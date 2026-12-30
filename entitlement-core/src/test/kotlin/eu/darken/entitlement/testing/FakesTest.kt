package eu.darken.entitlement.testing

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.Source
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FakesTest {
    private val free = EntitlementView(Entitlement.Free(FreeBasis.NoHistory), settled = true, historyKnown = true, source = Source.PLAY)
    private val pro = free.copy(entitlement = Entitlement.Pro(ProBasis.Confirmed(listOf("upgrade.pro"))))

    @Test
    fun `the gate answers with the decision it was given`() = runTest {
        val gate = FakeProGate(ProDecision.Denied(free))
        assertFalse(gate.allows())
        gate.decision = ProDecision.Granted(pro)
        assertTrue(gate.allows())
    }

    @Test
    fun `the display publishes the view it was given`() = runTest {
        val display = FakeProDisplay(free)
        display.view = pro
        assertEquals(pro, display.views.value)
        assertEquals(pro, display.snapshot())
        assertEquals(pro, display.firstFrame())
    }
}
