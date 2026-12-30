package eu.darken.entitlement

import kotlinx.coroutines.flow.StateFlow

/** For rendering: badges, locked rows, the upgrade screen, themes, widgets. Never the reason an action runs or not. */
interface ProDisplay {
    /** The latest publication. Change-driven code may use it as a trigger, then calls [ProGate.decide]. */
    val views: StateFlow<EntitlementView>

    /** Immediate, derived from the clock now; may be Loading. Any thread, never suspends, never throws. */
    fun snapshot(): EntitlementView

    /** Theme or widget first frame: waits only for the local history read, bounded. */
    suspend fun firstFrame(): EntitlementView
}
