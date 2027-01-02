package eu.darken.entitlement.play

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * The persistent acknowledgement safety net: the app's ack worker, enqueued with WorkManager, sweeps for
 * unacknowledged purchases if the process dies before acknowledging one.
 */
internal interface AckScheduler {
    /** A purchase flow is about to open: watch for its purchase once the user is likely out of the Play sheet. */
    suspend fun armLaunchWatch()

    /** Unacknowledged purchases exist: sweep soon, until [expiresAtMs]. */
    suspend fun armRescue(expiresAtMs: Long)

    /** Sweep every 12 hours, for purchases made outside the app. */
    suspend fun armPeriodicSweep()

    /** Stop the periodic sweep, if an earlier start armed it. */
    suspend fun disarmPeriodicSweep()
}

/** Where requests go: WorkManager in production. */
internal interface WorkEnqueuer {
    suspend fun enqueue(name: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest)
    suspend fun enqueuePeriodic(name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest)
    suspend fun cancel(name: String)
}

internal class WorkManagerEnqueuer(private val workManager: () -> WorkManager) : WorkEnqueuer {
    override suspend fun enqueue(name: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest) {
        workManager().enqueueUniqueWork(name, policy, request).await()
    }

    override suspend fun enqueuePeriodic(name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest) {
        workManager().enqueueUniquePeriodicWork(name, policy, request).await()
    }

    override suspend fun cancel(name: String) {
        workManager().cancelUniqueWork(name).await()
    }
}

/**
 * WorkManager persists the unique-work names, the worker's class name and the input keys with every request, so they
 * must not change: work enqueued by one app version runs on the next and after a rollback. Pinned by AckSchedulerTest.
 */
internal class WorkManagerAckScheduler(
    private val enqueuer: WorkEnqueuer,
    private val workerClass: Class<out ListenableWorker>,
    /** The app's application id, the prefix of every work name. */
    private val appId: String,
    private val clock: () -> Long,
) : AckScheduler {

    // REPLACE: a new flow refreshes the watch; the worker sweeps every unacknowledged purchase, so nothing is lost,
    // and the rescue lane has its own name, so a new flow can't displace a pending rescue.
    override suspend fun armLaunchWatch() = arm(
        name = "$appId.gplay.purchase-ack.launch.v1",
        policy = ExistingWorkPolicy.REPLACE,
        expiresAtMs = clock() + ACK_DEADLINE_MS,
        initialDelayMs = LAUNCH_DELAY_MS,
    )

    // KEEP: a pending rescue sweeps every unacknowledged purchase, though only until its own deadline, which a later
    // purchase doesn't extend; once it completed, KEEP enqueues anew.
    override suspend fun armRescue(expiresAtMs: Long) = arm(
        name = "$appId.gplay.purchase-ack.rescue.v1",
        policy = ExistingWorkPolicy.KEEP,
        expiresAtMs = expiresAtMs,
        initialDelayMs = RESCUE_DELAY_MS,
    )

    // UPDATE, not KEEP: periodic work never completes, so KEEP would ignore every later change to the request.
    override suspend fun armPeriodicSweep() {
        val request = PeriodicWorkRequest.Builder(workerClass, PERIODIC_INTERVAL_HOURS, TimeUnit.HOURS)
            .setConstraints(CONNECTED)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_DELAY_MS, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString(AckWork.KEY_MODE, AckWork.MODE_PERIODIC).build())
            .build()
        bounded { enqueuer.enqueuePeriodic(periodicName, ExistingPeriodicWorkPolicy.UPDATE, request) }
    }

    override suspend fun disarmPeriodicSweep() = bounded { enqueuer.cancel(periodicName) }

    private val periodicName get() = "$appId.gplay.purchase-ack.periodic"

    private suspend fun arm(name: String, policy: ExistingWorkPolicy, expiresAtMs: Long, initialDelayMs: Long) {
        // Past the deadline a sweep can't help.
        if (expiresAtMs <= clock()) return
        val request = OneTimeWorkRequest.Builder(workerClass)
            .setConstraints(CONNECTED)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_DELAY_MS, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putLong(AckWork.KEY_EXPIRES_AT, expiresAtMs).build())
            .build()
        bounded { enqueuer.enqueue(name, policy, request) }
    }

    /** Callers arm the net because the process may die any moment, so they await it, but never unbounded. */
    private suspend fun bounded(enqueue: suspend () -> Unit) {
        withTimeoutOrNull(ENQUEUE_TIMEOUT_MS) { enqueue() }
            ?: throw IllegalStateException("WorkManager enqueue did not settle within ${ENQUEUE_TIMEOUT_MS}ms")
    }

    companion object {
        /**
         * Play refunds a purchase that isn't acknowledged within 3 days (Play Billing docs, "Notify Google the purchase
         * was processed").
         */
        const val ACK_DEADLINE_MS = 3 * 24 * 60 * 60 * 1000L
        const val LAUNCH_DELAY_MS = 30 * 60 * 1000L
        const val RESCUE_DELAY_MS = 60 * 1000L
        const val BACKOFF_DELAY_MS = 30 * 60 * 1000L
        const val ENQUEUE_TIMEOUT_MS = 10_000L
        const val PERIODIC_INTERVAL_HOURS = 12L

        private val CONNECTED = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}
