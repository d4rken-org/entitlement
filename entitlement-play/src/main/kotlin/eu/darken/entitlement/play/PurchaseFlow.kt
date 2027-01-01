package eu.darken.entitlement.play

import android.app.Activity
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.Offer
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.LookupReport
import eu.darken.entitlement.core.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/**
 * Offers, the purchase check and the launch. Product details and launches run outside the owner, on the connection it
 * accepted, like acknowledgements; their failures reach it as [PlayInput.ActionFailed] / [PlayInput.LaunchReturned].
 */
internal class PurchaseFlow(
    /** The app's scope: a launch outlives the screen that started it. */
    private val scope: CoroutineScope,
    private val config: EntitlementConfig,
    private val store: EntitlementStore<PlayState>,
    private val inbox: Inbox,
    private val live: LiveConnection,
    private val scheduler: AckScheduler,
    private val diagnostics: Diagnostics,
    private val timings: PlayTimings,
    /** Where launchBillingFlow runs: the main thread (BillingClient docs). */
    private val main: CoroutineContext,
) {
    private val _busy = MutableStateFlow<BusyState>(BusyState.Idle)
    val busy: StateFlow<BusyState> = _busy.asStateFlow()

    private val launchIds = AtomicLong(1L)

    val outcomes: Flow<PurchaseOutcome> = store.outward.mapNotNull { (it as? PlayEffect.PurchaseFlowResult)?.toOutcome() }

    suspend fun purchaseStatus(target: ProProduct, timeoutMs: Long): PurchaseCheck {
        misuse(target, null, launching = false)?.let { return PurchaseCheck.CouldNotVerify(it) }
        return purchaseCheck(target, store.refresh(timeoutMs))
    }

    /** Every product the app sells: one-time products, and subscriptions with configured offers. */
    suspend fun offers(timeoutMs: Long): OffersResult {
        val sold = config.products.filter { it.type == ProductType.ONE_TIME || it.offers.isNotEmpty() }
        if (sold.isEmpty()) return OffersResult.Loaded(emptyList(), emptyList())
        val answers = coroutineScope {
            sold.groupBy { it.type }.map { (type, products) ->
                async { products to (withTimeoutOrNull(timeoutMs) { details(type, products) } ?: TypeDetails.Failed(BillingFailure.Timeout)) }
            }.awaitAll()
        }
        val failures = answers.mapNotNull { (it.second as? TypeDetails.Failed)?.cause }
        if (failures.size == answers.size) return OffersResult.Failed(failures.firstOrNull { it == BillingFailure.Unavailable } ?: failures.first())
        val offers = answers.flatMap { (products, answer) ->
            if (answer !is TypeDetails.Answered) return@flatMap emptyList()
            products.flatMap { productOffers(it, answer.details[it]) }
        }
        val unavailable = sold.filter { p -> offers.none { it.product == p } }
        return OffersResult.Loaded(offers, unavailable, failures.firstOrNull())
    }

    suspend fun launch(activity: Activity, target: ProProduct, offer: Offer?): LaunchResult {
        misuse(target, offer, launching = true)?.let { return LaunchResult.Failed(it) }
        if (!_busy.compareAndSet(BusyState.Idle, BusyState.Launching(target))) return LaunchResult.AlreadyBusy
        // On the app's scope: the caller's cancellation (a closed screen) only abandons the wait.
        val job = scope.async {
            try {
                launchHolding(activity, SheetLaunch(launchIds.getAndIncrement(), target, offer))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not on the app's scope: an escaping exception would cancel it.
                diagnostics.bug(sanitized("launch failed unexpectedly", e))
                LaunchResult.Failed(BillingFailure.Internal(Codes.ERROR, "launch failed: ${e::class.java.name}"))
            }
        }
        // Also when the scope was cancelled before the body started.
        job.invokeOnCompletion { _busy.value = BusyState.Idle }
        return job.await()
    }

    private suspend fun launchHolding(activity: Activity, launch: SheetLaunch): LaunchResult {
        val check = purchaseCheck(launch.product, store.refresh(timings.launchCheckMs))
        if (check != PurchaseCheck.Clear) return LaunchResult.Blocked(check)
        try {
            // Awaited before the sheet can open: the net must be in WorkManager if the process dies around the sheet.
            scheduler.armLaunchWatch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.log(LogPriority.WARN) { "arming the launch watch failed: ${e::class.java.name}" }
        }
        val opened = withTimeoutOrNull(timings.launchMs) { open(activity, launch) }
            ?: return LaunchResult.Failed(BillingFailure.Timeout)
        if (opened !is Opened.AlreadyOwned) return (opened as Opened.Done).result
        _busy.value = BusyState.Restoring(launch.product)
        return alreadyOwnedResult(launch.product, store.refresh(timings.ownedRestoreMs)) { store.snapshot() }
    }

    private sealed interface Opened {
        data class Done(val result: LaunchResult) : Opened
        data object AlreadyOwned : Opened
    }

    private suspend fun open(activity: Activity, launch: SheetLaunch): Opened {
        val target = launch.product
        val unavailable = Opened.Done(LaunchResult.Failed(BillingFailure.OfferUnavailable(target, launch.offer)))
        val answer = details(target.type, listOf(target))
        if (answer is TypeDetails.Failed) return Opened.Done(LaunchResult.Failed(answer.cause))
        val details = (answer as TypeDetails.Answered).details[target] ?: return unavailable
        val token = launch.offer?.let { offer ->
            // Never guess: an absent offer (withheld) and an ambiguous duplicate both leave the price unknown.
            details.offers.singleOrNull { it.matches(offer) }?.offerToken ?: return unavailable.also {
                diagnostics.log(LogPriority.WARN) {
                    "offer ${offer.basePlanId}/${offer.offerId} unavailable for ${target.id}, " +
                        "available=${details.offers.map { "${it.basePlanId}/${it.offerId}" }}"
                }
            }
        }
        val startSeq = store.providerState.seq
        val connection = live.await(inbox)
        val result = withContext(main) {
            val returned = try {
                connection.client.launchBillingFlow(activity, details, token)
            } catch (e: Exception) {
                diagnostics.bug(sanitized("launchBillingFlow threw", e))
                return@withContext PlayDriver.threw("launchBillingFlow", e)
            }
            // Posted before the main thread runs anything else, so it reaches the owner before the purchase update that
            // ends this sheet (or repeats this failure).
            inbox.post(PlayInput.LaunchReturned(launch, returned, startSeq, connection.id))
            if (returned.killsConnection) live.dead(connection)
            returned
        }
        return when (result.outcome) {
            Outcome.OK -> Opened.Done(LaunchResult.SheetShown(launch.id))
            Outcome.ALREADY_OWNED -> Opened.AlreadyOwned
            Outcome.CANCELLED -> Opened.Done(LaunchResult.Cancelled)
            Outcome.ITEM_UNAVAILABLE -> unavailable
            else -> {
                if (result.outcome == Outcome.PERMANENT) diagnostics.bug(IllegalStateException("Play rejected a launch: code=${result.code}"))
                Opened.Done(LaunchResult.Failed(result.toFailure().toBillingFailure()))
            }
        }
    }

    private sealed interface TypeDetails {
        /** Per requested product: its one detail, or null if Play returned none or more than one. */
        data class Answered(val details: Map<ProProduct, Details?>) : TypeDetails
        data class Failed(val cause: BillingFailure) : TypeDetails
    }

    /** One product details query; [products] are all of [type]. */
    private suspend fun details(type: ProductType, products: List<ProProduct>): TypeDetails {
        val startSeq = store.providerState.seq
        val connection = live.await(inbox)
        val (result, answer) = query(connection, type, products.map { it.id })
            ?: return TypeDetails.Failed(BillingFailure.Internal(Codes.ERROR, "queryProductDetails threw"))
        if (result.outcome != Outcome.OK) {
            inbox.post(PlayInput.ActionFailed(result, startSeq, connection.id))
            if (result.killsConnection) live.dead(connection)
            diagnostics.log(LogPriority.WARN) { "product details for $type failed: code=${result.code}" }
            // Merchandising (region, account, pulled product), not a defect.
            if (result.outcome == Outcome.ITEM_UNAVAILABLE) return TypeDetails.Answered(products.associateWith { null })
            if (result.outcome == Outcome.PERMANENT) diagnostics.bug(IllegalStateException("Play rejected product details: code=${result.code}"))
            return TypeDetails.Failed(result.toFailure().toBillingFailure())
        }
        answer.unfetched.forEach { diagnostics.log(LogPriority.WARN) { "Play did not fetch ${it.productId} (${it.type}): status=${it.status}" } }
        // A malformed id is the app's configuration defect; the other statuses fall out of the matching below.
        answer.unfetched.firstOrNull { it.invalidIdFormat }?.let {
            val message = "Invalid product id format: ${it.productId} (${it.type})"
            diagnostics.bug(IllegalStateException(message))
            return TypeDetails.Failed(BillingFailure.DeveloperError(Codes.DEVELOPER_ERROR, message))
        }
        answer.details.filterNot { d -> products.any { it.id == d.productId && it.type == d.type } }
            .forEach { diagnostics.log(LogPriority.WARN) { "skipping unrequested product ${it.productId} (${it.type})" } }
        return TypeDetails.Answered(
            products.associateWith { p ->
                // Exactly one: with several, which one Play meant is unknown, and a guess sells the wrong product.
                val matches = answer.details.filter { it.productId == p.id && it.type == p.type }
                matches.singleOrNull().also {
                    if (it == null) diagnostics.log(LogPriority.WARN) { "expected 1 detail for ${p.id}, got ${matches.size}" }
                }
            },
        )
    }

    /** Null if the call threw. */
    private suspend fun query(connection: Connection, type: ProductType, ids: List<String>): Pair<PlayResult, DetailsAnswer>? =
        suspendCancellableCoroutine { cont ->
            // A second callback, or one after a throw, is a no-op.
            val answered = AtomicBoolean(false)
            try {
                connection.client.queryProductDetails(type, ids) { result, answer ->
                    if (answered.compareAndSet(false, true)) cont.resume(result to answer)
                }
            } catch (e: Exception) {
                if (answered.compareAndSet(false, true)) {
                    diagnostics.log(LogPriority.WARN) { "queryProductDetails threw ${e::class.java.name}" }
                    cont.resume(null)
                }
            }
        }

    /** A target the app didn't configure, or an offer its product doesn't have: the app's defect, reported once here. */
    private fun misuse(target: ProProduct, offer: Offer?, launching: Boolean): BillingFailure? {
        val problem = when {
            target !in config.products -> "${target.id} is not a configured product"
            !launching -> null
            target.type == ProductType.SUBSCRIPTION && offer !in target.offers -> "${target.id} has no offer $offer"
            target.type == ProductType.ONE_TIME && offer != null -> "${target.id} is a one-time product, it has no offers"
            else -> null
        } ?: return null
        diagnostics.bug(IllegalArgumentException(problem))
        return BillingFailure.DeveloperError(Codes.DEVELOPER_ERROR, problem)
    }
}

