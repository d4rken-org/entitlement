package eu.darken.entitlement.play

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.Offer
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.OutwardEvent
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderAnswer
import eu.darken.entitlement.core.ProviderReducer
import eu.darken.entitlement.core.ProviderReply
import eu.darken.entitlement.core.ProviderStatus
import eu.darken.entitlement.core.ProviderStep
import eu.darken.entitlement.core.ProviderUpdate

/** Play's inputs: BillingClient callbacks and results of the driver's calls. */
internal sealed interface PlayInput : Input {
    data class ConnectionUp(val connId: Long) : PlayInput
    data class ConnectionLost(val connId: Long, val result: PlayResult) : PlayInput
    data class QueryDone(val lookupId: Long, val type: ProductType, val result: TypeResult) : PlayInput
    data class PurchasesUpdated(val result: PlayResult, val purchases: List<Purchase>) : PlayInput
    /** A non-query call (ack, product details, launch) on connection [connId], started at [startSeq], came back non-OK. */
    data class ActionFailed(val result: PlayResult, val startSeq: Long, val connId: Long) : PlayInput
    /** The acknowledgement of [token] ended; [acknowledged] if Play confirmed it. */
    data class AckFinished(val token: String, val acknowledged: Boolean = false) : PlayInput {
        override fun toString() = "AckFinished(acknowledged=$acknowledged)"
    }

    /** launchBillingFlow for [launch] returned [result]. A non-OK [result] also counts like [ActionFailed]. */
    data class LaunchReturned(val launch: SheetLaunch, val result: PlayResult, val startSeq: Long, val connId: Long) : PlayInput

    /** Re-run acknowledgements that ended without success, without waiting for a fresh sighting. */
    data object AckRedrive : PlayInput
    /** Someone wants billing now: cut a pending reconnect backoff short. */
    data object Demand : PlayInput
    data class ReconnectDue(val connId: Long) : PlayInput
}

internal sealed interface PlayEffect : Effect {
    data class Connect(val connId: Long) : PlayEffect
    data class Disconnect(val connId: Long) : PlayEffect
    data class StartQueries(val lookupId: Long) : PlayEffect
    data class ScheduleReconnect(val connId: Long, val delayMs: Long) : PlayEffect
    /** [rescueFromMs]: the newest purchase time of this sighting, so the safety net's deadline covers all of it. */
    data class Acknowledge(val purchase: Purchase, val rescueFromMs: Long = purchase.purchaseTime) : PlayEffect
    /**
     * How a payment attempt ended (non-OK onPurchasesUpdated), for the purchase flow. Not an entitlement fact. [launch]:
     * the open sheet's, else [PlayState.lastSheet].
     */
    data class PurchaseFlowResult(
        val result: PlayResult,
        val launch: SheetLaunch? = null,
        /** ITEM_ALREADY_OWNED whose silent lookup didn't find the product: why. */
        val unreconciled: BillingFailure? = null,
    ) : PlayEffect, OutwardEvent

    /** [PlayState.reconciling] changed, for the purchase flow's busy state. */
    data class Reconciling(val product: ProProduct?) : PlayEffect
}

internal sealed interface TypeResult {
    data class Answered(val purchases: List<Purchase>) : TypeResult
    data class Failed(val result: PlayResult) : TypeResult
}

/** One call of the purchase flow's launch. */
internal data class SheetLaunch(val id: Long, val product: ProProduct, val offer: Offer?)

/** What an ack sweep over a lookup's commit has to acknowledge. */
internal data class AckCandidates(val seq: Long, val purchases: List<Purchase>)

/** Carried in a lookup's reply ([ProviderReply.detail]): the product types that answered, and the ack candidates. */
internal data class LookupDetail(val answered: Set<ProductType>, val unacknowledged: AckCandidates)

internal data class EventEntry(val purchase: Purchase, val seq: Long, val type: ProductType?)

internal data class Lookup(
    val id: Long,
    val connId: Long,
    val startSeq: Long,
    val initial: Boolean,
    val results: Map<ProductType, TypeResult> = emptyMap(),
    val waiters: List<Long> = emptyList(),
)

/** The latest finished lookup: which product types answered, and why the others didn't. */
internal data class LastLookup(
    val connId: Long,
    val startSeq: Long,
    val answered: Set<ProductType>,
    val failure: PlayResult?,
) {
    val isComplete: Boolean get() = answered.size == ProductType.entries.size
}

