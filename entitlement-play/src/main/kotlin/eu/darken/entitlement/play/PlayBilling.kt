package eu.darken.entitlement.play

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.Offer
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.Source
import eu.darken.entitlement.android.MainProcess
import eu.darken.entitlement.android.ProcessCheck
import eu.darken.entitlement.android.ProcessForeground
import eu.darken.entitlement.android.RecordStorages
import eu.darken.entitlement.core.ForegroundSource
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.core.LookupReport
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor

/** The Play flavor: display and decisions, Restore, the purchase flow, and the acknowledgement worker's entry points. */
interface PlayBilling : ProDisplay, ProGate {
    /** The upgrade screen opened: re-check Play, joining a check already running. */
    fun revalidate()

    /** Explicit Restore: a fresh lookup, mapped to what the user is told. */
    suspend fun restore(timeoutMs: Long = 15_000L): RestoreResult

    /**
     * What the upgrade screen can sell, priced by Play: one-time products, and subscriptions' configured offers. While
     * the connection's last failure was BILLING_UNAVAILABLE, fails at once with [BillingFailure.Unavailable] and asks
     * for a new connection, which a later call can use once it's up.
     */
    suspend fun offers(timeoutMs: Long = 15_000L): OffersResult

    /** The check [launch] runs for [target], from a fresh lookup: for showing why a buy button is locked. */
    suspend fun purchaseStatus(target: ProProduct, timeoutMs: Long = 10_000L): PurchaseCheck

    /**
     * Buys [target] ([offer]: one of its configured offers, null for a one-time product). One launch at a time,
     * process-wide. Runs the purchase check and opens the sheet only if it says [PurchaseCheck.Clear]. Runs on the
     * library's scope: cancelling the caller abandons only the wait.
     */
    suspend fun launch(activity: Activity, target: ProProduct, offer: Offer?): LaunchResult

    /** How sheets ended without a purchase. One consumer; up to 16 are kept for it until it collects, the oldest dropped. */
    val purchaseOutcomes: Flow<PurchaseOutcome>

    val busy: StateFlow<BusyState>

    /** COMPLETE only once every unacknowledged purchase of a fresh lookup was acknowledged. */
    suspend fun ensureAllAcknowledged(): AckSweepResult

    /** One run of the acknowledgement worker: its input keys, deadline or periodic mode and attempt cap. */
    suspend fun runAckWork(inputData: Data, runAttemptCount: Int): ListenableWorker.Result

    /** One line on the last published state. Reads nothing that needs a connection. */
    suspend fun diagnostics(): String

    companion object {
        private val process = OncePerProcess<PlayBilling>()

        /**
         * Call once; a second call returns the first instance. [appScope] must live as long as the process. In the
         * main process the store starts at once; in any other one this is an inert instance ([InertEntitlements]).
         * [ackWorker] is the worker class that calls [runAckWork]; WorkManager stores its name with every request.
         */
        fun create(
            context: Context,
            appScope: CoroutineScope,
            config: EntitlementConfig,
            hooks: EntitlementHooks,
            storage: StorageOptions = StorageOptions(),
            ackWorker: Class<out ListenableWorker>,
        ): PlayBilling {
            val app = context.applicationContext
            val check = MainProcess.check(app)
            val diagnostics = Diagnostics(hooks)
            return process.get(
                onFirst = {
                    if (check == ProcessCheck.UNKNOWN) {
                        diagnostics.log(LogPriority.WARN) { "process name unknown; treating this as the main process" }
                    }
                },
                onRepeat = { diagnostics.log(LogPriority.WARN) { "PlayBilling.create called again; returning the first instance" } },
            ) {
                playBilling(check != ProcessCheck.SECONDARY, hooks, config, ProcessForeground()) {
                    val clock: () -> Long = System::currentTimeMillis
                    val records = RecordStorages.dataStore(app, hooks, storage.recordFile())
                    // The supplier runs at the first enqueue, not here: see PlayStack's afterAppStart.
                    val scheduler =
                        WorkManagerAckScheduler(WorkManagerEnqueuer { WorkManager.getInstance(app) }, ackWorker, app.packageName, clock)
                    val main = Handler(Looper.getMainLooper())
                    val stack = PlayStack(
                        appScope, config, PlayBillingClientPort(app), records, clock, hooks, scheduler,
                        main = Executor { main.post(it) }.asCoroutineDispatcher(),
                        afterAppStart = { main.post(it) },
                    )
                    stack to records::recoveredAt
                }
            }
        }
    }
}

