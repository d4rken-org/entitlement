package eu.darken.entitlement.server

import eu.darken.entitlement.core.Attempt
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Holding
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderAnswer
import eu.darken.entitlement.core.ProviderDriver
import eu.darken.entitlement.core.ProviderFailure
import eu.darken.entitlement.core.ProviderReducer
import eu.darken.entitlement.core.ProviderReply
import eu.darken.entitlement.core.ProviderStatus
import eu.darken.entitlement.core.ProviderStep
import eu.darken.entitlement.core.ProviderUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal sealed interface ServerInput : Input {
    data class Reported(val report: ServerReport) : ServerInput

    /** An attempt that starts now, nobody waits for it. */
    data object Demand : ServerInput

    /** The source took request [requestId]'s demand: the first attempt above [floor] answers it. */
    data class Demanded(val requestId: Long, val floor: Long) : ServerInput

    /** The source threw instead of taking request [requestId]'s demand. */
    data class DemandFailed(val requestId: Long) : ServerInput
}

internal sealed interface ServerEffect : Effect {
    data object Revalidate : ServerEffect

    /** Ask the source for an attempt that starts now; [requestId] is the waiting request, null for none. */
    data class DemandFresh(val requestId: Long?) : ServerEffect
}

/** How the attempt that answered a request ended: [failure] is null for an answer. */
internal data class ServerReplyDetail(val failure: FailureKind?)

internal data class ServerState(
    val started: Boolean = false,
    /** Reports that arrived before [started], in order; replayed at start. */
    val early: List<ServerReport> = emptyList(),
    /** Requests (null: a demand without a waiter) that arrived before [started]; demanded at start, after the replay. */
    val queued: List<Long?> = emptyList(),
    /** Requests whose demand the source hasn't confirmed yet. */
    val demanding: Set<Long> = emptySet(),
    /**
     * Attempts applied while [demanding] is not empty, oldest first: one may finish before its demand's floor arrives,
     * and then it answers that demand.
     */
    val appliedWhileDemanding: List<Applied> = emptyList(),
    /** Request id to its floor: answered by the first applied attempt above the floor. */
    val waiters: Map<Long, Long> = emptyMap(),
    /** The newest applied attempt and how it ended. */
    val lastAttempt: Long? = null,
    val lastFailure: FailureKind? = null,
    /** Sticky until a report grants or answers Free: a revoked installation doesn't recover by itself. */
    val revoked: Boolean = false,
    val status: ProviderStatus = ProviderStatus(),
) {
    data class Applied(val attemptId: Long, val failure: FailureKind?, val status: ProviderStatus)

    fun withoutDemand(requestId: Long): ServerState {
        val left = demanding - requestId
        return copy(demanding = left, appliedWhileDemanding = if (left.isEmpty()) emptyList() else appliedWhileDemanding)
    }
}

/**
 * The server provider's pure part. Every report the source delivers is one complete answer or one failure; the newest
 * attempt wins, whatever order reports arrive in. It asks the source for attempts and never times anything itself.
 */
internal class ServerReducer(private val productIds: Set<String>) : ProviderReducer<ServerState> {

    override fun initial() = ServerState()

    override fun reduce(state: ServerState, input: Input, now: Long): ProviderStep<ServerState> = when (input) {
        Input.Start -> if (state.started) ProviderStep(state) else start(state)
        Input.Foreground -> ProviderStep(state, effects = if (state.started) listOf(ServerEffect.Revalidate) else emptyList())
        is ServerInput.Reported -> when {
            state.started -> apply(state, input.report)
            // Not newer than the last early report: the replay would drop it.
            state.early.lastOrNull()?.let { input.report.attemptId <= it.attemptId } == true -> ProviderStep(state)
            else -> ProviderStep(state.copy(early = state.early + input.report))
        }
        ServerInput.Demand -> request(state, null)
        is Input.RefreshRequested -> request(state, input.requestId)
        is Input.RefreshCancelled -> ProviderStep(
            state.withoutDemand(input.requestId).copy(
                // Only the wait ends: a request not yet demanded is still demanded at start.
                queued = state.queued.map { if (it == input.requestId) null else it },
                waiters = state.waiters - input.requestId,
            ),
        )
        is ServerInput.Demanded -> if (input.requestId !in state.demanding) {
            ProviderStep(state)
        } else {
            // Started after the demand, so applied while it was out: it answers now, from this step's state.
            val first = state.appliedWhileDemanding.firstOrNull { it.attemptId > input.floor }
            val next = state.withoutDemand(input.requestId)
            if (first != null) {
                ProviderStep(next, replies = listOf(reply(input.requestId, first.failure, first.status)))
            } else {
                ProviderStep(next.copy(waiters = next.waiters + (input.requestId to input.floor)))
            }
        }
        is ServerInput.DemandFailed -> if (input.requestId in state.demanding) {
            ProviderStep(
                state.withoutDemand(input.requestId),
                replies = listOf(reply(input.requestId, FailureKind.TEMPORARY, state.status)),
            )
        } else {
            ProviderStep(state)
        }
        else -> ProviderStep(state)
    }