/** Play's own state: connection, lookups, purchase events, acknowledgements. No Pro rules live here. */
internal data class PlayState(
    val seq: Long = 0L,
    val started: Boolean = false,
    val connId: Long = 0L,
    val connUp: Boolean = false,
    val upSinceSeq: Long = 0L,
    val failStreak: Int = 0,
    val reconnectPending: Boolean = false,
    /**
     * A call waited for a connection while an attempt was running: if that attempt fails, the next one starts without
     * the backoff, once. Kept if the caller stops waiting meanwhile; that costs one attempt.
     */
    val demandWhileConnecting: Boolean = false,
    val snapshots: Map<ProductType, List<Purchase>> = emptyMap(),
    val events: List<EventEntry> = emptyList(),
    val lastLookup: LastLookup? = null,
    val lookup: Lookup? = null,
    val nextLookupId: Long = 1L,
    val queuedRequests: List<Long> = emptyList(),
    val unavailable: Boolean = false,
    /** Seq of the lookup or connection result that last decided [unavailable]. Older calls can't override it. */
    val availabilitySeq: Long = 0L,
    /** A Play round trip finished (answer or failure) in this process. */
    val settled: Boolean = false,
    val ackInFlight: Set<String> = emptySet(),
    /** Tokens Play confirmed acknowledging in this process. Only a re-drive skips them; a fresh sighting re-acks. */
    val ackedTokens: Set<String> = emptySet(),
    /** The latest launch whose sheet opened and hasn't ended yet. */
    val openSheet: SheetLaunch? = null,
    /** The latest launch whose sheet opened, ended or not: Play can call back for a sheet after it ended. */
    val lastSheet: SheetLaunch? = null,
    /** The product of a sheet Play ended with "already owned", while the silent lookup for it waits or runs. */
    val reconciling: ProProduct? = null,
    /**
     * Sheet endings with "already owned", held until the silent lookup for them answers: then they report its result.
     * Endings that arrive meanwhile wait behind them, in order.
     */
    val alreadyOwned: List<PlayEffect.PurchaseFlowResult> = emptyList(),
    /** The code launchBillingFlow last returned as a failure, until its echo on the purchases listener arrives. */
    val launchEcho: Int? = null,
)

/**
 * The Play adapter's pure part. It turns BillingClient callbacks into [ProviderAnswer]s for the policy core and keeps
 * Play's quirks to itself: two product types queried separately, purchase events racing queries, connection ids,
 * acknowledgements.
 */
internal class PlayReducer(config: EntitlementConfig) : ProviderReducer<PlayState> {

    /** Which of Play's two product types each known Pro product is. */
    private val types: Map<String, ProductType> = config.products.associate { it.id to it.type }

    private fun typeOf(productId: String): ProductType? = types[productId]

    private fun typeOf(purchase: Purchase): ProductType? = purchase.productIds.firstNotNullOfOrNull { types[it] }

    private fun isKnown(purchase: Purchase): Boolean = typeOf(purchase) != null

    private class Out {
        val fx = mutableListOf<Effect>()
        val updates = mutableListOf<ProviderUpdate>()
        val replies = mutableListOf<ProviderReply>()
    }

    override fun initial() = PlayState()