private fun OfferDetails.matches(offer: Offer) = basePlanId == offer.basePlanId && offerId == offer.offerId

/** What [product] can be sold as, from its one detail. */
internal fun productOffers(product: ProProduct, details: Details?): List<ProductOffer> = when {
    details == null -> emptyList()
    product.type == ProductType.ONE_TIME -> listOfNotNull(details.oneTimePrice?.let { ProductOffer(product, null, it, null, false) })
    else -> product.offers.mapNotNull { offer ->
        val match = details.offers.singleOrNull { it.matches(offer) } ?: return@mapNotNull null
        val recurring = match.phases.lastOrNull() ?: return@mapNotNull null
        ProductOffer(product, offer, recurring.formattedPrice, recurring.billingPeriod, match.phases.any { it.priceMicros == 0L })
    }
}

/**
 * The purchase check, first match wins. [report] null: the lookup didn't answer in time. What the lookup itself
 * confirmed counts as much as the view it committed.
 */
internal fun purchaseCheck(target: ProProduct, report: LookupReport?): PurchaseCheck {
    if (report == null) return PurchaseCheck.CouldNotVerify(BillingFailure.Timeout)
    if (!report.isComplete) return PurchaseCheck.CouldNotVerify(report.failure.toBillingFailure())
    val v = report.view
    return when {
        report.pendingProducts.isNotEmpty() || v.pending.any { it.product != null } -> PurchaseCheck.PaymentPending
        report.confirmedProducts.isNotEmpty() || v.owned.any { it.product != null } -> PurchaseCheck.AlreadyPro(v)
        target.type == ProductType.ONE_TIME && v.hasAutoRenewing -> PurchaseCheck.RenewingSubscription
        else -> PurchaseCheck.Clear
    }
}

