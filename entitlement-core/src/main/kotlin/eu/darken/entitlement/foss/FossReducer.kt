package eu.darken.entitlement.foss

import eu.darken.entitlement.core.Attempt
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.ProviderAnswer
import eu.darken.entitlement.core.ProviderDriver
import eu.darken.entitlement.core.ProviderReducer
import eu.darken.entitlement.core.ProviderReply
import eu.darken.entitlement.core.ProviderStatus
import eu.darken.entitlement.core.ProviderStep
import eu.darken.entitlement.core.ProviderUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface FossInput : Input {
    /** A read issued at [generation] returned [record], or failed (null). */
    data class Read(val generation: Long, val record: FossRecord?) : FossInput
    data object RetryDue : FossInput

    /** The sponsor-return unlock: create the record unless one exists (readable or not). */
    data class Create(val requestId: Long) : FossInput

    /** The create finished: what is stored now, or null if it failed or timed out (what is stored is unknown). */
    data class Created(val requestId: Long, val nowMs: Long, val record: FossRecord?) : FossInput
}

internal sealed interface FossEffect : Effect {
    data class ReadRecord(val generation: Long) : FossEffect
    data class ScheduleRetry(val delayMs: Long) : FossEffect
    data class CreateIfAbsent(val requestId: Long, val nowMs: Long) : FossEffect
}

internal data class FossState(
    val started: Boolean = false,
    val reading: Boolean = false,
    /** Bumped by every create: a read issued before it may have missed the new record, so its result is dropped. */
    val generation: Long = 0L,
    val failStreak: Int = 0,
    val status: ProviderStatus = ProviderStatus(localReady = false),
    /** Creates asked for before [started]: they run once the policy has its history, so nothing races hydration. */
    val waitingCreates: List<Long> = emptyList(),
)

/**
 * The FOSS adapter's pure part: the unlock record, reduced to the same four answers as Play. A record is a permanent
 * confirmation; a failed read withdraws the current answer, so the policy keeps Pro only through a record it saw.
 */
internal class FossReducer(private val unlockId: String = UNLOCK_ID) : ProviderReducer<FossState> {

    override fun initial() = FossState()

    override fun reduce(state: FossState, input: Input, now: Long): ProviderStep<FossState> = when (input) {
        Input.Start -> if (state.started) {
            ProviderStep(state)
        } else {
            val step = read(state.copy(started = true, waitingCreates = emptyList()))
            step.copy(effects = step.effects + state.waitingCreates.map { FossEffect.CreateIfAbsent(it, now) })
        }
        Input.Foreground, FossInput.RetryDue -> if (!state.started || state.reading) ProviderStep(state) else read(state)
        // Issued before a create: it can't tell the truth any more, and a newer read may be running.
        is FossInput.Read -> if (input.generation < state.generation) {
            ProviderStep(state)
        } else {
            onRecord(state.copy(reading = false), input.record)
        }
        is FossInput.Create -> if (state.started) {
            ProviderStep(state, effects = listOf(FossEffect.CreateIfAbsent(input.requestId, now)))
        } else {
            ProviderStep(state.copy(waitingCreates = state.waitingCreates + input.requestId))
        }
        is FossInput.Created -> {
            // Any read still out was issued before the create and is obsolete.
            val bumped = state.copy(generation = state.generation + 1, reading = false)
            val step = if (input.record == null) {
                // Failed or timed out: the unlock may be stored, so a "no record" answer no longer holds; an unlock
                // already seen does. A fresh read decides.
                val status = if (state.status.liveProducts.isEmpty()) {
                    state.status.copy(liveAbsent = false, settled = false)
                } else {
                    state.status
                }
                read(bumped.copy(status = status))
            } else {
                onRecord(bumped, input.record)
            }
            val result = when (val record = input.record) {
                is FossRecord.Present ->
                    if (record.upgradedAtMs == input.nowMs) FossUnlockResult.Created else FossUnlockResult.AlreadyUnlocked
                FossRecord.Undecodable -> FossUnlockResult.AlreadyUnlocked
                // Absent breaks the codec contract: nothing is known to be stored.
                FossRecord.Absent, null -> FossUnlockResult.NotConfirmed
            }
            val reply = ProviderReply(
                input.requestId,
                isComplete = input.record != null,
                failure = null,
                confirmedProducts = if (result != FossUnlockResult.NotConfirmed) listOf(unlockId) else emptyList(),
                detail = result,
            )
            step.copy(replies = step.replies + reply)
        }
        is Input.RefreshCancelled -> ProviderStep(state.copy(waitingCreates = state.waitingCreates - input.requestId))
        // There is nothing to restore from: answer with what is known.
        is Input.RefreshRequested -> ProviderStep(
            state,
            replies = listOf(ProviderReply(input.requestId, state.status.settled, null, state.status.liveProducts)),
        )
        else -> ProviderStep(state)
    }

    private fun read(s: FossState) =
        ProviderStep(s.copy(reading = true), effects = listOf(FossEffect.ReadRecord(s.generation)))

    private fun onRecord(s: FossState, record: FossRecord?): ProviderStep<FossState> = when (record) {
        is FossRecord.Present, FossRecord.Undecodable -> {
            val status = ProviderStatus(
                liveProducts = listOf(unlockId),
                settled = true,
                upgradedAt = (record as? FossRecord.Present)?.upgradedAtMs ?: s.status.upgradedAt,
            )
            val next = s.copy(failStreak = 0, status = status)
            ProviderStep(next, listOf(ProviderUpdate(ProviderAnswer.Confirmed(listOf(unlockId), complete = true), status)))
        }
        FossRecord.Absent -> {
            val status = ProviderStatus(liveAbsent = true, settled = true)
            ProviderStep(s.copy(failStreak = 0, status = status), listOf(ProviderUpdate(ProviderAnswer.Absent, status)))
        }
        null -> {
            // Unreadable: no current answer at all. A record seen before still unlocks through the policy's permanent
            // verdict; otherwise the gate waits and ends Unresolved, never Denied, whatever an earlier read said.
            val streak = s.failStreak + 1
            val status = ProviderStatus(settled = false, upgradedAt = s.status.upgradedAt)
            val next = s.copy(failStreak = streak, status = status)
            ProviderStep(
                next,
                listOf(ProviderUpdate(ProviderAnswer.TemporaryFailure, status)),
                listOf(FossEffect.ScheduleRetry(minOf(30_000L * streak, 300_000L))),
            )
        }
    }

    override fun recover(state: FossState, now: Long) = ProviderStep(state.copy(reading = false))

    override fun status(state: FossState) = state.status

    companion object {
        const val UNLOCK_ID = "foss.unlock"
    }
}

/** FOSS's effects, through the app's codec. Every call is bounded and reports back exactly once. */
internal class FossDriver(
    private val records: FossRecordStore,
    private val timeoutMs: Long = 2_000L,
) : ProviderDriver<FossState> {
    override fun run(effect: Effect, state: FossState, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt): Boolean {
        when (effect) {
            is FossEffect.ReadRecord -> scope.launch {
                post(FossInput.Read(effect.generation, attempt { withTimeoutOrNull(timeoutMs) { records.read() } }))
            }
            is FossEffect.ScheduleRetry -> scope.launch {
                delay(effect.delayMs)
                post(FossInput.RetryDue)
            }
            is FossEffect.CreateIfAbsent -> scope.launch {
                val stored = attempt { withTimeoutOrNull(timeoutMs) { records.createIfAbsent(effect.nowMs) } }
                post(FossInput.Created(effect.requestId, effect.nowMs, stored))
            }
            else -> return false
        }
        return true
    }
}