    override fun reduce(state: PlayState, input: Input, now: Long): ProviderStep<PlayState> {
        val s = state.copy(seq = state.seq + 1)
        val o = Out()
        val next = when (input) {
            Input.Start -> if (s.started) s else connect(s.copy(started = true), o)
            is PlayInput.ConnectionUp -> onConnectionUp(s, input, o)
            is PlayInput.ConnectionLost -> onConnectionLost(s, input.connId, input.result, o)
            is PlayInput.QueryDone -> onQueryDone(s, input, o)
            is PlayInput.PurchasesUpdated -> onPurchasesUpdated(s, input, o)
            is PlayInput.ActionFailed -> onActionFailed(s, input, o)
            is PlayInput.LaunchReturned -> onLaunchReturned(s, input, o)
            is PlayInput.AckFinished -> s.copy(
                ackInFlight = s.ackInFlight - input.token,
                ackedTokens = if (input.acknowledged) s.ackedTokens + input.token else s.ackedTokens,
            )
            PlayInput.AckRedrive ->
                acknowledge(s, retainedPurchases(s).filter { it.token !in s.ackedTokens }, o)
            is Input.RefreshRequested -> onRefreshRequested(s, input.requestId, o)
            is Input.RefreshCancelled -> s.copy(
                queuedRequests = s.queuedRequests - input.requestId,
                lookup = s.lookup?.let { it.copy(waiters = it.waiters - input.requestId) },
            )
            PlayInput.Demand -> onDemand(s, o, remember = true)
            Input.Foreground -> onForeground(s, o)
            // Only the timer of the latest failure counts: an older one must not cut the current backoff short.
            is PlayInput.ReconnectDue -> if (s.reconnectPending && input.connId == s.connId) connect(s, o) else s
            else -> state
        }
        return ProviderStep(settleReconciling(state, next, o), o.updates, o.fx, o.replies)
    }

    /** After a reducer failure (a bug): drop the lookup, answer its waiters, reconnect. Events stay. */
    override fun recover(state: PlayState, now: Long): ProviderStep<PlayState> {
        val o = Out()
        val s = state.copy(seq = state.seq + 1)
        val abandoned = s.lookup
        var next = s.copy(lookup = null)
        if (next.connUp) next = markLost(next, PlayResult(Codes.ERROR, "reducer failure"), o)
        abandoned?.waiters?.forEach { o.replies += ProviderReply(it, false, null) }
        return ProviderStep(settleReconciling(state, next, o), o.updates, o.fx, o.replies)
    }

    /** Checked after every step: whichever path answered the last internal request ends [PlayState.reconciling]. */
    private fun settleReconciling(before: PlayState, after: PlayState, o: Out): PlayState {
        val waiting = INTERNAL_REQUEST in after.queuedRequests ||
            after.lookup?.waiters?.contains(INTERNAL_REQUEST) == true
        var next = if (after.reconciling != null && !waiting) after.copy(reconciling = null) else after
        // First in the step: the outcome it sends can wake a collector that reads busy at once.
        if (next.reconciling != before.reconciling) o.fx.add(0, PlayEffect.Reconciling(next.reconciling))
        if (next.alreadyOwned.isNotEmpty() && !waiting) {
            val replies = o.replies.filter { it.requestId == INTERNAL_REQUEST }
            next.alreadyOwned.forEach { ending ->
                o.fx += if (ending.result.outcome == Outcome.ALREADY_OWNED) {
                    ending.copy(unreconciled = unreconciled(ending.launch?.product, replies, next))
                } else {
                    ending
                }
            }
            next = next.copy(alreadyOwned = emptyList())
        }
        return next
    }

    /**
     * Why the silent lookup after "already owned" didn't find [target] (any known product without a sheet), or null if it
     * did, owned or pending. Like [alreadyOwnedResult] for a launch: a complete answer without it is a mismatch (another
     * Google account, typically). [replies]: usually one; a running lookup and a queued one cut short by the same lost
     * connection answer together, and then any that found it counts. None: nothing known, the views tell.
     */
    private fun unreconciled(target: ProProduct?, replies: List<ProviderReply>, s: PlayState): BillingFailure? {
        if (replies.isEmpty()) return null
        // What the views show too: owned now, or a pending payment.
        val shown = currentPurchases(s).filter { it.isOwned } + retainedPurchases(s).filter { it.state == PurchaseState.PENDING }
        val seen = replies.flatMap { it.confirmedProducts + it.pendingProducts } + knownIds(shown)
        val found = if (target == null) seen.isNotEmpty() else target.id in seen
        return when {
            found -> null
            replies.any { it.isComplete } -> BillingFailure.OwnershipMismatch
            else -> replies.firstNotNullOfOrNull { it.failure }.toBillingFailure()
        }
    }

    private fun report(s: PlayState, answer: ProviderAnswer?, o: Out) {
        o.updates += ProviderUpdate(answer, status(s))
    }

    // ---- lifecycle ----

    private fun connect(s: PlayState, o: Out): PlayState {
        val id = s.connId + 1
        o.fx += PlayEffect.Connect(id)
        return s.copy(connId = id, connUp = false, reconnectPending = false)
    }

