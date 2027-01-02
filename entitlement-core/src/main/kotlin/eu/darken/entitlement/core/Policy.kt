package eu.darken.entitlement.core

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.OwnedPurchase
import eu.darken.entitlement.PendingPayment
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProState
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.Source

/** The last verdict about Pro that survives process death. Only the latest one matters. */
sealed interface Verdict {
    data object None : Verdict

    /** A known Pro product was confirmed at [at]. [productId] picks the grace window. */
    data class Confirmed(val at: Long, val productId: String) : Verdict

    /** A complete answer found no known Pro product at [at]. Ends grace until the next confirmation. */
    data class Absent(val at: Long) : Verdict
}

/**
 * The durable record, written as one unit. [unconfirmedSince] only drives the upgrade screen's grace hint.
 * [everProAt] is the latest confirmation ever, kept through absences: the returning-buyer banner reads it.
 */
data class Record(
    val verdict: Verdict = Verdict.None,
    val unconfirmedSince: Long = 0L,
    val everProAt: Long = 0L,
    /**
     * Whom this history is about, or null for a provider whose history has none. An update for another owner replaces
     * it with an empty record for that owner, so a new installation gets no grace from another one's confirmation.
     */
    val owner: String? = null,
)

/** What a confirmation is worth to the policy: which grace window follows it. */
enum class Kind { SUBSCRIPTION, ONE_TIME, PERMANENT }

/** The policy's product configuration, provider-neutral: which ids grant Pro and how long grace lasts per kind. */
data class PolicyCatalog(
    val kinds: Map<String, Kind>,
    val graceSubMs: Long = 7 * EntitlementConfig.DAY_MS,
    val graceOneTimeMs: Long = 30 * EntitlementConfig.DAY_MS,
    /** The app's products by id, so the screens' purchase lists can name them. */
    val products: Map<String, ProProduct> = emptyMap(),
) {
    fun kindOf(productId: String?): Kind? = productId?.let { kinds[it] }

    /** Unknown or legacy product ids get the subscription window. */
    fun graceMs(productId: String?): Long = when (kindOf(productId)) {
        Kind.PERMANENT -> PERMANENT_MS
        Kind.ONE_TIME -> graceOneTimeMs
        else -> graceSubMs
    }

    fun productOf(productIds: List<String>): ProProduct? = productIds.firstNotNullOfOrNull { products[it] }

    companion object {
        private const val PERMANENT_MS = Long.MAX_VALUE / 4

        fun from(config: EntitlementConfig) = PolicyCatalog(
            kinds = config.products.associate { p ->
                p.id to when (p.type) {
                    ProductType.ONE_TIME -> Kind.ONE_TIME
                    ProductType.SUBSCRIPTION -> Kind.SUBSCRIPTION
                }
            },
            graceSubMs = config.graceSubscriptionMs,
            graceOneTimeMs = config.graceOneTimeMs,
            products = config.products.associateBy { it.id },
        )
    }
}

data class PolicyState(
    val hydrated: Boolean = false,
    /** The stored history couldn't be read at start; a later successful read may still supply it. */
    val hydrationFailed: Boolean = false,
    val record: Record = Record(),
    val recordVersion: Long = 0L,
    val persistedVersion: Long = 0L,
    val persistFailStreak: Int = 0,
    val status: ProviderStatus = ProviderStatus(),
    val lastProState: ProState? = null,
    /** Wall-clock time of the provider's latest ownership answer (Confirmed or Absent), for the daily revalidation. */
    val lastOwnershipCheckAt: Long = 0L,
    /**
     * The stored history is unreadable and may still be read, and nothing in this process has superseded it: its
     * one-time class could still apply to a confirmation that is not complete.
     */
    val storedClassPending: Boolean = false,
    /**
     * A confirmation that was not complete arrived while [storedClassPending]: it can't know whether it would shrink a
     * stored one-time class, so it isn't written until the history is read, given up on, or superseded.
     */
    val heldPartial: Boolean = false,
    /**
     * While the stored history is unreadable, an owner reset replaced a record that wasn't the untouched placeholder:
     * the in-memory record is what the file holds once the writes land, so the history, once read, is discarded. An
     * empty record alone can't tell "reset here" from "not read yet".
     */
    val storedSuperseded: Boolean = false,
) {
    /**
     * [Record.everProAt] once it is known, 0 for none. Null before the history is read, and while it is unreadable
     * unless Pro was confirmed in this process, or [storedSuperseded]: either is newer than anything stored.
     */
    internal val knownEverProAt: Long?
        get() = when {
            !hydrated -> null
            hydrationFailed && !storedSuperseded && record.everProAt == 0L -> null
            else -> record.everProAt
        }
}

