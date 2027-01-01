package eu.darken.entitlement.core

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.Source
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class InertEntitlementsTest {
    @Test
    fun `reads show no history, decisions stay unresolved, and the first use warns once`() = runTest {
        val hooks = TestHooks()
        val inert = InertEntitlements(Source.FOSS, hooks)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), inert.snapshot().entitlement)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), inert.views.value.entitlement)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), inert.firstFrame().entitlement)
        assertFalse(inert.snapshot().historyKnown)
        assertIs<ProDecision.Unresolved>(inert.decide())
        assertFalse(inert.allows())
        assertEquals(listOf(LogPriority.WARN), hooks.logs.map { it.first })
    }

    @Test
    fun `a throwing log hook doesn't reach the reader`() = runTest {
        val hooks = object : eu.darken.entitlement.EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) = error("logger broken")
            override fun reportBug(error: Throwable) {}
        }
        assertIs<ProDecision.Unresolved>(InertEntitlements(Source.PLAY, hooks).decide())
    }
}