    private fun onConnectionUp(s: PlayState, input: PlayInput.ConnectionUp, o: Out): PlayState {
        // A late setup success for an attempt that already failed doesn't revive it; the backoff decides.
        if (input.connId != s.connId || s.connUp || s.reconnectPending) return s
        val up = s.copy(connUp = true, upSinceSeq = s.seq, demandWhileConnecting = false)
        return startLookup(up, initial = true, waiters = up.queuedRequests, o).copy(queuedRequests = emptyList())
    }

    private fun onConnectionLost(s: PlayState, connId: Long, result: PlayResult, o: Out): PlayState {
        // Lost once is enough: the edge and a failed call can both report the same death.
        if (connId != s.connId || s.reconnectPending) return s
        val lookup = s.lookup
        if (lookup != null) {
            // What already arrived is evidence: commit it, and count what is missing as failed by the disconnect.
            val missing = ProductType.entries.filterNot { it in lookup.results }.associateWith { TypeResult.Failed(result) }
            return finishLookup(s.copy(lookup = null), lookup.copy(results = lookup.results + missing), o, result)
        }
        return markLost(s, result, o)
    }

    /** The connection is gone because of [decisive]: availability from its class, then back off and reconnect. */
    private fun markLost(s: PlayState, decisive: PlayResult, o: Out): PlayState {
        o.fx += PlayEffect.Disconnect(s.connId)
        val streak = s.failStreak + 1
        var next = s.copy(
            connUp = false,
            failStreak = streak,
            reconnectPending = true,
            // The latest failure decides: BILLING_UNAVAILABLE sets it, any other failure clears it.
            unavailable = decisive.outcome == Outcome.UNAVAILABLE,
            availabilitySeq = s.seq,
            settled = true,
        )
        // After this step's replies: a waiting Restore hears of this failure before the next client is built.
        o.fx += PlayEffect.ScheduleReconnect(s.connId, if (s.demandWhileConnecting) 0L else backoffMs(streak))
        report(next, if (next.unavailable) ProviderAnswer.Unavailable else ProviderAnswer.TemporaryFailure, o)
        // Requests waiting for a connection get this failure now, not a timeout: a device without Play billing answers
        // a Restore with "unavailable" at once. A caller who still wants a fresh answer asks again.
        if (next.queuedRequests.isNotEmpty()) {
            next.queuedRequests.forEach { o.replies += ProviderReply(it, false, decisive.toFailure()) }
            next = next.copy(queuedRequests = emptyList())
        }
        return next.copy(demandWhileConnecting = false)
    }

    /**
     * Cuts a pending backoff short. [remember]: a call is waiting for the connection, so an attempt that is still
     * running and fails skips its backoff too. A refresh isn't remembered: it gets that failure as its answer.
     */
    private fun onDemand(s: PlayState, o: Out, remember: Boolean = false): PlayState = when {
        !s.started || s.connUp -> s
        s.reconnectPending -> connect(s, o)
        remember -> s.copy(demandWhileConnecting = true)
        else -> s
    }

    // ---- lookups ----

    private fun onRefreshRequested(s: PlayState, requestId: Long, o: Out): PlayState = when {
        // Served by the NEXT lookup: one that started before the request may predate what the caller wants to see.
        s.lookup != null || !s.connUp -> onDemand(s.copy(queuedRequests = s.queuedRequests + requestId), o)
        else -> startLookup(s, initial = false, waiters = listOf(requestId), o)
    }

    private fun onForeground(s: PlayState, o: Out): PlayState = when {
        !s.started -> s
        // A running lookup is fresh enough for a revalidation; unlike Restore, coming back doesn't need a newer one.
        s.lookup != null -> s
        !s.connUp -> onDemand(s, o)
        else -> startLookup(s, initial = false, waiters = emptyList(), o)
    }

    private fun startLookup(s: PlayState, initial: Boolean, waiters: List<Long>, o: Out): PlayState {
        val lookup = Lookup(s.nextLookupId, s.connId, startSeq = s.seq, initial = initial, waiters = waiters)
        o.fx += PlayEffect.StartQueries(lookup.id)
        return s.copy(lookup = lookup, nextLookupId = s.nextLookupId + 1)
    }

