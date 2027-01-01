package eu.darken.entitlement

/**
 * The app's infrastructure, nothing else. Calls can come from any thread, the caller's included, so keep hooks
 * non-blocking; a throwing hook is contained.
 */
interface EntitlementHooks {
    fun log(priority: LogPriority, tag: String, message: () -> String)

    /** Defects that need a developer: a failing reducer or derivation, a throwing hook, an unhandled effect. */
    fun reportBug(error: Throwable)

    /** For the app's Pro-state history: called when the recorded state changes. */
    fun onProStateChanged(state: ProState) {}
}

enum class LogPriority { VERBOSE, DEBUG, INFO, WARN, ERROR }

enum class ProState { PURCHASED, GRACE, FREE }
