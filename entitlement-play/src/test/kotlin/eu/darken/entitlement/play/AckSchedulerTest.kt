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
import eu.darken.entitlement.play.testing.AckWorkFixture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The requests the safety net enqueues. Names and input keys are literals here: WorkManager persists them. */
@OptIn(ExperimentalCoroutinesApi::class)
class AckSchedulerTest {
    private val now = 1_000_000L

    class TestAckWorker(context: Context, params: WorkerParameters) : ListenableWorker(context, params) {
        override fun startWork(): ListenableFuture<Result> = error("not run in this test")
    }

    private class Enqueued(val name: String, val policy: Any, val request: WorkRequest)

    private class RecordingEnqueuer(var hang: Boolean = false, var throws: Exception? = null) : WorkEnqueuer {
        val enqueued = mutableListOf<Enqueued>()
        val cancelled = mutableListOf<String>()
        private suspend fun behave() {
            if (hang) awaitCancellation()
            throws?.let { throw it }
        }
        override suspend fun enqueue(name: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest) {
            behave()
            enqueued += Enqueued(name, policy, request)
        }
        override suspend fun enqueuePeriodic(name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest) {
            behave()
            enqueued += Enqueued(name, policy, request)
        }
        override suspend fun cancel(name: String) {
            behave()
            cancelled += name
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
        assertEquals(now + 3 * 24 * 60 * 60_000L, work.request.workSpec.input.getLong("purchase.ack.expiresAt", 0L))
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
        assertEquals(now + 60_000L, work.request.workSpec.input.getLong("purchase.ack.expiresAt", 0L))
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
        assertEquals("periodic", work.request.workSpec.input.getString("purchase.ack.mode"))
        assertCommon(work.request)
    }

    @Test
    fun `a disabled periodic sweep is cancelled by its name`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).disarmPeriodicSweep()
        assertEquals(listOf("eu.darken.app.gplay.purchase-ack.periodic"), enqueuer.cancelled)
    }

    @Test
    fun `an enqueue that never settles fails after 10 s instead of hanging`() = runTest {
        val scheduler = scheduler(RecordingEnqueuer(hang = true))
        for (arm in listOf<suspend () -> Unit>(
            { scheduler.armRescue(now + 60_000L) },
            { scheduler.armLaunchWatch() },
            { scheduler.armPeriodicSweep() },
            { scheduler.disarmPeriodicSweep() },
        )) {
            val started = testScheduler.currentTime
            assertFailsWith<IllegalStateException> { arm() }
            assertEquals(started + 10_000L, testScheduler.currentTime)
        }
    }

    @Test
    fun `an enqueue that throws reaches the caller`() = runTest {
        val scheduler = scheduler(RecordingEnqueuer(throws = IllegalStateException("WorkManager not initialized")))
        assertFailsWith<IllegalStateException> { scheduler.armRescue(now + 60_000L) }
        assertFailsWith<IllegalStateException> { scheduler.armLaunchWatch() }
        assertFailsWith<IllegalStateException> { scheduler.armPeriodicSweep() }
        assertFailsWith<IllegalStateException> { scheduler.disarmPeriodicSweep() }
    }

    private val fixture = AckWorkFixture(TestAckWorker::class.java, "eu.darken.app", clock = { now })

    /** Equal apart from the random id every request gets. */
    private fun assertSameWork(expected: Enqueued, name: String, policy: Any, request: WorkRequest) {
        assertEquals(expected.name, name)
        assertEquals(expected.policy, policy)
        assertEquals(expected.request::class, request::class)
        assertEquals(expected.request.tags, request.tags)
        assertEquals(expected.request.workSpec.copy(id = request.workSpec.id), request.workSpec)
    }

    @Test
    fun `the fixture builds the launch watch the scheduler enqueues`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armLaunchWatch()
        val work = fixture.launchWatch()
        assertSameWork(enqueuer.enqueued.single(), work.uniqueName, work.policy, work.request)
    }

    @Test
    fun `the fixture builds the rescue the scheduler enqueues`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armRescue(now + 60_000L)
        val work = fixture.rescue(now + 60_000L)
        assertSameWork(enqueuer.enqueued.single(), work.uniqueName, work.policy, work.request)
    }

    @Test
    fun `the fixture builds the periodic sweep the scheduler enqueues`() = runTest {
        val enqueuer = RecordingEnqueuer()
        scheduler(enqueuer).armPeriodicSweep()
        val work = fixture.periodicSweep()
        assertSameWork(enqueuer.enqueued.single(), work.uniqueName, work.policy, work.request)
    }

    @Test
    fun `the fixture refuses a rescue the scheduler wouldn't enqueue`() {
        assertFailsWith<IllegalArgumentException> { fixture.rescue(now) }
    }
}