    private fun onQueryDone(s: PlayState, input: PlayInput.QueryDone, o: Out): PlayState {
        val lookup = s.lookup?.takeIf { it.id == input.lookupId } ?: return s // stale or abandoned
        val updated = lookup.copy(results = lookup.results + (input.type to input.result))
        if (updated.results.size < ProductType.entries.size) return s.copy(lookup = updated)
        return finishLookup(s.copy(lookup = null), updated, o, lostWith = null)
    }

    private fun finishLookup(s: PlayState, lookup: Lookup, o: Out, lostWith: PlayResult?): PlayState {
        val answered = lookup.results.filterValues { it is TypeResult.Answered }
            .mapValues { (_, r) -> (r as TypeResult.Answered).purchases.filter { it.state != PurchaseState.OTHER } }
        val failures = lookup.results.values.filterIsInstance<TypeResult.Failed>().map { it.result }
        // Checked over ALL failures, not one representative: either half can carry the definitive or the fatal one.
        val unavailableFailure = failures.firstOrNull { it.outcome == Outcome.UNAVAILABLE }
        val fatalFailure = failures.firstOrNull { it.killsConnection }
        val failure = unavailableFailure ?: fatalFailure ?: failures.firstOrNull()
        val complete = answered.size == ProductType.entries.size

        var next = s.copy(
            snapshots = s.snapshots + answered,
            // A successful per-type answer supersedes the events it could have seen. Events newer than the lookup's
            // start, and events of a type that failed, survive. Untyped events only fall to a complete answer.
            events = s.events.filterNot { e ->
                e.seq <= lookup.startSeq && (e.type in answered.keys || (complete && e.type == null))
            },
            lastLookup = LastLookup(lookup.connId, lookup.startSeq, answered.keys, failure),
            settled = true,
        )

        val eventsSinceStart = next.events.filter { it.seq > lookup.startSeq }
        val confirmedKnown = answered.values.flatten().filter { it.isOwned && isKnown(it) } +
            eventsSinceStart.filter { it.purchase.isOwned && it.type != null }.map { it.purchase }

        next = next.copy(
            unavailable = when {
                unavailableFailure != null && confirmedKnown.isEmpty() -> true
                complete || confirmedKnown.isNotEmpty() -> false
                else -> next.unavailable
            },
            availabilitySeq = if (failure != null || complete || confirmedKnown.isNotEmpty()) s.seq else next.availabilitySeq,
        )

        // A connection's first lookup that learned nothing and had a failing query counts as a failed connection, so
        // the reconnect backoff retries it. Anything owned (raw), a known pending payment or a confirming event keeps it.
        val current = currentPurchases(next)
        val learnedNothing = failure != null && current.none { it.isOwned } &&
            current.none { it.state == PurchaseState.PENDING && isKnown(it) }
        val failedInitial = lookup.initial && learnedNothing
        val losing = lostWith != null || fatalFailure != null || failedInitial
        if (!losing && lookup.initial) {
            // An established connection ends an earlier "unavailable" unless this lookup said it again.
            next = next.copy(failStreak = 0, unavailable = next.unavailable && unavailableFailure != null, availabilitySeq = s.seq)
        }

        // The one absence rule: a complete answer without a KNOWN Pro purchase, racing known events counted. Unknown
        // products are listed (they still bill) but decide like an empty answer.
        val confirmedIds = knownIds(confirmedKnown)
        val answer = when {
            confirmedKnown.isNotEmpty() -> ProviderAnswer.Confirmed(confirmedIds, complete)
            complete -> ProviderAnswer.Absent
            next.unavailable -> ProviderAnswer.Unavailable
            else -> ProviderAnswer.TemporaryFailure
        }
        report(next, answer, o)
        next = acknowledge(next, answered.values.flatten(), o)

        if (losing) {
            val decisive = unavailableFailure?.takeIf { confirmedKnown.isEmpty() } ?: lostWith ?: fatalFailure ?: failure!!
            next = markLost(next, decisive, o)
        }
        if (next.connUp && next.lookup == null && next.queuedRequests.isNotEmpty()) {
            next = startLookup(next, initial = false, waiters = next.queuedRequests, o).copy(queuedRequests = emptyList())
        }
        // The lookup's own evidence travels with the reply: Restore reports what it found even if the connection
        // dropped right after and the view already shows grace.
        val pendingIds = knownIds(answered.values.flatten().filter { it.state == PurchaseState.PENDING })
        // What the ack sweep must acknowledge for this commit: every owned, unacknowledged purchase the lookup saw.
        val unacknowledged = AckCandidates(
            seq = s.seq,
            purchases = (answered.values.flatten() + eventsSinceStart.map { it.purchase })
                .filter { it.isOwned && !it.acknowledged }
                .distinctBy { it.token },
        )
        val detail = LookupDetail(answered.keys, unacknowledged)
        lookup.waiters.forEach {
            o.replies += ProviderReply(it, complete, failure?.toFailure(), confirmedIds, pendingIds, detail)
        }
        return next
    }

