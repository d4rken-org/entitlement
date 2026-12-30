package eu.darken.entitlement.play

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.Attempt
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Engine
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.Policy
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.ProviderDriver
import eu.darken.entitlement.core.RecordStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/** The BillingClient boundary. The real one wraps one BillingClient per connection id. */
internal interface PlayEdge {
    /**
     * Start a client for [connId]; report ConnectionUp/ConnectionLost and every onPurchasesUpdated through [post],
     * synchronously from the callback, so the inbox sees them in Play's delivery order.
     */
    fun connect(connId: Long, post: (Input) -> Unit)
    fun disconnect(connId: Long)
    suspend fun queryPurchases(type: ProductType): Pair<PlayResult, List<Purchase>>
    suspend fun acknowledge(purchase: Purchase): PlayResult
}

/** Play's effects: one BillingClient per connection id behind [PlayEdge]. */
internal class PlayDriver(
    private val edge: PlayEdge,
    private val queryTimeoutMs: Long = 30_000L,
) : ProviderDriver<PlayState> {
    override fun run(effect: Effect, state: PlayState, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt): Boolean {
        when (effect) {
            is PlayEffect.Connect -> try {
                edge.connect(effect.connId, post)
            } catch (e: Exception) {
                post(PlayInput.ConnectionLost(effect.connId, PlayResult(Codes.ERROR, "connect threw: $e")))
            }
            is PlayEffect.Disconnect -> edge.disconnect(effect.connId)
            is PlayEffect.StartQueries -> ProductType.entries.forEach { type ->
                scope.launch {
                    // Per type: a hanging query must not swallow its sibling's BILLING_UNAVAILABLE. A throwing edge is a
                    // failed query, so the lookup always finishes.
                    val answer = attempt { withTimeoutOrNull(queryTimeoutMs) { edge.queryPurchases(type) } }
                    val result = when {
                        answer == null -> TypeResult.Failed(PlayResult.timeout("query $type"))
                        answer.first.outcome == Outcome.OK -> TypeResult.Answered(answer.second)
                        else -> TypeResult.Failed(answer.first)
                    }
                    post(PlayInput.QueryDone(effect.lookupId, type, result))
                }
            }
            is PlayEffect.ScheduleReconnect -> scope.launch {
                delay(effect.delayMs)
                post(PlayInput.ReconnectDue(effect.connId))
            }
            is PlayEffect.Acknowledge -> {
                val startSeq = state.seq
                val connId = state.connId
                scope.launch {
                    // One attempt per sighting; the token is released either way, so the next sighting retries.
                    try {
                        val result = attempt { withTimeoutOrNull(queryTimeoutMs) { edge.acknowledge(effect.purchase) } }
                            ?: PlayResult.timeout("ack")
                        if (result.outcome != Outcome.OK) post(PlayInput.ActionFailed(result, startSeq, connId))
                    } finally {
                        post(PlayInput.AckFinished(effect.purchase.token))
                    }
                }
            }
            else -> return false
        }
        return true
    }
}

/** The Play flavor's store: Play adapter plus the policy. Not started: the caller calls [EntitlementStore.start]. */
internal fun playStore(
    scope: CoroutineScope,
    config: EntitlementConfig,
    edge: PlayEdge,
    storage: RecordStorage,
    clock: () -> Long,
    hooks: EntitlementHooks,
    queryTimeoutMs: Long = 30_000L,
    hydrationRetriesMs: List<Long> = listOf(5_000L, 30_000L, 120_000L),
    dispatcher: CoroutineContext = Dispatchers.Default,
): EntitlementStore<PlayState> {
    // Without products every purchase is unknown, and the first complete lookup would end every payer's grace.
    require(config.products.isNotEmpty()) { "The Play flavor needs the products that grant Pro" }
    return EntitlementStore(
        scope,
        Engine(Policy(PolicyCatalog.from(config), Source.PLAY), PlayReducer(config)),
        PlayDriver(edge, queryTimeoutMs),
        storage,
        clock,
        hooks,
        decisionTimeoutMs = config.decisionDeadlineMs,
        firstFrameTimeoutMs = config.firstFrameTimeoutMs,
        hydrationRetriesMs = hydrationRetriesMs,
        dispatcher = dispatcher,
    )
}
