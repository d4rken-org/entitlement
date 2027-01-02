package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import androidx.work.Data
import androidx.work.ListenableWorker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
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

    /** Added to the test clock: lets the wall clock move on by days without running the store's hourly ticks. */
    private var skew = 0L

    private fun TestScope.stack(
        port: FakePort,
        scheduler: FakeScheduler = FakeScheduler(),
        hooks: TestHooks = TestHooks(),
        config: EntitlementConfig = CONFIG,
        storage: FakeStorage = FakeStorage(),
    ) = playStack(backgroundScope, config, port, storage, { base + testScheduler.currentTime + skew }, hooks, EmptyCoroutineContext, scheduler)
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
    fun `an acknowledgement waiting on a connection attempt that fails gets the next one without the backoff`() = runTest {
        val port = portWith(unacked)
        stack(port) // the first setup is still running
        port.purchase(unacked)
        runCurrent()
        port.lose(NET)
        runCurrent()
        assertEquals(2, port.clients.size)
        port.up()
        runCurrent()
        assertEquals(listOf(port.clients[1]), port.ackedOn)
    }

    @Test
    fun `a pass that ran out on timeouts is re-driven after 5 minutes`() = runTest {
        val port = portWith(unacked)
        port.ackAnswer = { awaitCancellation() }
        stack(port)
        port.up()
        runCurrent()
        advanceTimeBy(99_001L) // 30 s, 3 s, 30 s, 6 s, 30 s
        runCurrent()
        assertEquals(3, port.acked.size)
        advanceTimeBy(299_000L)
        runCurrent()
        assertEquals(3, port.acked.size)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(4, port.acked.size)
    }

    @Test
    fun `hooks that throw don't stop the acknowledgements`() = runTest {
        var logs = 0
        var bugs = 0
        val hooks = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) {
                logs++
                error("log broken")
            }

            override fun reportBug(error: Throwable) {
                bugs++
                error("reporter broken")
            }
        }
        val port = portWith(unacked)
        port.ackAnswer = { PlayResult(Codes.NETWORK_ERROR) }
        val stack = playStack(backgroundScope, CONFIG, port, FakeStorage(), { base + testScheduler.currentTime }, hooks, EmptyCoroutineContext)
        stack.start()
        runCurrent()
        port.up()
        advanceTimeBy(9_001L)
        runCurrent()
        assertEquals(3, port.acked.size)
        port.ackAnswer = { PlayResult(Codes.DEVELOPER_ERROR) } // reported as a bug
        stack.store.refresh()
        runCurrent()
        assertEquals(4, port.acked.size)
        assertEquals(1, bugs)
        val other = owned(IAP_ID, token = "other", acknowledged = false)
        port.answers[ONE_TIME] = { PlayResult.OK to listOf(other) }
        stack.store.refresh()
        runCurrent()
        assertEquals(setOf(unacked.token, other.token), port.acked.drop(4).toSet()) // the token is still released after each
        assertEquals(2, bugs)
        assertTrue(logs > 0)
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
    fun `BILLING_UNAVAILABLE ends the pass, the rest is released, and the re-drive acknowledges all of it`() = runTest {
        val iap = owned(IAP_ID, acknowledged = false, purchaseTime = base - 120_000L)
        val port = portWith(unacked, iap = listOf(iap))
        port.ackAnswer = { PlayResult(Codes.BILLING_UNAVAILABLE) }
        val scheduler = FakeScheduler()
        stack(port, scheduler)
        port.up()
        runCurrent()
        assertEquals(1, port.acked.size)
        assertEquals(setOf(unacked.purchaseTime + 3 * DAY), scheduler.rescues.toSet()) // the skipped one is covered too
        port.ackAnswer = { PlayResult.OK }
        advanceTimeBy(5 * 60_000L + 1L)
        runCurrent()
        assertEquals(setOf(unacked.token, iap.token), port.acked.drop(1).toSet())
    }

    @Test
    fun `the rescue deadline covers the newest purchase of a sighting`() = runTest {
        val older = owned(IAP_ID, acknowledged = false, purchaseTime = base - 2 * DAY)
        val scheduler = FakeScheduler()
        val port = portWith(unacked, iap = listOf(older))
        stack(port, scheduler)
        port.up()
        runCurrent()
        assertEquals(listOf(unacked.purchaseTime + 3 * DAY, unacked.purchaseTime + 3 * DAY), scheduler.rescues)
    }

    @Test
    fun `a cancellation from the scheduler itself doesn't hold the acknowledgement back`() = runTest {
        val port = portWith(unacked)
        stack(port, FakeScheduler().apply { fail = kotlinx.coroutines.CancellationException("future cancelled") })
        port.up()
        runCurrent()
        assertEquals(listOf(unacked.token), port.acked)
    }

    @Test
    fun `an acknowledgement that throws is reported without the exception's message`() = runTest {
        val port = portWith(unacked)
        port.ackThrows = IllegalStateException("failed for ${unacked.token}")
        val hooks = TestHooks()
        stack(port, hooks = hooks)
        port.up()
        runCurrent()
        assertEquals(1, hooks.bugs.size)
        assertFalse(unacked.token in hooks.reported(), hooks.reported())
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
        val other = owned("legacy.pro", acknowledged = false)
        ready(iap = listOf(iap), sub = listOf(unacked, other))
        clear()
        feed(PlayInput.AckFinished(unacked.token, acknowledged = true))
        feed(PlayInput.AckFinished(iap.token, acknowledged = false)) // `other` is still running
        feed(PlayInput.AckRedrive)
        assertEquals(listOf(iap.token), all<PlayEffect.Acknowledge>().map { it.purchase.token })
    }

    @Test
    fun `a re-drive still acknowledges a purchase only the failed type's old answer holds`(): Unit = with(Harness()) {
        ready(sub = listOf(unacked))
        feed(PlayInput.AckFinished(unacked.token, acknowledged = false))
        refresh()
        answer(ONE_TIME)
        fail(SUBSCRIPTION, NET)
        clear()
        feed(PlayInput.AckRedrive)
        assertEquals(listOf(unacked.token), all<PlayEffect.Acknowledge>().map { it.purchase.token })
    }

    @Test
    fun `a lookup's reply names what it saw unacknowledged, also when the connection dropped right after`(): Unit =
        with(Harness()) {
            ready()
            refresh(7L)
            val waiting = pending(IAP_ID, token = "p")
            assertFalse(waiting.acknowledged)
            answer(SUBSCRIPTION, unacked, owned(IAP_ID), waiting)
            lose(DISCONNECTED)
            val detail = (all<Effect.Reply>().single { it.requestId == 7L }.report.detail as LookupDetail).unacknowledged
            assertEquals(listOf(unacked.token), detail.purchases.map { it.token })
            assertEquals(listOf(unacked.token), all<PlayEffect.Acknowledge>().map { it.purchase.token })
        }

    // ---- the worker's sweep ----

    /**
     * The runner alone, on one live connection of [port] unless not [connected], with no reducer acknowledging next to
     * it. What it posts lands in [posted].
     */
    private fun TestScope.runner(
        port: FakePort,
        timings: PlayTimings = PlayTimings(),
        posted: MutableList<Input> = mutableListOf(),
        connected: Boolean = true,
        scope: CoroutineScope = backgroundScope,
        hooks: TestHooks = TestHooks(),
    ): AckRunner {
        val live = LiveConnection()
        if (connected) live.up(Connection(1L, port.newClient { _, _ -> }))
        val inbox = Inbox().apply { post = { posted += it } }
        return AckRunner(scope, inbox, live, FakeScheduler(), Diagnostics(hooks), timings)
    }

    private fun report(vararg purchases: Purchase, complete: Boolean = true) = LookupReport(
        EntitlementView(Entitlement.Free(FreeBasis.NoHistory), settled = true, historyKnown = true, source = Source.PLAY),
        complete,
        null,
        detail = LookupDetail(ProductType.entries.toSet(), AckCandidates(0L, purchases.toList())),
    )

    @Test
    fun `the sweep acknowledges every purchase its lookup saw`() = runTest {
        val port = FakePort(backgroundScope)
        val iap = owned(IAP_ID, acknowledged = false)
        assertEquals(AckSweepResult.COMPLETE, runner(port).sweep { report(unacked, iap) })
        assertEquals(listOf(unacked.token, iap.token), port.acked)
    }

    @Test
    fun `the sweep counts an acknowledgement that finished while it waited, without repeating it`() = runTest {
        val port = FakePort(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        port.ackAnswer = {
            gate.await()
            PlayResult.OK
        }
        val runner = runner(port)
        runner.enqueue(unacked, 0L)
        runCurrent()
        val sweep = async { runner.sweep { report(unacked) } }
        runCurrent()
        assertFalse(sweep.isCompleted)
        assertEquals(1, port.acked.size) // the sweep waits for the lock instead of calling Play next to it
        gate.complete(Unit)
        assertEquals(AckSweepResult.COMPLETE, sweep.await())
        assertEquals(1, port.acked.size)
    }

    @Test
    fun `a queued acknowledgement doesn't repeat what a sweep acknowledged after it was queued`() = runTest {
        val port = FakePort(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        port.ackAnswer = {
            if (calls++ == 0) gate.await()
            PlayResult.OK
        }
        val iap = owned(IAP_ID, acknowledged = false)
        val runner = runner(port)
        runner.enqueue(unacked, 0L)
        runner.enqueue(iap, 0L)
        runCurrent()
        val sweep = async { runner.sweep { report(unacked, iap) } }
        runCurrent()
        gate.complete(Unit)
        assertEquals(AckSweepResult.COMPLETE, sweep.await())
        runCurrent()
        assertEquals(listOf(unacked.token, iap.token), port.acked) // the queued request for iap found it done
    }

    @Test
    fun `requests skipped after BILLING_UNAVAILABLE ask for the rescue at their newest purchase's deadline`() = runTest {
        val port = FakePort(backgroundScope)
        port.ackAnswer = { PlayResult(Codes.BILLING_UNAVAILABLE) }
        val scheduler = FakeScheduler()
        val live = LiveConnection().apply { up(Connection(1L, port.newClient { _, _ -> })) }
        val runner = AckRunner(backgroundScope, Inbox(), live, scheduler, Diagnostics(TestHooks()))
        runner.enqueue(unacked, 0L, rescueFromMs = 100L)
        runner.enqueue(owned(IAP_ID, acknowledged = false), 0L, rescueFromMs = 200L)
        runCurrent()
        assertEquals(1, port.acked.size)
        assertEquals(listOf(100L + 3 * DAY, 200L + 3 * DAY), scheduler.rescues)
    }

    @Test
    fun `the rescue deadline also counts a purchase whose acknowledgement is still running`(): Unit = with(Harness()) {
        val newer = owned(SUB_ID, acknowledged = false, purchaseTime = 2_000L)
        val older = owned(IAP_ID, acknowledged = false, purchaseTime = 1_000L)
        ready(sub = listOf(newer)) // newer is now in flight
        clear()
        event(older, newer)
        assertEquals(listOf(older.token to 2_000L), all<PlayEffect.Acknowledge>().map { it.purchase.token to it.rescueFromMs })
    }

    @Test
    fun `a sweep that can't get the lock in time says RETRY and leaves the lock usable`() = runTest {
        val port = FakePort(backgroundScope)
        var calls = 0
        port.ackAnswer = { if (calls++ == 0) awaitCancellation() else PlayResult.OK }
        val runner = runner(port, PlayTimings(sweepLockWaitMs = 1_000L, ackAttempts = 1))
        runner.enqueue(owned(IAP_ID, acknowledged = false), 0L) // holds the lock for its 30 s attempt
        runCurrent()
        assertEquals(AckSweepResult.RETRY, runner.sweep { report(unacked) })
        assertEquals(1_000L, testScheduler.currentTime)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(AckSweepResult.COMPLETE, runner.sweep { report(unacked) })
    }

    @Test
    fun `the sweep stops at BILLING_UNAVAILABLE and says RETRY`() = runTest {
        val port = FakePort(backgroundScope)
        port.ackAnswer = { PlayResult(Codes.BILLING_UNAVAILABLE) }
        assertEquals(AckSweepResult.RETRY, runner(port).sweep { report(unacked, owned(IAP_ID, acknowledged = false)) })
        assertEquals(1, port.acked.size)
    }

    @Test
    fun `a sweep that fails unexpectedly says RETRY`() = runTest {
        assertEquals(AckSweepResult.RETRY, runner(FakePort(backgroundScope)).sweep { error("refresh broken") })
    }

    @Test
    fun `failing passes share one re-drive timer at a time`() = runTest {
        val port = FakePort(backgroundScope)
        port.ackAnswer = { PlayResult(Codes.NETWORK_ERROR) }
        val posted = mutableListOf<Input>()
        val runner = runner(port, PlayTimings(ackAttempts = 1), posted)
        runner.enqueue(unacked, 0L)
        runner.enqueue(owned(IAP_ID, acknowledged = false), 0L)
        runCurrent()
        advanceTimeBy(60_000L)
        runner.enqueue(unacked, 0L)
        runCurrent()
        assertEquals(3, port.acked.size)
        advanceTimeBy(240_001L)
        runCurrent()
        assertEquals(1, posted.count { it == PlayInput.AckRedrive })
        runner.enqueue(unacked, 0L) // after the re-drive fired, the next failure arms a new one
        runCurrent()
        advanceTimeBy(300_001L)
        runCurrent()
        assertEquals(2, posted.count { it == PlayInput.AckRedrive })
    }

    @Test
    fun `a successful or permanently rejected acknowledgement arms no re-drive`() = runTest {
        for (answer in listOf(PlayResult.OK, PlayResult(Codes.DEVELOPER_ERROR))) {
            val port = FakePort(backgroundScope)
            port.ackAnswer = { answer }
            val posted = mutableListOf<Input>()
            runner(port, posted = posted).enqueue(unacked, 0L)
            runCurrent()
            advanceTimeBy(310_000L)
            runCurrent()
            assertEquals(1, port.acked.size, "$answer")
            assertFalse(PlayInput.AckRedrive in posted, "$answer")
        }
    }

    @Test
    fun `an attempt that never gets a connection asks for one, times out and is re-driven`() = runTest {
        val port = FakePort(backgroundScope)
        val posted = mutableListOf<Input>()
        runner(port, PlayTimings(ackAttempts = 1), posted, connected = false).enqueue(unacked, 0L)
        runCurrent()
        assertEquals(listOf<Input>(PlayInput.Demand), posted)
        advanceTimeBy(30_001L)
        runCurrent()
        assertEquals(listOf(PlayInput.Demand, PlayInput.AckFinished(unacked.token, acknowledged = false)), posted.toList())
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(PlayInput.AckRedrive, posted.last())
        assertTrue(port.acked.isEmpty())
    }

    @Test
    fun `cancelling the library's scope during an acknowledgement stops it without a re-drive`() = runTest {
        val port = FakePort(backgroundScope)
        port.ackAnswer = { PlayResult(Codes.NETWORK_ERROR) }
        val posted = mutableListOf<Input>()
        val library = Job(backgroundScope.coroutineContext.job)
        runner(port, posted = posted, scope = backgroundScope + library).enqueue(unacked, 0L)
        runCurrent()
        assertEquals(1, port.acked.size) // waiting 3 s for the second attempt
        val before = posted.size
        library.cancel()
        advanceTimeBy(10 * 60_000L)
        runCurrent()
        assertEquals(1, port.acked.size)
        assertEquals(listOf<Input>(PlayInput.AckFinished(unacked.token, acknowledged = false)), posted.drop(before))
    }

    @Test
    fun `an acknowledgement answering after its attempt timed out changes nothing`() = runTest {
        val port = FakePort(backgroundScope)
        val late = CompletableDeferred<Unit>()
        port.ackAnswer = {
            late.await()
            PlayResult.OK
        }
        val hooks = TestHooks()
        val posted = mutableListOf<Input>()
        runner(port, PlayTimings(ackAttempts = 1), posted, hooks = hooks).enqueue(unacked, 0L)
        runCurrent()
        advanceTimeBy(30_001L)
        runCurrent()
        late.complete(Unit)
        runCurrent()
        assertTrue(hooks.bugs.isEmpty())
        assertEquals(listOf<Input>(PlayInput.AckFinished(unacked.token, acknowledged = false)), posted)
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

    // ---- the periodic sweep ----

    private val periodicRun = Data.Builder().putString(AckWork.KEY_MODE, AckWork.MODE_PERIODIC).build()

    private fun proHistory(everProAt: Long) = FakeStorage(Record(everProAt = everProAt))

    @Test
    fun `the periodic sweep is armed by default while the last Pro confirmation is at most 90 days old`() = runTest {
        val scheduler = FakeScheduler()
        stack(portWith(), scheduler, config = EntitlementConfig(CONFIG.products), storage = proHistory(base - 90 * DAY))
        assertEquals(1, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)
    }

    @Test
    fun `without Pro history the periodic sweep isn't armed`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        stack(port, scheduler)
        port.up()
        runCurrent()
        assertEquals(0, scheduler.periodic)
    }

    @Test
    fun `the first Pro confirmation arms the periodic sweep`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        stack(port, scheduler)
        port.up()
        runCurrent()
        assertEquals(1, scheduler.disarmed)

        port.purchase(owned(SUB_ID))
        runCurrent()
        assertEquals(1, scheduler.periodic)
    }

    @Test
    fun `the periodic sweep stays armed through a complete no-purchase`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        val stack = stack(port, scheduler, storage = proHistory(base - DAY))
        port.up()
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), stack.store.views.value.entitlement)
        assertEquals(1, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)
    }

    @Test
    fun `a last Pro confirmation older than 90 days cancels the periodic sweep once Play answered`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        stack(port, scheduler, storage = proHistory(base - 90 * DAY - 1))
        assertEquals(0, scheduler.disarmed)

        port.up()
        runCurrent()
        assertEquals(0, scheduler.periodic)
        assertEquals(1, scheduler.disarmed)
    }

    @Test
    fun `a stale history doesn't cancel before Play's answer, which may renew it`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith(owned(SUB_ID))
        stack(port, scheduler, storage = proHistory(base - 91 * DAY))
        assertEquals(0, scheduler.disarmed)

        port.up()
        runCurrent()
        assertEquals(1, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)
    }

    @Test
    fun `a stale history isn't cancelled while a worker run waits for its own lookup`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith().apply { answers.remove(SUBSCRIPTION) }
        val stack = stack(port, scheduler, storage = proHistory(base - 91 * DAY))
        port.up()
        runCurrent()
        val run = async { stack.runAckWork(periodicRun, 0) }
        runCurrent()

        // The start's lookup finds nothing; the worker's lookup runs after it.
        port.client.answer(SUBSCRIPTION)
        runCurrent()
        assertTrue(stack.store.views.value.settled)
        assertEquals(0, scheduler.disarmed)

        port.client.answer(SUBSCRIPTION, owned(SUB_ID))
        runCurrent()
        assertEquals(ListenableWorker.Result.success(), run.await())
        assertEquals(1, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)
    }

    @Test
    fun `a history that passes 90 days while the process lives cancels the periodic sweep within the hour`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        stack(port, scheduler, storage = proHistory(base - 89 * DAY))
        port.up()
        runCurrent()
        assertEquals(1, scheduler.periodic)

        skew = 2 * DAY
        advanceTimeBy(PlayStack.SWEEP_RECHECK_MS + 1)
        assertEquals(1, scheduler.disarmed)
    }

    @Test
    fun `a device whose history passes 90 days cancels the periodic sweep on the sweep's own run`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        val stack = stack(port, scheduler, storage = proHistory(base - 89 * DAY))
        port.up()
        runCurrent()
        assertEquals(1, scheduler.periodic)

        skew = 2 * DAY
        assertEquals(ListenableWorker.Result.success(), stack.runAckWork(periodicRun, 0))
        assertEquals(1, scheduler.disarmed)
    }

    @Test
    fun `a confirmation in this process keeps the periodic sweep armed past the stored history's 90 days`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith(owned(SUB_ID))
        val stack = stack(port, scheduler, storage = proHistory(base - 89 * DAY))
        port.up()
        runCurrent()

        port.answers[SUBSCRIPTION] = { PlayResult.OK to emptyList() }
        skew = 2 * DAY
        stack.runAckWork(periodicRun, 0)
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), stack.store.views.value.entitlement)
        assertEquals(1, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)
    }

    @Test
    fun `a cancel that failed doesn't keep a later confirmation from arming again`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        val stack = stack(port, scheduler, storage = proHistory(base - 89 * DAY))
        port.up()
        runCurrent()

        skew = 2 * DAY
        scheduler.fail = IllegalStateException("WorkManager broken")
        stack.runAckWork(periodicRun, 0)
        assertEquals(1, scheduler.disarmed)

        scheduler.fail = null
        port.purchase(owned(SUB_ID))
        runCurrent()
        assertEquals(2, scheduler.periodic)
    }

    @Test
    fun `a cleared record cancels the periodic sweep an earlier start armed`() = runTest {
        val scheduler = FakeScheduler()
        stack(portWith(), scheduler, storage = proHistory(base - DAY))
        assertEquals(1, scheduler.periodic)

        val port = portWith()
        stack(port, scheduler, storage = FakeStorage())
        port.up()
        runCurrent()
        assertEquals(1, scheduler.disarmed)
    }

    @Test
    fun `while the history is unreadable the periodic sweep is left as it is`() = runTest {
        val scheduler = FakeScheduler()
        val port = portWith()
        // Failing writes keep the stored history for the retried read.
        stack(port, scheduler, storage = proHistory(base - DAY).apply { failedReads = 1; failWrites = true })
        port.up()
        runCurrent()
        // Play's "no purchase" doesn't say whether the unreadable history holds a recent confirmation.
        assertEquals(0, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)

        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals(1, scheduler.periodic)
        assertEquals(0, scheduler.disarmed)
    }

    @Test
    fun `a failure to arm the periodic sweep is contained and retried an hour later`() = runTest {
        val hooks = TestHooks()
        val scheduler = FakeScheduler().apply { fail = IllegalStateException("WorkManager broken") }
        val port = portWith()
        val stack = stack(port, scheduler, hooks, storage = proHistory(base - DAY))
        port.up()
        runCurrent()
        val attempts = scheduler.periodic
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), stack.store.views.value.entitlement)
        assertTrue(hooks.logs.any { (priority, message) ->
            priority == LogPriority.WARN && message == "setting up the periodic ack sweep failed: java.lang.IllegalStateException"
        })

        scheduler.fail = null
        advanceTimeBy(PlayStack.SWEEP_RECHECK_MS - 1)
        assertEquals(attempts, scheduler.periodic)
        advanceTimeBy(2)
        assertEquals(attempts + 1, scheduler.periodic)
        advanceTimeBy(PlayStack.SWEEP_RECHECK_MS + 1)
        assertEquals(attempts + 1, scheduler.periodic)
    }

    @Test
    fun `an app that opts out cancels the periodic sweep at start, whatever the history`() = runTest {
        val scheduler = FakeScheduler()
        stack(portWith(), scheduler, config = CONFIG.copy(periodicAckSweep = false), storage = FakeStorage().apply { failedReads = 9 })
        assertEquals(0, scheduler.periodic)
        assertEquals(1, scheduler.disarmed)
    }

    @Test
    fun `the 90 days are measured from the last Pro confirmation`() {
        val now = 1_000 * DAY
        fun wanted(enabled: Boolean, everProAt: Long?, answered: Boolean = true) =
            PlayStack.periodicSweepWanted(enabled, everProAt, answered, now)
        assertEquals(null, wanted(true, null))
        assertEquals(false, wanted(true, 0L))
        assertEquals(null, wanted(true, 0L, answered = false))
        assertEquals(true, wanted(true, now - 90 * DAY, answered = false))
        assertEquals(false, wanted(true, now - 90 * DAY - 1))
        assertEquals(null, wanted(true, now - 90 * DAY - 1, answered = false))
        assertEquals(true, wanted(true, now))
        // Dated after now: a clock set back, or a restored or edited file.
        assertEquals(false, wanted(true, now + 1))
        assertEquals(null, wanted(true, now + 1, answered = false))
        assertEquals(false, wanted(false, now))
        assertEquals(false, wanted(false, null, answered = false))
    }
}