    private fun knownIds(purchases: List<Purchase>): List<String> =
        purchases.flatMap { p -> p.productIds.filter { typeOf(it) != null } }.distinct()

    // ---- purchase events and other calls ----

    private fun onPurchasesUpdated(s: PlayState, input: PlayInput.PurchasesUpdated, o: Out): PlayState {
        if (input.result.outcome != Outcome.OK) {
            // PBL 8.3's launchBillingFlow also hands a failure it returns to the purchases listener; LaunchReturned
            // carried it already (PurchaseFlowTest: the echo).
            if (input.result.code == s.launchEcho) return s.copy(launchEcho = null)
            // A non-OK purchase callback reports how one payment attempt ended, not what the user owns or whether
            // billing works here: BILLING_UNAVAILABLE in it ("can't charge this payment method") leaves availability
            // alone. A BILLING_UNAVAILABLE returned by launchBillingFlow itself arrives as LaunchReturned and counts.
            // Play supplies no launch id. Attribute the callback to the open sheet, or the latest sheet that opened if
            // it has already ended. This is not proof of the callback's origin.
            val sheet = s.openSheet ?: s.lastSheet
            val ending = PlayEffect.PurchaseFlowResult(input.result, sheet)
            val ended = s.copy(openSheet = null)
            if (input.result.outcome != Outcome.ALREADY_OWNED) {
                // Behind a held ending, in order: an app that takes a launch's first outcome must get the held one.
                if (ended.alreadyOwned.isNotEmpty()) return ended.copy(alreadyOwned = ended.alreadyOwned + ending)
                return ended.also { o.fx += ending }
            }
            // Async ITEM_ALREADY_OWNED after the sheet opened: reconcile silently with a fresh lookup, busy meanwhile.
            // The ending waits for that lookup, so the app hears whether it found the product.
            val reconciling = ended.copy(reconciling = sheet?.product, alreadyOwned = ended.alreadyOwned + ending)
            return onRefreshRequested(reconciling, INTERNAL_REQUEST, o)
        }
        // Events are facts whatever connection delivered them: never dropped because a connection ended.
        val relevant = input.purchases.filter { it.state != PurchaseState.OTHER }
        // One sheet, one ending: its purchase arriving ends it too.
        val sheet = s.openSheet
        val sheetEnded = sheet != null && relevant.any { sheet.product.id in it.productIds }
        val next = s.copy(
            events = s.events + relevant.map { EventEntry(it, s.seq, typeOf(it)) },
            openSheet = if (sheetEnded) null else sheet,
        )
        val confirmed = relevant.filter { it.isOwned && isKnown(it) }
        report(next, if (confirmed.isNotEmpty()) ProviderAnswer.Confirmed(knownIds(confirmed), complete = false) else null, o)
        return acknowledge(next, relevant, o)
    }

    private fun onActionFailed(s: PlayState, input: PlayInput.ActionFailed, o: Out): PlayState {
        // Ordered by when the call started, not when it returned: a slow call that began before a newer lookup
        // decided availability must not overrule it.
        val next = if (input.result.outcome == Outcome.UNAVAILABLE && input.startSeq >= s.availabilitySeq) {
            // A status change, not an ownership answer: it must not start the grace-hint clock or count as a check.
            s.copy(unavailable = true, availabilitySeq = s.seq).also { report(it, null, o) }
        } else {
            s
        }
        // Only the connection the call ran on can be declared dead by it, never its replacement.
        return if (input.result.killsConnection && input.connId == next.connId && next.connUp) {
            onConnectionLost(next, next.connId, input.result, o)
        } else {
            next
        }
    }

