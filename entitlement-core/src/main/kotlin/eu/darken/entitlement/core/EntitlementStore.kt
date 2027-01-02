package eu.darken.entitlement.core

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/** Where the policy's [Record] lives. Read once at start, written after publishing. */
interface RecordStorage {
    suspend fun read(): Record
    suspend fun write(record: Record)
}

/** For a provider whose own record is the durable source (FOSS): the policy's history lives in memory only. */
class InMemoryStorage : RecordStorage {
    @Volatile
    private var record = Record()
    override suspend fun read() = record
    override suspend fun write(record: Record) {
        this.record = record
    }
}

/**
 * The single owner, for any provider. One coroutine applies every input in arrival order through the pure [Engine]
 * (provider reducer plus policy), publishes the derived [EntitlementView], then runs the effects. Effects never touch
 * state; they report back through [post], and every started operation reports exactly once: success, failure,
 * timeout, or an exception turned into a failure.
 */
class EntitlementStore<S>(
    scope: CoroutineScope,
    private val engine: Engine<S>,
    private val driver: ProviderDriver<S>,
    private val storage: RecordStorage,
    private val clock: () -> Long,
    private val hooks: EntitlementHooks,
    private val decisionTimeoutMs: Long = 2_000L,
    private val firstFrameTimeoutMs: Long = 500L,
    private val storageTimeoutMs: Long = 2_000L,
    private val hydrationRetriesMs: List<Long> = listOf(5_000L, 30_000L, 120_000L),
    /** The library's own: the owner and storage never run on Main, whatever scope the app hands in. */
    dispatcher: CoroutineContext = Dispatchers.Default,
) : ProDisplay, ProGate {
    private val scope: CoroutineScope = scope + dispatcher

    private val inbox = Channel<Input>(Channel.UNLIMITED)
    private val writes = Channel<Pair<Record, Long>>(Channel.CONFLATED)

    @Volatile
    private var state = engine.initial()

    /** The provider's state as of the latest step, readable outside the owner. */
    val providerState: S get() = state.provider
    private val _view = MutableStateFlow(engine.derive(state, clock()))

    override val views: StateFlow<EntitlementView> = _view.asStateFlow()

    private val _knownEverProAt = MutableStateFlow<Long?>(null)

    /**
     * The last Pro confirmation ever on this install ([Record.everProAt]) as of the latest step, 0 for none. Null before
     * the history is read, and while it is unreadable unless Pro was confirmed in this process.
     */
    val knownEverProAt: StateFlow<Long?> = _knownEverProAt.asStateFlow()

    private val started = AtomicBoolean(false)
    private val tickPending = AtomicBoolean(false)
    private val deriveFailureReported = AtomicBoolean(false)

    private val _outward = Channel<OutwardEvent>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Provider events meant for the app (Play: how a payment attempt ended). Buffered until collected, so an event that
     * arrives while no screen listens reaches the next collector. One consumer: the provider's purchase flow.
     */
    val outward: Flow<OutwardEvent> = _outward.receiveAsFlow()

    /** The upgrade screen opened: re-check the provider, joining a check that is already running. */
    fun revalidate() = post(Input.Foreground)

    private val replies = ConcurrentHashMap<Long, CompletableDeferred<LookupReport>>()
    private val requestIds = AtomicLong(1L)
    // Owner-confined: only the inbox coroutine touches these.
    private var tickJob: Job? = null
    private var reducerFailureReported = false
    private var ownerFailureReported = false

    /** Thread-safe, never suspends: provider callbacks post synchronously, in the order the provider delivered them. */
    fun post(input: Input) {
        inbox.trySend(input)
    }

    /** At most one correction tick in the inbox, however many readers notice a stale publication. */
    private fun requestTick() {
        if (tickPending.compareAndSet(false, true)) post(Input.Tick)
    }

    /** Starts the owner. Once: a second call does nothing, so there is never more than one owner. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            // Hourly: the policy decides whether a re-check is due, so it happens within an hour of falling due.
            while (true) {
                delay(TICK_MS)
                requestTick()
            }
        }
        scope.launch {
            for (input in inbox) {
                if (input == Input.Tick) tickPending.set(false)
                // Nothing in here suspends, so an exception, even a CancellationException, is a defect, not this
                // coroutine being cancelled: report it and take the next input.
                try {
                    process(input)
                } catch (e: Exception) {
                    // The input is dropped and the state stays as it was; its caller, if any, runs into its timeout.
                    if (!ownerFailureReported) {
                        ownerFailureReported = true
                        reportBug("owner failed on ${input.name}", e)
                    }
                }
            }
        }
        scope.launch {
            // One writer, latest record wins. Bounded: a wedged storage must not hold back every later verdict.
            for ((record, version) in writes) {
                val ok = attempt { withTimeoutOrNull(storageTimeoutMs) { storage.write(record) } != null }
                post(if (ok == true) Input.PersistDone(version) else Input.PersistFailed(version))
            }
        }
        scope.launch {
            val record = attempt { withTimeoutOrNull(storageTimeoutMs) { storage.read() } }
            post(Input.Hydrated(record ?: Record(), readFailed = record == null))
            if (record != null) return@launch
            // The first read can fail transiently (lock timeout); the history may still be there.
            for (backoff in hydrationRetriesMs) {
                delay(backoff)
                val retried = attempt { withTimeoutOrNull(storageTimeoutMs) { storage.read() } } ?: continue
                post(Input.HistoryRecovered(retried))
                return@launch
            }
            post(Input.HistoryUnrecoverable)
        }
    }

    private fun process(input: Input) {
        val now = clock()
        val step = try {
            engine.reduce(state, input, now)
        } catch (e: Exception) {
            if (!reducerFailureReported) {
                reducerFailureReported = true
                reportBug("reducer failed on ${input.name}", e)
            }
            engine.recover(state, now)
        }
        state = step.state
        _knownEverProAt.value = state.policy.knownEverProAt
        // Derived at the same instant as the replies in this step, so a reply and the publication can't disagree.
        publish(now)
        step.effects.forEach { effect ->
            try {
                run(effect)
            } catch (e: Exception) {
                reportBug("effect ${effect.name} failed", e)
            }
        }
    }

    /**
     * The view as of now. The grace timer below runs on delay(), which doesn't advance in deep sleep, so a published
     * Grace can outlive its window in a long-lived process; readers derive from the clock instead. Never throws: a
     * failing derivation (a bug) returns the last publication.
     */
    override fun snapshot(): EntitlementView = derivedNow() ?: _view.value

    /** The provider's state and the view derived from it, both from one step; null when deriving failed (a bug). */
    fun providerView(): Pair<S, EntitlementView>? {
        val s = state
        return try {
            s.provider to engine.derive(s, clock())
        } catch (e: Exception) {
            reportDeriveFailure(e)
            null
        }
    }

    /** The answer as of now, or null when deriving it failed (a bug): display falls back, decisions don't. */
    private fun derivedNow(): EntitlementView? {
        val v = try {
            engine.derive(state, clock())
        } catch (e: Exception) {
            reportDeriveFailure(e)
            return null
        }
        if (v != _view.value) requestTick()
        return v
    }

    override suspend fun firstFrame(): EntitlementView {
        withTimeoutOrNull(firstFrameTimeoutMs) { views.first { it.entitlement != LOADING } }
        return snapshot()
    }

    /**
     * Ready means: the provider answered or failed in this process, or the answer is Pro. Checked on the clock-derived
     * answer for every publication, so a stale published Grace neither ends the wait early nor grants. One deadline
     * overall, the history read included.
     */
    override suspend fun decide(): ProDecision {
        // Settled but with unreadable history can't become a denial by waiting, so it stops at once.
        val ready = withTimeoutOrNull(decisionTimeoutMs) {
            views.map { derivedNow() }.first { it == null || it.entitlement.isPro || it.settled }
        }
        val v = ready ?: derivedNow()
            ?: return ProDecision.Unresolved(_view.value.copy(entitlement = LOADING))
        return when {
            v.entitlement.isPro -> ProDecision.Granted(v)
            v.settled && v.historyKnown -> ProDecision.Denied(v)
            else -> ProDecision.Unresolved(v)
        }
    }

    /**
     * Explicit restore / pre-purchase check: answered from the state right after a lookup that started after the call.
     * Null after [timeoutMs]: the caller works from [snapshot]; the lookup still commits when the provider answers,
     * and the request is withdrawn so it doesn't start another one.
     */
    suspend fun refresh(timeoutMs: Long = 15_000L): LookupReport? = request(timeoutMs) { Input.RefreshRequested(it) }

    /** Posts the input [make] builds for a fresh request id and waits up to [timeoutMs] for the provider's reply. */
    internal suspend fun request(timeoutMs: Long, make: (Long) -> Input): LookupReport? {
        val id = requestIds.getAndIncrement()
        val reply = CompletableDeferred<LookupReport>()
        replies[id] = reply
        post(make(id))
        var answered = false
        return try {
            withTimeoutOrNull(timeoutMs) { reply.await() }.also { answered = it != null }
        } finally {
            replies.remove(id)
            if (!answered) post(Input.RefreshCancelled(id))
        }
    }

    private fun publish(now: Long) {
        val v = try {
            engine.derive(state, now)
        } catch (e: Exception) {
            reportDeriveFailure(e)
            return
        }
        _view.value = v
        tickJob?.cancel()
        v.wakeAt?.let { at ->
            tickJob = scope.launch {
                // Measured when the timer starts, so the owner's own latency doesn't delay the expiry.
                val wait = try {
                    at - clock()
                } catch (e: Exception) {
                    at - now
                }
                delay(wait.coerceAtLeast(0L) + 1L)
                requestTick()
            }
        }
    }

    private val attemptFn = object : Attempt {
        override suspend fun <T> invoke(block: suspend () -> T): T? = attempt(block)
    }

    private fun run(effect: Effect) {
        when (effect) {
            is Effect.Persist -> writes.trySend(effect.record to effect.version)
            is Effect.SchedulePersistRetry -> scope.launch {
                delay(effect.delayMs)
                post(Input.PersistRetryDue)
            }
            is Effect.Reply -> replies[effect.requestId]?.complete(effect.report)
            is Effect.RecordProState -> hooks.onProStateChanged(effect.state)
            is OutwardEvent -> {
                _outward.trySend(effect)
                driver.run(effect, state.provider, ::post, scope, attemptFn)
            }
            else -> if (!driver.run(effect, state.provider, ::post, scope, attemptFn)) {
                reportBug("unhandled ${effect.name}", IllegalStateException("no driver for ${effect.name}"))
            }
        }
    }

    /**
     * Runs [block]; an exception becomes null and is logged. Storage and provider calls fail for reasons outside the
     * app (I/O, a dead binder), so they are not bugs. A CancellationException counts as a failure too unless this
     * coroutine itself was cancelled: a storage's own timeout or a cancelled deferred must not end the operation
     * without a report. Only the exception's class is logged; its message comes from code outside the library.
     */
    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        log(LogPriority.WARN) { "operation cancelled: ${e::class.java.name}" }
        null
    } catch (e: Exception) {
        log(LogPriority.WARN) { "operation failed: ${e::class.java.name}" }
        null
    }

    private fun reportDeriveFailure(e: Exception) {
        if (deriveFailureReported.compareAndSet(false, true)) reportBug("derive failed", e)
    }

    /** Diagnostics must never take the owner down. [what] names types only: inputs and effects carry purchase tokens. */
    private fun reportBug(what: String, e: Throwable) {
        log(LogPriority.ERROR) { "$what: ${e::class.java.name}" }
        try {
            hooks.reportBug(IllegalStateException("entitlement: $what", e))
        } catch (_: Exception) {
        }
    }

    private fun log(priority: LogPriority, message: () -> String) {
        try {
            hooks.log(priority, TAG, message)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val TAG = "Entitlement"
        val LOADING = Entitlement.Free(FreeBasis.Loading)
        const val TICK_MS = 60 * 60 * 1000L

        val Any.name: String get() = this::class.java.name

        /** When the published answer changes by itself (grace running out). */
        val EntitlementView.wakeAt: Long?
            get() = ((entitlement as? Entitlement.Pro)?.basis as? ProBasis.Grace)?.untilMs
    }
}
