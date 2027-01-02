package eu.darken.entitlement.play

import androidx.work.Data
import androidx.work.ListenableWorker
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.Engine
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.Policy
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.RecordStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** The Play flavor's parts, wired: the store with the Play adapter, its driver, the acknowledgements. */
internal class PlayStack(
    scope: CoroutineScope,
    private val config: EntitlementConfig,
    port: BillingClientPort,
    storage: RecordStorage,
    private val clock: () -> Long,
    hooks: EntitlementHooks,
    private val scheduler: AckScheduler,
    /** The main thread, in production. */
    main: CoroutineContext,
    timings: PlayTimings = PlayTimings(),
    hydrationRetriesMs: List<Long> = listOf(5_000L, 30_000L, 120_000L),
    dispatcher: CoroutineContext = Dispatchers.Default,
    /**
     * Runs the start-time sweep setup. The app's DI graph may build the stack inside Application.onCreate, before the
     * app's WorkManager configuration exists; posting to the main looper waits for onCreate to return.
     */
    private val afterAppStart: (() -> Unit) -> Unit = { it() },
) {
    private val ownScope = scope + dispatcher
    private val diagnostics = Diagnostics(hooks)
    private val inbox = Inbox()
    private val live = LiveConnection()
    private val acks = AckRunner(ownScope, inbox, live, scheduler, diagnostics, timings)
    private val busy = BusyTracker()

    val store: EntitlementStore<PlayState>
    val purchases: PurchaseFlow

    init {
        // Without products every purchase is unknown, and the first complete lookup would end every payer's grace.
        require(config.products.isNotEmpty()) { "The Play flavor needs the products that grant Pro" }
        store = EntitlementStore(
            scope,
            Engine(Policy(PolicyCatalog.from(config), Source.PLAY), PlayReducer(config)),
            PlayDriver(port, ownScope, inbox, live, acks, diagnostics, timings, busy::reconciling),
            storage,
            clock,
            hooks,
            decisionTimeoutMs = config.decisionDeadlineMs,
            firstFrameTimeoutMs = config.firstFrameTimeoutMs,
            hydrationRetriesMs = hydrationRetriesMs,
            dispatcher = dispatcher,
        )
        inbox.post = store::post
        purchases = PurchaseFlow(ownScope, config, store, inbox, live, scheduler, diagnostics, timings, main, busy)
    }

    fun start() {
        store.start()
        afterAppStart {
            ownScope.launch {
                // A history change or Play's first answer re-checks at once. The hourly re-check catches the history's
                // age, which changes without a store update, and retries a failed call.
                combine(store.knownEverProAt, store.views.map { it.settled }.distinctUntilChanged()) { _, _ -> }
                    .collectLatest {
                        while (true) {
                            syncPeriodicSweep()
                            delay(SWEEP_RECHECK_MS)
                        }
                    }
            }
        }
    }

    private val sweepLock = Mutex()

    /** What this process last set the periodic sweep to; null before it set anything. Guarded by [sweepLock]. */
    private var sweepArmed: Boolean? = null

    /** Worker runs in progress: their own lookups may still bring a confirmation. */
    private val workerRuns = AtomicInteger(0)

    /** Arms or cancels the periodic sweep to match the history as of now. A failure is logged, and the next check retries. */
    private suspend fun syncPeriodicSweep() = sweepLock.withLock {
        val wanted = periodicSweepWanted(
            enabled = config.periodicAckSweep,
            everProAt = store.knownEverProAt.value,
            answered = store.views.value.settled && workerRuns.get() == 0,
            now = clock(),
        )
        if (wanted == null || wanted == sweepArmed) return@withLock
        // A call that fails, times out or is cancelled (WorkManager stopping this very worker) may still have taken
        // effect, so what it set is unknown until it returns.
        sweepArmed = null
        try {
            if (wanted) scheduler.armPeriodicSweep() else scheduler.disarmPeriodicSweep()
            sweepArmed = wanted
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            diagnostics.log(LogPriority.WARN) { "setting up the periodic ack sweep cancelled: ${e::class.java.name}" }
        } catch (e: Exception) {
            diagnostics.log(LogPriority.WARN) { "setting up the periodic ack sweep failed: ${e::class.java.name}" }
        }
    }

    /** The worker's sweep: COMPLETE only once every unacknowledged purchase of a fresh lookup was acknowledged. */
    suspend fun ensureAllAcknowledged(): AckSweepResult = acks.sweep { store.refresh(sweepRefreshTimeoutMs) }

    /**
     * One run of the app's ack worker. Afterwards the periodic sweep is checked again: delay() doesn't run in deep sleep,
     * so a lapsed device cancels its sweep on the sweep's own run.
     */
    suspend fun runAckWork(input: Data, runAttemptCount: Int): ListenableWorker.Result {
        workerRuns.incrementAndGet()
        val result = try {
            AckWork.run(input, runAttemptCount, clock) { ensureAllAcknowledged() }
        } finally {
            workerRuns.decrementAndGet()
        }
        syncPeriodicSweep()
        return result
    }

    /** A connection setup, then a lookup that may have to wait for one already running. */
    private val sweepRefreshTimeoutMs = timings.setupMs + 2 * timings.queryMs

    companion object {
        /** How long after the last Pro confirmation the periodic sweep stays armed. */
        const val PERIODIC_SWEEP_HISTORY_MS = 90 * EntitlementConfig.DAY_MS
        const val SWEEP_RECHECK_MS = 60 * 60 * 1000L

        /**
         * Whether the periodic sweep should be armed, given the last Pro confirmation ever ([everProAt], 0 for none).
         * [answered]: the first billing check in this process completed or failed, and no worker run is waiting for
         * its own. Null leaves the sweep as it is: an unknown history is not "no history", and a cancel waits for
         * those checks, which may bring a new confirmation (a periodic run must not cancel itself before its lookup).
         * Opting out cancels regardless.
         */
        fun periodicSweepWanted(enabled: Boolean, everProAt: Long?, answered: Boolean, now: Long): Boolean? = when {
            !enabled -> false
            everProAt == null -> null
            // A confirmation dated after now (a clock set back, a restored or edited file) arms nothing.
            everProAt > 0L && now - everProAt in 0..PERIODIC_SWEEP_HISTORY_MS -> true
            !answered -> null
            else -> false
        }
    }
}