    private fun onLaunchReturned(s: PlayState, input: PlayInput.LaunchReturned, o: Out): PlayState {
        // A new launch ends the wait for an older launch's echo: one that never came must not swallow this sheet's ending.
        if (input.result.outcome == Outcome.OK) {
            return s.copy(openSheet = input.launch, lastSheet = input.launch, launchEcho = null)
        }
        val marked = s.copy(launchEcho = input.result.code)
        return onActionFailed(marked, PlayInput.ActionFailed(input.result, input.startSeq, input.connId), o)
    }

    private fun acknowledge(s: PlayState, seen: List<Purchase>, o: Out): PlayState {
        // Re-fires on every fresh sighting of an unacknowledged purchase: Purchase.isAcknowledged stays stale until a
        // requery, and re-acking is a no-op at Play.
        val unacknowledged = seen.filter { it.isOwned && !it.acknowledged }
        // Over the whole sighting, those still in flight included: their own rescue may not have been armed.
        val newest = unacknowledged.maxOfOrNull { it.purchaseTime } ?: 0L
        val need = unacknowledged.filter { it.token !in s.ackInFlight }.distinctBy { it.token }
        need.forEach { o.fx += PlayEffect.Acknowledge(it, rescueFromMs = newest) }
        return s.copy(ackInFlight = s.ackInFlight + need.map { it.token })
    }

    // ---- what Play vouches for ----

    private fun merge(byToken: LinkedHashMap<String, Purchase>, p: Purchase) {
        // Newer data wins, except that a purchase never goes back from PURCHASED to PENDING: a pending event that
        // raced a query which already saw the completed payment must not hide it.
        val existing = byToken[p.token]
        if (existing?.isOwned == true && p.state == PurchaseState.PENDING) return
        byToken[p.token] = p
    }

    /** Purchases Play vouches for right now: the latest lookup's answered types plus the events since it started. */
    fun currentPurchases(s: PlayState): List<Purchase> {
        if (!s.connUp) return emptyList()
        val last = s.lastLookup?.takeIf { it.connId == s.connId }
        val since = last?.startSeq ?: s.upSinceSeq
        val byToken = LinkedHashMap<String, Purchase>()
        last?.answered?.forEach { type -> s.snapshots[type].orEmpty().forEach { merge(byToken, it) } }
        s.events.filter { it.seq > since }.forEach { merge(byToken, it.purchase) }
        return byToken.values.toList()
    }

    /** Everything still remembered: every type's latest snapshot and every surviving event, current or not. */
    private fun retainedPurchases(s: PlayState): List<Purchase> {
        val byToken = LinkedHashMap<String, Purchase>()
        s.snapshots.values.flatten().forEach { merge(byToken, it) }
        s.events.forEach { merge(byToken, it.purchase) }
        return byToken.values.toList()
    }

    override fun status(state: PlayState): ProviderStatus {
        val owned = currentPurchases(state).filter { it.isOwned }
        val known = owned.filter { isKnown(it) }
        val last = state.lastLookup?.takeIf { it.connId == state.connId && state.connUp }
        return ProviderStatus(
            liveProducts = knownIds(known),
            liveAbsent = known.isEmpty() && last?.isComplete == true,
            unavailable = state.unavailable,
            settled = state.settled,
            // Newest first, whatever product type each came from.
            owned = owned.sortedByDescending { it.purchaseTime }.map { it.toHolding() },
            // Pending payments come from everything retained (a failed type's snapshot, a dropped connection): the
            // user must keep seeing why the buy buttons are locked. Grants nothing.
            pending = retainedPurchases(state).filter { p ->
                p.state == PurchaseState.PENDING && owned.none { it.token == p.token }
            }.sortedByDescending { it.purchaseTime }.map { it.toHolding() },
            upgradedAt = known.maxOfOrNull { it.purchaseTime },
        )
    }

    companion object {
        const val INTERNAL_REQUEST = 0L
        private const val MAX_BACKOFF_MS = 300_000L

        /** 2s, 8s, 32s, 128s, then 5 min. */
        fun backoffMs(streak: Int): Long = if (streak >= 5) MAX_BACKOFF_MS else 2_000L shl (2 * (streak - 1))
    }
}

private val Purchase.isOwned: Boolean get() = state == PurchaseState.PURCHASED
