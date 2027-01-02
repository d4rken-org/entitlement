package eu.darken.entitlement.server

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProState
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.DAY
import eu.darken.entitlement.core.ForegroundSource
import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.RecordStorage
import eu.darken.entitlement.core.TestHooks
import eu.darken.entitlement.core.Verdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The server provider through its public surface, on a real store. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerEntitlementsTest {
    private val start = 100 * DAY
    private var now = start
    private val hour = 60 * 60 * 1000L

    private fun TestScope.entitlements(
        source: ServerSource = FakeSource(),
        storage: RecordStorage = FakeStorage(),
        foreground: ForegroundSource = ForegroundSource.NONE,
        hooks: TestHooks = TestHooks(),
    ) = ServerEntitlements.create(
        backgroundScope, SERVER_CONFIG, hooks, source, storage, Source("server"), foreground, { now }, EmptyCoroutineContext,
    ).also { runCurrent() }

    private fun report(attemptId: Long, outcome: ServerOutcome, owner: String? = "A") = ServerReport(attemptId, owner, outcome)

    // ---- readiness when the source can't ask yet ----

    @Test
    fun `not ready without history denies at once`() = runTest {
        val entitlements = entitlements()
        entitlements.report(report(1, NOT_READY, owner = null))
        runCurrent()
        assertIs<ProDecision.Denied>(entitlements.decide())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `not ready with unreadable history is unresolved at once`() = runTest {
        val entitlements = entitlements(storage = FakeStorage { throw java.io.IOException("locked") })
        entitlements.report(report(1, NOT_READY, owner = null))
        runCurrent()
        val started = testScheduler.currentTime
        assertIs<ProDecision.Unresolved>(entitlements.decide())
        assertEquals(started, testScheduler.currentTime)
    }

    @Test
    fun `not ready with a recent confirmation grants`() = runTest {
        val entitlements = entitlements(
            storage = FakeStorage { Record(Verdict.Confirmed(now - DAY, SUBSCRIBER), everProAt = now - DAY, owner = "A") },
        )
        entitlements.report(report(1, NOT_READY))
        runCurrent()
        assertIs<ProDecision.Granted>(entitlements.decide())
    }

    @Test
    fun `reports that arrive while the history is being read all count`() = runTest {
        val read = CompletableDeferred<Record>()
        val entitlements = entitlements(storage = FakeStorage { read.await() })
        val grants = mutableListOf(SUBSCRIBER)
        entitlements.report(report(1, ServerOutcome.Grants(grants)))
        grants.clear() // the source reuses its list: the report keeps what it said
        entitlements.report(report(2, TEMPORARY))
        runCurrent()
        read.complete(Record())
        runCurrent()
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 7 * DAY)), entitlements.snapshot().entitlement)
    }

    @Test
    fun `a history that couldn't be read at first is still there for the retry`() = runTest {
        val storage = FirstReadFails(Record(Verdict.Confirmed(now - DAY, SUBSCRIBER), everProAt = now - DAY, owner = "A"))
        val entitlements = entitlements(storage = storage)
        entitlements.report(report(1, TEMPORARY, owner = "A"))
        runCurrent()
        advanceTimeBy(5_001L)
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 6 * DAY)), entitlements.snapshot().entitlement)
    }

    @Test
    fun `another installation's history read on the retry is replaced on disk, so a restart doesn't revive it`() = runTest {
        val storage = FirstReadFails(Record(Verdict.Confirmed(now - DAY, SUBSCRIBER), everProAt = now - DAY, owner = "A"))
        val entitlements = entitlements(storage = storage)
        entitlements.report(report(1, TEMPORARY, owner = "B"))
        runCurrent()
        assertEquals("A", storage.stored.owner) // nothing written while the file was unread
        advanceTimeBy(5_001L)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), entitlements.snapshot().entitlement)
        assertEquals(Record(owner = "B"), storage.stored)

        val restarted = entitlements(storage = FakeStorage { storage.stored })
        restarted.report(report(1, NOT_READY, owner = null))
        runCurrent()
        assertIs<ProDecision.Denied>(restarted.decide())
    }

    @Test
    fun `a revocation still counts after a restart, before the source reports it again`() = runTest {
        val states = mutableListOf<ProState>()
        val storage = FakeStorage { Record(Verdict.Confirmed(now - DAY, SUBSCRIBER), everProAt = now - DAY, owner = "A") }
        val first = entitlements(storage = storage, hooks = TestHooks { states += it })
        first.report(report(1, REVOKED))
        runCurrent()
        assertIs<ProDecision.Denied>(first.decide())
        assertEquals(ProState.FREE, states.last())

        val restarted = entitlements(storage = FakeStorage { storage.writes.last() })
        restarted.report(report(1, TEMPORARY))
        runCurrent()
        assertIs<ProDecision.Denied>(restarted.decide())
    }

    // ---- requests ----

    @Test
    fun `attempts that finish before the source returns its floor answer from the first of them`() = runTest {
        lateinit var server: ServerEntitlements
        val source = object : ServerSource {
            override fun revalidate() = Unit
            override fun demandFresh(): Long {
                server.report(report(3, grants())) // started before the demand
                server.report(report(5, grants(SUBSCRIBER)))
                server.report(report(6, TEMPORARY))
                return 4
            }
        }
        server = entitlements(source)
        val result = server.recheck()
        assertIs<RecheckResult.Answered>(result)
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), result.view.entitlement)
        runCurrent()
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 7 * DAY)), server.snapshot().entitlement)
    }

    @Test
    fun `a recheck is answered by the first attempt that started after it`() = runTest {
        val source = FakeSource(floor = 10)
        val entitlements = entitlements(source)
        val recheck = async { entitlements.recheck() }
        runCurrent()
        assertEquals(1, source.demands.get())

        entitlements.report(report(10, grants())) // started before the demand
        runCurrent()
        assertFalse(recheck.isCompleted)

        entitlements.report(report(11, grants(SUBSCRIBER)))
        val result = recheck.await()
        assertIs<RecheckResult.Answered>(result)
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), result.view.entitlement)
    }

    @Test
    fun `a recheck answered by a failure says which, with the grace view`() = runTest {
        val source = FakeSource(floor = 1)
        val entitlements = entitlements(source)
        entitlements.report(report(1, grants(SUBSCRIBER)))
        val recheck = async { entitlements.recheck() }
        runCurrent()
        entitlements.report(report(2, TEMPORARY))
        val result = recheck.await()
        assertIs<RecheckResult.Failed>(result)
        assertEquals(FailureKind.TEMPORARY, result.kind)
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 7 * DAY)), result.view.entitlement)
    }

    @Test
    fun `a recheck whose caller stops waiting leaves the attempt demanded, and its report still applies`() = runTest {
        val source = FakeSource(floor = 3)
        val entitlements = entitlements(source)
        val result = entitlements.recheck(timeoutMs = 1_000L)
        assertIs<RecheckResult.TimedOut>(result)
        assertEquals(1, source.demands.get())

        entitlements.report(report(4, grants(SUBSCRIBER)))
        runCurrent()
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), entitlements.snapshot().entitlement)
    }

    @Test
    fun `a demand asks the source without waiting`() = runTest {
        val source = FakeSource()
        val entitlements = entitlements(source)
        entitlements.demand()
        runCurrent()
        assertEquals(1, source.demands.get())
    }

    @Test
    fun `a source that throws on a demand fails the recheck at once`() = runTest {
        val hooks = TestHooks()
        val entitlements = entitlements(FakeSource(demandFails = true), hooks = hooks)
        val result = entitlements.recheck()
        assertIs<RecheckResult.Failed>(result)
        assertEquals(FailureKind.TEMPORARY, result.kind)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(emptyList(), hooks.bugs) // the source's failure is no defect of the library
        assertFalse("source down" in hooks.reported())
    }

    @Test
    fun `requests made before the history is read are demanded once it is`() = runTest {
        val read = CompletableDeferred<Record>()
        val source = FakeSource(floor = 5)
        val entitlements = entitlements(source, FakeStorage { read.await() })
        val recheck = async { entitlements.recheck() }
        entitlements.demand()
        runCurrent()
        assertEquals(0, source.demands.get())

        read.complete(Record())
        runCurrent()
        assertEquals(2, source.demands.get())
        entitlements.report(report(6, grants(FEEDER)))
        assertIs<RecheckResult.Answered>(recheck.await())
    }

    // ---- the policy through the provider ----

    @Test
    fun `grace lasts 7 days from the last confirmation for either tier, on the clock at read time`() = runTest {
        for (tier in listOf(FEEDER, SUBSCRIBER)) {
            now = start
            val entitlements = entitlements()
            entitlements.report(report(1, grants(tier)))
            entitlements.report(report(2, TEMPORARY))
            runCurrent()
            now = start + 7 * DAY - 1
            assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = start + 7 * DAY)), entitlements.snapshot().entitlement)
            now = start + 7 * DAY
            assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), entitlements.snapshot().entitlement)
        }
    }

    @Test
    fun `the source revalidates at start, on foreground, and hourly once the last answer is a day old`() = runTest {
        val source = FakeSource()
        var onForeground: () -> Unit = {}
        val entitlements = entitlements(source, foreground = { onForeground = it })
        assertEquals(1, source.revalidations.get())

        onForeground()
        runCurrent()
        assertEquals(2, source.revalidations.get())

        entitlements.revalidate()
        runCurrent()
        assertEquals(3, source.revalidations.get())

        entitlements.report(report(1, grants(SUBSCRIBER)))
        runCurrent()
        now = start + hour
        advanceTimeBy(hour + 1)
        assertEquals(3, source.revalidations.get())

        now = start + DAY
        advanceTimeBy(hour)
        assertEquals(4, source.revalidations.get())
    }

    @Test
    fun `the history is stored with its owner`() = runTest {
        val storage = FakeStorage()
        val entitlements = entitlements(storage = storage)
        entitlements.report(report(1, grants(SUBSCRIBER), owner = "A"))
        runCurrent()
        assertEquals(Record(Verdict.Confirmed(now, SUBSCRIBER), everProAt = now, owner = "A"), storage.writes.last())
    }

    @Test
    fun `diagnostics describe the state without naming the installation`() = runTest {
        val entitlements = entitlements()
        entitlements.report(report(3, REVOKED, owner = "installation-1234"))
        runCurrent()
        val line = entitlements.diagnostics()
        assertTrue("revoked=true" in line, line)
        assertFalse("installation-1234" in line, line)
    }

    @Test
    fun `a config without products is refused`() = runTest {
        assertFailsWith<IllegalArgumentException> {
            ServerEntitlements.create(backgroundScope, EntitlementConfig(emptyList()), TestHooks(), FakeSource(), FakeStorage())
        }
    }
}

/** The first read fails (a lock timeout); later reads see what was written since. */
private class FirstReadFails(var stored: Record) : RecordStorage {
    private var reads = 0
    override suspend fun read(): Record = if (reads++ == 0) throw java.io.IOException("locked") else stored
    override suspend fun write(record: Record) {
        stored = record
    }
}
