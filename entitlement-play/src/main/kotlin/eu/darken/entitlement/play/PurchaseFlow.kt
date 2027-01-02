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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/**
 * Offers, the purchase check and the launch. Product details and launches run outside the owner, on the connection it
 * accepted, like acknowledgements; their failures reach it as [PlayInput.ActionFailed] / [PlayInput.LaunchReturned].
 */
internal class PurchaseFlow(
    private val scope: CoroutineScope,
    private val config: EntitlementConfig,
    private val store: EntitlementStore<PlayState>,
    private val inbox: Inbox,
    private val live: LiveConnection,
    private val scheduler: AckScheduler,
    private val diagnostics: Diagnostics,
    private val timings: PlayTimings,
    private val main: CoroutineContext,
    private val tracker: BusyTracker,
) {
    val busy: StateFlow<BusyState> = tracker.state

    private val launchIds = AtomicLong(1L)

    // Not ConcurrentHashMap.newKeySet(): that is API 24, and minSdk is 23.
    private val reportedMisuse: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    val outcomes: Flow<PurchaseOutcome> = store.outward.mapNotNull { (it as? PlayEffect.PurchaseFlowResult)?.toOutcome() }

    suspend fun purchaseStatus(target: ProProduct, timeoutMs: Long): PurchaseCheck {
        misuse(target, null, launching = false)?.let { return PurchaseCheck.CouldNotVerify(it) }
        return purchaseCheck(target, store.refresh(timeoutMs), config.products)
    }

    /** Every product the app sells: one-time products, and subscriptions with configured offers. */
    suspend fun offers(timeoutMs: Long): OffersResult {
        val sold = config.products.filter { it.type == ProductType.ONE_TIME || it.offers.isNotEmpty() }
        if (sold.isEmpty()) return OffersResult.Loaded(emptyList(), emptyList())
        // The connection last failed with BILLING_UNAVAILABLE: answer that now rather than wait out the timeout for an
        // attempt that would likely say it again. Asking still starts that attempt, for a later call. One read of the
        // owner's state: the live connection can drop before the owner has heard why.
        val known = store.providerState
        if (known.unavailable && !known.connUp) {
            inbox.post(PlayInput.Demand)
            return OffersResult.Failed(BillingFailure.Unavailable)
        }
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
        if (!tracker.tryLaunch(target)) return LaunchResult.AlreadyBusy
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
        job.invokeOnCompletion { tracker.launchEnded() }
        return job.await()
    }

    private suspend fun launchHolding(activity: Activity, launch: SheetLaunch): LaunchResult {
        val check = purchaseCheck(launch.product, store.refresh(timings.launchCheckMs), config.products)
        if (check != PurchaseCheck.Clear) return LaunchResult.Blocked(check)
        armLaunchWatch()
        val ready = when (val prepared = withTimeoutOrNull(timings.launchMs) { prepare(launch) }) {
            null -> return LaunchResult.Failed(BillingFailure.Timeout)
            is Prepared.Done -> return prepared.result
            is Prepared.Ready -> prepared
        }
        // Not under the timeout: once the call ran, the sheet may be open, and what it returned must be acted on.
        val result = when (val committed = withContext(main) { commit(activity, launch, ready) }) {
            is Committed.Done -> return committed.result
            is Committed.Returned -> committed.result
        }
        val unavailable = LaunchResult.Failed(BillingFailure.OfferUnavailable(launch.product, launch.offer))
        return when (result.outcome) {
            Outcome.OK -> LaunchResult.SheetShown(launch.id)
            Outcome.CANCELLED -> LaunchResult.Cancelled
            Outcome.ITEM_UNAVAILABLE -> unavailable
            Outcome.ALREADY_OWNED -> {
                tracker.launchRestoring(launch.product)
                alreadyOwnedResult(launch.product, store.refresh(timings.ownedRestoreMs)) { store.snapshot() }
            }
            else -> {
                if (result.code == Codes.DEVELOPER_ERROR) diagnostics.bug(IllegalStateException("Play rejected a launch: code=${result.code}"))
                LaunchResult.Failed(result.toFailure().toBillingFailure())
            }
        }
    }

    /** Awaited: the net must be in WorkManager before the sheet can open, in case the process dies around it. */
    private suspend fun armLaunchWatch() {
        try {
            scheduler.armLaunchWatch()
        } catch (e: CancellationException) {
            // The enqueue's own cancellation is a failure to arm; only this launch's cancellation ends it.
            currentCoroutineContext().ensureActive()
            diagnostics.log(LogPriority.WARN) { "arming the launch watch was cancelled" }
        } catch (e: Exception) {
            diagnostics.log(LogPriority.WARN) { "arming the launch watch failed: ${e::class.java.name}" }
        }
    }

    private sealed interface Prepared {
        data class Done(val result: LaunchResult) : Prepared
        class Ready(val details: Details, val offerToken: String?) : Prepared
    }

    private suspend fun prepare(launch: SheetLaunch): Prepared {
        val target = launch.product
        val answer = details(target.type, listOf(target))
        if (answer is TypeDetails.Failed) return Prepared.Done(LaunchResult.Failed(answer.cause))
        val details = (answer as TypeDetails.Answered).details[target]
        // Only what offers() would list.
        if (details == null || productOffers(target, details).none { it.offer == launch.offer }) {
            diagnostics.log(LogPriority.WARN) {
                "${target.id} ${launch.offer?.let { "${it.basePlanId}/${it.offerId} " } ?: ""}unavailable, " +
                    "offers=${details?.offers?.map { "${it.basePlanId}/${it.offerId}" }}"
            }
            return Prepared.Done(LaunchResult.Failed(BillingFailure.OfferUnavailable(target, launch.offer)))
        }
        val token = launch.offer?.let { offer -> details.offers.single { it.matches(offer) }.offerToken }
        live.await(inbox)
        return Prepared.Ready(details, token)
    }

    private sealed interface Committed {
        data class Done(val result: LaunchResult) : Committed
        data class Returned(val result: PlayResult) : Committed
    }

    /** On the main thread and without suspending, so the call directly follows the last look at the owner's state. */
    private fun commit(activity: Activity, launch: SheetLaunch, ready: Prepared.Ready): Committed {
        val connection = live.current.value
            ?: return Committed.Done(LaunchResult.Failed(BillingFailure.ServiceUnavailable))
        // One read: the lookup's completeness and what the view says must come from the same step.
        val (state, view) = store.providerView()
            ?: return Committed.Done(LaunchResult.Blocked(PurchaseCheck.CouldNotVerify(BillingFailure.Internal(Codes.ERROR, ""))))
        // The view only vouches while the latest complete lookup is the live connection's: after a reconnect whose
        // lookup hasn't answered, or a newer partial one, "nothing owned" means "not known".
        val last = state.lastLookup
        if (!state.connUp || state.connId != connection.id || last == null || !last.isComplete || last.connId != connection.id) {
            return Committed.Done(LaunchResult.Blocked(PurchaseCheck.CouldNotVerify(BillingFailure.ServiceUnavailable)))
        }
        // Play said something is owned since the check, and the silent lookup hasn't told the view yet.
        if (state.reconciling != null) return Committed.Done(LaunchResult.AlreadyBusy)
        // What the owner learned since the check counts too: a purchase or pending payment that arrived meanwhile.
        blockers(launch.product, view, config.products).let { if (it != PurchaseCheck.Clear) return Committed.Done(LaunchResult.Blocked(it)) }
        // A screen closed during the preparation; the user starts again from the one that replaced it.
        if (!connection.client.canHost(activity)) return Committed.Done(LaunchResult.Cancelled)
        val startSeq = state.seq
        val returned = try {
            connection.client.launchBillingFlow(activity, ready.details, ready.offerToken)
        } catch (e: Exception) {
            diagnostics.bug(sanitized("launchBillingFlow threw", e))
            return Committed.Done(LaunchResult.Failed(PlayDriver.threw("launchBillingFlow", e).toFailure().toBillingFailure()))
        }
        // Before the main looper runs PBL 8.3's repeat of this failure to the purchases listener.
        val launchReturned = PlayInput.LaunchReturned(launch, returned, startSeq, connection.id)
        if (returned.killsConnection) live.dead(connection) { inbox.post(launchReturned) } else inbox.post(launchReturned)
        return Committed.Returned(returned)
    }

    private sealed interface TypeDetails {
        /** Per requested product: its one detail, or null if Play returned none or more than one. */
        data class Answered(val details: Map<ProProduct, Details?>) : TypeDetails
        data class Failed(val cause: BillingFailure) : TypeDetails
    }

    /** One product details query; [products] are all of [type]. */
    private suspend fun details(type: ProductType, products: List<ProProduct>): TypeDetails {
        val connection = live.await(inbox)
        val (result, answer) = query(connection, type, products.map { it.id })
            ?: return TypeDetails.Failed(BillingFailure.Internal(Codes.ERROR, "queryProductDetails threw"))
        if (result.outcome != Outcome.OK) {
            diagnostics.log(LogPriority.WARN) { "product details for $type failed: code=${result.code}" }
            // Merchandising (region, account, pulled product), not a defect.
            if (result.outcome == Outcome.ITEM_UNAVAILABLE) return TypeDetails.Answered(products.associateWith { null })
            if (result.code == Codes.DEVELOPER_ERROR) diagnostics.bug(IllegalStateException("Play rejected product details: code=${result.code}"))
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
                val matches = answer.details.filter { it.productId == p.id && it.type == p.type }
                matches.singleOrNull().also {
                    if (it == null) diagnostics.log(LogPriority.WARN) { "expected 1 detail for ${p.id}, got ${matches.size}" }
                }
            },
        )
    }

    /** Null if the call threw. A failure reaches the owner even when nobody waits for the answer any more. */
    private suspend fun query(connection: Connection, type: ProductType, ids: List<String>): Pair<PlayResult, DetailsAnswer>? {
        val startSeq = store.providerState.seq
        return suspendCancellableCoroutine { cont ->
            // A second callback, or one after a throw, is a no-op.
            val answered = AtomicBoolean(false)
            try {
                connection.client.queryProductDetails(type, ids) { result, answer ->
                    if (answered.compareAndSet(false, true)) {
                        if (result.outcome != Outcome.OK) {
                            val failed = PlayInput.ActionFailed(result, startSeq, connection.id)
                            if (result.killsConnection) live.dead(connection) { inbox.post(failed) } else inbox.post(failed)
                        }
                        cont.resume(result to answer)
                    }
                }
            } catch (e: Exception) {
                if (answered.compareAndSet(false, true)) {
                    diagnostics.log(LogPriority.WARN) { "queryProductDetails threw ${e::class.java.name}" }
                    cont.resume(null)
                }
            }
        }
    }

    /** A target the app didn't configure, or an offer its product doesn't have: the app's defect, reported once each. */
    private fun misuse(target: ProProduct, offer: Offer?, launching: Boolean): BillingFailure? {
        val problem = when {
            target !in config.products -> "${target.id} is not a configured product"
            !launching -> null
            target.type == ProductType.SUBSCRIPTION && offer !in target.offers -> "${target.id} has no offer $offer"
            target.type == ProductType.ONE_TIME && offer != null -> "${target.id} is a one-time product, it has no offers"
            else -> null
        } ?: return null
        if (reportedMisuse.add(problem)) diagnostics.bug(IllegalArgumentException(problem))
        return BillingFailure.DeveloperError(Codes.DEVELOPER_ERROR, problem)
    }
}

