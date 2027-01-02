package eu.darken.entitlement.server

import eu.darken.entitlement.core.Input
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class DemandGateTest {
    private val posted = mutableListOf<Input>()
    private val gate = DemandGate()
    private fun report(id: Long) = reported(id, grants())

    @Test
    fun `reports wait only for the asks that were running when they arrived, and keep their order`() = runTest {
        val a = CompletableDeferred<Input?>()
        val b = CompletableDeferred<Input?>()
        launch { gate.asking(posted::add) { a.await() } }
        runCurrent()
        gate.report(report(1), posted::add)
        launch { gate.asking(posted::add) { b.await() } }
        runCurrent()
        gate.report(report(2), posted::add)
        assertEquals(emptyList(), posted)

        a.complete(ServerInput.Demanded(7, 0))
        runCurrent()
        assertEquals(listOf(ServerInput.Demanded(7, 0), report(1)), posted)

        // A demand without a waiter posts nothing of its own, and still releases what waited for it.
        b.complete(null)
        runCurrent()
        assertEquals(listOf(ServerInput.Demanded(7, 0), report(1), report(2)), posted)

        gate.report(report(3), posted::add)
        assertEquals(report(3), posted.last())
    }

    @Test
    fun `a report that arrived after an ask started waits for it, even when an older ask finishes later`() = runTest {
        val a = CompletableDeferred<Input?>()
        val b = CompletableDeferred<Input?>()
        launch { gate.asking(posted::add) { a.await() } }
        launch { gate.asking(posted::add) { b.await() } }
        runCurrent()
        gate.report(report(1), posted::add)

        b.complete(ServerInput.Demanded(8, 0))
        runCurrent()
        assertEquals(listOf<Input>(ServerInput.Demanded(8, 0)), posted)

        a.complete(ServerInput.Demanded(7, 0))
        runCurrent()
        assertEquals(listOf(ServerInput.Demanded(8, 0), ServerInput.Demanded(7, 0), report(1)), posted)
    }

    @Test
    fun `an ask that is cancelled still releases what waited for it`() = runTest {
        val job = launch { gate.asking(posted::add) { CompletableDeferred<Input?>().await() } }
        runCurrent()
        gate.report(report(1), posted::add)
        job.cancel()
        runCurrent()
        assertEquals(listOf(report(1)), posted)
    }
}
