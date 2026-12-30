package eu.darken.entitlement.play

import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.core.LookupReport
import eu.darken.entitlement.core.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Acknowledges purchases. Requests from the reducer run one at a time, under a lock the worker's sweep shares, so
 * no two acknowledgements of one purchase interleave. Each one gets [PlayTimings.ackAttempts] attempts; every
 * request ends with [PlayInput.AckFinished], so the token is free for the next sighting whatever happened.
 */
internal class AckRunner(
    private val scope: CoroutineScope,
    private val inbox: Inbox,
    private val live: LiveConnection,
    private val scheduler: AckScheduler,
    private val diagnostics: Diagnostics,
    private val timings: PlayTimings = PlayTimings(),
) {
    private class Request(val purchase: Purchase, val startSeq: Long, val rescueFromMs: Long, val enqueuedAt: Long)

    private enum class Result { ACKNOWLEDGED, TRANSIENT, UNAVAILABLE, PERMANENT }

    private sealed interface Call {
        class Answered(val result: PlayResult, val connection: Connection) : Call
        class Threw(val error: Exception) : Call
    }

    private val requests = Channel<Request>(Channel.UNLIMITED)
    private val lock = Mutex()

    // Not ConcurrentHashMap.newKeySet(): that is API 24, and minSdk is 23.
    private val reportedPermanent: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val redrivePending = AtomicBoolean(false)

    /** When each token was last acknowledged, on [ackClock]: a sweep counts an acknowledgement newer than its start. */
    private val acknowledgedAt = ConcurrentHashMap<String, Long>()
    private val ackClock = AtomicLong(0L)

    init {
        scope.launch { for (request in requests) process(request) }
    }

    /** From the owner, for an owned purchase Play still lists as unacknowledged. */
    fun enqueue(purchase: Purchase, startSeq: Long, rescueFromMs: Long = purchase.purchaseTime) {
        requests.trySend(Request(purchase, startSeq, rescueFromMs, ackClock.get()))
    }

    private suspend fun process(request: Request) {
        var result = Result.TRANSIENT
        try {
            lock.lock()
            try {
                armRescue(request.rescueFromMs)
                // A sweep acknowledged it after this request was made: nothing left to do. An older success doesn't
                // count: a fresh sighting that still lists the purchase unacknowledged acknowledges again.
                result = if (acknowledgedSince(request.purchase, request.enqueuedAt)) {
                    Result.ACKNOWLEDGED
                } else {
                    acknowledge(request.purchase, request.startSeq)
                }
            } finally {
                lock.unlock()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.bug(sanitized("acknowledgement failed unexpectedly", e))
        } finally {
            inbox.post(PlayInput.AckFinished(request.purchase.token, acknowledged = result == Result.ACKNOWLEDGED))
        }
        if (result == Result.UNAVAILABLE) {
            // Billing is off on this device for now: everything queued behind it would fail the same way. The net
            // still covers them.
            val skipped = generateSequence { requests.tryReceive().getOrNull() }.toList()
            skipped.forEach { inbox.post(PlayInput.AckFinished(it.purchase.token)) }
            skipped.maxOfOrNull { it.rescueFromMs }?.let { armRescue(it) }
        }
        if (result == Result.TRANSIENT || result == Result.UNAVAILABLE) scheduleRedrive()
    }

    /**
     * The worker's sweep: a fresh lookup, then every unacknowledged purchase it saw, acknowledged here and now unless
     * an acknowledgement that ran after the sweep began already succeeded. COMPLETE only if all of them were
     * acknowledged. Never throws but for cancellation: a defect is reported and the worker retries.
     */
    suspend fun sweep(refresh: suspend () -> LookupReport?): AckSweepResult = try {
        sweepOnce(refresh)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        diagnostics.bug(sanitized("ack sweep failed unexpectedly", e))
        AckSweepResult.RETRY
    }

    private suspend fun sweepOnce(refresh: suspend () -> LookupReport?): AckSweepResult {
        val startedAt = ackClock.get()
        val report = refresh() ?: return AckSweepResult.RETRY
        val candidates = report.detail as? AckCandidates
        // A running acknowledgement holds the lock; one that doesn't finish in time leaves the outcome open. The
        // timeout can fire after lock() returned, so ownership is tracked and released outside the timed block.
        var locked = false
        val results = try {
            withTimeoutOrNull(timings.sweepLockWaitMs) {
                lock.lock()
                locked = true
            } ?: return AckSweepResult.RETRY
            val purchases = candidates?.purchases.orEmpty()
            purchases.maxOfOrNull { it.purchaseTime }?.let { armRescue(it) }
            val results = mutableListOf<Result>()
            for (purchase in purchases) {
                val done = acknowledgedSince(purchase, startedAt)
                val result = if (done) Result.ACKNOWLEDGED else acknowledge(purchase, candidates?.seq ?: 0L)
                results += result
                if (result == Result.UNAVAILABLE) break
            }
            results
        } finally {
            if (locked) lock.unlock()
        }
        return when {
            !report.isComplete || results.any { it == Result.TRANSIENT || it == Result.UNAVAILABLE } -> AckSweepResult.RETRY
            results.any { it == Result.PERMANENT } -> AckSweepResult.PERMANENT_FAILURE
            else -> AckSweepResult.COMPLETE
        }
    }

    private fun acknowledgedSince(purchase: Purchase, clock: Long) = (acknowledgedAt[purchase.token] ?: Long.MIN_VALUE) > clock

    private suspend fun acknowledge(purchase: Purchase, startSeq: Long): Result {
        for (attempt in 1..timings.ackAttempts) {
            val result = attempt(purchase, startSeq)
            if (result == Result.ACKNOWLEDGED) acknowledgedAt[purchase.token] = ackClock.incrementAndGet()
            if (result != Result.TRANSIENT) return result
            if (attempt < timings.ackAttempts) delay(timings.ackRetryBaseMs * attempt)
        }
        return Result.TRANSIENT
    }

    private suspend fun attempt(purchase: Purchase, startSeq: Long): Result {
        val call = withTimeoutOrNull(timings.ackAttemptMs) {
            val connection = live.current.value ?: run {
                inbox.post(PlayInput.Demand) // cut a reconnect backoff short: someone needs billing now
                live.current.filterNotNull().first()
            }
            call(connection, purchase.token)
        }
        return when (call) {
            null -> {
                diagnostics.log(LogPriority.WARN) { "acknowledgement of ${purchase.productIds} timed out" }
                Result.TRANSIENT
            }
            // Not a Play answer: a defect in the edge. Retrying won't change it; the next sighting tries again.
            is Call.Threw -> {
                reportPermanent(purchase, sanitized("acknowledgePurchase threw", call.error))
                Result.PERMANENT
            }
            is Call.Answered -> onAnswer(purchase, startSeq, call)
        }
    }

    private fun onAnswer(purchase: Purchase, startSeq: Long, call: Call.Answered): Result {
        val result = call.result
        if (result.outcome == Outcome.OK) {
            diagnostics.log(LogPriority.INFO) { "acknowledged ${purchase.productIds}" }
            return Result.ACKNOWLEDGED
        }
        // For the owner: availability, and a dead connection it may not have heard of.
        inbox.post(PlayInput.ActionFailed(result, startSeq, call.connection.id))
        if (result.killsConnection) live.dead(call.connection)
        return when (result.outcome) {
            Outcome.UNAVAILABLE -> Result.UNAVAILABLE
            Outcome.PERMANENT -> {
                reportPermanent(purchase, IllegalStateException("Play rejected an acknowledgement: code=${result.code}"))
                Result.PERMANENT
            }
            else -> {
                diagnostics.log(LogPriority.WARN) { "acknowledgement of ${purchase.productIds} failed: code=${result.code}" }
                Result.TRANSIENT
            }
        }
    }

    private suspend fun call(connection: Connection, token: String): Call = suspendCancellableCoroutine { cont ->
        // The callback and a throw can race on different threads; the first one answers.
        val answered = AtomicBoolean(false)
        try {
            connection.client.acknowledge(token) { result ->
                if (answered.compareAndSet(false, true)) cont.resume(Call.Answered(result, connection))
            }
        } catch (e: Exception) {
            if (answered.compareAndSet(false, true)) cont.resume(Call.Threw(e))
        }
    }

    /** Before the first attempt: if the process dies during the attempts, the worker still acknowledges in time. */
    private suspend fun armRescue(newestPurchaseMs: Long) {
        try {
            scheduler.armRescue(newestPurchaseMs + WorkManagerAckScheduler.ACK_DEADLINE_MS)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            diagnostics.log(LogPriority.WARN) { "arming the ack rescue was cancelled" }
        } catch (e: Exception) {
            // The net is an extra layer; it never holds back the acknowledgement itself.
            diagnostics.log(LogPriority.WARN) { "arming the ack rescue failed: ${e::class.java.name}" }
        }
    }

    /** Play keeps rejecting these: report once per purchase, and keep trying on later sightings. */
    private fun reportPermanent(purchase: Purchase, error: Exception) {
        if (reportedPermanent.add(purchase.token)) diagnostics.bug(error)
    }

    /** One re-drive at a time: more transient failures join the scheduled one. */
    private fun scheduleRedrive() {
        if (!redrivePending.compareAndSet(false, true)) return
        scope.launch {
            delay(timings.ackRedriveMs)
            redrivePending.set(false)
            inbox.post(PlayInput.AckRedrive)
        }
    }

    private companion object {
        /** The cause's class and stack, not its message or cause chain: those come from code outside the library. */
        fun sanitized(what: String, e: Exception) =
            IllegalStateException("$what: ${e::class.java.name}").apply { stackTrace = e.stackTrace }
    }
}