/**
 * [BusyState] from its two sources: the launch in flight, and the silent lookup after a sheet ended with "already owned"
 * ([PlayState.reconciling]). A running launch's state wins. Thread-safe.
 */
internal class BusyTracker {
    private var launch: BusyState? = null
    private var reconciling: ProProduct? = null
    private val _state = MutableStateFlow<BusyState>(BusyState.Idle)
    val state: StateFlow<BusyState> = _state.asStateFlow()

    /** Claims busy for [product]'s launch; false while anything is busy. */
    @Synchronized
    fun tryLaunch(product: ProProduct): Boolean {
        if (_state.value != BusyState.Idle) return false
        launch = BusyState.Launching(product)
        publish()
        return true
    }

    @Synchronized
    fun launchRestoring(product: ProProduct) {
        launch = BusyState.Restoring(product)
        publish()
    }

    @Synchronized
    fun launchEnded() {
        launch = null
        publish()
    }

    @Synchronized
    fun reconciling(product: ProProduct?) {
        reconciling = product
        publish()
    }

    private fun publish() {
        _state.value = launch ?: reconciling?.let { BusyState.Restoring(it) } ?: BusyState.Idle
    }
}

private fun OfferDetails.matches(offer: Offer) = basePlanId == offer.basePlanId && offerId == offer.offerId

