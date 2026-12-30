package eu.darken.entitlement

/**
 * The action side: the only way feature code asks whether it may do something Pro. Call it from a coroutine, never
 * through `runBlocking` on the main thread. One operation calls [decide] once and passes the decision on to whatever
 * builds that operation's settings.
 */
interface ProGate {
    suspend fun decide(): ProDecision

    /** For ordinary actions: [ProDecision.Granted] is true; [ProDecision.Denied] and [ProDecision.Unresolved] are false. */
    suspend fun allows(): Boolean = decide() is ProDecision.Granted
}

sealed interface ProDecision {
    val view: EntitlementView

    /** Pro: the user owns it, or is within grace. */
    data class Granted(override val view: EntitlementView) : ProDecision

    /** Free, decided: the provider answered or failed and the history is known. Apply the free rule. */
    data class Denied(override val view: EntitlementView) : ProDecision

    /**
     * No decision within the deadline (a cold start without local Pro history and a silent provider, or an unreadable
     * history while the provider fails). Grants nothing. Ordinary actions treat it like [Denied]; actions whose free
     * behavior destroys something (trimming, device writes) must not destroy on it.
     */
    data class Unresolved(override val view: EntitlementView) : ProDecision
}
