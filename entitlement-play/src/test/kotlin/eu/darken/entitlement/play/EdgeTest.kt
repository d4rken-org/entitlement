package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The BillingClient boundary: connections, queries, and a port that throws or never answers at each call. */
@OptIn(ExperimentalCoroutinesApi::class)
class EdgeTest {
    private val base = 100 * DAY

    private fun TestScope.stack(port: FakePort, storage: FakeStorage = FakeStorage(), hooks: TestHooks = TestHooks()) =
        playStack(backgroundScope, CONFIG, port, storage, { base + testScheduler.currentTime }, hooks, EmptyCoroutineContext)
            .also {
                it.start()
                runCurrent()
            }

    @Test
    fun `a setup that never answers fails after 30 s into the backoff, and its late answer is ignored`() = runTest {
        val port = FakePort(backgroundScope)
        val stack = stack(port)
        advanceTimeBy(30_001L)
        runCurrent()
        assertTrue(stack.store.views.value.settled)
        assertTrue(port.clients[0].ended)
        port.clients[0].onSetupFinished!!.invoke(PlayResult.OK) // Play wakes up after all
        runCurrent()
        assertEquals(0, port.clients[0].queries)
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(2, port.clients.size) // the 2 s backoff, then a fresh client
    }

    @Test
    fun `a setup that never answers starts the grace-hint clock when it times out`() = runTest {
        val port = FakePort(backgroundScope)
        val stack = stack(port, FakeStorage(confirmedAt(base - DAY)))
        assertTrue(stack.store.views.value.isPro) // the history is read
        assertNull(stack.store.views.value.graceHintSinceMs)
        advanceTimeBy(30_001L)
        runCurrent()
        assertEquals(base + 30_000L, stack.store.views.value.graceHintSinceMs)
    }

    @Test
    fun `a connection that dies after it worked waits the 2 s backoff`() = runTest {
        val port = FakePort(backgroundScope)
        stack(port)
        port.up()
        runCurrent()
        port.disconnect()
        runCurrent()
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(1, port.clients.size)
        advanceTimeBy(2L)
        runCurrent()
        assertEquals(2, port.clients.size)
    }

    @Test
    fun `Play's disconnect is posted while the connection is still live, so a waiter's demand comes after it`() = runTest {
        val port = FakePort(backgroundScope)
        val live = LiveConnection()
        val posted = mutableListOf<Input>()
        var liveAtLoss: Connection? = null
        val inbox = Inbox().apply {
            post = {
                if (it is PlayInput.ConnectionLost) liveAtLoss = live.current.value
                posted += it
            }
        }
        val acks = AckRunner(backgroundScope, inbox, live, FakeScheduler(), Diagnostics(TestHooks()))
        val driver = PlayDriver(port, backgroundScope, inbox, live, acks, Diagnostics(TestHooks()))
        val attempt = object : Attempt {
            override suspend fun <T> invoke(block: suspend () -> T): T? = block()
        }
        fun run(effect: Effect) = driver.run(effect, PlayState(connId = 1L), inbox.post, backgroundScope, attempt)
        run(PlayEffect.Connect(1L))
        port.up()
        run(PlayEffect.StartQueries(1L)) // the owner accepted it: live
        runCurrent()
        val connection = live.current.value!!
        posted.clear()
        port.disconnect()
        assertEquals(connection, liveAtLoss)
        assertNull(live.current.value)
        val waiter = async { live.await(inbox) } // a call starting right after Play reported it
        runCurrent()
        val lost = posted.first() as PlayInput.ConnectionLost
        assertEquals(1L to Codes.SERVICE_DISCONNECTED, lost.connId to lost.result.code)
        assertEquals(listOf<Input>(lost, PlayInput.Demand), posted)
        waiter.cancel()
    }

    @Test
    fun `a first lookup whose queries both hang fails the connection after 30 s`() = runTest {
        val port = FakePort(backgroundScope)
        port.answers[ONE_TIME] = null
        port.answers[SUBSCRIPTION] = null
        val stack = stack(port, FakeStorage(confirmedAt(base - DAY)))
        port.up()
        advanceTimeBy(30_001L)
        runCurrent()
        val view = stack.store.views.value
        assertTrue(view.settled)
        assertEquals(base + 30_000L, view.graceHintSinceMs)
        assertTrue(port.clients[0].ended)
        assertEquals(1, port.clients.size)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(2, port.clients.size)
    }

    @Test
    fun `query results and a disconnect arrive in the order Play delivered them`() = runTest {
        val port = FakePort(backgroundScope)
        port.answers[ONE_TIME] = null
        port.answers[SUBSCRIPTION] = null
        val storage = FakeStorage()
        val stack = stack(port, storage)
        port.up()
        runCurrent()
        val client = port.client
        // Back to back on Play's thread: the purchase must count, not be dropped as a lookup the disconnect ended.
        client.answer(ONE_TIME)
        client.answer(SUBSCRIPTION, owned(SUB_ID))
        port.disconnect()
        runCurrent()
        assertIs<Verdict.Confirmed>(storage.record.verdict)
        assertTrue(stack.store.views.value.isPro)
    }

    @Test
    fun `a query that never answers fails after 30 s, and its late answer is ignored`() = runTest {
        val port = FakePort(backgroundScope)
        port.answers[ONE_TIME] = null
        val stack = stack(port, FakeStorage(confirmedAt(base - DAY)))
        port.up()
        advanceTimeBy(30_001L)
        runCurrent()
        assertTrue(stack.store.views.value.settled)
        port.clients[0].answer(ONE_TIME, owned(IAP_ID))
        runCurrent()
        assertIs<ProBasis.Grace>((stack.store.views.value.entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a client that can't be created is a failed connection, retried with backoff`() = runTest {
        val port = FakePort(backgroundScope)
        port.newClientThrows = IllegalStateException("no Play")
        val hooks = TestHooks()
        val stack = stack(port, hooks = hooks)
        assertIs<ProDecision.Denied>(stack.store.decide())
        port.newClientThrows = null
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(1, port.clients.size)
        assertTrue(hooks.bugs.isEmpty())
    }

    @Test
    fun `a startConnection that throws is a failed connection, retried with backoff`() = runTest {
        val port = FakePort(backgroundScope)
        port.startThrows = IllegalStateException("binder")
        val stack = stack(port)
        assertIs<ProDecision.Denied>(stack.store.decide())
        port.startThrows = null
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(2, port.clients.size)
    }

    @Test
    fun `an endConnection that throws doesn't stop the reconnect`() = runTest {
        val port = FakePort(backgroundScope)
        port.endThrows = IllegalStateException("binder")
        stack(port)
        port.up()
        runCurrent()
        port.disconnect()
        runCurrent()
        assertTrue(port.clients[0].ended)
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(2, port.clients.size)
    }

    @Test
    fun `a disconnect during setup fails the attempt`() = runTest {
        val port = FakePort(backgroundScope)
        val stack = stack(port)
        port.disconnect()
        runCurrent()
        assertTrue(stack.store.views.value.settled)
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(2, port.clients.size)
    }

    @Test
    fun `purchase updates reach the store whichever client delivers them`() = runTest {
        val port = FakePort(backgroundScope)
        val stack = stack(port)
        port.up()
        runCurrent()
        val first = port.client
        port.disconnect()
        advanceTimeBy(2_001L)
        runCurrent()
        first.listener(PlayResult.OK, listOf(owned(SUB_ID))) // the old client's listener, late
        runCurrent()
        assertTrue(stack.store.views.value.isPro)
    }
}
