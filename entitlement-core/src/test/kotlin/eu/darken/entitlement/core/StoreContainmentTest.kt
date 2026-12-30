package eu.darken.entitlement.core

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The owner loop survives defects and dependency failures, and its diagnostics carry no purchase data. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreContainmentTest {
    private val now = 100 * DAY

    /** Prints its token, as Play's inputs would without redaction. */
    data class Secret(val token: String) : Input
    data object Boom : Input
    data object Ping : Input

    data class ProbeState(val started: Boolean = false, val pings: Long = 0L)

    /** Throws on [Secret] and [Boom]; counts [Ping]s into the view's upgradedAtMs. */
    class ProbeReducer(private val failRecover: Boolean = false) : ProviderReducer<ProbeState> {
        override fun initial() = ProbeState()
        override fun reduce(state: ProbeState, input: Input, now: Long): ProviderStep<ProbeState> = when (input) {
            Input.Start -> ProviderStep(state.copy(started = true))
            is Secret, Boom -> error("reducer bug")
            Ping -> ProviderStep(state.copy(pings = state.pings + 1))
            else -> ProviderStep(state)
        }
        override fun recover(state: ProbeState, now: Long) =
            if (failRecover) error("recovery bug") else ProviderStep(state)
        override fun status(state: ProbeState) = ProviderStatus(settled = state.started, upgradedAt = state.pings)
    }

    private val noEffects = object : ProviderDriver<ProbeState> {
        override fun run(effect: Effect, state: ProbeState, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt) =
            false
    }

    private class CountingStorage(private val read: suspend () -> Record = { Record() }) : RecordStorage {
        var reads = 0
        override suspend fun read(): Record {
            reads++
            return read.invoke()
        }
        override suspend fun write(record: Record) {}
    }

    private fun TestScope.store(
        hooks: TestHooks,
        reducer: ProbeReducer = ProbeReducer(),
        storage: RecordStorage = CountingStorage(),
    ) = EntitlementStore(
        backgroundScope,
        Engine(Policy(PolicyCatalog(emptyMap()), Source("probe")), reducer),
        noEffects,
        storage,
        { now },
        hooks,
        dispatcher = EmptyCoroutineContext,
    )

    @Test
    fun `a reducer failure is reported once, without the input's contents, and the store keeps going`() = runTest {
        val hooks = TestHooks()
        val store = store(hooks).apply { start() }
        store.post(Secret("SECRET-TOKEN"))
        store.post(Secret("SECRET-TOKEN"))
        store.post(Ping)
        runCurrent()
        assertEquals(1, hooks.bugs.size)
        assertFalse("SECRET-TOKEN" in hooks.reported(), hooks.reported())
        assertEquals(1L, store.views.value.upgradedAtMs)
    }

    @Test
    fun `when recovery fails too, the input is dropped and the next one is still processed`() = runTest {
        val hooks = TestHooks()
        val store = store(hooks, ProbeReducer(failRecover = true)).apply { start() }
        store.post(Boom)
        store.post(Ping)
        runCurrent()
        assertEquals(2, hooks.bugs.size) // the reducer's failure, then the owner's
        assertEquals(1L, store.views.value.upgradedAtMs)
    }

    @Test
    fun `a cancellation thrown by the storage itself is a failed read, not a stuck store`() = runTest {
        val hooks = TestHooks()
        val store = store(hooks, storage = CountingStorage { throw CancellationException("storage gave up") })
        store.start()
        runCurrent()
        assertNotEquals(Entitlement.Free(FreeBasis.Loading), store.views.value.entitlement)
        assertFalse(store.views.value.historyKnown)
        advanceTimeBy(160_000L) // every retry fails the same way and the store stops waiting for the history
        runCurrent()
        assertTrue(hooks.bugs.isEmpty())
        assertTrue(hooks.logs.isNotEmpty())
        assertTrue(hooks.logs.all { it.first == LogPriority.WARN })
    }

    @Test
    fun `a second start doesn't start a second owner`() = runTest {
        val storage = CountingStorage()
        val store = store(TestHooks(), storage = storage)
        store.start()
        store.start()
        runCurrent()
        assertEquals(1, storage.reads)
    }

    @Test
    fun `a contract violation names products, never what the provider holds`() {
        val status = ProviderStatus(liveProducts = listOf(SUB_ID), owned = listOf(Holding("SECRET-TOKEN", listOf(SUB_ID))))
        val e = assertFailsWith<IllegalStateException> { ProviderUpdate(ProviderAnswer.Absent, status).checkCoherent() }
        assertFalse("SECRET-TOKEN" in e.message.orEmpty(), e.message)
    }

    @Test
    fun `hooks that throw don't take the store down`() = runTest {
        val hooks = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) = error("log broken")
            override fun reportBug(error: Throwable) = error("reporter broken")
        }
        val store = EntitlementStore(
            backgroundScope, Engine(Policy(PolicyCatalog(emptyMap()), Source("probe")), ProbeReducer()), noEffects,
            CountingStorage(), { now }, hooks, dispatcher = EmptyCoroutineContext,
        )
        store.start()
        store.post(Boom)
        store.post(Ping)
        runCurrent()
        assertEquals(1L, store.views.value.upgradedAtMs)
    }

    @Test
    fun `an effect no driver handles is reported as a bug`() = runTest {
        val hooks = TestHooks()
        val reducer = object : ProviderReducer<ProbeState> by ProbeReducer() {
            override fun reduce(state: ProbeState, input: Input, now: Long) =
                if (input == Ping) ProviderStep(state, effects = listOf(Orphan)) else ProbeReducer().reduce(state, input, now)
        }
        val store = EntitlementStore(
            backgroundScope, Engine(Policy(PolicyCatalog(emptyMap()), Source("probe")), reducer), noEffects,
            CountingStorage(), { now }, hooks, dispatcher = EmptyCoroutineContext,
        )
        store.start()
        store.post(Ping)
        runCurrent()
        assertEquals(1, hooks.bugs.size)
    }

    data object Orphan : Effect
}
