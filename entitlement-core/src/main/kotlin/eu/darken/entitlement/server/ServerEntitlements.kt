package eu.darken.entitlement.server

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.Engine
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.ForegroundSource
import eu.darken.entitlement.core.Policy
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.RecordStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/** A server as the only Pro authority: the shared policy over the answers a [ServerSource] reports. */
interface ServerEntitlements : ProDisplay, ProGate {
    /** The upgrade screen opened: the source re-checks if its own rules say so. */
    fun revalidate()

    /**
     * Asks for an attempt that starts now and waits up to [timeoutMs] for its outcome (Restore, manual refresh). A
     * caller that stops waiting withdraws only its wait: the attempt stays demanded and its report still applies.
     */
    suspend fun recheck(timeoutMs: Long = 15_000L): RecheckResult

    /** The same attempt, nobody waits (after a purchase submission). */
    fun demand()

    /** Every finished attempt, from the source. Thread-safe, never suspends, keeps the order of calls. */
    fun report(report: ServerReport)

    /** One line on the last published state. */
    suspend fun diagnostics(): String

    companion object {
        /**
         * Call once per process; the store starts at once and may call [source] before this returns. [config] lists the
         * product ids the server grants; each gets the grace window of its type. [storage] keeps `Record.owner`. Until
         * a report names the current owner, the stored history counts whoever it belongs to, so a storage that can
         * tell should read another installation's history as empty.
         */
        fun create(
            scope: CoroutineScope,
            config: EntitlementConfig,
            hooks: EntitlementHooks,
            source: ServerSource,
            storage: RecordStorage,
            sourceName: Source = Source("server"),
            /** Revalidates whenever the app comes to the foreground. */
            foreground: ForegroundSource = ForegroundSource.NONE,
        ): ServerEntitlements = create(
            scope, config, hooks, source, storage, sourceName, foreground, System::currentTimeMillis, Dispatchers.Default,
        )

        internal fun create(
            scope: CoroutineScope,
            config: EntitlementConfig,
            hooks: EntitlementHooks,
            source: ServerSource,
            storage: RecordStorage,
            sourceName: Source,
            foreground: ForegroundSource,
            clock: () -> Long,
            dispatcher: CoroutineContext,
        ): ServerEntitlements {
            require(config.products.isNotEmpty()) { "The server provider needs the product ids the server grants" }
            val gate = DemandGate()
            val store = EntitlementStore(
                scope,
                Engine(Policy(PolicyCatalog.from(config), sourceName), ServerReducer(config.products.map { it.id }.toSet())),
                ServerDriver(source, gate),
                storage,
                clock,
                hooks,
                decisionTimeoutMs = config.decisionDeadlineMs,
                firstFrameTimeoutMs = config.firstFrameTimeoutMs,
                dispatcher = dispatcher,
            )
            store.start()
            foreground.register(store::revalidate)
            return ServerEntitlementsImpl(store, gate)
        }
    }
}

/** [Answered] and [Failed] carry the view from the step that applied the answering attempt (or saw the source throw). */
sealed interface RecheckResult {
    val view: EntitlementView

    /** The server answered; the view says Pro or Free. */
    data class Answered(override val view: EntitlementView) : RecheckResult

    /** The attempt failed (or the source couldn't take the demand: [FailureKind.TEMPORARY]). */
    data class Failed(override val view: EntitlementView, val kind: FailureKind) : RecheckResult

    /** No attempt finished in time; [view] is the state now. The attempt stays demanded. */
    data class TimedOut(override val view: EntitlementView) : RecheckResult
}

private class ServerEntitlementsImpl(
    private val store: EntitlementStore<ServerState>,
    private val gate: DemandGate,
) : ServerEntitlements, ProDisplay by store, ProGate by store {
    override fun revalidate() = store.revalidate()

    override suspend fun recheck(timeoutMs: Long): RecheckResult {
        val report = store.refresh(timeoutMs) ?: return RecheckResult.TimedOut(store.snapshot())
        val failure = (report.detail as? ServerReplyDetail)?.failure
        return if (failure == null) RecheckResult.Answered(report.view) else RecheckResult.Failed(report.view, failure)
    }

    override fun demand() = store.post(ServerInput.Demand)

    override fun report(report: ServerReport) {
        // Applied later, on the owner: a list the source reuses after this call must not change what it reported.
        val outcome = report.outcome
        val owned = if (outcome is ServerOutcome.Grants) report.copy(outcome = ServerOutcome.Grants(outcome.grants.toList())) else report
        gate.report(ServerInput.Reported(owned), store::post)
    }

    override suspend fun diagnostics(): String {
        val (state, view) = store.providerView() ?: return "server: unavailable (derive failed)"
        return "server: ${view.entitlement}, settled=${view.settled}, historyKnown=${view.historyKnown}, " +
            "lastAttempt=${state.lastAttempt}, lastFailure=${state.lastFailure}, revoked=${state.revoked}, " +
            "waiting=${state.waiters.size + state.demanding.size}"
    }
}
