package eu.darken.entitlement.play

import androidx.work.ListenableWorker
import androidx.work.workDataOf
import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.OwnedPurchase
import eu.darken.entitlement.PendingPayment
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.ForegroundSource
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.core.LookupReport
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderFailure
import eu.darken.entitlement.core.Record
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PlayBillingTest {
    private val now = 100 * DAY

    private fun TestScope.billing(
        edge: FakePort,
        storage: FakeStorage = FakeStorage(),
        recoveredAt: suspend () -> Long? = { null },
    ): PlayBillingImpl {
        val stack = playStack(backgroundScope, CONFIG, edge, storage, { now + testScheduler.currentTime }, TestHooks(), EmptyCoroutineContext)
        stack.start()
        runCurrent()
        return PlayBillingImpl(stack, recoveredAt)
    }

    @Test
    fun `failures map to what the error UI needs, with Play's text where it has nothing better`() {
        fun map(code: Int, message: String = "play says") = PlayResult(code, message).toFailure().toBillingFailure()
        assertEquals(BillingFailure.Unavailable, map(Codes.BILLING_UNAVAILABLE))
        assertEquals(BillingFailure.ServiceUnavailable, map(Codes.SERVICE_UNAVAILABLE))
        assertEquals(BillingFailure.ServiceUnavailable, map(Codes.SERVICE_DISCONNECTED))
        assertEquals(BillingFailure.ServiceUnavailable, map(Codes.SERVICE_TIMEOUT))
        assertEquals(BillingFailure.Network, map(Codes.NETWORK_ERROR))
        assertEquals(BillingFailure.Timeout, PlayResult.timeout("query").toFailure().toBillingFailure())
        assertEquals(BillingFailure.DeveloperError(Codes.DEVELOPER_ERROR, "play says"), map(Codes.DEVELOPER_ERROR))
        assertEquals(BillingFailure.DeveloperError(Codes.FEATURE_NOT_SUPPORTED, "play says"), map(Codes.FEATURE_NOT_SUPPORTED))
        assertEquals(BillingFailure.Internal(Codes.ERROR, "play says"), map(Codes.ERROR))
        assertEquals(BillingFailure.Internal(99, "new"), map(99, "new")) // a code newer than the table
        assertEquals(BillingFailure.Internal(Codes.ERROR, ""), (null as ProviderFailure?).toBillingFailure())
        assertEquals(Outcome.TEMPORARY, PlayResult(99).outcome)
    }

    @Test
    fun `restore finds the purchase`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val billing = billing(edge)
        edge.up()
        runCurrent()
        val result = billing.restore()
        assertIs<RestoreResult.Restored>(result)
        assertTrue(result.view.entitlement.isPro)
    }

    @Test
    fun `restore with a complete answer and no purchase finds nothing`() = runTest {
        val edge = FakePort(backgroundScope)
        val billing = billing(edge)
        edge.up()
        runCurrent()
        assertIs<RestoreResult.NothingFound>(billing.restore())

        val returning = FakePort(backgroundScope)
        val withHistory = billing(returning, FakeStorage(confirmedAt(now - DAY)))
        returning.up()
        runCurrent()
        val result = withHistory.restore()
        assertIs<RestoreResult.NothingFound>(result)
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), result.view.entitlement)
    }

    @Test
    fun `restore reports a payment Play is still processing`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[ONE_TIME] = { PlayResult.OK to listOf(pending(IAP_ID)) }
        val billing = billing(edge)
        edge.up()
        runCurrent()
        assertIs<RestoreResult.PaymentPending>(billing.restore())
    }

    @Test
    fun `a purchase found next to a failed half is restored, a failed half alone is inconclusive with its cause`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[ONE_TIME] = { PlayResult(Codes.NETWORK_ERROR) to emptyList() }
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val billing = billing(edge)
        edge.up()
        runCurrent()
        assertIs<RestoreResult.Restored>(billing.restore())

        edge.answers[SUBSCRIPTION] = { PlayResult.OK to emptyList() }
        val inconclusive = billing.restore()
        assertIs<RestoreResult.Inconclusive>(inconclusive)
        assertEquals(BillingFailure.Network, inconclusive.cause)
        assertTrue(inconclusive.partial) // the subscriptions answered
        assertIs<ProBasis.Grace>((inconclusive.view.entitlement as Entitlement.Pro).basis) // the first restore's history

        edge.answers[SUBSCRIPTION] = { PlayResult(Codes.NETWORK_ERROR) to emptyList() }
        val bothFailed = billing.restore()
        assertIs<RestoreResult.Inconclusive>(bothFailed)
        assertEquals(BillingFailure.Network, bothFailed.cause)
        assertFalse(bothFailed.partial)
        assertIs<ProBasis.Grace>((bothFailed.view.entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `restore that runs out of time is inconclusive with the gates' view`() = runTest {
        val edge = FakePort(backgroundScope)
        val billing = billing(edge)
        edge.up()
        runCurrent()
        edge.answers[ONE_TIME] = { CompletableDeferred<Nothing>().await() }
        val result = billing.restore(timeoutMs = 1_000L)
        assertIs<RestoreResult.Inconclusive>(result)
        assertEquals(BillingFailure.Timeout, result.cause)
        assertFalse(result.partial) // the call's own deadline came first: no reply to tell
        assertEquals(billing.snapshot(), result.view)
    }

    @Test
    fun `a query timing out within the restore's deadline leaves a partial answer`() = runTest {
        val edge = FakePort(backgroundScope)
        val billing = billing(edge)
        edge.up()
        runCurrent()
        edge.answers[SUBSCRIPTION] = null // never answers; the driver's per-type timeout fails it
        val result = billing.restore(timeoutMs = PlayTimings().queryMs + 5_000L)
        assertIs<RestoreResult.Inconclusive>(result)
        assertEquals(BillingFailure.Timeout, result.cause)
        assertTrue(result.partial)
    }

    @Test
    fun `a restore whose connection drops after one product type answered is partial`(): Unit = with(Harness()) {
        ready()
        refresh(7L)
        answer(ONE_TIME)
        lose(DISCONNECTED)
        val reply = all<Effect.Reply>().single { it.requestId == 7L }.report
        assertEquals(
            RestoreResult.Inconclusive(reply.view, BillingFailure.ServiceUnavailable, partial = true),
            restoreResult(reply) { error("unused") },
        )
    }

    @Test
    fun `restore while billing can't connect says unavailable`() = runTest {
        val edge = FakePort(backgroundScope)
        val billing = billing(edge)
        edge.lose(BU) // waiting for the reconnect backoff
        runCurrent()
        val result = async { billing.restore() }
        runCurrent() // Demand reconnects
        edge.lose(BU)
        runCurrent()
        val inconclusive = result.await()
        assertIs<RestoreResult.Inconclusive>(inconclusive)
        assertEquals(BillingFailure.Unavailable, inconclusive.cause)
        assertFalse(inconclusive.partial)
    }

    @Test
    fun `diagnostics is one line with the recovery marker, and a stuck read doesn't hold it up`() = runTest {
        val edge = FakePort(backgroundScope)
        assertContains(billing(edge, recoveredAt = { null }).diagnostics(), "recoveredAt=never")
        assertContains(billing(FakePort(backgroundScope), recoveredAt = { 1_234L }).diagnostics(), "recoveredAt=1234")
        assertContains(billing(FakePort(backgroundScope), recoveredAt = { error("io") }).diagnostics(), "recoveredAt=unreadable")
        val stuck = billing(FakePort(backgroundScope), recoveredAt = { CompletableDeferred<Long?>().await() }).diagnostics()
        assertContains(stuck, "recoveredAt=unknown")
        assertTrue('\n' !in stuck)
    }

    @Test
    fun `the worker shim runs the library's deadline handling`() = runTest {
        val edge = FakePort(backgroundScope)
        val billing = billing(edge)
        edge.up()
        runCurrent()
        // Past its deadline the work ends, whatever the sweep would say.
        val expired = workDataOf(AckWork.KEY_EXPIRES_AT to 1L)
        assertEquals(ListenableWorker.Result.failure(), billing.runAckWork(expired, 0))
        assertEquals(AckSweepResult.COMPLETE, billing.ensureAllAcknowledged())
    }

    @Test
    fun `the start-time sweep setup waits for the app's start`() = runTest {
        val scheduler = FakeScheduler()
        var posted: (() -> Unit)? = null
        val stack = PlayStack(
            backgroundScope, CONFIG, FakePort(backgroundScope), FakeStorage(Record(everProAt = now)), { now }, TestHooks(),
            scheduler, main = EmptyCoroutineContext, dispatcher = EmptyCoroutineContext, afterAppStart = { posted = it },
        )
        stack.start()
        runCurrent()
        assertEquals(0, scheduler.periodic)
        posted!!.invoke()
        runCurrent()
        assertEquals(1, scheduler.periodic)
    }

    @Test
    fun `outside the main process nothing connects and decisions stay unresolved`() = runTest {
        val hooks = TestHooks()
        val inert = InertPlayBilling(InertEntitlements(Source.PLAY, hooks))
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), inert.snapshot().entitlement)
        assertIs<ProDecision.Unresolved>(inert.decide())
        assertEquals(BillingFailure.Unavailable, (inert.restore() as RestoreResult.Inconclusive).cause)
        assertEquals(AckSweepResult.RETRY, inert.ensureAllAcknowledged())
        inert.revalidate()
        assertEquals(1, hooks.logs.size)
    }

    @Test
    fun `an inert instance warns on its first use, whichever it is`() = runTest {
        val viaDiagnostics = TestHooks()
        assertContains(InertPlayBilling(InertEntitlements(Source.PLAY, viaDiagnostics)).diagnostics(), "inert")
        assertEquals(1, viaDiagnostics.logs.size)

        val viaWorker = TestHooks()
        val worker = InertPlayBilling(InertEntitlements(Source.PLAY, viaWorker))
        assertEquals(ListenableWorker.Result.failure(), worker.runAckWork(workDataOf(AckWork.KEY_EXPIRES_AT to 1L), 0))
        assertEquals(1, viaWorker.logs.size)
        worker.diagnostics()
        assertEquals(1, viaWorker.logs.size)
    }

    @Test
    fun `the factory registers the foreground re-check on a started store`() = runTest {
        val edge = FakePort(backgroundScope)
        var onForeground: (() -> Unit)? = null
        val billing = playBilling(true, TestHooks(), CONFIG, ForegroundSource { onForeground = it }) {
            playStack(backgroundScope, CONFIG, edge, FakeStorage(), { now }, TestHooks(), EmptyCoroutineContext) to { null }
        }
        runCurrent()
        edge.up()
        runCurrent() // the start's own lookup
        val before = edge.client.queries
        onForeground!!.invoke()
        runCurrent()
        assertTrue(edge.client.queries > before)
        assertIs<PlayBillingImpl>(billing)
    }

    @Test
    fun `the factory builds nothing outside the main process or for a config without products`() {
        var built = false
        var registered = false
        val foreground = ForegroundSource { registered = true }
        val build: () -> Pair<PlayStack, suspend () -> Long?> = { built = true; error("must not build") }
        assertIs<InertPlayBilling>(playBilling(false, TestHooks(), CONFIG, foreground, build))
        assertFailsWith<IllegalArgumentException> { playBilling(true, TestHooks(), CONFIG.copy(products = emptyList()), foreground, build) }
        assertFalse(built)
        assertFalse(registered)
    }

    @Test
    fun `restore maps the report and the view it carries, first match wins`() {
        val sub = CONFIG.products.first { it.id == SUB_ID }
        val iap = CONFIG.products.first { it.id == IAP_ID }
        fun view(owned: List<OwnedPurchase> = emptyList(), pending: List<PendingPayment> = emptyList(), pro: Boolean = false) =
            EntitlementView(
                entitlement = if (pro) Entitlement.Pro(ProBasis.Grace(now + DAY)) else Entitlement.Free(FreeBasis.NoHistory),
                settled = true, historyKnown = true, owned = owned, pending = pending, source = Source.PLAY,
            )
        val known = OwnedPurchase(listOf(SUB_ID), sub, 0L, autoRenewing = true, acknowledged = true)
        val unknown = OwnedPurchase(listOf("legacy"), null, 0L, autoRenewing = false, acknowledged = true)
        val net = PlayResult(Codes.NETWORK_ERROR).toFailure()
        val reread: () -> EntitlementView = { error("a report's own view is the answer") }
        fun report(v: EntitlementView, complete: Boolean, confirmed: List<String> = emptyList(), pending: List<String> = emptyList()) =
            LookupReport(v, complete, if (complete) null else net, confirmed, pending)

        val v0 = view()
        assertEquals(RestoreResult.Restored(v0), restoreResult(report(v0, false, confirmed = listOf(SUB_ID)), reread))
        val owned = view(owned = listOf(known))
        assertEquals(RestoreResult.Restored(owned), restoreResult(report(owned, false), reread))
        val legacyOnly = view(owned = listOf(unknown))
        assertEquals(RestoreResult.NothingFound(legacyOnly), restoreResult(report(legacyOnly, true), reread))
        assertEquals(RestoreResult.PaymentPending(v0), restoreResult(report(v0, false, pending = listOf(IAP_ID)), reread))
        val waiting = view(pending = listOf(PendingPayment(listOf(IAP_ID), iap)))
        assertEquals(RestoreResult.PaymentPending(waiting), restoreResult(report(waiting, true), reread))
        val unknownWaiting = view(pending = listOf(PendingPayment(listOf("legacy"), null)))
        assertEquals(RestoreResult.NothingFound(unknownWaiting), restoreResult(report(unknownWaiting, true), reread))
        assertEquals(RestoreResult.Inconclusive(unknownWaiting, BillingFailure.Network), restoreResult(report(unknownWaiting, false), reread))
        val halfAnswered = report(v0, false).copy(detail = LookupDetail(setOf(ONE_TIME), AckCandidates(0L, emptyList())))
        assertEquals(RestoreResult.Inconclusive(v0, BillingFailure.Network, partial = true), restoreResult(halfAnswered, reread))
        val noneAnswered = report(v0, false).copy(detail = LookupDetail(emptySet(), AckCandidates(0L, emptyList())))
        assertEquals(RestoreResult.Inconclusive(v0, BillingFailure.Network, partial = false), restoreResult(noneAnswered, reread))
        assertEquals(RestoreResult.Restored(v0), restoreResult(report(v0, true, listOf(SUB_ID), listOf(IAP_ID)), reread))
        assertEquals(RestoreResult.Inconclusive(v0, BillingFailure.Internal(Codes.ERROR, "")), restoreResult(LookupReport(v0, false, null), reread))

        // No report: the caller's time ran out. The gates' view decides what it can; grace alone is no purchase.
        val grace = view(pro = true)
        assertEquals(RestoreResult.Inconclusive(grace, BillingFailure.Timeout), restoreResult(null) { grace })
        assertEquals(RestoreResult.Restored(owned), restoreResult(null) { owned })
        assertEquals(RestoreResult.PaymentPending(waiting), restoreResult(null) { waiting })
    }

    @Test
    fun `a second create returns the first instance`() {
        val once = OncePerProcess<Any>()
        var firsts = 0
        var repeats = 0
        val first = once.get({ firsts++ }, { repeats++ }) { Any() }
        assertSame(first, once.get({ firsts++ }, { repeats++ }) { error("created twice") })
        assertEquals(1, firsts)
        assertEquals(1, repeats)
    }
}
