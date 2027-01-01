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
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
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
                try {
                    if (config.periodicAckSweep) scheduler.armPeriodicSweep() else scheduler.disarmPeriodicSweep()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    diagnostics.log(LogPriority.WARN) { "setting up the periodic ack sweep failed: ${e::class.java.name}" }
                }
            }
        }
    }

    /** The worker's sweep: COMPLETE only once every unacknowledged purchase of a fresh lookup was acknowledged. */
    suspend fun ensureAllAcknowledged(): AckSweepResult = acks.sweep { store.refresh(sweepRefreshTimeoutMs) }

    /** One run of the app's ack worker. */
    suspend fun runAckWork(input: Data, runAttemptCount: Int): ListenableWorker.Result =
        AckWork.run(input, runAttemptCount, clock) { ensureAllAcknowledged() }

    /** A connection setup, then a lookup that may have to wait for one already running. */
    private val sweepRefreshTimeoutMs = timings.setupMs + 2 * timings.queryMs
}
