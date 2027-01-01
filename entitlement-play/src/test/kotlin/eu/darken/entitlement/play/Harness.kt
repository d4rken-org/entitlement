package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION

internal const val SUB_ID = "upgrade.pro"
internal const val IAP_ID = "eu.darken.app.iap.upgrade.pro"
internal const val DAY = EntitlementConfig.DAY_MS

internal val CONFIG = EntitlementConfig(listOf(ProProduct(SUB_ID, SUBSCRIPTION), ProProduct(IAP_ID, ONE_TIME)))

internal fun owned(
    id: String,
    token: String = "t-$id",
    acknowledged: Boolean = true,
    autoRenewing: Boolean = false,
    purchaseTime: Long = 0L,
) = Purchase(token, listOf(id), PurchaseState.PURCHASED, purchaseTime, acknowledged, autoRenewing)

internal fun pending(id: String, token: String = "t-$id", purchaseTime: Long = 0L, acknowledged: Boolean = false) =
    Purchase(token, listOf(id), PurchaseState.PENDING, purchaseTime, acknowledged)

internal val BU = PlayResult(Codes.BILLING_UNAVAILABLE)
internal val NET = PlayResult(Codes.NETWORK_ERROR)
internal val DISCONNECTED = PlayResult(Codes.SERVICE_DISCONNECTED)

/** Drives the engine (Play reducer plus policy) like the store would, recording every effect. */
internal class Harness(var now: Long = 100 * DAY, config: EntitlementConfig = CONFIG) {
    val engine = Engine(Policy(PolicyCatalog.from(config), Source.PLAY), PlayReducer(config))
    var engineState = engine.initial()
    val effects = mutableListOf<Effect>()

    /** Play's own state. */
    val state: PlayState get() = engineState.provider

    /** The policy's durable record. */
    val record: Record get() = engineState.policy.record

    /** The provider status the view was derived from (Play: tokens included). */
    val status: ProviderStatus get() = engineState.policy.status

    val view: EntitlementView get() = engine.derive(engineState, now)
    val entitlement: Entitlement get() = view.entitlement

    fun feed(input: Input): List<Effect> {
        val step = engine.reduce(engineState, input, now)
        engineState = step.state
        effects += step.effects
        return step.effects
    }

    fun recover(): List<Effect> {
        val step = engine.recover(engineState, now)
        engineState = step.state
        effects += step.effects
        return step.effects
    }

    fun hydrate(record: Record = Record()) = feed(Input.Hydrated(record))

    fun up() = feed(PlayInput.ConnectionUp(state.connId))

    fun lookupId(): Long = state.lookup!!.id

    fun answer(type: ProductType, vararg purchases: Purchase, lookupId: Long = lookupId()) =
        feed(PlayInput.QueryDone(lookupId, type, TypeResult.Answered(purchases.toList())))

    fun fail(type: ProductType, result: PlayResult, lookupId: Long = lookupId()) =
        feed(PlayInput.QueryDone(lookupId, type, TypeResult.Failed(result)))

    fun event(vararg purchases: Purchase) = feed(PlayInput.PurchasesUpdated(PlayResult.OK, purchases.toList()))

    fun lose(result: PlayResult = NET) = feed(PlayInput.ConnectionLost(state.connId, result))

    fun refresh(id: Long = 7L) = feed(Input.RefreshRequested(id))

    /** Hydrated, connected, and the initial lookup answered for both types. */
    fun ready(record: Record = Record(), iap: List<Purchase> = emptyList(), sub: List<Purchase> = emptyList()) {
        hydrate(record)
        up()
        answer(ONE_TIME, *iap.toTypedArray())
        answer(SUBSCRIPTION, *sub.toTypedArray())
    }

    inline fun <reified T : Effect> all(): List<T> = effects.filterIsInstance<T>()

    fun proStates(): List<ProState> = all<Effect.RecordProState>().map { it.state }

    fun clear() = effects.clear()
}

internal fun confirmedAt(at: Long, id: String = SUB_ID) = Record(Verdict.Confirmed(at, id))

internal val EntitlementView.isPro: Boolean get() = entitlement.isPro

/** Records what the store reports; [onProState] stands in for the app's Pro-state history. */
internal class TestHooks(private val onProState: (ProState) -> Unit = {}) : EntitlementHooks {
    val bugs = mutableListOf<Throwable>()
    val logs = mutableListOf<Pair<LogPriority, String>>()
    override fun log(priority: LogPriority, tag: String, message: () -> String) {
        logs += priority to message()
    }

    /** Everything the store handed to the app's logging and bug reporting, messages and causes included. */
    fun reported(): String = (logs.map { it.second } + bugs.flatMap { generateSequence(it) { e -> e.cause }.map { e -> "$e" } })
        .joinToString("\n")
    override fun reportBug(error: Throwable) {
        bugs += error
    }
    override fun onProStateChanged(state: ProState) = onProState(state)
}