/** After Play said [target] is already owned: what the silent restore found. [now] when it didn't answer in time. */
internal fun alreadyOwnedResult(target: ProProduct, report: LookupReport?, now: () -> EntitlementView): LaunchResult {
    val v = report?.view ?: now()
    return when {
        target.id in report?.confirmedProducts.orEmpty() || v.owned.any { target.id in it.productIds } ->
            LaunchResult.AlreadyOwnedRestored(v)
        target.id in report?.pendingProducts.orEmpty() || v.pending.any { target.id in it.productIds } ->
            LaunchResult.AlreadyOwnedPending
        report == null -> LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.Timeout)
        report.isComplete -> LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.OwnershipMismatch)
        else -> LaunchResult.AlreadyOwnedUnreconciled(report.failure.toBillingFailure())
    }
}

internal fun PlayEffect.PurchaseFlowResult.toOutcome(): PurchaseOutcome {
    val launch = launch
    val kind = when {
        result.outcome == Outcome.CANCELLED -> PurchaseOutcome.Kind.Cancelled
        result.outcome == Outcome.ALREADY_OWNED -> PurchaseOutcome.Kind.AlreadyOwned
        result.outcome == Outcome.ITEM_UNAVAILABLE && launch != null ->
            PurchaseOutcome.Kind.Failed(BillingFailure.OfferUnavailable(launch.product, launch.offer))
        else -> PurchaseOutcome.Kind.Failed(result.toFailure().toBillingFailure())
    }
    return PurchaseOutcome(launch?.id, kind)
}
