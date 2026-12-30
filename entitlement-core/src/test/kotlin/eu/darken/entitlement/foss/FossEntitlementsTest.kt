package eu.darken.entitlement.foss

import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.DAY
import eu.darken.entitlement.core.FOSS_CONFIG
import eu.darken.entitlement.core.TestHooks
import eu.darken.entitlement.core.records
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
}