    /** Replays the early reports in order, one update each, then demands what was asked for meanwhile. */
    private fun start(state: ServerState): ProviderStep<ServerState> {
        var s = state.copy(started = true, early = emptyList(), queued = emptyList())
        val updates = mutableListOf<ProviderUpdate>()
        val replies = mutableListOf<ProviderReply>()
        for (report in state.early) {
            val step = apply(s, report)
            s = step.state
            updates += step.updates
            replies += step.replies
        }
        s = s.copy(demanding = s.demanding + state.queued.filterNotNull())
        val effects = listOf<Effect>(ServerEffect.Revalidate) + state.queued.map { ServerEffect.DemandFresh(it) }
        return ProviderStep(s, updates, effects, replies)
    }

    private fun request(state: ServerState, requestId: Long?): ProviderStep<ServerState> = if (state.started) {
        ProviderStep(
            if (requestId != null) state.copy(demanding = state.demanding + requestId) else state,
            effects = listOf(ServerEffect.DemandFresh(requestId)),
        )
    } else {
        ProviderStep(state.copy(queued = state.queued + requestId))
    }

    private fun apply(state: ServerState, report: ServerReport): ProviderStep<ServerState> {
        if (state.lastAttempt != null && report.attemptId <= state.lastAttempt) return ProviderStep(state)
        var revoked = state.revoked
        val answer: ProviderAnswer?
        val status: ProviderStatus
        val failure: FailureKind?
        when (val outcome = report.outcome) {
            is ServerOutcome.Grants -> {
                val known = outcome.grants.filter { it in productIds }.distinct()
                revoked = false
                failure = null
                if (known.isEmpty()) {
                    answer = ProviderAnswer.Absent
                    status = ProviderStatus(liveAbsent = true, settled = true)
                } else {
                    answer = ProviderAnswer.Confirmed(known, complete = true)
                    // A neutral holding per grant, so a screen can name where Pro comes from.
                    status = ProviderStatus(liveProducts = known, settled = true, owned = known.map { Holding(it, listOf(it)) })
                }
            }
            is ServerOutcome.Failed -> {
                failure = outcome.kind
                if (outcome.kind == FailureKind.REVOKED) revoked = true
                if (revoked) {
                    status = ProviderStatus(unavailable = true, settled = true)
                    answer = if (outcome.kind == FailureKind.REVOKED) ProviderAnswer.Unavailable else null
                } else {
                    // Live withdrawn: the policy falls back to the stored verdict (grace, or a stored absence).
                    status = ProviderStatus(settled = true)
                    answer = ProviderAnswer.TemporaryFailure
                }
            }
        }
        val answered = state.waiters.filterValues { floor -> report.attemptId > floor }.keys
        val next = state.copy(
            lastAttempt = report.attemptId,
            lastFailure = failure,
            revoked = revoked,
            status = status,
            waiters = state.waiters - answered,
            appliedWhileDemanding = if (state.demanding.isEmpty()) {
                emptyList()
            } else {
                state.appliedWhileDemanding + ServerState.Applied(report.attemptId, failure, status)
            },
        )
        val update = ProviderUpdate(answer, status, owner = report.owner)
        // Revocation ends the stored grace too, as a complete Free answer would, so a restart doesn't revive it before
        // the source reports the revocation again.
        val updates = if (answer == ProviderAnswer.Unavailable) {
            listOf(ProviderUpdate(ProviderAnswer.Absent, ProviderStatus(liveAbsent = true, settled = true), report.owner), update)
        } else {
            listOf(update)
        }
        return ProviderStep(next, updates = updates, replies = answered.map { reply(it, failure, status) })
    }

    private fun reply(requestId: Long, failure: FailureKind?, status: ProviderStatus) = ProviderReply(
        requestId,
        isComplete = failure == null,
        failure = failure?.let {
            ProviderFailure(if (it == FailureKind.REVOKED) Outcome.UNAVAILABLE else Outcome.TEMPORARY, 0, it.name)
        },
        confirmedProducts = if (failure == null) status.liveProducts else emptyList(),
        detail = ServerReplyDetail(failure),
    )

    /** The input that threw may have been the report a waiter needed: fail every open request rather than leave it. */
    override fun recover(state: ServerState, now: Long) = ProviderStep(
        state.copy(waiters = emptyMap(), demanding = emptySet(), appliedWhileDemanding = emptyList()),
        replies = (state.waiters.keys + state.demanding).map { reply(it, FailureKind.TEMPORARY, state.status) },
    )

    override fun status(state: ServerState) = state.status
}

/** Asks the source; its answers come back as reports. A throwing source fails the waiting request at once. */
internal class ServerDriver(private val source: ServerSource) : ProviderDriver<ServerState> {
    override fun run(effect: Effect, state: ServerState, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt): Boolean {
        when (effect) {
            ServerEffect.Revalidate -> scope.launch { attempt { source.revalidate() } }
            is ServerEffect.DemandFresh -> scope.launch {
                val floor = attempt { source.demandFresh() }
                val id = effect.requestId ?: return@launch
                post(if (floor != null) ServerInput.Demanded(id, floor) else ServerInput.DemandFailed(id))
            }
            else -> return false
        }
        return true
    }
}
