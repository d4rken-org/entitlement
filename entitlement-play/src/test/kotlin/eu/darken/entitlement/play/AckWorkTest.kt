package eu.darken.entitlement.play

import androidx.work.Data
import androidx.work.ListenableWorker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** One run of the app's ack worker. Input keys and modes are literals here: WorkManager persists them. */
@OptIn(ExperimentalCoroutinesApi::class)
class AckWorkTest {
    private val now = 1_000_000L

    private fun deadline(expiresAt: Long) = Data.Builder().putLong("purchase.ack.expiresAt", expiresAt).build()
    private val periodic = Data.Builder().putString("purchase.ack.mode", "periodic").build()

    private val ListenableWorker.Result.kind: String get() = this::class.java.simpleName

    @Test
    fun `deadline mode - the sweep's result decides, and a missed deadline ends the work`() = runTest {
        suspend fun run(input: Data, sweep: AckSweepResult, clock: () -> Long = { now }) =
            AckWork.run(input, 0, clock) { sweep }.kind
        assertEquals("Success", run(deadline(now + 1_000L), AckSweepResult.COMPLETE))
        assertEquals("Failure", run(deadline(now + 1_000L), AckSweepResult.PERMANENT_FAILURE))
        assertEquals("Retry", run(deadline(now + 1_000L), AckSweepResult.RETRY))
        var t = now
        assertEquals("Failure", run(deadline(now + 1_000L), AckSweepResult.RETRY) { t.also { t += 2_000L } })
    }

    @Test
    fun `deadline mode - past the deadline or without one, nothing is swept`() = runTest {
        var swept = false
        val sweep: suspend () -> AckSweepResult = { swept = true; AckSweepResult.COMPLETE }
        assertEquals("Failure", AckWork.run(deadline(now), 0, { now }, sweep).kind)
        assertEquals("Failure", AckWork.run(Data.EMPTY, 0, { now }, sweep).kind) // malformed input
        assertFalse(swept)
    }

    @Test
    fun `a sweep that runs out of time is retried, never a success`() = runTest {
        assertEquals("Retry", AckWork.run(deadline(Long.MAX_VALUE), 0, { now }) { awaitCancellation() }.kind)
        assertEquals("Retry", AckWork.run(periodic, 0, { now }) { awaitCancellation() }.kind)
        assertEquals("Failure", AckWork.run(periodic, 2, { now }) { awaitCancellation() }.kind)
        // Its deadline passed while it ran: nothing left to retry for.
        val soon = deadline(now + testScheduler.currentTime + 1_000L)
        var swept = false
        val result = AckWork.run(soon, 0, { now + testScheduler.currentTime }) {
            swept = true
            awaitCancellation()
        }
        assertEquals("Failure", result.kind)
        assertTrue(swept)
    }

    @Test
    fun `an explicit deadline mode is the deadline mode`() = runTest {
        val input = Data.Builder().putString("purchase.ack.mode", "deadline").putLong("purchase.ack.expiresAt", now).build()
        assertEquals("Failure", AckWork.run(input, 0, { now }) { AckSweepResult.COMPLETE }.kind) // its deadline passed
    }

    @Test
    fun `periodic mode - at most three attempts a period`() = runTest {
        assertEquals("Success", AckWork.run(periodic, 0, { now }) { AckSweepResult.COMPLETE }.kind)
        assertEquals("Failure", AckWork.run(periodic, 0, { now }) { AckSweepResult.PERMANENT_FAILURE }.kind)
        assertEquals("Retry", AckWork.run(periodic, 1, { now }) { AckSweepResult.RETRY }.kind)
        assertEquals("Failure", AckWork.run(periodic, 2, { now }) { AckSweepResult.RETRY }.kind)
    }
}
