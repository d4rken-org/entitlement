package eu.darken.entitlement.play

import androidx.work.ListenableWorker
import androidx.work.workDataOf
import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderFailure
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
            backgroundScope, CONFIG, FakePort(backgroundScope), FakeStorage(), { now }, TestHooks(), scheduler,
            dispatcher = EmptyCoroutineContext, afterAppStart = { posted = it },
        )
        stack.start()
        runCurrent()
        assertEquals(0, scheduler.disarmed)
        posted!!.invoke()
        runCurrent()
        assertEquals(1, scheduler.disarmed)
    }

    @Test
    fun `outside the main process nothing connects and decisions stay unresolved`() = runTest {
        val hooks = TestHooks()
        val inert = InertPlayBilling(InertEntitlements(Source.PLAY, hooks))
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), inert.snapshot().entitlement)
        assertIs<ProDecision.Unresolved>(inert.decide())
        assertEquals(BillingFailure.Unavailable, (inert.restore() as RestoreResult.Inconclusive).cause)
        assertEquals(AckSweepResult.RETRY, inert.ensureAllAcknowledged())
        assertEquals(1, hooks.logs.size)
    }

    @Test
    fun `a second create returns the first instance`() {
        val once = OncePerProcess<Any>()
        var repeats = 0
        val first = once.get({ repeats++ }) { Any() }
        assertSame(first, once.get({ repeats++ }) { error("created twice") })
        assertEquals(1, repeats)
    }
}
