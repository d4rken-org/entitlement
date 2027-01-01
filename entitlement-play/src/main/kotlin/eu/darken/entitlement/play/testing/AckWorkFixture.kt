package eu.darken.entitlement.play.testing

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import eu.darken.entitlement.play.WorkEnqueuer
import eu.darken.entitlement.play.WorkManagerAckScheduler
import kotlinx.coroutines.runBlocking

/**
 * For the apps' tests: the acknowledgement work the library enqueues, built by its own scheduler with a recorder in
 * place of WorkManager, for the app's ack worker and package name (the prefix of every work name).
 *
 * ```
 * val work = AckWorkFixture(PurchaseAckWorker::class.java, "eu.darken.app")
 *     .rescue(System.currentTimeMillis() + 24 * 60 * 60_000L)
 * workManager.enqueueUniqueWork(work.uniqueName, work.policy, work.request).result.get()
 * ```
 */
class AckWorkFixture(
    private val workerClass: Class<out ListenableWorker>,
    private val packageName: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    class OneTime(val uniqueName: String, val policy: ExistingWorkPolicy, val request: OneTimeWorkRequest)

    class Periodic(val uniqueName: String, val policy: ExistingPeriodicWorkPolicy, val request: PeriodicWorkRequest)

    /** What a purchase launch enqueues. */
    fun launchWatch(): OneTime = record { armLaunchWatch() }.oneTime.single()

    /**
     * What unacknowledged purchases enqueue. Throws [IllegalArgumentException] if [expiresAtMs] isn't after the clock:
     * the scheduler enqueues nothing then.
     */
    fun rescue(expiresAtMs: Long): OneTime {
        val work = record { armRescue(expiresAtMs) }.oneTime
        require(work.isNotEmpty()) { "a rescue deadline at or before the clock enqueues nothing" }
        return work.single()
    }

    /** What an enabled periodic sweep enqueues. */
    fun periodicSweep(): Periodic = record { armPeriodicSweep() }.periodic.single()

    private class Recorder : WorkEnqueuer {
        val oneTime = mutableListOf<OneTime>()
        val periodic = mutableListOf<Periodic>()

        override suspend fun enqueue(name: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest) {
            oneTime += OneTime(name, policy, request)
        }

        override suspend fun enqueuePeriodic(name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest) {
            periodic += Periodic(name, policy, request)
        }

        override suspend fun cancel(name: String) = error("the fixture never cancels")
    }

    // Nothing here suspends, so runBlocking returns at once.
    private fun record(arm: suspend WorkManagerAckScheduler.() -> Unit): Recorder {
        val recorder = Recorder()
        runBlocking { WorkManagerAckScheduler(recorder, workerClass, packageName, clock).arm() }
        return recorder
    }
}
