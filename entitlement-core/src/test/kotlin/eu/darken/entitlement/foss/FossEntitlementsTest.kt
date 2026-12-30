package eu.darken.entitlement.foss

import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.DAY
import eu.darken.entitlement.core.FOSS_CONFIG
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.TestHooks
import eu.darken.entitlement.core.records
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FossEntitlementsTest {
    private val now = 100 * DAY

    private fun TestScope.entitlements(store: FossRecordStore) =
        FossEntitlements.create(backgroundScope, FOSS_CONFIG, TestHooks(), store, { now }, EmptyCoroutineContext)
            .also { runCurrent() }

    @Test
    fun `the unlock creates a record dated now and grants at once`() = runTest {
        var stored: FossRecord = FossRecord.Absent
        val created = mutableListOf<Long>()
        val entitlements = entitlements(
            records(read = { stored }, create = { at -> created += at; FossRecord.Present(at).also { stored = it } }),
        )
        assertIs<ProDecision.Denied>(entitlements.decide())

        assertTrue(entitlements.persistUpgrade())
        assertEquals(listOf(now), created)
        val decision = entitlements.decide()
        assertIs<ProDecision.Granted>(decision)
        assertEquals(now, decision.view.upgradedAtMs)
    }

    @Test
    fun `an existing record, even one that no longer decodes, is kept and counts as unlocked`() = runTest {
        val entitlements = entitlements(records(read = { FossRecord.Absent }, create = { FossRecord.Undecodable }))
        assertTrue(entitlements.persistUpgrade())
        assertIs<ProDecision.Granted>(entitlements.decide())
    }

    @Test
    fun `a failing record store reports the unlock as not confirmed and keeps the answer it had`() = runTest {
        val entitlements = entitlements(
            records(read = { FossRecord.Absent }, create = { throw java.io.IOException("locked") }),
        )
        assertFalse(entitlements.persistUpgrade())
        assertEquals(0L, testScheduler.currentTime) // answered by the store, not by running out of time
        val started = testScheduler.currentTime
        assertIs<ProDecision.Denied>(entitlements.decide())
        assertEquals(started, testScheduler.currentTime)
    }

    @Test
    fun `a create that doesn't answer is bounded, and the reread that follows finds a record it wrote late`() = runTest {
        var stored: FossRecord = FossRecord.Absent
        val entitlements = entitlements(
            records(read = { stored }, create = { at -> stored = FossRecord.Present(at); awaitCancellation() }),
        )
        assertFalse(entitlements.persistUpgrade())
        assertTrue(testScheduler.currentTime < 10_000L) // the driver's bound, not the caller's
        runCurrent()
        assertIs<ProDecision.Granted>(entitlements.decide())
    }

    @Test
    fun `an unlock asked for before the store has started waits for the history`() = runTest {
        var stored: FossRecord = FossRecord.Absent
        val entitlements = FossEntitlements.create(
            backgroundScope, FOSS_CONFIG, TestHooks(),
            records(read = { stored }, create = { at -> FossRecord.Present(at).also { stored = it } }),
            { now }, EmptyCoroutineContext,
        )
        assertTrue(entitlements.persistUpgrade())
        val decision = entitlements.decide()
        assertIs<ProDecision.Granted>(decision)
        assertEquals(Source.FOSS, decision.view.source)
    }

    @Test
    fun `a failed reread after an unlock shows no grace hint`() = runTest {
        var reads = 0
        var clock = now
        val store = fossStore(
            backgroundScope, FOSS_CONFIG, TestHooks(),
            records(read = { if (reads++ == 0) FossRecord.Present(1L) else throw java.io.IOException("locked") }),
            clock = { clock }, dispatcher = EmptyCoroutineContext,
        )
        store.start()
        runCurrent()
        clock += DAY
        store.revalidate()
        runCurrent()
        assertIs<ProDecision.Granted>(store.decide())
        assertNull(store.snapshot().graceHintSinceMs)
    }

    @Test
    fun `while an uncertain create is being reconciled, nothing is denied`() = runTest {
        var stored: FossRecord = FossRecord.Absent
        val reread = CompletableDeferred<Unit>()
        var reads = 0
        val entitlements = entitlements(
            records(
                read = { if (reads++ > 0) reread.await(); stored },
                create = { at -> stored = FossRecord.Present(at); awaitCancellation() },
            ),
        )
        assertFalse(entitlements.persistUpgrade())
        val decision = async { entitlements.decide() }
        runCurrent()
        assertFalse(decision.isCompleted) // "no record" no longer holds, so the gate waits for the reread
        reread.complete(Unit)
        assertIs<ProDecision.Granted>(decision.await())
    }

    @Test
    fun `a read that a create made obsolete neither counts nor ends the read that replaced it`() {
        val reducer = FossReducer()
        var s = reducer.reduce(FossState(), Input.Start, now).state // read 0 out
        s = reducer.reduce(s, FossInput.Created(1L, null), now).state // read 1 out
        s = reducer.reduce(s, FossInput.Read(0, FossRecord.Absent), now).state
        assertTrue(s.reading)
        assertFalse(s.status.settled)
        assertTrue(reducer.reduce(s, Input.Foreground, now).effects.isEmpty())
    }

    @Test
    fun `an unlock withdrawn before the store started is never created`() {
        val reducer = FossReducer()
        var s = reducer.reduce(FossState(), FossInput.Create(5L), now).state
        s = reducer.reduce(s, Input.RefreshCancelled(5L), now).state
        val effects = reducer.reduce(s, Input.Start, now).effects
        assertEquals(listOf<Any>(FossEffect.ReadRecord(0L)), effects)
    }
}