/** Process selection, then validation, then construction: nothing opens or starts for a config that can't work. */
internal fun playBilling(
    isMain: Boolean,
    hooks: EntitlementHooks,
    config: EntitlementConfig,
    foreground: ForegroundSource,
    build: () -> Pair<PlayStack, suspend () -> Long?>,
): PlayBilling {
    if (!isMain) return InertPlayBilling(InertEntitlements(Source.PLAY, hooks))
    require(config.products.isNotEmpty()) { "The Play flavor needs the products that grant Pro" }
    val (stack, recoveredAt) = build()
    stack.start()
    foreground.register(stack.store::revalidate)
    return PlayBillingImpl(stack, recoveredAt)
}

/** Every case carries the view from the same commit the gates read. */
sealed interface RestoreResult {
    val view: EntitlementView

    /** The lookup confirmed a Pro purchase, or one is owned in the current answer. */
    data class Restored(override val view: EntitlementView) : RestoreResult

    /** A complete answer without a Pro purchase. */
    data class NothingFound(override val view: EntitlementView) : RestoreResult

    /** Play is still processing a payment for a Pro product. */
    data class PaymentPending(override val view: EntitlementView) : RestoreResult

    /**
     * No complete answer: partial, failed or timed out. Grace may still apply; [view] says so. [partial]: the lookup
     * replied and at least one product type answered, without a Pro purchase; [cause] is why another didn't. One-time
     * products answering while the subscriptions query fails with a network error gives `partial = true`. Play being
     * unreachable, or this call's own deadline ending before the lookup replied ([BillingFailure.Timeout]), gives
     * `false`.
     */
    data class Inconclusive(
        override val view: EntitlementView,
        val cause: BillingFailure,
        val partial: Boolean = false,
    ) : RestoreResult
}

/** Why Play couldn't answer, classified for the app's error UI. */
sealed interface BillingFailure {
    /**
     * Play billing isn't available on this device or account (BILLING_UNAVAILABLE). The same code in the purchase
     * callback is [PurchaseOutcome.Kind.PaymentDeclined] instead, unless it repeats what the launch call returned.
     */
    data object Unavailable : BillingFailure

    /** The Play service is unreachable, disconnected or timed out. */
    data object ServiceUnavailable : BillingFailure

    data object Network : BillingFailure

    /** Play didn't answer within the library's own bound. */
    data object Timeout : BillingFailure

    /** Play said "already owned", and a complete lookup didn't find it. */
    data object OwnershipMismatch : BillingFailure

    /** Play has nothing to sell for [product] ([offer]) here: pulled, not in this region, or withheld for this user. */
    data class OfferUnavailable(val product: ProProduct, val offer: Offer?) : BillingFailure

    /** A request Play rejects as malformed or unsupported; [debugMessage] is Play's text. */
    data class DeveloperError(val code: Int, val debugMessage: String) : BillingFailure

    /**
     * Any other Play error, codes newer than the library included. [debugMessage] is Play's text, or the library's
     * note naming the call when the call itself threw, or empty.
     */
    data class Internal(val code: Int, val debugMessage: String) : BillingFailure
}

/** A missing failure is an internal one; the library's own timeout never shows its placeholder code. */
internal fun ProviderFailure?.toBillingFailure(): BillingFailure = when {
    this == null -> BillingFailure.Internal(Codes.ERROR, "")
    code == Codes.LOCAL_TIMEOUT -> BillingFailure.Timeout
    code == Codes.BILLING_UNAVAILABLE -> BillingFailure.Unavailable
    code == Codes.SERVICE_UNAVAILABLE || code == Codes.SERVICE_DISCONNECTED || code == Codes.SERVICE_TIMEOUT ->
        BillingFailure.ServiceUnavailable
    code == Codes.NETWORK_ERROR -> BillingFailure.Network
    outcome == Outcome.PERMANENT -> BillingFailure.DeveloperError(code, message)
    else -> BillingFailure.Internal(code, message)
}

/**
 * First match wins, so a purchase found next to a failed half is restored, and one still owned in the current answer
 * when the caller's time ran out ([report] null, [now] the gates' view meanwhile) too. Grace alone is no purchase.
 */
internal fun restoreResult(report: LookupReport?, now: () -> EntitlementView): RestoreResult {
    val v = report?.view ?: now()
    return when {
        report?.confirmedProducts.orEmpty().isNotEmpty() || v.owned.any { it.product != null } -> RestoreResult.Restored(v)
        report?.pendingProducts.orEmpty().isNotEmpty() || v.pending.any { it.product != null } ->
            RestoreResult.PaymentPending(v)
        report == null -> RestoreResult.Inconclusive(v, BillingFailure.Timeout)
        report.isComplete -> RestoreResult.NothingFound(v)
        else -> {
            val answered = (report.detail as? LookupDetail)?.answered.orEmpty()
            RestoreResult.Inconclusive(v, report.failure.toBillingFailure(), partial = answered.isNotEmpty())
        }
    }
}

