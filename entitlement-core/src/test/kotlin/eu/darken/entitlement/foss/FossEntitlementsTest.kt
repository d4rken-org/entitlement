package eu.darken.entitlement.foss

import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.core.DAY
import eu.darken.entitlement.core.FOSS_CONFIG
import eu.darken.entitlement.core.TestHooks
import eu.darken.entitlement.core.records
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
    fun `a failing record store reports the unlock as not stored and grants nothing`() = runTest {
        val entitlements = entitlements(
            records(read = { FossRecord.Absent }, create = { throw java.io.IOException("locked") }),
        )
        assertFalse(entitlements.persistUpgrade())
        assertFalse(entitlements.allows())
    }
}
