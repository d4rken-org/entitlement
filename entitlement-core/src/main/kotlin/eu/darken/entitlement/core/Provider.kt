package eu.darken.entitlement.core

import kotlinx.coroutines.CoroutineScope

/** One of the four answers every provider reduces its world to. */
sealed interface ProviderAnswer {
    /**
     * Known Pro products confirmed now, all of them that this answer saw. [complete]: the answer covered everything,
     * so it may shrink a stored grace class. Which one sets the grace window is the policy's choice, not the provider's.
     */
    data class Confirmed(val productIds: List<String>, val complete: Boolean) : ProviderAnswer {
        init {
            require(productIds.isNotEmpty()) { "Confirmed needs at least one product" }
        }
    }

    /** A complete answer: no known Pro product. */
    data object Absent : ProviderAnswer

    /** No answer this time (timeout, disconnect, network, unreadable record, half an answer). */
    data object TemporaryFailure : ProviderAnswer

    /** The provider can't work on this device (Play's BILLING_UNAVAILABLE). Free even with history. */
    data object Unavailable : ProviderAnswer
}

/** What the provider vouches for right now, for the derivation and the screens. */
data class ProviderStatus(
    /** Known Pro product ids in the provider's current answer. */
    val liveProducts: List<String> = emptyList(),
    /** The provider's current answer is complete and holds no known Pro product. */
    val liveAbsent: Boolean = false,
    val unavailable: Boolean = false,
    /** The provider answered or definitively failed in this process. */
    val settled: Boolean = false,
    /**
     * The provider's local part has been read. False only for a provider whose local state is itself the answer (FOSS's
     * unlock record) until its first read finishes: the view stays Loading, so a first frame waits for it.
     */
    val localReady: Boolean = true,
    val owned: List<Holding> = emptyList(),
    val pending: List<Holding> = emptyList(),
    /** When the user got Pro, as the provider knows it (Play: newest purchase; FOSS: the record's date). */
    val upgradedAt: Long? = null,
)

/**
 * A provider's report: an answer (or none: a status change only) and its status at that moment. The two must agree;
 * the engine checks it ([checkCoherent]).
 */
data class ProviderUpdate(
    val answer: ProviderAnswer?,
    val status: ProviderStatus,
    /** Whom the answer is about (a server's installation); null for a provider whose history has no owner. See [Record.owner]. */
    val owner: String? = null,
) {
    fun checkCoherent() {
        when (answer) {
            ProviderAnswer.Absent -> check(status.liveProducts.isEmpty()) {
                "Absent with live products ${status.liveProducts}"
            }
            ProviderAnswer.Unavailable -> check(status.unavailable && status.liveProducts.isEmpty()) {
                "Unavailable with unavailable=${status.unavailable}, live products ${status.liveProducts}"
            }
            else -> Unit
        }
    }
}

/** What screens may see of something a provider holds. */
data class Holding(
    /** Stable identity within the provider, e.g. Play's purchase token. Left out of [toString]. */
    val id: String,
    val productIds: List<String>,
    val autoRenewing: Boolean = false,
    val since: Long = 0L,
    val acknowledged: Boolean = true,
) {
    override fun toString() =
        "Holding(productIds=$productIds, autoRenewing=$autoRenewing, since=$since, acknowledged=$acknowledged)"
}

enum class Outcome { OK, TEMPORARY, UNAVAILABLE, CANCELLED, ALREADY_OWNED, ITEM_UNAVAILABLE, PERMANENT }

/** Why a provider couldn't answer, classified once at its edge. */
data class ProviderFailure(val outcome: Outcome, val code: Int, val message: String = "")

/** A provider's reply to a request; the engine turns it into a [LookupReport] with the policy's view. */
data class ProviderReply(
    val requestId: Long,
    val isComplete: Boolean,
    val failure: ProviderFailure?,
    val confirmedProducts: List<String> = emptyList(),
    val pendingProducts: List<String> = emptyList(),
    /** A provider-specific answer to a provider-specific request (FOSS: `FossUnlockResult`). */
    val detail: Any? = null,
)

data class ProviderStep<S>(
    val state: S,
    val updates: List<ProviderUpdate> = emptyList(),
    val effects: List<Effect> = emptyList(),
    val replies: List<ProviderReply> = emptyList(),
)

/**
 * The pure part of a provider adapter. It reads only provider inputs, keeps its own state, and reports
 * [ProviderUpdate]s; it never decides Pro.
 */
interface ProviderReducer<S> {
    fun initial(): S
    fun reduce(state: S, input: Input, now: Long): ProviderStep<S>

    /** After [reduce] threw (a bug): get back to a state that answers its waiters and makes progress. */
    fun recover(state: S, now: Long): ProviderStep<S>
    fun status(state: S): ProviderStatus
}

/** Runs a provider's own effects (connections, queries, record reads). Reports back through post. */
interface ProviderDriver<S> {
    /** Returns false if [effect] isn't this provider's. */
    fun run(effect: Effect, state: S, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt): Boolean
}

/** Runs a block; an exception (not cancellation) becomes null and is logged. */
interface Attempt {
    suspend operator fun <T> invoke(block: suspend () -> T): T?
}