/** What [product] can be sold as, from its one detail. Never a guess: an offer Play lists twice is not sold. */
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
internal fun purchaseCheck(target: ProProduct, report: LookupReport?, products: List<ProProduct>): PurchaseCheck {
    if (report == null) return PurchaseCheck.CouldNotVerify(BillingFailure.Timeout)
    if (!report.isComplete) return PurchaseCheck.CouldNotVerify(report.failure.toBillingFailure())
    return blockers(target, report.view, products, report.pendingProducts.isNotEmpty(), report.confirmedProducts)
}

/**
 * What [v] says against buying [target] (D13): a subscriber whose subscription no longer renews may still buy a
 * one-time product, but no one-time product is sold twice, e.g. a new lifetime id to the owner of a legacy one.
 * [pending] and [confirmed]: a lookup's own findings beyond [v], [confirmed] typed by [products].
 */
internal fun blockers(
    target: ProProduct,
    v: EntitlementView,
    products: List<ProProduct>,
    pending: Boolean = false,
    confirmed: List<String> = emptyList(),
): PurchaseCheck {
    val ownedKnown = v.owned.mapNotNull { it.product } + confirmed.mapNotNull { id -> products.find { it.id == id } }
    return when {
        pending || v.pending.any { it.product != null } -> PurchaseCheck.PaymentPending
        target.type == ProductType.ONE_TIME && ownedKnown.any { it.type == ProductType.ONE_TIME } -> PurchaseCheck.AlreadyPro(v)
        target.type == ProductType.SUBSCRIPTION && ownedKnown.isNotEmpty() -> PurchaseCheck.AlreadyPro(v)
        v.hasAutoRenewing -> PurchaseCheck.RenewingSubscription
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
        result.outcome == Outcome.ALREADY_OWNED -> unreconciled?.let { PurchaseOutcome.Kind.Failed(it) } ?: PurchaseOutcome.Kind.AlreadyOwned
        result.code == Codes.BILLING_UNAVAILABLE -> PurchaseOutcome.Kind.PaymentDeclined
        result.outcome == Outcome.ITEM_UNAVAILABLE && launch != null ->
            PurchaseOutcome.Kind.Failed(BillingFailure.OfferUnavailable(launch.product, launch.offer))
        else -> PurchaseOutcome.Kind.Failed(result.toFailure().toBillingFailure())
    }
    return PurchaseOutcome(launch?.id, kind)
}
