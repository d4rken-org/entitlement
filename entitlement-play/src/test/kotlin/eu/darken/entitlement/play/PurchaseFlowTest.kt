package eu.darken.entitlement.play

import android.app.Activity
import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.Offer
import eu.darken.entitlement.OwnedPurchase
import eu.darken.entitlement.PendingPayment
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.core.LookupReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val LEGACY_IAP_ID = "upgrade.premium"

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseFlowTest {
    private val now = 100 * DAY
    private val base = Offer("base-plan")
    private val trial = Offer("base-plan", "trial")
    private val sub = ProProduct(SUB_ID, SUBSCRIPTION, listOf(base, trial))
    private val iap = ProProduct(IAP_ID, ONE_TIME)

    /** No longer sold: a subscription without offers is never asked about. */
    private val legacy = ProProduct("legacy.sub", SUBSCRIPTION)
    private val config = EntitlementConfig(listOf(sub, iap, legacy))
    private val activity = Activity()

    private fun phase(price: String, period: String, micros: Long) = PricingPhase(price, period, micros)

    private fun subDetails(vararg offers: OfferDetails, id: String = SUB_ID) = Details(id, SUBSCRIPTION, null, offers.toList(), Unit)

    private val baseOffer = OfferDetails("base-plan", null, "token-base", listOf(phase("€2.99", "P1M", 2_990_000)))
    private val trialOffer = OfferDetails(
        "base-plan", "trial", "token-trial",
        listOf(phase("Free", "P1W", 0), phase("€2.99", "P1M", 2_990_000)),
    )
    private val iapDetails = Details(IAP_ID, ONE_TIME, "€9.99", emptyList(), Unit)

    private class Setup(
        val edge: FakePort,
        val stack: PlayStack,
        val billing: PlayBillingImpl,
        val hooks: TestHooks,
        val scheduler: FakeScheduler,
    )

    private fun TestScope.setup(
        connect: Boolean = true,
        main: CoroutineContext = EmptyCoroutineContext,
        config: EntitlementConfig = this@PurchaseFlowTest.config,
        configure: FakePort.() -> Unit = {},
    ): Setup {
        val edge = FakePort(backgroundScope)
        edge.catalogue = listOf(subDetails(baseOffer, trialOffer), iapDetails)
        edge.configure()
        val hooks = TestHooks()
        val scheduler = FakeScheduler(edge.events)
        val stack = playStack(
            backgroundScope, config, edge, FakeStorage(), { now + testScheduler.currentTime }, hooks,
            EmptyCoroutineContext, scheduler, main = main,
        )
        stack.start()
        runCurrent()
        if (connect) {
            edge.up()
            runCurrent()
        }
        return Setup(edge, stack, PlayBillingImpl(stack) { null }, hooks, scheduler)
    }

    // ---- offers ----

    @Test
    fun `offers carry Play's price, period and trial, for what the app sells`() = runTest {
        val s = setup()
        val result = s.billing.offers()
        assertIs<OffersResult.Loaded>(result)
        assertEquals(
            listOf(
                ProductOffer(sub, base, "€2.99", "P1M", freeTrial = false),
                ProductOffer(sub, trial, "€2.99", "P1M", freeTrial = true),
                ProductOffer(iap, null, "€9.99", null, freeTrial = false),
            ),
            result.offers,
        )
        assertEquals(emptyList(), result.unavailable)
        assertEquals(null, result.failure)
        // One query per product type; the legacy subscription isn't asked about.
        assertEquals(setOf(SUBSCRIPTION to listOf(SUB_ID), ONE_TIME to listOf(IAP_ID)), s.edge.detailQueries.toSet())
    }

    @Test
    fun `a withheld offer is left out, a product with nothing to sell is unavailable`() = runTest {
        val s = setup { catalogue = listOf(subDetails(baseOffer)) }
        val result = s.billing.offers() as OffersResult.Loaded
        assertEquals(listOf(ProductOffer(sub, base, "€2.99", "P1M", false)), result.offers)
        assertEquals(listOf(iap), result.unavailable)
    }

    @Test
    fun `duplicate and unrequested details are never guessed from`() = runTest {
        val s = setup {
            catalogue = listOf(subDetails(baseOffer), subDetails(baseOffer), iapDetails)
            detailsAnswers[ONE_TIME] = { PlayResult.OK to DetailsAnswer(listOf(iapDetails, iapDetails.copy(productId = "other"))) }
        }
        val result = s.billing.offers() as OffersResult.Loaded
        assertEquals(listOf(ProductOffer(iap, null, "€9.99", null, false)), result.offers)
        assertEquals(listOf(sub), result.unavailable)
        // Two offers matching one configured offer are as ambiguous as two details.
        s.edge.catalogue = listOf(subDetails(baseOffer, baseOffer.copy(offerToken = "other")), iapDetails)
        assertEquals(listOf(sub), (s.billing.offers() as OffersResult.Loaded).unavailable)
    }

    @Test
    fun `merchandising is unavailability, a malformed id is the app's defect`() = runTest {
        val s = setup {
            detailsAnswers[SUBSCRIPTION] = { PlayResult(Codes.ITEM_UNAVAILABLE) to DetailsAnswer(emptyList()) }
            detailsAnswers[ONE_TIME] = {
                PlayResult.OK to DetailsAnswer(emptyList(), listOf(Unfetched(IAP_ID, ONE_TIME, invalidIdFormat = true, status = 1)))
            }
        }
        val result = s.billing.offers() as OffersResult.Loaded
        assertEquals(emptyList(), result.offers)
        assertEquals(listOf(sub, iap), result.unavailable)
        val failure = result.failure
        assertIs<BillingFailure.DeveloperError>(failure)
        assertEquals(Codes.DEVELOPER_ERROR, failure.code)
        assertEquals(1, s.hooks.bugs.size)
    }

    @Test
    fun `one product type failing keeps the other's offers, both failing is a failure`() = runTest {
        val s = setup { detailsAnswers[ONE_TIME] = { NET to DetailsAnswer(emptyList()) } }
        val partial = s.billing.offers() as OffersResult.Loaded
        assertEquals(listOf(sub), partial.offers.map { it.product }.distinct())
        assertEquals(listOf(iap), partial.unavailable)
        assertEquals(BillingFailure.Network, partial.failure)

        // Unavailable is the failure that says most, whichever product type reported it.
        s.edge.detailsAnswers[SUBSCRIPTION] = { NET to DetailsAnswer(emptyList()) }
        s.edge.detailsAnswers[ONE_TIME] = { BU to DetailsAnswer(emptyList()) }
        assertEquals(OffersResult.Failed(BillingFailure.Unavailable), s.billing.offers())
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a device that can't do something is no app defect`() = runTest {
        val s = setup { detailsAnswers[ONE_TIME] = { PlayResult(Codes.FEATURE_NOT_SUPPORTED) to DetailsAnswer(emptyList()) } }
        assertEquals(BillingFailure.DeveloperError(Codes.FEATURE_NOT_SUPPORTED, ""), (s.billing.offers() as OffersResult.Loaded).failure)
        s.edge.launchAnswer = { PlayResult(Codes.FEATURE_NOT_SUPPORTED) }
        s.billing.launch(activity, sub, base)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a killing answer reaches the owner even after the caller gave up`() = runTest {
        val s = setup {
            detailsAnswers[SUBSCRIPTION] = {
                delay(2_000L)
                DISCONNECTED to DetailsAnswer(emptyList())
            }
        }
        assertEquals(BillingFailure.Timeout, (s.billing.offers(timeoutMs = 1_000L) as OffersResult.Loaded).failure)
        assertTrue(s.stack.store.providerState.connUp)
        advanceTimeBy(1_500L)
        runCurrent()
        assertFalse(s.stack.store.providerState.connUp)
        assertTrue(s.edge.clients.first().ended)
    }

    @Test
    fun `a details query that never answers or throws fails the offers in time`() = runTest {
        val s = setup { detailsAnswers[ONE_TIME] = { CompletableDeferred<Nothing>().await() } }
        s.edge.detailsAnswers[SUBSCRIPTION] = { CompletableDeferred<Nothing>().await() }
        val started = testScheduler.currentTime
        assertEquals(OffersResult.Failed(BillingFailure.Timeout), s.billing.offers(timeoutMs = 1_000L))
        assertEquals(1_000L, testScheduler.currentTime - started)

        s.edge.detailsThrows = IllegalStateException("binder")
        assertIs<BillingFailure.Internal>((s.billing.offers() as OffersResult.Failed).cause)
    }

    @Test
    fun `offers wait for a connection, and cut the reconnect backoff short`() = runTest {
        val s = setup(connect = false)
        s.edge.lose(NET) // backing off for 2 s
        runCurrent()
        val offers = async { s.billing.offers() }
        runCurrent()
        assertEquals(2, s.edge.clients.size) // Demand reconnected at once
        s.edge.up()
        runCurrent()
        assertIs<OffersResult.Loaded>(offers.await())
    }

    @Test
    fun `offers waiting on a connection attempt that fails get the next one without the backoff`() = runTest {
        val s = setup(connect = false) // the first setup is still running
        val offers = async { s.billing.offers() }
        runCurrent()
        s.edge.lose(NET)
        runCurrent()
        assertEquals(2, s.edge.clients.size)
        s.edge.up()
        runCurrent()
        assertTrue(offers.isCompleted) // no virtual time passed: nothing waited out a backoff
        assertIs<OffersResult.Loaded>(offers.await())
    }

    @Test
    fun `offers fail at once while the connection last failed with BILLING_UNAVAILABLE, and the next call reconnects`() = runTest {
        val s = setup(connect = false)
        s.edge.lose(BU) // backing off
        runCurrent()
        val offers = async { s.billing.offers() }
        runCurrent()
        assertTrue(offers.isCompleted) // no virtual time passed: nothing waited for the timeout
        assertEquals(OffersResult.Failed(BillingFailure.Unavailable), offers.await())
        assertEquals(2, s.edge.clients.size) // it still asked for a connection
        assertTrue(s.edge.detailQueries.isEmpty())

        s.edge.up() // Play billing works again
        runCurrent()
        assertIs<OffersResult.Loaded>(s.billing.offers())
    }

    @Test
    fun `offers still wait for a connection whose last failure wasn't BILLING_UNAVAILABLE`() = runTest {
        val s = setup(connect = false)
        s.edge.lose(BU)
        runCurrent()
        assertEquals(OffersResult.Failed(BillingFailure.Unavailable), s.billing.offers())
        runCurrent() // the reconnect it asked for starts
        s.edge.lose(NET) // and fails differently
        runCurrent()
        val offers = async { s.billing.offers() }
        runCurrent()
        assertFalse(offers.isCompleted)
        s.edge.up()
        runCurrent()
        assertIs<OffersResult.Loaded>(offers.await())
    }

    @Test
    fun `one details query per product type, and a product Play leaves out is unavailable`() = runTest {
        val other = ProProduct("other.iap", ONE_TIME)
        val s = setup(config = EntitlementConfig(listOf(sub, iap, other)))
        val result = s.billing.offers() as OffersResult.Loaded
        assertEquals(2, s.edge.detailQueries.size)
        assertEquals(setOf(SUBSCRIPTION to listOf(SUB_ID), ONE_TIME to listOf(IAP_ID, "other.iap")), s.edge.detailQueries.toSet())
        assertEquals(listOf(other), result.unavailable)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a product Play answers only with an unrequested row is unavailable, at launch too`() = runTest {
        val s = setup { detailsAnswers[ONE_TIME] = { PlayResult.OK to DetailsAnswer(listOf(iapDetails.copy(productId = "other"))) } }
        assertEquals(listOf(iap), (s.billing.offers() as OffersResult.Loaded).unavailable)
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(iap, null)), s.billing.launch(activity, iap, null))
        assertTrue(s.edge.launched.isEmpty())
    }

    @Test
    fun `a product Play didn't fetch for another reason is unavailable, without a failure or a defect`() = runTest {
        val s = setup {
            detailsAnswers[ONE_TIME] = {
                PlayResult.OK to DetailsAnswer(emptyList(), listOf(Unfetched(IAP_ID, ONE_TIME, invalidIdFormat = false, status = 2)))
            }
        }
        val result = s.billing.offers() as OffersResult.Loaded
        assertEquals(listOf(iap), result.unavailable)
        assertEquals(null, result.failure)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `BILLING_UNAVAILABLE from a details query counts for availability, but a live connection is still asked`() = runTest {
        val s = setup { detailsAnswers[ONE_TIME] = { BU to DetailsAnswer(emptyList()) } }
        s.billing.offers()
        runCurrent()
        assertTrue(s.stack.store.providerState.unavailable)
        val asked = s.edge.detailQueries.size
        s.edge.detailsAnswers.remove(ONE_TIME)
        assertIs<OffersResult.Loaded>(s.billing.offers())
        assertEquals(asked + 2, s.edge.detailQueries.size)

        // The connection drops, and offers() runs before the owner has heard why: not a BILLING_UNAVAILABLE failure.
        s.edge.detailsAnswers[ONE_TIME] = { BU to DetailsAnswer(emptyList()) }
        s.billing.offers()
        runCurrent()
        s.edge.detailsAnswers.remove(ONE_TIME)
        s.edge.disconnect()
        val offers = async(start = CoroutineStart.UNDISPATCHED) { s.billing.offers() }
        assertFalse(offers.isCompleted)
        runCurrent()
        s.edge.up()
        runCurrent()
        assertIs<OffersResult.Loaded>(offers.await())
    }

    // ---- the purchase check ----

    private fun view(
        owned: List<OwnedPurchase> = emptyList(),
        pending: List<PendingPayment> = emptyList(),
    ) = EntitlementView(Entitlement.Free(FreeBasis.NoHistory), settled = true, historyKnown = true, owned = owned, pending = pending, source = Source.PLAY)

    private fun report(v: EntitlementView, complete: Boolean = true, confirmed: List<String> = emptyList(), pending: List<String> = emptyList()) =
        LookupReport(v, complete, if (complete) null else NET.toFailure(), confirmed, pending)

    private fun ownedSub(autoRenewing: Boolean) = OwnedPurchase(listOf(SUB_ID), sub, 0L, autoRenewing, acknowledged = true)
    private val renewingLegacy = OwnedPurchase(listOf("legacy.other"), null, 0L, autoRenewing = true, acknowledged = true)

    /** No longer sold, still Pro. */
    private val legacyIap = ProProduct(LEGACY_IAP_ID, ONE_TIME)

    private fun check(target: ProProduct, report: LookupReport?) = purchaseCheck(target, report, config.products + legacyIap)

    @Test
    fun `the purchase check, first match wins`() {
        assertEquals(PurchaseCheck.CouldNotVerify(BillingFailure.Timeout), check(iap, null))
        assertEquals(PurchaseCheck.CouldNotVerify(BillingFailure.Network), check(iap, report(view(), complete = false, confirmed = listOf(SUB_ID))))
        assertEquals(PurchaseCheck.CouldNotVerify(BillingFailure.Network), check(iap, report(view(), complete = false, confirmed = listOf(IAP_ID))))
        val waiting = view(owned = listOf(ownedSub(true)), pending = listOf(PendingPayment(listOf(IAP_ID), iap)))
        assertEquals(PurchaseCheck.PaymentPending, check(sub, report(waiting)))
        assertEquals(PurchaseCheck.PaymentPending, check(sub, report(view(), pending = listOf(IAP_ID))))
        // An unknown product's pending payment locks nothing.
        assertEquals(PurchaseCheck.Clear, check(sub, report(view(pending = listOf(PendingPayment(listOf("x"), null))))))
        // A subscription that no longer renews: the subscriber may switch to the one-time product, not subscribe again.
        val owner = view(owned = listOf(ownedSub(false)))
        assertEquals(PurchaseCheck.Clear, check(iap, report(owner)))
        assertEquals(PurchaseCheck.AlreadyPro(owner), check(sub, report(owner)))
        assertEquals(PurchaseCheck.AlreadyPro(view()), check(sub, report(view(), confirmed = listOf(SUB_ID))))
        assertEquals(PurchaseCheck.Clear, check(iap, report(view(), confirmed = listOf(SUB_ID))))
        // The one-time product owned blocks both.
        val lifetime = view(owned = listOf(OwnedPurchase(listOf(IAP_ID), iap, 0L, autoRenewing = false, acknowledged = true)))
        assertEquals(PurchaseCheck.AlreadyPro(lifetime), check(iap, report(lifetime)))
        assertEquals(PurchaseCheck.AlreadyPro(lifetime), check(sub, report(lifetime)))
        assertEquals(PurchaseCheck.AlreadyPro(view()), check(iap, report(view(), confirmed = listOf(IAP_ID))))
        // Any known one-time product owned blocks a one-time target: the owner of a legacy id isn't sold the new one.
        val legacyLifetime = view(owned = listOf(OwnedPurchase(listOf(LEGACY_IAP_ID), legacyIap, 0L, false, true)))
        assertEquals(PurchaseCheck.AlreadyPro(legacyLifetime), check(iap, report(legacyLifetime)))
        assertEquals(PurchaseCheck.AlreadyPro(legacyLifetime), check(sub, report(legacyLifetime)))
        assertEquals(PurchaseCheck.AlreadyPro(view()), check(iap, report(view(), confirmed = listOf(LEGACY_IAP_ID))))
        // A product the app doesn't know blocks nothing unless it renews.
        val unknownLifetime = view(owned = listOf(OwnedPurchase(listOf("other.iap"), null, 0L, false, true)))
        assertEquals(PurchaseCheck.Clear, check(iap, report(unknownLifetime)))
        assertEquals(PurchaseCheck.Clear, check(iap, report(view(), confirmed = listOf("other.iap"))))
        // Anything that renews, unknown products included, blocks either target.
        val legacyRenews = view(owned = listOf(renewingLegacy))
        assertEquals(PurchaseCheck.RenewingSubscription, check(iap, report(legacyRenews)))
        assertEquals(PurchaseCheck.RenewingSubscription, check(sub, report(legacyRenews)))
        val renewingOwner = view(owned = listOf(ownedSub(true)))
        assertEquals(PurchaseCheck.RenewingSubscription, check(iap, report(renewingOwner)))
        assertEquals(PurchaseCheck.AlreadyPro(renewingOwner), check(sub, report(renewingOwner)))
        assertEquals(PurchaseCheck.Clear, check(iap, report(view())))
        assertEquals(PurchaseCheck.Clear, check(sub, report(view())))
        // Owned says more than renewing; a pending payment says more than both.
        val lifetimeAndLegacy = view(owned = listOf(lifetime.owned.single(), renewingLegacy))
        assertEquals(PurchaseCheck.AlreadyPro(lifetimeAndLegacy), check(iap, report(lifetimeAndLegacy)))
        val legacyAndWaiting = view(owned = listOf(renewingLegacy), pending = listOf(PendingPayment(listOf(IAP_ID), iap)))
        assertEquals(PurchaseCheck.PaymentPending, check(iap, report(legacyAndWaiting)))
    }

    @Test
    fun `a check whose lookup finds the connection dead can't verify, and the next one reconnects at once`() = runTest {
        val s = setup()
        s.edge.answers[ONE_TIME] = { DISCONNECTED to emptyList() }
        assertEquals(PurchaseCheck.CouldNotVerify(BillingFailure.ServiceUnavailable), s.billing.purchaseStatus(sub))
        assertFalse(s.stack.store.providerState.connUp)
        s.edge.answers[ONE_TIME] = { PlayResult.OK to emptyList() }
        val next = async { s.billing.purchaseStatus(sub) }
        runCurrent()
        assertEquals(2, s.edge.clients.size)
        s.edge.up()
        runCurrent()
        assertTrue(next.isCompleted) // no virtual time passed: nothing waited out a backoff
        assertEquals(PurchaseCheck.Clear, next.await())
    }

    @Test
    fun `a check whose lookup says BILLING_UNAVAILABLE can't verify because billing is unavailable`() = runTest {
        val s = setup()
        s.edge.answers[ONE_TIME] = { BU to emptyList() }
        s.edge.answers[SUBSCRIPTION] = { PlayResult.OK to emptyList() }
        assertEquals(PurchaseCheck.CouldNotVerify(BillingFailure.Unavailable), s.billing.purchaseStatus(sub))
    }

    @Test
    fun `purchase status checks against a lookup that starts after the call`() = runTest {
        val s = setup()
        s.edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val check = s.billing.purchaseStatus(sub)
        assertIs<PurchaseCheck.AlreadyPro>(check)
        assertTrue(check.view.entitlement.isPro)
    }

    @Test
    fun `the already-owned restore, first match wins`() {
        val reread: () -> EntitlementView = { error("a report's own view is the answer") }
        val owner = view(owned = listOf(ownedSub(true)))
        assertEquals(LaunchResult.AlreadyOwnedRestored(owner), alreadyOwnedResult(sub, report(owner, complete = false), reread))
        assertEquals(LaunchResult.AlreadyOwnedRestored(view()), alreadyOwnedResult(sub, report(view(), complete = false, confirmed = listOf(SUB_ID)), reread))
        // Owning the other product doesn't reconcile the one Play claimed.
        assertEquals(LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.OwnershipMismatch), alreadyOwnedResult(iap, report(owner), reread))
        val waiting = view(pending = listOf(PendingPayment(listOf(IAP_ID), iap)))
        assertEquals(LaunchResult.AlreadyOwnedPending, alreadyOwnedResult(iap, report(waiting), reread))
        assertEquals(LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.OwnershipMismatch), alreadyOwnedResult(sub, report(waiting), reread))
        assertEquals(LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.Network), alreadyOwnedResult(sub, report(view(), complete = false), reread))
        assertEquals(LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.Timeout), alreadyOwnedResult(sub, null) { view() })
        assertEquals(LaunchResult.AlreadyOwnedRestored(owner), alreadyOwnedResult(sub, null) { owner })
    }

    // ---- launch ----

    @Test
    fun `a launch checks, arms the watch, then opens the sheet with the offer's token`() = runTest {
        val s = setup()
        val queriesBefore = s.edge.client.queries
        val result = s.billing.launch(activity, sub, trial)
        assertIs<LaunchResult.SheetShown>(result)
        assertEquals(listOf<Pair<String, String?>>(SUB_ID to "token-trial"), s.edge.launched)
        assertEquals(queriesBefore + 2, s.edge.client.queries) // the check's own lookup
        assertEquals(listOf("watch", "launch"), s.edge.events)
        assertEquals(BusyState.Idle, s.billing.busy.value)
        // A one-time product launches without an offer token.
        assertIs<LaunchResult.SheetShown>(s.billing.launch(activity, iap, null))
        assertEquals<Pair<String, String?>>(IAP_ID to null, s.edge.launched.last())
    }

    @Test
    fun `a launch the check blocks opens nothing`() = runTest {
        val s = setup()
        s.edge.answers[ONE_TIME] = { PlayResult.OK to listOf(pending(IAP_ID)) }
        assertEquals(LaunchResult.Blocked(PurchaseCheck.PaymentPending), s.billing.launch(activity, sub, base))
        s.edge.answers[ONE_TIME] = { NET to emptyList() }
        assertEquals(LaunchResult.Blocked(PurchaseCheck.CouldNotVerify(BillingFailure.Network)), s.billing.launch(activity, sub, base))
        assertTrue(s.edge.launched.isEmpty())
        assertEquals(0, s.scheduler.launches)
    }

    @Test
    fun `one launch at a time, and the caller leaving doesn't abort it`() = runTest {
        val s = setup()
        val details = CompletableDeferred<Unit>()
        s.edge.detailsAnswers[SUBSCRIPTION] = { ids ->
            details.await()
            PlayResult.OK to DetailsAnswer(s.edge.catalogue.filter { it.productId in ids })
        }
        val caller = launch { s.billing.launch(activity, sub, base) }
        runCurrent()
        assertEquals(BusyState.Launching(sub), s.billing.busy.value)
        assertEquals(LaunchResult.AlreadyBusy, s.billing.launch(activity, iap, null))
        caller.cancel()
        details.complete(Unit)
        runCurrent()
        assertEquals(listOf<Pair<String, String?>>(SUB_ID to "token-base"), s.edge.launched)
        assertEquals(BusyState.Idle, s.billing.busy.value)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a launch whose library scope is cancelled throws the cancellation and frees the slot`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.catalogue = listOf(subDetails(baseOffer, trialOffer), iapDetails)
        edge.detailsAnswers[SUBSCRIPTION] = { CompletableDeferred<Nothing>().await() }
        val library = Job(backgroundScope.coroutineContext.job)
        val stack = playStack(
            backgroundScope + library, config, edge, FakeStorage(), { now + testScheduler.currentTime }, TestHooks(),
            EmptyCoroutineContext,
        )
        stack.start()
        runCurrent()
        edge.up()
        runCurrent()
        val billing = PlayBillingImpl(stack) { null }
        val result = async { runCatching { billing.launch(activity, sub, base) } }
        runCurrent()
        assertEquals(BusyState.Launching(sub), billing.busy.value)
        library.cancel()
        runCurrent()
        assertIs<CancellationException>(result.await().exceptionOrNull())
        assertEquals(BusyState.Idle, billing.busy.value)
    }

    @Test
    fun `a launch the app got wrong fails without asking Play, and is reported`() = runTest {
        val s = setup()
        val queries = s.edge.client.queries
        val failures = listOf(
            s.billing.launch(activity, sub, null),
            s.billing.launch(activity, sub, Offer("other")),
            s.billing.launch(activity, iap, base),
            s.billing.launch(activity, ProProduct("unknown", ONE_TIME), null),
        )
        failures.forEach { assertIs<BillingFailure.DeveloperError>((it as LaunchResult.Failed).cause) }
        repeat(2) {
            assertIs<BillingFailure.DeveloperError>((s.billing.purchaseStatus(ProProduct("other", ONE_TIME)) as PurchaseCheck.CouldNotVerify).cause)
        }
        // Once per defect, however often a screen asks.
        assertEquals(5, s.hooks.bugs.size)
        assertEquals(queries, s.edge.client.queries)
        assertEquals(BusyState.Idle, s.billing.busy.value)
    }

    @Test
    fun `an offer Play withholds at launch is unavailable, nothing is guessed`() = runTest {
        val s = setup { catalogue = listOf(subDetails(baseOffer), iapDetails) }
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(sub, trial)), s.billing.launch(activity, sub, trial))
        s.edge.catalogue = listOf(subDetails(baseOffer))
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(iap, null)), s.billing.launch(activity, iap, null))
        s.edge.launchAnswer = { PlayResult(Codes.ITEM_UNAVAILABLE) }
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(sub, base)), s.billing.launch(activity, sub, base))
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a subscription offer Play lists twice or not at all is not launched`() = runTest {
        val s = setup { catalogue = listOf(subDetails(baseOffer, baseOffer.copy(offerToken = "other")), iapDetails) }
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(sub, base)), s.billing.launch(activity, sub, base))
        s.edge.catalogue = listOf(subDetails(), iapDetails)
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(sub, base)), s.billing.launch(activity, sub, base))
        assertTrue(s.edge.launched.isEmpty())
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `already owned at launch restores silently, and Play's echo of it adds nothing`() = runTest {
        val s = setup()
        val queries = s.edge.client.queries
        s.edge.launchAnswer = {
            // Bought on another device since the check.
            s.edge.answers[ONE_TIME] = { PlayResult.OK to listOf(owned(IAP_ID)) }
            PlayResult(Codes.ITEM_ALREADY_OWNED)
        }
        val busy = mutableListOf<BusyState>()
        backgroundScope.launch { s.billing.busy.collect { busy += it } }
        val outcomes = mutableListOf<PurchaseOutcome>()
        backgroundScope.launch { s.billing.purchaseOutcomes.toList(outcomes) }
        runCurrent()
        val restored = s.billing.launch(activity, iap, null)
        assertIs<LaunchResult.AlreadyOwnedRestored>(restored)
        assertTrue(restored.view.entitlement.isPro)
        runCurrent()
        assertEquals(listOf(BusyState.Idle, BusyState.Launching(iap), BusyState.Restoring(iap), BusyState.Idle), busy)
        assertEquals(emptyList<PurchaseOutcome>(), outcomes)
        // The check's lookup and the restore's, none for the echo.
        assertEquals(queries + 4, s.edge.client.queries)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `already owned at launch that the restore doesn't find is a mismatch`() = runTest {
        val s = setup()
        s.edge.launchAnswer = { PlayResult(Codes.ITEM_ALREADY_OWNED) }
        assertEquals(LaunchResult.AlreadyOwnedUnreconciled(BillingFailure.OwnershipMismatch), s.billing.launch(activity, iap, null))
        s.edge.answers[ONE_TIME] = { PlayResult.OK to listOf(pending(IAP_ID)) }
        // The check sees the pending payment first.
        assertEquals(LaunchResult.Blocked(PurchaseCheck.PaymentPending), s.billing.launch(activity, iap, null))
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `launch failures are classified, count for availability, and aren't repeated as outcomes`() = runTest {
        val s = setup()
        val outcomes = mutableListOf<PurchaseOutcome>()
        backgroundScope.launch { s.billing.purchaseOutcomes.toList(outcomes) }
        s.edge.launchAnswer = { BU }
        assertEquals(LaunchResult.Failed(BillingFailure.Unavailable), s.billing.launch(activity, sub, base))
        runCurrent()
        assertTrue(s.stack.store.providerState.unavailable)
        assertTrue(s.hooks.bugs.isEmpty())

        s.edge.launchAnswer = { PlayResult(Codes.DEVELOPER_ERROR, "bad params") }
        assertEquals(LaunchResult.Failed(BillingFailure.DeveloperError(Codes.DEVELOPER_ERROR, "bad params")), s.billing.launch(activity, sub, base))
        assertEquals(1, s.hooks.bugs.size)
        s.edge.launchAnswer = { PlayResult(Codes.USER_CANCELED) }
        assertEquals(LaunchResult.Cancelled, s.billing.launch(activity, sub, base))
        runCurrent()
        assertEquals(emptyList<PurchaseOutcome>(), outcomes)
        assertEquals(1, s.hooks.bugs.size) // the developer error's, none for the cancel
    }

    @Test
    fun `a launch that throws or hangs fails and frees the slot`() = runTest {
        val s = setup()
        s.edge.launchThrows = IllegalStateException("activity gone")
        assertIs<BillingFailure.Internal>((s.billing.launch(activity, sub, base) as LaunchResult.Failed).cause)
        assertEquals(1, s.hooks.bugs.size)
        assertTrue("activity gone" !in s.hooks.reported())

        s.edge.launchThrows = null
        s.edge.detailsAnswers[SUBSCRIPTION] = { CompletableDeferred<Nothing>().await() }
        val started = testScheduler.currentTime
        assertEquals(LaunchResult.Failed(BillingFailure.Timeout), s.billing.launch(activity, sub, base))
        assertTrue(testScheduler.currentTime - started >= PlayTimings().launchMs)
        assertEquals(BusyState.Idle, s.billing.busy.value)
    }

    @Test
    fun `a launch watch that can't be armed doesn't hold back the purchase`() = runTest {
        val s = setup()
        s.scheduler.fail = IllegalStateException("WorkManager not initialized")
        assertIs<LaunchResult.SheetShown>(s.billing.launch(activity, sub, base))
        // The enqueue's own cancellation too: only the launch's cancellation ends the launch.
        s.scheduler.fail = kotlinx.coroutines.CancellationException("operation cancelled")
        assertIs<LaunchResult.SheetShown>(s.billing.launch(activity, sub, base))
    }

    @Test
    fun `a purchase that arrives after the check blocks the sheet`() = runTest {
        val s = setup()
        s.edge.detailsAnswers[ONE_TIME] = { ids ->
            s.edge.purchase(owned(SUB_ID, autoRenewing = true))
            delay(1L)
            PlayResult.OK to DetailsAnswer(s.edge.catalogue.filter { it.productId in ids })
        }
        val result = s.billing.launch(activity, iap, null)
        assertEquals(PurchaseCheck.RenewingSubscription, (result as LaunchResult.Blocked).check)
        assertTrue(s.edge.launched.isEmpty())
    }

    @Test
    fun `an owned legacy one-time product blocks buying the current one`() = runTest {
        val s = setup(config = EntitlementConfig(config.products + legacyIap)) {
            answers[ONE_TIME] = { PlayResult.OK to listOf(owned(LEGACY_IAP_ID)) }
        }
        assertIs<PurchaseCheck.AlreadyPro>(s.billing.purchaseStatus(iap))
        assertIs<PurchaseCheck.AlreadyPro>((s.billing.launch(activity, iap, null) as LaunchResult.Blocked).check)
        assertTrue(s.edge.launched.isEmpty())
    }

    @Test
    fun `a legacy one-time purchase that arrives after the check blocks the sheet`() = runTest {
        val s = setup(config = EntitlementConfig(config.products + legacyIap))
        s.edge.detailsAnswers[ONE_TIME] = { ids ->
            s.edge.purchase(owned(LEGACY_IAP_ID))
            delay(1L)
            PlayResult.OK to DetailsAnswer(s.edge.catalogue.filter { it.productId in ids })
        }
        val result = s.billing.launch(activity, iap, null)
        assertIs<PurchaseCheck.AlreadyPro>((result as LaunchResult.Blocked).check)
        assertTrue(s.edge.launched.isEmpty())
    }

    @Test
    fun `a reconnect whose lookup hasn't answered leaves nothing to sell on`() = runTest {
        val s = setup()
        s.edge.detailsAnswers[ONE_TIME] = { ids ->
            s.edge.answers[ONE_TIME] = null // the next connection's lookup stays open
            s.edge.disconnect()
            PlayResult.OK to DetailsAnswer(s.edge.catalogue.filter { it.productId in ids })
        }
        val result = async { s.billing.launch(activity, iap, null) }
        runCurrent()
        s.edge.up() // the reconnect Demand started; its lookup starts and stays unanswered
        runCurrent()
        assertEquals(LaunchResult.Blocked(PurchaseCheck.CouldNotVerify(BillingFailure.ServiceUnavailable)), result.await())
        assertTrue(s.edge.launched.isEmpty())
    }

    @Test
    fun `launchBillingFlow runs on the main context`() = runTest {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "fake-main") }
        try {
            val s = setup(main = executor.asCoroutineDispatcher())
            var thread: String? = null
            s.edge.onLaunch = { thread = Thread.currentThread().name }
            assertIs<LaunchResult.SheetShown>(s.billing.launch(activity, sub, base))
            assertTrue(thread!!.startsWith("fake-main"), "ran on $thread")
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun `a check that doesn't answer in time blocks the launch and frees the slot`() = runTest {
        val s = setup()
        s.edge.answers[ONE_TIME] = null
        val started = testScheduler.currentTime
        assertEquals(LaunchResult.Blocked(PurchaseCheck.CouldNotVerify(BillingFailure.Timeout)), s.billing.launch(activity, iap, null))
        assertEquals(PlayTimings().launchCheckMs, testScheduler.currentTime - started)
        assertEquals(BusyState.Idle, s.billing.busy.value)
        assertEquals(0, s.scheduler.launches)
    }

    @Test
    fun `a screen closed before the sheet could open is cancelled, not a defect`() = runTest {
        val s = setup()
        s.edge.hostUsable = false
        assertEquals(LaunchResult.Cancelled, s.billing.launch(activity, sub, base))
        assertTrue(s.edge.launched.isEmpty())
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a killing launch answer drops the connection it ran on`() = runTest {
        val s = setup()
        s.edge.launchAnswer = { DISCONNECTED }
        assertEquals(LaunchResult.Failed(BillingFailure.ServiceUnavailable), s.billing.launch(activity, sub, base))
        runCurrent()
        assertFalse(s.stack.store.providerState.connUp)
        assertTrue(s.edge.client.ended)
    }

    @Test
    fun `launch sells only what offers would list`() = runTest {
        val s = setup { catalogue = listOf(subDetails(baseOffer.copy(phases = emptyList())), iapDetails.copy(oneTimePrice = null)) }
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(sub, base)), s.billing.launch(activity, sub, base))
        assertEquals(LaunchResult.Failed(BillingFailure.OfferUnavailable(iap, null)), s.billing.launch(activity, iap, null))
        assertTrue(s.edge.launched.isEmpty())
    }

    @Test
    fun `outcomes wait for the collector, the oldest dropped past 16`() = runTest {
        val s = setup()
        repeat(17) { s.edge.purchasesUpdated(PlayResult(Codes.ERROR, "m$it")) }
        runCurrent()
        val first = s.billing.purchaseOutcomes.first()
        assertEquals(PurchaseOutcome(null, PurchaseOutcome.Kind.Failed(BillingFailure.Internal(Codes.ERROR, "m1"))), first)
    }

    // ---- outcomes ----

    @Test
    fun `an outcome names the latest launch whose sheet opened, also after that sheet ended`() = runTest {
        val s = setup()
        val shown = s.billing.launch(activity, sub, base) as LaunchResult.SheetShown
        s.edge.purchasesUpdated(PlayResult(Codes.USER_CANCELED))
        s.edge.purchasesUpdated(PlayResult(Codes.USER_CANCELED)) // Play repeating itself
        runCurrent()
        val outcomes = s.billing.purchaseOutcomes
        assertEquals(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.Cancelled), outcomes.first())
        assertEquals(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.Cancelled), outcomes.first())

        val next = s.billing.launch(activity, sub, trial) as LaunchResult.SheetShown
        assertTrue(next.launchId > shown.launchId)
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_UNAVAILABLE))
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED))
        runCurrent()
        assertEquals(PurchaseOutcome(next.launchId, PurchaseOutcome.Kind.Failed(BillingFailure.OfferUnavailable(sub, trial))), outcomes.first())
        // The silent lookup found neither product.
        assertEquals(PurchaseOutcome(next.launchId, PurchaseOutcome.Kind.Failed(BillingFailure.OwnershipMismatch)), outcomes.first())
    }

    @Test
    fun `BILLING_UNAVAILABLE ending a sheet is a declined payment, from the launch call it is unavailable`() = runTest {
        val s = setup()
        val outcomes = mutableListOf<PurchaseOutcome>()
        backgroundScope.launch { s.billing.purchaseOutcomes.toList(outcomes) }
        val shown = s.billing.launch(activity, sub, base) as LaunchResult.SheetShown
        s.edge.purchasesUpdated(BU) // Play's "Declined" sheet for a declined card
        runCurrent()
        assertEquals(listOf(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.PaymentDeclined)), outcomes)
        assertFalse(s.stack.store.providerState.unavailable)
        assertTrue(s.stack.store.views.value.entitlement != Entitlement.Free(FreeBasis.Unavailable))
        assertIs<LaunchResult.SheetShown>(s.billing.launch(activity, sub, base)) // another payment method

        s.edge.launchAnswer = { BU }
        assertEquals(LaunchResult.Failed(BillingFailure.Unavailable), s.billing.launch(activity, sub, base))
        runCurrent()
        assertEquals(1, outcomes.size) // the launch's echo adds no declined payment
        assertTrue(s.stack.store.providerState.unavailable)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `a declined payment maps alike with or without a sheet to name`() {
        val launch = SheetLaunch(3L, sub, base)
        assertEquals(PurchaseOutcome(3L, PurchaseOutcome.Kind.PaymentDeclined), PlayEffect.PurchaseFlowResult(BU, launch).toOutcome())
        assertEquals(PurchaseOutcome(null, PurchaseOutcome.Kind.PaymentDeclined), PlayEffect.PurchaseFlowResult(BU, null).toOutcome())
    }

    @Test
    fun `a callback after the sheet's purchase still names its launch`() = runTest {
        val s = setup()
        val shown = s.billing.launch(activity, sub, base) as LaunchResult.SheetShown
        s.edge.purchase(owned(SUB_ID, acknowledged = true))
        runCurrent()
        assertEquals(null, s.stack.store.providerState.openSheet) // the purchase ended the sheet
        s.edge.purchasesUpdated(PlayResult(Codes.ERROR))
        runCurrent()
        val failed = PurchaseOutcome.Kind.Failed(BillingFailure.Internal(Codes.ERROR, ""))
        assertEquals(PurchaseOutcome(shown.launchId, failed), s.billing.purchaseOutcomes.first())
    }

    @Test
    fun `a leftover callback names its own sheet's launch, not a newer one`() = runTest {
        val s = setup()
        val first = s.billing.launch(activity, sub, base) as LaunchResult.SheetShown
        s.edge.purchasesUpdated(PlayResult(Codes.USER_CANCELED)) // the first sheet ends
        runCurrent()
        // A second launch fails before a sheet opens; Play's echo of that failure is dropped.
        s.edge.launchAnswer = { PlayResult(Codes.ERROR) }
        assertIs<LaunchResult.Failed>(s.billing.launch(activity, sub, base))
        runCurrent()
        s.edge.purchasesUpdated(NET) // a leftover of the first sheet
        // A third sheet opens and ends before the app collects anything.
        s.edge.launchAnswer = { PlayResult.OK }
        val third = s.billing.launch(activity, sub, base) as LaunchResult.SheetShown
        s.edge.purchasesUpdated(PlayResult(Codes.USER_CANCELED))
        runCurrent()
        val outcomes = s.billing.purchaseOutcomes
        assertEquals(PurchaseOutcome(first.launchId, PurchaseOutcome.Kind.Cancelled), outcomes.first())
        assertEquals(PurchaseOutcome(first.launchId, PurchaseOutcome.Kind.Failed(BillingFailure.Network)), outcomes.first())
        assertEquals(PurchaseOutcome(third.launchId, PurchaseOutcome.Kind.Cancelled), outcomes.first())
    }

    // ---- busy after a sheet ended with "already owned" ----

    @Test
    fun `a sheet ending with already owned is busy restoring until the silent lookup finishes`() = runTest {
        val s = setup()
        val busy = mutableListOf<BusyState>()
        backgroundScope.launch { s.billing.busy.collect { busy += it } }
        runCurrent()
        val shown = s.billing.launch(activity, iap, null) as LaunchResult.SheetShown
        runCurrent()
        assertEquals(BusyState.Idle, s.billing.busy.value)
        // Bought on another device while the sheet was open. The silent lookup's one-time query waits.
        s.edge.answers[ONE_TIME] = null
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED))
        runCurrent()
        assertEquals(BusyState.Restoring(iap), s.billing.busy.value)
        assertEquals(LaunchResult.AlreadyBusy, s.billing.launch(activity, sub, base))
        s.edge.client.answer(ONE_TIME, owned(IAP_ID))
        runCurrent()
        assertEquals(BusyState.Idle, s.billing.busy.value)
        assertTrue(s.billing.snapshot().entitlement.isPro)
        assertEquals(listOf(BusyState.Idle, BusyState.Launching(iap), BusyState.Idle, BusyState.Restoring(iap), BusyState.Idle), busy)
        assertEquals(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.AlreadyOwned), s.billing.purchaseOutcomes.first())
    }

    @Test
    fun `a silent lookup that fails ends the busy state too, and the outcome says why`() = runTest {
        val s = setup()
        val outcomes = mutableListOf<PurchaseOutcome>()
        backgroundScope.launch { s.billing.purchaseOutcomes.toList(outcomes) }
        val shown = s.billing.launch(activity, iap, null) as LaunchResult.SheetShown
        s.edge.answers[ONE_TIME] = null
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED))
        runCurrent()
        assertEquals(BusyState.Restoring(iap), s.billing.busy.value)
        assertEquals(emptyList(), outcomes) // the ending waits for the lookup
        s.edge.disconnect()
        runCurrent()
        assertEquals(BusyState.Idle, s.billing.busy.value)
        assertEquals(listOf(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.Failed(BillingFailure.ServiceUnavailable))), outcomes)
    }

    @Test
    fun `already owned that the silent lookup doesn't find is a mismatch, reported once busy ended`() = runTest {
        val s = setup()
        val shown = s.billing.launch(activity, iap, null) as LaunchResult.SheetShown
        // Owned by the Google account Play's sheet used, not by the one the library's lookup sees.
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED))
        runCurrent()
        assertEquals(BusyState.Idle, s.billing.busy.value)
        val outcome = s.billing.purchaseOutcomes.first()
        assertEquals(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.Failed(BillingFailure.OwnershipMismatch)), outcome)
        assertTrue(s.hooks.bugs.isEmpty())
    }

    @Test
    fun `already owned with a pending payment for it is reconciled`() = runTest {
        val s = setup()
        val shown = s.billing.launch(activity, iap, null) as LaunchResult.SheetShown
        s.edge.answers[ONE_TIME] = { PlayResult.OK to listOf(pending(IAP_ID)) }
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED))
        runCurrent()
        assertEquals(PurchaseOutcome(shown.launchId, PurchaseOutcome.Kind.AlreadyOwned), s.billing.purchaseOutcomes.first())
        assertTrue(s.billing.snapshot().pending.any { IAP_ID in it.productIds })
    }

    @Test
    fun `a launch reaching its sheet while a silent restore runs opens nothing`() = runTest {
        val s = setup()
        assertIs<LaunchResult.SheetShown>(s.billing.launch(activity, iap, null))
        s.edge.purchasesUpdated(PlayResult(Codes.USER_CANCELED)) // the first sheet ends
        runCurrent()
        val details = CompletableDeferred<Unit>()
        s.edge.detailsAnswers[SUBSCRIPTION] = { ids ->
            details.await()
            PlayResult.OK to DetailsAnswer(s.edge.catalogue.filter { it.productId in ids })
        }
        val second = async { s.billing.launch(activity, sub, base) }
        runCurrent() // its check passed; it waits for the details
        s.edge.answers[ONE_TIME] = null // the silent lookup's one-time query waits
        s.edge.purchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED)) // late, for the first sheet
        runCurrent()
        assertEquals(BusyState.Launching(sub), s.billing.busy.value)
        details.complete(Unit)
        runCurrent()
        assertEquals(LaunchResult.AlreadyBusy, second.await())
        assertEquals(listOf<Pair<String, String?>>(IAP_ID to null), s.edge.launched)
        assertEquals(BusyState.Restoring(iap), s.billing.busy.value)
        s.edge.client.answer(ONE_TIME)
        runCurrent()
        assertEquals(BusyState.Idle, s.billing.busy.value)
    }

    @Test
    fun `busy shows a running launch first, then the silent restore, and refuses a launch while either runs`() {
        val tracker = BusyTracker()
        assertTrue(tracker.tryLaunch(sub))
        tracker.reconciling(iap)
        assertEquals(BusyState.Launching(sub), tracker.state.value)
        assertFalse(tracker.tryLaunch(iap))
        tracker.launchEnded()
        assertEquals(BusyState.Restoring(iap), tracker.state.value)
        assertFalse(tracker.tryLaunch(iap))
        tracker.reconciling(null)
        assertEquals(BusyState.Idle, tracker.state.value)
        assertTrue(tracker.tryLaunch(iap))
        // The launch's own restore wins too, and the silent one shows once the launch ended.
        tracker.launchRestoring(iap)
        tracker.reconciling(sub)
        assertEquals(BusyState.Restoring(iap), tracker.state.value)
        tracker.launchEnded()
        assertEquals(BusyState.Restoring(sub), tracker.state.value)
    }

    @Test
    fun `the reducer reconciles until the last internal request is answered, whichever way`(): Unit = with(Harness()) {
        ready()
        val sheet = SheetLaunch(1L, iap, null)
        feed(PlayInput.LaunchReturned(sheet, PlayResult.OK, state.seq, state.connId))
        val alreadyOwned = PlayInput.PurchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED), emptyList())

        // Queued behind a Restore's lookup, which started before the callback: the next lookup answers it.
        refresh(7L)
        assertEquals(PlayEffect.Reconciling(iap), feed(alreadyOwned).first()) // before the outcome goes out
        assertEquals(iap, state.reconciling)
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertEquals(iap, state.reconciling)
        answer(ONE_TIME, owned(IAP_ID))
        answer(SUBSCRIPTION)
        assertEquals(null, state.reconciling)

        // Waiting for a connection: the failed attempt answers it. The sheet had ended; its launch still names the product.
        lose(NET)
        val reconnecting = feed(alreadyOwned)
        assertEquals(PlayEffect.Reconciling(iap), reconnecting.first())
        assertTrue(reconnecting.any { it is PlayEffect.Connect })
        assertEquals(iap, state.reconciling)
        lose(NET)
        assertEquals(null, state.reconciling)

        // A reducer failure abandons the lookup it waited on, and answers it.
        feed(PlayInput.ReconnectDue(state.connId))
        up()
        feed(alreadyOwned)
        answer(ONE_TIME)
        answer(SUBSCRIPTION) // the initial lookup; the internal request's own starts
        assertEquals(iap, state.reconciling)
        recover()
        assertEquals(null, state.reconciling)

        assertEquals(List(3) { listOf(PlayEffect.Reconciling(iap), PlayEffect.Reconciling(null)) }.flatten(), all<PlayEffect.Reconciling>())
    }

    @Test
    fun `already owned with no sheet ever opened reconciles without a busy product`(): Unit = with(Harness()) {
        ready()
        val alreadyOwned = PlayResult(Codes.ITEM_ALREADY_OWNED)
        feed(PlayInput.PurchasesUpdated(alreadyOwned, emptyList()))
        assertTrue(state.lookup != null)
        assertEquals(null, state.reconciling)
        assertEquals(emptyList(), all<PlayEffect.Reconciling>())
        assertEquals(emptyList(), all<PlayEffect.PurchaseFlowResult>())
        // Without a product to look for, any known one counts.
        answer(ONE_TIME, owned(IAP_ID))
        answer(SUBSCRIPTION)
        assertEquals(listOf(PlayEffect.PurchaseFlowResult(alreadyOwned, null)), all<PlayEffect.PurchaseFlowResult>())
        assertEquals(emptyList(), state.alreadyOwned)
    }

    @Test
    fun `every held already-owned ending gets the lookup's result, a partial one included`(): Unit = with(Harness()) {
        ready()
        val first = SheetLaunch(1L, iap, null)
        feed(PlayInput.LaunchReturned(first, PlayResult.OK, state.seq, state.connId))
        val alreadyOwned = PlayResult(Codes.ITEM_ALREADY_OWNED)
        feed(PlayInput.PurchasesUpdated(alreadyOwned, emptyList()))
        // Play repeating itself while that lookup runs: the next lookup answers both.
        feed(PlayInput.PurchasesUpdated(alreadyOwned, emptyList()))
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        assertEquals(emptyList(), all<PlayEffect.PurchaseFlowResult>())
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        val held = PlayEffect.PurchaseFlowResult(alreadyOwned, first, unreconciled = BillingFailure.Network)
        assertEquals(listOf(held, held), all<PlayEffect.PurchaseFlowResult>())
        assertEquals(PurchaseOutcome(1L, PurchaseOutcome.Kind.Failed(BillingFailure.Network)), held.toOutcome())
    }

    @Test
    fun `an ending Play reports while an already-owned one is held follows it, after busy ended`(): Unit = with(Harness()) {
        ready()
        val sheet = SheetLaunch(1L, iap, null)
        feed(PlayInput.LaunchReturned(sheet, PlayResult.OK, state.seq, state.connId))
        val alreadyOwned = PlayResult(Codes.ITEM_ALREADY_OWNED)
        feed(PlayInput.PurchasesUpdated(alreadyOwned, emptyList()))
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.USER_CANCELED), emptyList()))
        assertEquals(emptyList(), all<PlayEffect.PurchaseFlowResult>())
        answer(ONE_TIME)
        val last = answer(SUBSCRIPTION)
        val released = last.filter { it is PlayEffect.Reconciling || it is PlayEffect.PurchaseFlowResult }
        assertEquals(
            listOf(
                PlayEffect.Reconciling(null),
                PlayEffect.PurchaseFlowResult(alreadyOwned, sheet, unreconciled = BillingFailure.OwnershipMismatch),
                PlayEffect.PurchaseFlowResult(PlayResult(Codes.USER_CANCELED), sheet),
            ),
            released,
        )
    }

    @Test
    fun `a running and a queued silent lookup cut short together count what either found`(): Unit = with(Harness()) {
        ready()
        val sheet = SheetLaunch(1L, iap, null)
        feed(PlayInput.LaunchReturned(sheet, PlayResult.OK, state.seq, state.connId))
        val alreadyOwned = PlayResult(Codes.ITEM_ALREADY_OWNED)
        feed(PlayInput.PurchasesUpdated(alreadyOwned, emptyList())) // starts lookup A
        answer(ONE_TIME, owned(IAP_ID))
        feed(PlayInput.PurchasesUpdated(alreadyOwned, emptyList())) // queued for the next lookup
        lose(NET) // A's subscription half never answers; the queued request gets the failure
        assertEquals(List(2) { PlayEffect.PurchaseFlowResult(alreadyOwned, sheet) }, all<PlayEffect.PurchaseFlowResult>())
        assertEquals(emptyList(), state.alreadyOwned)
    }

    @Test
    fun `the reducer drops only the echo of the failure a launch returned`(): Unit = with(Harness()) {
        ready()
        val failedLaunch = SheetLaunch(1L, iap, null)
        feed(PlayInput.LaunchReturned(failedLaunch, NET, state.seq, state.connId))
        feed(PlayInput.PurchasesUpdated(NET, emptyList())) // the echo
        feed(PlayInput.PurchasesUpdated(NET, emptyList()))
        val shown = SheetLaunch(2L, sub, base)
        feed(PlayInput.LaunchReturned(shown, PlayResult.OK, state.seq, state.connId))
        // Another launch fails while the first sheet is open: the sheet's ending keeps its launch, the echo is still dropped.
        feed(PlayInput.LaunchReturned(SheetLaunch(3L, iap, null), PlayResult(Codes.ERROR), state.seq, state.connId))
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.USER_CANCELED), emptyList()))
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.ERROR), emptyList()))
        // A failed launch whose echo never came, then a shown sheet ending with the same code: the ending is reported.
        feed(PlayInput.LaunchReturned(SheetLaunch(4L, iap, null), PlayResult(Codes.ITEM_ALREADY_OWNED), state.seq, state.connId))
        val next = SheetLaunch(5L, iap, null)
        feed(PlayInput.LaunchReturned(next, PlayResult.OK, state.seq, state.connId))
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED), emptyList()))
        answer(ONE_TIME, owned(IAP_ID)) // the silent lookup that ending waits for
        answer(SUBSCRIPTION)
        assertEquals(
            listOf(
                PlayEffect.PurchaseFlowResult(NET, null),
                PlayEffect.PurchaseFlowResult(PlayResult(Codes.USER_CANCELED), shown),
                PlayEffect.PurchaseFlowResult(PlayResult(Codes.ITEM_ALREADY_OWNED), next),
            ),
            all<PlayEffect.PurchaseFlowResult>(),
        )
    }

    @Test
    fun `outside the main process the purchase flow does nothing`() = runTest {
        val hooks = TestHooks()
        val inert = InertPlayBilling(InertEntitlements(Source.PLAY, hooks))
        assertEquals(OffersResult.Failed(BillingFailure.Unavailable), inert.offers())
        assertEquals(PurchaseCheck.CouldNotVerify(BillingFailure.Unavailable), inert.purchaseStatus(iap))
        assertEquals(LaunchResult.Failed(BillingFailure.Unavailable), inert.launch(activity, iap, null))
        assertEquals(BusyState.Idle, inert.busy.value)
        assertEquals(emptyList(), inert.purchaseOutcomes.toList())
        assertEquals(1, hooks.logs.size)
    }
}
