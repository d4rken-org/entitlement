package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The acknowledgement pass, the worker's sweep and the safety net's arming. */
@OptIn(ExperimentalCoroutinesApi::class)
class AckTest {
    private val base = 100 * DAY
    private val unacked = owned(SUB_ID, acknowledged = false, purchaseTime = base - 60_000L)

    private fun TestScope.stack(
        port: FakePort,
        scheduler: FakeScheduler = FakeScheduler(),
        hooks: TestHooks = TestHooks(),
        config: EntitlementConfig = CONFIG,
    ) = playStack(backgroundScope, config, port, FakeStorage(), { base + testScheduler.currentTime }, hooks, EmptyCoroutineContext, scheduler)
        .also {
            it.start()
            runCurrent()
        }

    private fun TestScope.portWith(vararg sub: Purchase, iap: List<Purchase> = emptyList()) = FakePort(backgroundScope).apply {
        answers[SUBSCRIPTION] = { PlayResult.OK to sub.toList() }
        answers[ONE_TIME] = { PlayResult.OK to iap }
    }

    @Test
    fun `the rescue is armed for the purchase's 3-day deadline before the first attempt`() = runTest {
        val events = mutableListOf<String>()
        val port = portWith(unacked).apply { this.events = events }
        val scheduler = FakeScheduler(events)
        stack(port, scheduler)
        port.up()
        runCurrent()
        assertEquals(listOf("rescue", "ack"), events)
        assertEquals(listOf(unacked.purchaseTime + 3 * DAY), scheduler.rescues)
    }

    @Test
    fun `a transient failure is retried after 3 s and 6 s, then re-driven after 5 minutes`() = runTest {
        val port = portWith(unacked)
        port.ackAnswer = { PlayResult(Codes.NETWORK_ERROR) }
        stack(port)
        port.up()
        runCurrent()
        assertEquals(1, port.acked.size)
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(2, port.acked.size)
        advanceTimeBy(6_000L)
        runCurrent()
        assertEquals(3, port.acked.size)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(3, port.acked.size)
        advanceTimeBy(240_001L) // the re-drive, 5 minutes after the third attempt at 9 s
        runCurrent()
        assertEquals(4, port.acked.size)
    }

    @Test
    fun `an acknowledgement that never answers is bounded per attempt, and the token is released`() = runTest {
        val port = portWith(unacked)
        port.ackAnswer = { awaitCancellation() }
        val stack = stack(port)
        port.up()
        runCurrent()
        advanceTimeBy(99_001L) // 30 s, 3 s, 30 s, 6 s, 30 s
        runCurrent()
        assertEquals(3, port.acked.size)
        stack.store.refresh()
        runCurrent()
        assertEquals(4, port.acked.size) // the next sighting acknowledges again
    }

    @Test
    fun `an acknowledgement waiting for a connection cuts the reconnect backoff short`() = runTest {
        val port = portWith(unacked)
        stack(port)
        port.lose(PlayResult(Codes.NETWORK_ERROR)) // a 2 s backoff starts
        runCurrent()
        port.purchase(unacked) // the old client's listener
        runCurrent()
        assertEquals(2, port.clients.size)
        port.up()
        runCurrent()
        assertEquals(listOf(port.clients[1]), port.ackedOn)
    }

    @Test
    fun `an acknowledgement that finds the connection dead continues on the next one`() = runTest {
        val port = portWith(unacked)
        var calls = 0
        port.ackAnswer = { if (calls++ == 0) PlayResult(Codes.SERVICE_DISCONNECTED) else PlayResult.OK }
        stack(port)
        port.up()
        runCurrent()
        assertTrue(port.clients[0].ended) // torn down at once: Play doesn't always report the disconnect
        advanceTimeBy(3_000L)
        runCurrent()
        port.up()
        runCurrent()
        assertEquals(listOf(port.clients[0], port.clients[1]), port.ackedOn)
    }

    @Test
    fun `BILLING_UNAVAILABLE ends the pass, and the re-drive tries again`() = runTest {
        val port = portWith(unacked, iap = listOf(owned(IAP_ID, acknowledged = false)))
        port.ackAnswer = { PlayResult(Codes.BILLING_UNAVAILABLE) }
        stack(port)
        port.up()
        runCurrent()
        assertEquals(1, port.acked.size)
        advanceTimeBy(5 * 60_000L + 1L)
        runCurrent()
        assertEquals(2, port.acked.size)
    }

