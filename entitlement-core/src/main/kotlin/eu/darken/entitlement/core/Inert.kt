package eu.darken.entitlement.core

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a process other than the app's main one gets: two writers on one store corrupt it, so nothing here reads,
 * connects or writes. Display reads `Free(NoHistory)`; [decide] answers `Unresolved`, which grants nothing and
 * destroys nothing. The first use logs a warning.
 */
class InertEntitlements(source: Source, private val hooks: EntitlementHooks) : ProDisplay, ProGate {
    private val view = EntitlementView(
        entitlement = Entitlement.Free(FreeBasis.NoHistory),
        settled = false,
        historyKnown = false,
        source = source,
    )
    private val state = MutableStateFlow(view)
    private val warned = AtomicBoolean(false)

    override val views: StateFlow<EntitlementView>
        get() = state.also { warnOnce() }

    override fun snapshot(): EntitlementView = view.also { warnOnce() }

    override suspend fun firstFrame(): EntitlementView = snapshot()

    override suspend fun decide(): ProDecision = ProDecision.Unresolved(snapshot())

    /** Logs once, the first time anything reads. */
    fun warnOnce() {
        if (!warned.compareAndSet(false, true)) return
        try {
            hooks.log(LogPriority.WARN, TAG) { "used outside the app's main process: nothing connects, decide() is Unresolved" }
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val TAG = "Entitlement"
    }
}

/** Where the app's "came to the foreground" signal comes from (Android: the process lifecycle). */
fun interface ForegroundSource {
    /** Calls [onForeground] on every foreground, from any thread, for the life of the process. */
    fun register(onForeground: () -> Unit)

    companion object {
        /** No signal: the store re-checks only at start, on requests and on its own schedule. */
        val NONE = ForegroundSource { }
    }
}
