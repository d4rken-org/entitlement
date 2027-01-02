package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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

class FakeStorage(var record: Record = Record()) : RecordStorage {
    var failWrites = false
    var failedReads = 0
    var wedgeWrites = false
    var writeThrows: Exception? = null
    val written = mutableListOf<Record>()

    override suspend fun read(): Record {
        if (failedReads > 0) {
            failedReads--
            throw java.io.IOException("locked")
        }
        return record
    }

    override suspend fun write(record: Record) {
        if (wedgeWrites) CompletableDeferred<Unit>().await()
        if (failWrites) throw java.io.IOException("disk full")
        writeThrows?.let { throw it }
        written += record
        this.record = record
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class StoreTest {
    private val base = 100 * DAY

    /** Wall-clock time that passes without virtual time: deep sleep, where delay() doesn't advance. */
    private var slept = 0L

    private fun TestScope.store(
        edge: FakePort,
        storage: FakeStorage,
        onProState: (ProState) -> Unit = {},
    ) = playStore(
        backgroundScope, CONFIG, edge, storage,
        clock = { base + slept + testScheduler.currentTime },
        hooks = TestHooks(onProState),
        dispatcher = EmptyCoroutineContext,
    ).also {
            it.start()
            runCurrent()
        }

    @Test
    fun `a paying user with history is Pro before Play answers, and the gate does not wait`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage(confirmedAt(base - DAY)))
        assertIs<ProBasis.Grace>((store.views.value.entitlement as Entitlement.Pro).basis)
        assertIs<ProDecision.Granted>(store.decide())
    }