internal class PlayBillingImpl(
    private val stack: PlayStack,
    private val recoveredAt: suspend () -> Long?,
) : PlayBilling, ProDisplay by stack.store, ProGate by stack.store {

    override fun revalidate() = stack.store.revalidate()

    override suspend fun restore(timeoutMs: Long): RestoreResult =
        restoreResult(stack.store.refresh(timeoutMs)) { stack.store.snapshot() }

    override suspend fun offers(timeoutMs: Long): OffersResult = stack.purchases.offers(timeoutMs)

    override suspend fun purchaseStatus(target: ProProduct, timeoutMs: Long): PurchaseCheck =
        stack.purchases.purchaseStatus(target, timeoutMs)

    override suspend fun launch(activity: Activity, target: ProProduct, offer: Offer?): LaunchResult =
        stack.purchases.launch(activity, target, offer)

    override val purchaseOutcomes: Flow<PurchaseOutcome> get() = stack.purchases.outcomes

    override val busy: StateFlow<BusyState> get() = stack.purchases.busy

    override suspend fun ensureAllAcknowledged(): AckSweepResult = stack.ensureAllAcknowledged()

    override suspend fun runAckWork(inputData: Data, runAttemptCount: Int): ListenableWorker.Result =
        stack.runAckWork(inputData, runAttemptCount)

    override suspend fun diagnostics(): String {
        // The publication, not snapshot(): deriving afresh can ask for a re-check, and with it a connection.
        val v = stack.store.views.value
        // Bounded: a stuck file mustn't hold up the caller.
        val recovered = try {
            withTimeoutOrNull(DIAGNOSTICS_READ_MS) { Read(recoveredAt()) }?.let { it.at?.toString() ?: "never" } ?: "unknown"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "unreadable"
        }
        return "PlayBilling(entitlement=${v.entitlement}, settled=${v.settled}, historyKnown=${v.historyKnown}, " +
            "owned=${v.owned.map { it.productIds }}, pending=${v.pending.map { it.productIds }}, " +
            "everProAt=${v.everProAtMs ?: "never"}, graceHintSince=${v.graceHintSinceMs ?: "none"}, recoveredAt=$recovered)"
    }

    private class Read(val at: Long?)

    private companion object {
        const val DIAGNOSTICS_READ_MS = 2_000L
    }
}

internal class InertPlayBilling(private val inert: InertEntitlements) : PlayBilling, ProDisplay by inert, ProGate by inert {
    override fun revalidate() = inert.warnOnce()

    override suspend fun restore(timeoutMs: Long): RestoreResult =
        RestoreResult.Inconclusive(snapshot(), BillingFailure.Unavailable)

    override suspend fun offers(timeoutMs: Long): OffersResult =
        OffersResult.Failed(BillingFailure.Unavailable).also { inert.warnOnce() }

    override suspend fun purchaseStatus(target: ProProduct, timeoutMs: Long): PurchaseCheck =
        PurchaseCheck.CouldNotVerify(BillingFailure.Unavailable).also { inert.warnOnce() }

    override suspend fun launch(activity: Activity, target: ProProduct, offer: Offer?): LaunchResult =
        LaunchResult.Failed(BillingFailure.Unavailable).also { inert.warnOnce() }

    override val purchaseOutcomes: Flow<PurchaseOutcome> = emptyFlow()

    override val busy: StateFlow<BusyState> = MutableStateFlow(BusyState.Idle).asStateFlow()

    override suspend fun ensureAllAcknowledged(): AckSweepResult = AckSweepResult.RETRY.also { inert.warnOnce() }

    /** Retries until the work's deadline; the main process's own work does the acknowledging. */
    override suspend fun runAckWork(inputData: Data, runAttemptCount: Int): ListenableWorker.Result {
        inert.warnOnce()
        return AckWork.run(inputData, runAttemptCount, System::currentTimeMillis) { AckSweepResult.RETRY }
    }

    override suspend fun diagnostics(): String = "PlayBilling(inert: not the app's main process)".also { inert.warnOnce() }
}

/** The first [get] creates; later ones return it. Both callbacks run outside the monitor. */
internal class OncePerProcess<T : Any> {
    private var instance: T? = null

    fun get(onFirst: () -> Unit = {}, onRepeat: () -> Unit, create: () -> T): T {
        var created = false
        val result = synchronized(this) {
            instance ?: create().also {
                instance = it
                created = true
            }
        }
        if (created) onFirst() else onRepeat()
        return result
    }
}
