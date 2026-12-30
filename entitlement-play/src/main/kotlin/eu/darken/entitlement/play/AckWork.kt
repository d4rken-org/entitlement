package eu.darken.entitlement.play

import androidx.work.Data
import androidx.work.ListenableWorker
import kotlinx.coroutines.withTimeoutOrNull

internal enum class AckSweepResult { COMPLETE, RETRY, PERMANENT_FAILURE }

/** What the app's ack worker does with one run: the input keys and modes the apps' workers already use. */
internal object AckWork {
    const val KEY_EXPIRES_AT = "purchase.ack.expiresAt"

    /** Absent means [MODE_DEADLINE], so requests enqueued by app versions without the periodic sweep keep working. */
    const val KEY_MODE = "purchase.ack.mode"
    const val MODE_DEADLINE = "deadline"
    const val MODE_PERIODIC = "periodic"

    /** Below WorkManager's 10-minute limit, enough for a connection wait plus the inline ack retries. */
    const val SWEEP_TIMEOUT_MS = 4 * 60 * 1000L

    /** A periodic run retries within its period at most this often; the next period is the next retry. */
    const val PERIODIC_MAX_ATTEMPTS = 3

    suspend fun run(
        input: Data,
        runAttemptCount: Int,
        now: () -> Long,
        sweep: suspend () -> AckSweepResult,
    ): ListenableWorker.Result {
        // A sweep that runs out of time is a transient outcome, never a success.
        val bounded: suspend () -> AckSweepResult? = { withTimeoutOrNull(SWEEP_TIMEOUT_MS) { sweep() } }
        if (input.getString(KEY_MODE) == MODE_PERIODIC) {
            return when (bounded()) {
                AckSweepResult.COMPLETE -> ListenableWorker.Result.success()
                AckSweepResult.PERMANENT_FAILURE -> ListenableWorker.Result.failure()
                else -> if (runAttemptCount + 1 < PERIODIC_MAX_ATTEMPTS) {
                    ListenableWorker.Result.retry()
                } else {
                    ListenableWorker.Result.failure()
                }
            }
        }
        val expiresAt = input.getLong(KEY_EXPIRES_AT, 0L)
        // Past Play's refund deadline, or malformed: retrying can't help. failure() lets a later KEEP enqueue anew.
        if (expiresAt <= 0L || now() >= expiresAt) return ListenableWorker.Result.failure()
        return when (bounded()) {
            AckSweepResult.COMPLETE -> ListenableWorker.Result.success()
            AckSweepResult.PERMANENT_FAILURE -> ListenableWorker.Result.failure()
            else -> if (now() < expiresAt) ListenableWorker.Result.retry() else ListenableWorker.Result.failure()
        }
    }
}