    @Test
    fun `without history the gate waits for the first answer`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val store = store(edge, FakeStorage())
        val decision = async { store.decide() }
        runCurrent()
        edge.up()
        runCurrent()
        assertIs<ProDecision.Granted>(decision.await())
    }

    @Test
    fun `restore answers from the same state the gates read`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage())
        edge.up()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        edge.answers[ONE_TIME] = { gate.await(); PlayResult(Codes.NETWORK_ERROR) to emptyList() }
        val report = async { store.refresh() }
        runCurrent()
        edge.purchase(owned(SUB_ID)) // payment completes during the restore
        gate.complete(Unit)
        runCurrent()
        assertEquals(store.views.value, report.await()!!.view)
        assertTrue(store.views.value.isPro)
    }

    @Test
    fun `a purchase delivered after the connection died is not lost`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage()
        val store = store(edge, storage)
        edge.up()
        runCurrent()
        edge.lose(PlayResult(Codes.SERVICE_DISCONNECTED))
        edge.purchase(owned(SUB_ID)) // the old client's listener fires late
        runCurrent()
        assertTrue(store.views.value.isPro)
        assertIs<Verdict.Confirmed>(storage.record.verdict)
    }

    @Test
    fun `a failed write keeps the in-memory answer and is retried`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage(confirmedAt(base - DAY))
        val store = store(edge, storage)
        storage.failWrites = true
        edge.up()
        runCurrent()
        edge.lose(PlayResult(Codes.NETWORK_ERROR))
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), store.views.value.entitlement)
        assertIs<Verdict.Confirmed>(storage.record.verdict)
        storage.failWrites = false
        advanceTimeBy(5_000L)
        runCurrent()
        assertIs<Verdict.Absent>(storage.record.verdict)
    }

    @Test
    fun `a hanging query times out per type`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage(confirmedAt(base - DAY)))
        edge.answers[ONE_TIME] = { CompletableDeferred<Nothing>().await() }
        edge.answers[SUBSCRIPTION] = { PlayResult(Codes.BILLING_UNAVAILABLE) to emptyList() }
        edge.up()
        advanceTimeBy(31_000L)
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), store.views.value.entitlement)
    }

    @Test
    fun `grace ends on its own`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage(confirmedAt(base - 6 * DAY)))
        assertTrue(store.views.value.isPro)
        advanceTimeBy(DAY + 1_000L)
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), store.views.value.entitlement)
    }

    @Test
    fun `grace from a confirmation dated after now starts on its own`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage(confirmedAt(base + 10 * 60_000L)))
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), store.views.value.entitlement)
        advanceTimeBy(10 * 60_000L + 1_000L) // well before the hourly tick
        runCurrent()
        assertIs<ProBasis.Grace>((store.views.value.entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `one-time purchase grace ends on its own after 30 days`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage(confirmedAt(base - 29 * DAY, IAP_ID)))
        advanceTimeBy(DAY - 1_000L)
        runCurrent()
        assertTrue(store.views.value.isPro)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), store.views.value.entitlement)
    }

    @Test
    fun `grace that ran out during deep sleep is free at the next gate read`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage(confirmedAt(base - 6 * DAY)))
        assertTrue(store.views.value.isPro)
        slept = 2 * DAY // the timer's delay() didn't run
        val decision = store.decide() // keeps waiting: the stale published Grace is not an answer
        assertIs<ProDecision.Unresolved>(decision)
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), decision.view.entitlement)
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), store.views.value.entitlement)
    }

    @Test
    fun `a throwing history sink doesn't stop the store or the acknowledgement`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID, acknowledged = false)) }
        val store = store(edge, FakeStorage(), onProState = { error("history store broken") })
        edge.up()
        runCurrent()
        assertTrue(store.views.value.isPro)
        assertEquals(listOf("t-$SUB_ID"), edge.acked)
        edge.purchase(owned(IAP_ID))
        runCurrent()
        assertIs<ProBasis.Confirmed>((store.views.value.entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a throwing history sink doesn't stop a confirmation or an absence from being written`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val storage = FakeStorage()
        val store = store(edge, storage, onProState = { error("history store broken") })
        edge.up()
        runCurrent()
        assertIs<Verdict.Confirmed>(storage.record.verdict)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to emptyList() }
        store.refresh()
        runCurrent()
        assertIs<Verdict.Absent>(storage.record.verdict)
    }

    @Test
    fun `a throwing query is a failed query, so the lookup finishes`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.queryThrows[ONE_TIME] = IllegalStateException("binder")
        val store = store(edge, FakeStorage(confirmedAt(base - DAY)))
        edge.up()
        runCurrent()
        assertTrue(store.views.value.settled)
        assertIs<ProBasis.Grace>((store.views.value.entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a throwing acknowledge frees the token for the next sighting`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID, acknowledged = false)) }
        edge.ackThrows = IllegalStateException("binder")
        val store = store(edge, FakeStorage())
        edge.up()
        runCurrent()
        store.refresh()
        runCurrent()
        assertEquals(2, edge.acked.size)
    }

    @Test
    fun `a wedged write times out and is retried with the newest record`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage()
        storage.wedgeWrites = true
        val store = store(edge, storage)
        edge.up()
        runCurrent()
        edge.purchase(owned(SUB_ID))
        advanceTimeBy(2_500L)
        storage.wedgeWrites = false
        advanceTimeBy(70_000L)
        runCurrent()
        assertIs<Verdict.Confirmed>(storage.record.verdict)
        assertTrue(store.views.value.isPro)
    }

    @Test
    fun `a write that throws a cancellation is a failed write, retried, and no bug`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val storage = FakeStorage()
        storage.writeThrows = CancellationException("write gave up")
        val hooks = TestHooks()
        val store = playStore(
            backgroundScope, CONFIG, edge, storage,
            clock = { base + testScheduler.currentTime },
            hooks = hooks,
            dispatcher = EmptyCoroutineContext,
        )
        store.start()
        runCurrent()
        edge.up()
        runCurrent()
        assertTrue(storage.written.isEmpty())
        storage.writeThrows = null
        advanceTimeBy(1_001L)
        runCurrent()
        assertIs<Verdict.Confirmed>(storage.record.verdict)
        assertTrue(hooks.bugs.isEmpty())
    }

    @Test
    fun `display reads and a tick never write the record`() = runTest {
        val edge = FakePort(backgroundScope) // Play never answers: no ownership answer can write
        val storage = FakeStorage(confirmedAt(base - 6 * DAY))
        val store = store(edge, storage)
        assertIs<ProBasis.Grace>((store.views.value.entitlement as Entitlement.Pro).basis)
        slept = 2 * DAY // past the end of grace, with no timer firing: only the tick republishes
        store.snapshot()
        store.decide()
        store.firstFrame()
        store.views.first()
        store.post(Input.Tick)
        runCurrent()
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), store.views.value.entitlement) // the tick republished
        assertTrue(storage.written.isEmpty())
    }

    @Test
    fun `history that couldn't be read at start is picked up by the retry`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage(confirmedAt(base - DAY))
        storage.failedReads = 1
        val store = store(edge, storage)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), store.views.value.entitlement)
        advanceTimeBy(6_000L)
        runCurrent()
        assertTrue(store.views.value.isPro)
    }

    @Test
    fun `unreadable history shows no banner or grace-hint dates until the retry reads them`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage(Record(Verdict.Confirmed(base - DAY, SUB_ID), unconfirmedSince = base - 60_000L, everProAt = base - DAY))
        storage.failedReads = 1
        val store = store(edge, storage)
        assertNull(store.views.value.everProAtMs)
        assertNull(store.views.value.graceHintSinceMs)
        advanceTimeBy(6_000L)
        runCurrent()
        assertEquals(base - DAY, store.views.value.everProAtMs)
        assertEquals(base - 60_000L, store.views.value.graceHintSinceMs)
    }

    @Test
    fun `a known purchase grants while the history can't be read`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val storage = FakeStorage(confirmedAt(base - DAY))
        storage.failedReads = 99
        val store = store(edge, storage)
        edge.up()
        runCurrent()
        assertIs<ProDecision.Granted>(store.decide())
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUB_ID))), store.views.value.entitlement)
    }

    @Test
    fun `first-frame readers wait for the local history, not for Play`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage(confirmedAt(base - DAY))
        val store = playStore(backgroundScope, CONFIG, edge, storage, clock = { base + testScheduler.currentTime }, hooks = TestHooks(), dispatcher = EmptyCoroutineContext)
        assertEquals(Entitlement.Free(FreeBasis.Loading), store.snapshot().entitlement)
        val local = async { store.firstFrame() }
        store.start()
        runCurrent()
        assertTrue(local.await().isPro)
    }

    @Test
    fun `a confirmation arriving within the budget after a stale grace is granted`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val store = store(edge, FakeStorage(confirmedAt(base - 6 * DAY)))
        slept = 2 * DAY
        val decision = async { store.decide() }
        advanceTimeBy(500L)
        edge.up()
        assertIs<ProDecision.Granted>(decision.await())
    }

    @Test
    fun `a device without Play billing is denied at once, not after the budget`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage())
        edge.lose(PlayResult(Codes.BILLING_UNAVAILABLE))
        runCurrent()
        val started = testScheduler.currentTime
        assertIs<ProDecision.Denied>(store.decide())
        assertEquals(started, testScheduler.currentTime)
    }

    @Test
    fun `a refresh during the reconnect backoff reconnects at once and is answered by the new connection`() = runTest {
        val edge = FakePort(backgroundScope)
        edge.answers[SUBSCRIPTION] = { PlayResult.OK to listOf(owned(SUB_ID)) }
        val store = store(edge, FakeStorage())
        edge.lose(PlayResult(Codes.NETWORK_ERROR)) // a 2 s backoff starts
        runCurrent()
        val report = async { store.refresh() }
        runCurrent()
        assertEquals(2, edge.clients.size)
        edge.up()
        runCurrent()
        assertTrue(report.isCompleted) // no virtual time passed: nothing waited out the backoff
        assertEquals(listOf(SUB_ID), report.await()!!.confirmedProducts)
    }

    @Test
    fun `restore while billing can't connect answers unavailable at once`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage())
        edge.lose(PlayResult(Codes.BILLING_UNAVAILABLE)) // waiting for the reconnect backoff
        runCurrent()
        val report = async { store.refresh() }
        runCurrent() // Demand reconnects
        edge.lose(PlayResult(Codes.BILLING_UNAVAILABLE))
        runCurrent()
        assertEquals(Codes.BILLING_UNAVAILABLE, report.await()!!.failure!!.code)
    }

    @Test
    fun `a throwing derivation keeps the last view and never reaches the reader`() = runTest {
        val edge = FakePort(backgroundScope)
        var broken = false
        val store = playStore(
            backgroundScope, CONFIG, edge, FakeStorage(confirmedAt(base - DAY)),
            clock = { if (broken) error("clock broken") else base + testScheduler.currentTime },
            hooks = TestHooks(),
            dispatcher = EmptyCoroutineContext,
        )
        store.start()
        runCurrent()
        val before = store.views.value
        broken = true
        assertEquals(before, store.snapshot())
    }

    @Test
    fun `unreadable history and a failing Play is unresolved, not denied`() = runTest {
        val edge = FakePort(backgroundScope)
        val storage = FakeStorage(confirmedAt(base - DAY))
        storage.failedReads = 99
        val store = store(edge, storage)
        edge.lose(PlayResult(Codes.NETWORK_ERROR))
        runCurrent()
        val started = testScheduler.currentTime
        assertIs<ProDecision.Unresolved>(store.decide())
        assertEquals(started, testScheduler.currentTime) // waiting wouldn't help: decided at once
    }

    @Test
    fun `a failed derivation never grants, even if the last publication was Pro`() = runTest {
        val edge = FakePort(backgroundScope)
        var broken = false
        val store = playStore(
            backgroundScope, CONFIG, edge, FakeStorage(confirmedAt(base - DAY)),
            clock = { if (broken) error("clock broken") else base + testScheduler.currentTime },
            hooks = TestHooks(),
            dispatcher = EmptyCoroutineContext,
        )
        store.start()
        runCurrent()
        assertTrue(store.views.value.isPro)
        broken = true
        val decision = store.decide()
        assertIs<ProDecision.Unresolved>(decision)
        assertEquals(Entitlement.Free(FreeBasis.Loading), decision.view.entitlement)
    }

    @Test
    fun `a payment outcome that arrives with no screen listening reaches the next collector`() = runTest {
        val edge = FakePort(backgroundScope)
        val store = store(edge, FakeStorage())
        edge.up()
        runCurrent()
        edge.purchasesUpdated(PlayResult(Codes.USER_CANCELED))
        runCurrent()
        assertEquals(Codes.USER_CANCELED, (store.outward.first() as PlayEffect.PurchaseFlowResult).result.code)
    }

    @Test
    fun `a failing derivation reaches the bug reporter once, a failing storage read only the log`() = runTest {
        val hooks = TestHooks()
        var broken = false
        val storage = FakeStorage(confirmedAt(base - DAY))
        storage.failedReads = 1
        val store = playStore(
            backgroundScope, CONFIG, FakePort(backgroundScope), storage,
            clock = { if (broken) error("clock broken") else base + testScheduler.currentTime },
            hooks = hooks,
            dispatcher = EmptyCoroutineContext,
        )
        store.start()
        runCurrent()
        assertTrue(hooks.bugs.isEmpty())
        assertEquals(listOf(LogPriority.WARN), hooks.logs.map { it.first })
        broken = true
        store.snapshot()
        store.snapshot()
        assertEquals(1, hooks.bugs.size)
    }
}