/**
 * The Pro rules, once, for every provider: history, grace windows, "a complete no-purchase ends grace",
 * "unavailable is free", the Pro-state history, persistence. It never sees a BillingClient or a record file: only
 * [ProviderUpdate]s.
 */
class Policy(private val catalog: PolicyCatalog, private val source: Source) {

    data class Step(val state: PolicyState, val effects: List<Effect> = emptyList())

    fun reduce(s: PolicyState, input: Input, now: Long): Step {
        val fx = mutableListOf<Effect>()
        val next = when (input) {
            is Input.Hydrated -> if (s.hydrated) {
                s
            } else {
                // The provider starts only once the history is known (or known to be unreadable): no answer races it.
                fx += Effect.StartProvider
                s.copy(
                    hydrated = true,
                    hydrationFailed = input.readFailed,
                    storedClassPending = input.readFailed,
                    record = input.record,
                )
            }
            is Input.HistoryRecovered -> onHistoryRecovered(s, input, fx)
            Input.HistoryUnrecoverable -> release(s.copy(storedClassPending = false), fx)
            is Input.Update -> onUpdate(s, input.update, now, fx)
            // Processes that never come to the foreground live for weeks: re-check daily so a lapsed subscription ends
            // and a live one keeps its confirmation fresh. A check dated after now (the clock was set back) is due too.
            Input.Tick -> {
                if (s.hydrated && now - s.lastOwnershipCheckAt !in 0..<REVALIDATE_MS) fx += Effect.RevalidateProvider
                s
            }
            is Input.PersistDone -> s.copy(
                persistedVersion = maxOf(s.persistedVersion, input.version),
                persistFailStreak = 0,
            )
            is Input.PersistFailed -> onPersistFailed(s, input, fx)
            Input.PersistRetryDue -> {
                if (s.persistedVersion < s.recordVersion) fx += Effect.Persist(s.record, s.recordVersion)
                s
            }
            else -> s
        }
        return Step(next, fx)
    }

    private fun onUpdate(s: PolicyState, update: ProviderUpdate, now: Long, fx: MutableList<Effect>): PolicyState {
        var before = s
        var next = s.copy(status = update.status)
        if (update.owner != null && update.owner != s.record.owner) {
            val reset = Record(owner = update.owner)
            next = next.copy(record = reset, lastOwnershipCheckAt = 0L)
            if (s.hydrationFailed && s.record.verdict == Verdict.None && s.record.owner == null) {
                // Unread history that nothing in this process replaced may be this owner's own: the placeholder takes
                // the owner without a write, so the retried read still finds it. Only the first owner: after B, A's
                // return starts empty, as it would have with the history read.
                before = s.copy(record = reset)
            } else if (s.hydrationFailed) {
                // Written, and the stored history no longer applies. A held partial confirmation was the replaced owner's.
                next = next.copy(storedSuperseded = true, storedClassPending = false, heldPartial = false)
            }
        }
        val answer = update.answer ?: return persistIfDirty(before, next, fx)
        next = when (answer) {
            is ProviderAnswer.Confirmed -> confirm(next, answer, now).copy(
                lastOwnershipCheckAt = now,
                // Only an answer that can't shrink a class may be held; a complete one supersedes whatever is on disk.
                storedClassPending = next.storedClassPending && !answer.complete,
                heldPartial = !answer.complete && next.storedClassPending,
            )
            ProviderAnswer.Absent -> next.copy(
                record = next.record.copy(verdict = Verdict.Absent(now)),
                lastOwnershipCheckAt = now,
                storedClassPending = false,
                heldPartial = false,
            )
            // The grace-hint clock starts only when ownership isn't live: an offer lookup failing next to a current
            // purchase is no unconfirmed episode.
            ProviderAnswer.TemporaryFailure, ProviderAnswer.Unavailable ->
                if (update.status.liveProducts.isEmpty()) noteUnconfirmed(next, now) else next
        }
        next = persistIfDirty(before, next, fx)
        return recordProState(next, now, fx, completeAbsence = answer == ProviderAnswer.Absent)
    }

