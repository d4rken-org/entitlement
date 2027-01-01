package eu.darken.entitlement.play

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
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.android.MainProcess
import eu.darken.entitlement.android.ProcessForeground
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.core.LookupReport
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** The Play flavor: display and decisions, plus what the upgrade screen and the app's ack worker need. */
interface PlayBilling : ProDisplay, ProGate {
    /** The upgrade screen opened: re-check Play, joining a check already running. */
    fun revalidate()

    /** Explicit Restore: a fresh lookup, mapped to what the user is told. */
    suspend fun restore(timeoutMs: Long = 15_000L): RestoreResult

    /** COMPLETE only once every unacknowledged purchase of a fresh lookup was acknowledged. */
    suspend fun ensureAllAcknowledged(): AckSweepResult

    /**
     * The app's `PurchaseAckWorker.doWork()`: `= billing.runAckWork(inputData, runAttemptCount)`. Reads the work's
     * input keys, applies its deadline or periodic mode and attempt cap, and returns WorkManager's result.
     */
    suspend fun runAckWork(inputData: Data, runAttemptCount: Int): ListenableWorker.Result

    /** One line for the debug-log header. Reads no Play state that needs a connection. */
    suspend fun diagnostics(): String

    companion object {
        private val process = OncePerProcess<PlayBilling>()

        /**
         * Call once, from the app's DI graph; a second call returns the first instance. In the main process the store
         * starts at once; in any other process this is an inert instance ([InertEntitlements]). [ackWorker] is the
         * app's `PurchaseAckWorker`: WorkManager stores its class name with every request.
         */
        fun create(
            context: Context,
            scope: CoroutineScope,
            config: EntitlementConfig,
            hooks: EntitlementHooks,
            storage: StorageOptions = StorageOptions(),
            ackWorker: Class<out ListenableWorker>,
        ): PlayBilling = process.get(
            onRepeat = { Diagnostics(hooks).log(LogPriority.WARN) { "PlayBilling.create called again; returning the first instance" } },
        ) {
            val app = context.applicationContext
            if (!MainProcess.isMain(app)) return@get InertPlayBilling(InertEntitlements(Source.PLAY, hooks))
            val clock: () -> Long = System::currentTimeMillis
            val records = RecordDataStores.open(app, storage, hooks, clock)
            // Resolved at the first enqueue, not here: see PlayStack's afterAppStart.
            val scheduler = WorkManagerAckScheduler(WorkManagerEnqueuer { WorkManager.getInstance(app) }, ackWorker, app.packageName, clock)
            val main = Handler(Looper.getMainLooper())
            val stack = PlayStack(
                scope, config, PlayBillingClientPort(app), records, clock, hooks, scheduler,
                afterAppStart = { main.post(it) },
            )
            stack.start()
            ProcessForeground().register(stack.store::revalidate)
            PlayBillingImpl(stack, records::recoveredAt)
        }
    }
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

    /** No complete answer: partial, failed or timed out. Grace may still apply; [view] says so. */
    data class Inconclusive(override val view: EntitlementView, val cause: BillingFailure) : RestoreResult
}

/** Why Play couldn't answer, classified for the app's error UI. */
sealed interface BillingFailure {
    /** Play billing isn't available on this device or account (BILLING_UNAVAILABLE). */
    data object Unavailable : BillingFailure

    /** The Play service is unreachable, disconnected or timed out. */
    data object ServiceUnavailable : BillingFailure

    data object Network : BillingFailure

    /** Play didn't answer within the library's own bound. */
    data object Timeout : BillingFailure

    /** A request Play rejects as malformed or unsupported; [debugMessage] is Play's text. */
    data class DeveloperError(val code: Int, val debugMessage: String) : BillingFailure

    /** Any other Play error, codes newer than the library included; [debugMessage] is Play's text. */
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
 * First match wins, so a purchase found next to a failed half is restored. [report] null: the caller's time ran out,
 * [now] is what the gates show meanwhile.
 */
internal fun restoreResult(report: LookupReport?, now: () -> EntitlementView): RestoreResult {
    if (report == null) return RestoreResult.Inconclusive(now(), BillingFailure.Timeout)
    val v = report.view
    return when {
        report.confirmedProducts.isNotEmpty() || v.owned.any { it.product != null } -> RestoreResult.Restored(v)
        report.pendingProducts.isNotEmpty() || v.pending.any { it.product != null } -> RestoreResult.PaymentPending(v)
        report.isComplete -> RestoreResult.NothingFound(v)
        else -> RestoreResult.Inconclusive(v, report.failure.toBillingFailure())
    }
}

internal class PlayBillingImpl(
    private val stack: PlayStack,
    private val recoveredAt: suspend () -> Long?,
) : PlayBilling, ProDisplay by stack.store, ProGate by stack.store {

    override fun revalidate() = stack.store.revalidate()

    override suspend fun restore(timeoutMs: Long): RestoreResult =
        restoreResult(stack.store.refresh(timeoutMs)) { stack.store.snapshot() }

    override suspend fun ensureAllAcknowledged(): AckSweepResult = stack.ensureAllAcknowledged()

    override suspend fun runAckWork(inputData: Data, runAttemptCount: Int): ListenableWorker.Result =
        stack.runAckWork(inputData, runAttemptCount)

    override suspend fun diagnostics(): String {
        val v = stack.store.snapshot()
        // Bounded: a stuck file mustn't hold up the log header.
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

    override suspend fun ensureAllAcknowledged(): AckSweepResult = AckSweepResult.RETRY.also { inert.warnOnce() }

    /** Retries until the work's deadline; the main process's own work does the acknowledging. */
    override suspend fun runAckWork(inputData: Data, runAttemptCount: Int): ListenableWorker.Result =
        AckWork.run(inputData, runAttemptCount, System::currentTimeMillis) { ensureAllAcknowledged() }

    override suspend fun diagnostics(): String = "PlayBilling(inert: not the app's main process)"
}

/** The first [get] creates; later ones return it and call onRepeat. */
internal class OncePerProcess<T : Any> {
    private var instance: T? = null

    @Synchronized
    fun get(onRepeat: () -> Unit, create: () -> T): T {
        instance?.let {
            onRepeat()
            return it
        }
        return create().also { instance = it }
    }
}
