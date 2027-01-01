package eu.darken.entitlement.play

import android.app.Activity
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.RecordStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * A scriptable BillingClient. Queries and acknowledgements answer from [answers] / [ackAnswer] in a coroutine of
 * [scope], like Play answering later on its own thread; a null answer leaves the callback pending for the test to
 * fire with [FakeClient.answer]. Setup and disconnect callbacks fire only when the test calls them.
 */
internal class FakePort(private val scope: CoroutineScope) : BillingClientPort {
    val clients = mutableListOf<FakeClient>()
    var newClientThrows: Exception? = null
    var startThrows: Exception? = null
    var endThrows: Exception? = null
    val answers = mutableMapOf<ProductType, (suspend () -> Pair<PlayResult, List<Purchase>>)?>(
        ONE_TIME to { PlayResult.OK to emptyList() },
        SUBSCRIPTION to { PlayResult.OK to emptyList() },
    )
    val queryThrows = mutableMapOf<ProductType, Exception>()
    var ackAnswer: suspend () -> PlayResult = { PlayResult.OK }
    var ackThrows: Exception? = null

    /** What Play knows about products; details queries answer from it unless [detailsAnswers] has the type. */
    var catalogue: List<Details> = emptyList()
    val detailsAnswers = mutableMapOf<ProductType, suspend (List<String>) -> Pair<PlayResult, DetailsAnswer>>()
    var detailsThrows: Exception? = null

    /** Every details query: its type and the ids asked for. */
    val detailQueries = mutableListOf<Pair<ProductType, List<String>>>()

    var launchAnswer: () -> PlayResult = { PlayResult.OK }
    var hostUsable = true

    /** Runs inside launchBillingFlow, before it answers: what the main thread sees at the call. */
    var onLaunch: () -> Unit = {}
    var launchThrows: Exception? = null

    /** Every launchBillingFlow call: the product and offer token. */
    val launched = mutableListOf<Pair<String, String?>>()

    /** Every acknowledgement call, by token, in order. */
    val acked = mutableListOf<String>()

    /** Which client each acknowledgement call went to. */
    val ackedOn = mutableListOf<FakeClient>()

    /** Shared with [FakeScheduler] to check what happened first. */
    var events: MutableList<String> = mutableListOf()

    val client: FakeClient get() = clients.last()

    override fun newClient(onPurchasesUpdated: (PlayResult, List<Purchase>) -> Unit): BillingClientPort.Client {
        newClientThrows?.let { throw it }
        return FakeClient(onPurchasesUpdated).also { clients += it }
    }

    inner class FakeClient(val listener: (PlayResult, List<Purchase>) -> Unit) : BillingClientPort.Client {
        var onSetupFinished: ((PlayResult) -> Unit)? = null
        var onDisconnected: (() -> Unit)? = null
        var setupDone = false
        var ended = false
        var queries = 0
        val pending = mutableMapOf<ProductType, (PlayResult, List<Purchase>) -> Unit>()

        override fun startConnection(onSetupFinished: (PlayResult) -> Unit, onDisconnected: () -> Unit) {
            startThrows?.let { throw it }
            this.onSetupFinished = onSetupFinished
            this.onDisconnected = onDisconnected
        }

        override fun endConnection() {
            ended = true
            endThrows?.let { throw it }
        }

        override fun queryPurchases(type: ProductType, onResult: (PlayResult, List<Purchase>) -> Unit) {
            queries++
            queryThrows[type]?.let { throw it }
            val answer = answers[type]
            if (answer == null) {
                pending[type] = onResult
            } else {
                scope.launch {
                    val (result, purchases) = answer()
                    onResult(result, purchases)
                }
            }
        }

        override fun acknowledge(token: String, onResult: (PlayResult) -> Unit) {
            acked += token
            ackedOn += this
            events += "ack"
            ackThrows?.let { throw it }
            scope.launch { onResult(ackAnswer()) }
        }

        override fun queryProductDetails(
            type: ProductType,
            productIds: List<String>,
            onResult: (PlayResult, DetailsAnswer) -> Unit,
        ) {
            detailQueries += type to productIds
            detailsThrows?.let { throw it }
            val answer = detailsAnswers[type]
                ?: { ids -> PlayResult.OK to DetailsAnswer(catalogue.filter { it.type == type && it.productId in ids }) }
            scope.launch {
                val (result, details) = answer(productIds)
                onResult(result, details)
            }
        }

        /** Like PBL 8.3: a failure it returns also reaches the purchases listener, posted to the main looper. */
        override fun launchBillingFlow(activity: Activity, details: Details, offerToken: String?): PlayResult {
            launched += details.productId to offerToken
            events += "launch"
            onLaunch()
            launchThrows?.let { throw it }
            val result = launchAnswer()
            if (result.outcome != Outcome.OK) scope.launch { listener(result, emptyList()) }
            return result
        }

        override fun canHost(activity: Activity) = hostUsable

        /** Fires a pending query callback, synchronously, as Play's thread would. */
        fun answer(type: ProductType, vararg purchases: Purchase, result: PlayResult = PlayResult.OK) {
            pending.remove(type)!!.invoke(result, purchases.toList())
        }
    }

    fun up() {
        client.setupDone = true
        client.onSetupFinished!!.invoke(PlayResult.OK)
    }

    /** The latest connection ends: its setup fails with [result], or, once it is up, Play disconnects it. */
    fun lose(result: PlayResult) {
        val c = client
        if (!c.setupDone) {
            c.setupDone = true
            c.onSetupFinished!!.invoke(result)
        } else {
            c.onDisconnected!!.invoke()
        }
    }

    fun disconnect() = client.onDisconnected!!.invoke()

    fun purchase(vararg p: Purchase) = client.listener(PlayResult.OK, p.toList())

    fun purchasesUpdated(result: PlayResult, purchases: List<Purchase> = emptyList()) = client.listener(result, purchases)
}

internal class FakeScheduler(var events: MutableList<String> = mutableListOf()) : AckScheduler {
    val rescues = mutableListOf<Long>()
    var launches = 0
    var periodic = 0
    var disarmed = 0
    var fail: Exception? = null
    var hang = false

    override suspend fun armLaunchWatch() {
        launches++
        events += "watch"
        behave()
    }

    override suspend fun armRescue(expiresAtMs: Long) {
        rescues += expiresAtMs
        events += "rescue"
        behave()
    }

    override suspend fun armPeriodicSweep() {
        periodic++
        behave()
    }

    override suspend fun disarmPeriodicSweep() {
        disarmed++
        behave()
    }

    private suspend fun behave() {
        if (hang) awaitCancellation()
        fail?.let { throw it }
    }
}

/** The Play store with fakes at both boundaries, not started. */
internal fun playStack(
    scope: CoroutineScope,
    config: EntitlementConfig,
    port: BillingClientPort,
    storage: RecordStorage,
    clock: () -> Long,
    hooks: EntitlementHooks,
    dispatcher: CoroutineContext,
    scheduler: AckScheduler = FakeScheduler(),
    timings: PlayTimings = PlayTimings(),
    main: CoroutineContext = dispatcher,
) = PlayStack(scope, config, port, storage, clock, hooks, scheduler, main = main, timings = timings, dispatcher = dispatcher)

/** The store alone, for tests that don't look at acknowledgements. */
internal fun playStore(
    scope: CoroutineScope,
    config: EntitlementConfig,
    port: BillingClientPort,
    storage: RecordStorage,
    clock: () -> Long,
    hooks: EntitlementHooks,
    dispatcher: CoroutineContext,
): EntitlementStore<PlayState> = playStack(scope, config, port, storage, clock, hooks, dispatcher).store
