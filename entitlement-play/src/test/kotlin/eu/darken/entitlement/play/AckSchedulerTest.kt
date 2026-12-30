package eu.darken.entitlement.play

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The requests the safety net enqueues: names, policies and input keys as the apps' own schedulers had them. */
@OptIn(ExperimentalCoroutinesApi::class)
class AckSchedulerTest {
    private val now = 1_000_000L

    class TestAckWorker(context: Context, params: WorkerParameters) : ListenableWorker(context, params) {
        override fun startWork(): ListenableFuture<Result> = error("not run in this test")
    }

    private class Enqueued(val name: String, val policy: Any, val request: WorkRequest)

    private class RecordingEnqueuer(var hang: Boolean = false) : WorkEnqueuer {
        val enqueued = mutableListOf<Enqueued>()
        override suspend fun enqueue(name: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest) {
            if (hang) awaitCancellation()
            enqueued += Enqueued(name, policy, request)
        }
        override suspend fun enqueuePeriodic(name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest) {
            if (hang) awaitCancellation()
            enqueued += Enqueued(name, policy, request)
        }
    }

    private fun scheduler(enqueuer: WorkEnqueuer) =
        WorkManagerAckScheduler(enqueuer, TestAckWorker::class.java, "eu.darken.app", clock = { now })

    private fun assertCommon(request: WorkRequest) {
        assertEquals(TestAckWorker::class.java.name, request.workSpec.workerClassName)
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, request.workSpec.backoffPolicy)
        assertEquals(30 * 60_000L, request.workSpec.backoffDelayDuration)
    }

    @Test
    fun `a purchase flow arms the launch watch`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armLaunchWatch()
        val work = enqueuer.enqueued.single()
        assertEquals("eu.darken.app.gplay.purchase-ack.launch.v1", work.name)
        assertEquals(ExistingWorkPolicy.REPLACE, work.policy)
        assertEquals(30 * 60_000L, work.request.workSpec.initialDelay)
        assertEquals(now + 3 * 24 * 60 * 60_000L, work.request.workSpec.input.getLong(AckWork.KEY_EXPIRES_AT, 0L))
        assertCommon(work.request)
    }

    @Test
    fun `unacknowledged purchases arm the rescue lane`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armRescue(now + 60_000L)
        val work = enqueuer.enqueued.single()
        assertEquals("eu.darken.app.gplay.purchase-ack.rescue.v1", work.name)
        assertEquals(ExistingWorkPolicy.KEEP, work.policy)
        assertEquals(60_000L, work.request.workSpec.initialDelay)
        assertEquals(now + 60_000L, work.request.workSpec.input.getLong(AckWork.KEY_EXPIRES_AT, 0L))
        assertCommon(work.request)
    }

    @Test
    fun `a deadline that already passed schedules nothing`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armRescue(now)
        assertTrue(enqueuer.enqueued.isEmpty())
    }

    @Test
    fun `the periodic sweep runs every 12 hours and updates in place`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armPeriodicSweep()
        val work = enqueuer.enqueued.single()
        assertEquals("eu.darken.app.gplay.purchase-ack.periodic", work.name)
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, work.policy)
        assertEquals(12 * 60 * 60_000L, work.request.workSpec.intervalDuration)
        assertEquals(AckWork.MODE_PERIODIC, work.request.workSpec.input.getString(AckWork.KEY_MODE))
        assertCommon(work.request)
    }

    @Test
    fun `an enqueue that never settles fails after 10 s instead of hanging`() = runTest {
        val scheduler = scheduler(RecordingEnqueuer(hang = true))
        assertFailsWith<IllegalStateException> { scheduler.armRescue(now + 60_000L) }
        assertEquals(10_000L, testScheduler.currentTime)
    }
}