    /** Ends a hold: writes what is in memory now. */
    private fun release(s: PolicyState, fx: MutableList<Effect>): PolicyState {
        if (!s.heldPartial) return s
        val version = s.recordVersion + 1
        fx += Effect.Persist(s.record, version)
        return s.copy(heldPartial = false, recordVersion = version)
    }

    private fun onHistoryRecovered(s: PolicyState, input: Input.HistoryRecovered, fx: MutableList<Effect>): PolicyState {
        if (!s.hydrationFailed) return s
        // Installation A's history read back while B reports, or one a reset here superseded: what is in memory is the
        // history, and it is known now. Written over the stored one: a placeholder's reset wasn't written, and another
        // reset's write may not have landed.
        if (s.storedSuperseded || (s.record.owner != null && input.record.owner != s.record.owner)) {
            val version = s.recordVersion + 1
            fx += Effect.Persist(s.record, version)
            return s.copy(
                hydrationFailed = false,
                storedClassPending = false,
                heldPartial = false,
                storedSuperseded = false,
                recordVersion = version,
            )
        }
        // A verdict the provider gave in this process is newer than anything on disk; otherwise the recovered one applies.
        val fresh = s.record.verdict == Verdict.None
        var verdict = if (fresh) input.record.verdict else s.record.verdict
        // A held partial confirmation keeps its time, but a stored one-time class survives it, as if it had been read.
        val stored = input.record.verdict as? Verdict.Confirmed
        if (s.heldPartial && verdict is Verdict.Confirmed && stored != null &&
            catalog.kindOf(stored.productId) == Kind.ONE_TIME && catalog.kindOf(verdict.productId) != Kind.ONE_TIME
        ) {
            verdict = verdict.copy(productId = stored.productId)
        }
        val next = s.copy(
            hydrationFailed = false,
            storedClassPending = false,
            record = Record(
                verdict = verdict,
                unconfirmedSince = if (fresh) input.record.unconfirmedSince else s.record.unconfirmedSince,
                // A confirmation in this process is the latest, even against a stored one dated after it.
                everProAt = s.record.everProAt.takeIf { it > 0L } ?: input.record.everProAt,
                owner = s.record.owner ?: input.record.owner,
            ),
        )
        return if (s.heldPartial) release(next.copy(heldPartial = true), fx) else persistIfDirty(s, next, fx)
    }

    private fun confirm(s: PolicyState, answer: ProviderAnswer.Confirmed, now: Long): PolicyState {
        // The one-time purchase wins: its 30-day window is the one to keep.
        val picked = answer.productIds.firstOrNull { catalog.kindOf(it) == Kind.ONE_TIME } ?: answer.productIds.first()
        val stored = s.record.verdict as? Verdict.Confirmed
        // An answer that is not complete proves what it contains, not that the one-time purchase is gone: it must not
        // shrink a stored 30-day class to the 7-day one.
        val productId = if (
            !answer.complete && stored != null &&
            catalog.kindOf(stored.productId) == Kind.ONE_TIME && catalog.kindOf(picked) != Kind.ONE_TIME
        ) {
            stored.productId
        } else {
            picked
        }
        return s.copy(
            record = s.record.copy(verdict = Verdict.Confirmed(now, productId), unconfirmedSince = 0L, everProAt = now),
        )
    }

    private fun noteUnconfirmed(s: PolicyState, now: Long): PolicyState {
        val v = s.record.verdict as? Verdict.Confirmed ?: return s
        // A permanent unlock has no grace to hint at.
        if (catalog.kindOf(v.productId) == Kind.PERMANENT) return s
        val since = now - v.at
        if (since <= 0 || since >= catalog.graceMs(v.productId)) return s
        if (s.record.unconfirmedSince in v.at..now) return s
        return s.copy(record = s.record.copy(unconfirmedSince = now))
    }

    private fun persistIfDirty(before: PolicyState, after: PolicyState, fx: MutableList<Effect>): PolicyState {
        if (after.heldPartial) return after
        // A released hold was never written, even if the record it ends with looks the same.
        if (after.record == before.record && !before.heldPartial) return after
        val version = after.recordVersion + 1
        fx += Effect.Persist(after.record, version)
        return after.copy(recordVersion = version)
    }