    @Test
    fun `a permanent rejection is reported once per purchase and not retried inline`() = runTest {
        val port = portWith(unacked)
        port.ackAnswer = { PlayResult(Codes.DEVELOPER_ERROR) }
        val hooks = TestHooks()
        val stack = stack(port, hooks = hooks)
        port.up()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(1, port.acked.size)
        assertEquals(1, hooks.bugs.size)
        stack.store.refresh()
        runCurrent()
        assertEquals(2, port.acked.size)
        assertEquals(1, hooks.bugs.size)
        assertFalse(unacked.token in hooks.reported())
    }

    @Test
    fun `a rescue that can't be armed doesn't hold the acknowledgement back`() = runTest {
        val port = portWith(unacked)
        val scheduler = FakeScheduler().apply { fail = IllegalStateException("WorkManager broken") }
        stack(port, scheduler)
        port.up()
        runCurrent()
        assertEquals(listOf(unacked.token), port.acked)
    }

    @Test
    fun `a re-drive skips what Play confirmed and what is still running`(): Unit = with(Harness()) {
        val iap = owned(IAP_ID, acknowledged = false)
        ready(iap = listOf(iap), sub = listOf(unacked))
        clear()
        feed(PlayInput.AckFinished(unacked.token, acknowledged = true))
        feed(PlayInput.AckFinished(iap.token, acknowledged = false))
        feed(PlayInput.AckRedrive)
        assertEquals(listOf(iap.token), all<PlayEffect.Acknowledge>().map { it.purchase.token })
    }

    // ---- the worker's sweep ----

    @Test
    fun `the sweep acknowledges what its lookup saw`() = runTest {
        val port = portWith(unacked)
        val stack = stack(port)
        port.up()
        runCurrent()
        assertEquals(AckSweepResult.COMPLETE, stack.ensureAllAcknowledged())
        assertEquals(unacked.token, port.acked.last())
    }

    @Test
    fun `the sweep says RETRY after a transient failure`() = runTest {
        val port = portWith(unacked)
        port.ackAnswer = { PlayResult(Codes.NETWORK_ERROR) }
        val stack = stack(port)
        port.up()
        runCurrent()
        assertEquals(AckSweepResult.RETRY, stack.ensureAllAcknowledged())
    }

    @Test
    fun `the sweep says RETRY when its lookup was incomplete`() = runTest {
        val port = portWith(unacked)
        port.answers[ONE_TIME] = { PlayResult(Codes.NETWORK_ERROR) to emptyList() }
        val stack = stack(port)
        port.up()
        runCurrent()
        assertEquals(AckSweepResult.RETRY, stack.ensureAllAcknowledged())
    }

    @Test
    fun `the sweep says RETRY when billing never connects`() = runTest {
        val stack = stack(portWith(unacked)) // setup never answers
        assertEquals(AckSweepResult.RETRY, stack.ensureAllAcknowledged())
    }

    @Test
    fun `the sweep says PERMANENT_FAILURE when Play rejects for good`() = runTest {
        val port = portWith(unacked)
        port.ackAnswer = { PlayResult(Codes.ITEM_NOT_OWNED) }
        val stack = stack(port)
        port.up()
        runCurrent()
        assertEquals(AckSweepResult.PERMANENT_FAILURE, stack.ensureAllAcknowledged())
    }

    @Test
    fun `the sweep waits for an acknowledgement that is already running`() = runTest {
        val port = portWith(unacked)
        val gate = CompletableDeferred<Unit>()
        port.ackAnswer = {
            gate.await()
            PlayResult.OK
        }
        val stack = stack(port)
        port.up()
        runCurrent()
        val sweep = async { stack.ensureAllAcknowledged() }
        runCurrent()
        assertFalse(sweep.isCompleted)
        gate.complete(Unit)
        assertEquals(AckSweepResult.COMPLETE, sweep.await())
    }

    // ---- the periodic sweep ----

    @Test
    fun `the periodic sweep is armed at start only when configured, and a failure to arm is contained`() = runTest {
        val off = FakeScheduler()
        stack(portWith(), off)
        assertEquals(0, off.periodic)

        val on = FakeScheduler().apply { fail = IllegalStateException("WorkManager broken") }
        val stack = stack(portWith(), on, config = CONFIG.copy(periodicAckSweep = true))
        assertEquals(1, on.periodic)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), stack.store.views.value.entitlement)
    }
}
