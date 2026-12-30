package eu.darken.entitlement.core

import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.ProState

/**
 * Everything the owner loop consumes. The engine routes each one to the policy or to the provider. Open, not sealed:
 * each provider declares its own inputs next to its reducer.
 */
interface Input {
    // ---- policy ----
    data class Hydrated(val record: Record, val readFailed: Boolean = false) : Input

    /** A retried read of the stored history succeeded after the first one failed. */
    data class HistoryRecovered(val record: Record) : Input

    /** Every retry of the history read failed: stop waiting for it. */
    data object HistoryUnrecoverable : Input

    /** Internal: a provider's report, fed to the policy by the engine. */
    data class Update(val update: ProviderUpdate) : Input
    data object Tick : Input
    data class PersistDone(val version: Long) : Input
    data class PersistFailed(val version: Long) : Input
    data object PersistRetryDue : Input

    // ---- every provider ----
    /** Internal: the policy has the history; the provider may start. */
    data object Start : Input

    /** Re-check now (app foreground, upgrade screen opened, daily revalidation); joins a running check. */
    data object Foreground : Input

    /** Explicit Restore or pre-purchase check: served by a check that starts after the request. */
    data class RefreshRequested(val requestId: Long) : Input

    /** The caller of a request stopped waiting (timeout or cancellation). */
    data class RefreshCancelled(val requestId: Long) : Input
}

val Input.isPolicyInput: Boolean
    get() = this is Input.Hydrated || this is Input.HistoryRecovered || this is Input.HistoryUnrecoverable ||
        this is Input.Update || this is Input.Tick || this is Input.PersistDone || this is Input.PersistFailed ||
        this is Input.PersistRetryDue

/** Open for the same reason as [Input]: each provider's driver handles its own effects. */
interface Effect {
    // ---- policy ----
    data class Persist(val record: Record, val version: Long) : Effect
    data class SchedulePersistRetry(val delayMs: Long) : Effect
    data class RecordProState(val state: ProState) : Effect

    /** Internal, consumed by the engine. */
    data object StartProvider : Effect

    /** Internal, consumed by the engine. */
    data object RevalidateProvider : Effect

    // ---- engine ----
    data class Reply(val requestId: Long, val report: LookupReport) : Effect
}

/** A provider effect meant for the app (Play: how a payment attempt ended); the store hands it out on `outward`. */
interface OutwardEvent : Effect

/**
 * What a caller of a request gets. [view] is the published view right after its own check committed, the same one
 * the gates read. [confirmedProducts] and [pendingProducts] are what that check itself found, even if the connection
 * dropped right after and the view already shows grace: Restore maps from both.
 */
data class LookupReport(
    val view: EntitlementView,
    val isComplete: Boolean,
    val failure: ProviderFailure?,
    val confirmedProducts: List<String> = emptyList(),
    val pendingProducts: List<String> = emptyList(),
    /** See [ProviderReply.detail]. */
    val detail: Any? = null,
)