    private fun onPersistFailed(s: PolicyState, input: Input.PersistFailed, fx: MutableList<Effect>): PolicyState {
        // A newer record is already on its way; its own write covers this one.
        if (input.version < s.recordVersion || s.persistedVersion >= input.version) return s
        val streak = s.persistFailStreak + 1
        fx += Effect.SchedulePersistRetry(
            minOf(PERSIST_RETRY_BASE_MS shl (streak - 1).coerceAtMost(8), PERSIST_RETRY_MAX_MS),
        )
        return s.copy(persistFailStreak = streak)
    }

    private fun recordProState(s: PolicyState, now: Long, fx: MutableList<Effect>, completeAbsence: Boolean): PolicyState {
        val e = derive(s, now).entitlement
        val proState = when {
            e is Entitlement.Pro && e.basis is ProBasis.Grace -> ProState.GRACE
            e is Entitlement.Pro -> ProState.PURCHASED
            completeAbsence -> ProState.FREE
            else -> return s
        }
        if (proState == s.lastProState) return s
        fx += Effect.RecordProState(proState)
        return s.copy(lastProState = proState)
    }

    fun derive(s: PolicyState, now: Long): EntitlementView {
        val st = s.status
        val verdict = s.record.verdict
        val entitlement = when {
            !s.hydrated || !st.localReady -> Entitlement.Free(FreeBasis.Loading)
            st.liveProducts.isNotEmpty() -> if (st.liveProducts.all { catalog.kindOf(it) == Kind.PERMANENT }) {
                Entitlement.Pro(ProBasis.Unlocked)
            } else {
                Entitlement.Pro(ProBasis.Confirmed(st.liveProducts))
            }
            st.unavailable -> Entitlement.Free(FreeBasis.Unavailable)
            st.liveAbsent -> Entitlement.Free(FreeBasis.ConfirmedAbsent)
            verdict is Verdict.Confirmed && catalog.kindOf(verdict.productId) == Kind.PERMANENT ->
                Entitlement.Pro(ProBasis.Unlocked)
            // A confirmation dated after now (a clock set back, a restored or edited file) grants no grace.
            verdict is Verdict.Confirmed && now - verdict.at in 0..<catalog.graceMs(verdict.productId) ->
                Entitlement.Pro(ProBasis.Grace(untilMs = verdict.at + catalog.graceMs(verdict.productId)))
            verdict is Verdict.Absent -> Entitlement.Free(FreeBasis.ConfirmedAbsent)
            verdict is Verdict.Confirmed -> Entitlement.Free(FreeBasis.HistoryExpired)
            else -> Entitlement.Free(FreeBasis.NoHistory)
        }
        // Free only because the confirmation is dated after now: no history a gate may deny on.
        val notYet = graceStartsAt(s, now) != null
        return EntitlementView(
            entitlement = entitlement,
            settled = st.settled,
            historyKnown = s.hydrated && (!s.hydrationFailed || verdict != Verdict.None || s.storedSuperseded) && !notYet,
            owned = st.owned.map {
                OwnedPurchase(it.productIds, catalog.productOf(it.productIds), it.since, it.autoRenewing, it.acknowledged)
            },
            pending = st.pending.map { PendingPayment(it.productIds, catalog.productOf(it.productIds)) },
            upgradedAtMs = st.upgradedAt,
            everProAtMs = s.record.everProAt.takeIf { it > 0L },
            graceHintSinceMs = s.record.unconfirmedSince.takeIf { it > 0L },
            source = source,
        )
    }

    /**
     * When a confirmation dated after [now] starts its grace window, if nothing else decides the answer: [derive]
     * changes then without an input. Until then the answer is Free only because of that date.
     */
    fun graceStartsAt(s: PolicyState, now: Long): Long? {
        val v = s.record.verdict as? Verdict.Confirmed ?: return null
        val st = s.status
        if (!s.hydrated || !st.localReady || st.liveProducts.isNotEmpty() || st.unavailable || st.liveAbsent) return null
        if (catalog.kindOf(v.productId) == Kind.PERMANENT || catalog.graceMs(v.productId) <= 0L) return null
        return v.at.takeIf { it > now }
    }

    companion object {
        private const val PERSIST_RETRY_BASE_MS = 1_000L
        private const val PERSIST_RETRY_MAX_MS = 60_000L
        const val REVALIDATE_MS = 24 * 60 * 60 * 1000L
    }
}
