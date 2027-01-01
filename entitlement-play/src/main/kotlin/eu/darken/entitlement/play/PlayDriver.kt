package eu.darken.entitlement.play

import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.core.Attempt
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class PlayTimings(
    /** A connection whose setup never calls back fails after this, into the reconnect backoff. */
    val setupMs: Long = 30_000L,
    /** Per product type: a hanging query must not swallow its sibling's answer. */
    val queryMs: Long = 30_000L,
    /** One acknowledgement attempt, the wait for a connection included. */
    val ackAttemptMs: Long = 30_000L,
    val ackAttempts: Int = 3,
    /** Attempt n waits n times this before the next one: 3 s, 6 s. */
    val ackRetryBaseMs: Long = 3_000L,
    /** The purchase check inside a launch. */
    val launchCheckMs: Long = 10_000L,
    /** Product details for a launch, the wait for a connection included. */
    val launchMs: Long = 30_000L,
    /** The silent restore after Play said "already owned". */
    val ownedRestoreMs: Long = 15_000L,
    /** After a pass left a purchase unacknowledged for a transient reason. */
    val ackRedriveMs: Long = 5 * 60_000L,
    /** How long a sweep waits for acknowledgements already running. */
    val sweepLockWaitMs: Long = 2 * 60_000L,
)

/** Set once the store exists: the driver is built before it. Until then posts go nowhere (nothing runs yet). */
internal class Inbox {
    @Volatile
    var post: (Input) -> Unit = {}
}

/** The connection the owner accepted and that nobody has declared lost since: the one new calls may use. */
internal class LiveConnection {
    private val _current = MutableStateFlow<Connection?>(null)
    val current: StateFlow<Connection?> = _current

    // up() and dead() run on the owner's, Play's and the acknowledgements' threads: serialized, a dead connection is
    // never published, not even for a moment.
    private val lock = Any()

    /** A connection declared dead never comes back. */
    fun up(connection: Connection) {
        synchronized(lock) {
            if (!connection.dead.get()) _current.value = connection
        }
    }

    /**
     * Only [connection] itself: a replacement must not be dropped for its predecessor's death. [announce] tells the owner,
     * under the same lock as [currentOrAsk]: a caller either got the connection before it died, or asks for the next one
     * after the owner has heard of the loss.
     */
    fun dead(connection: Connection, announce: () -> Unit = {}) {
        synchronized(lock) {
            connection.dead.set(true)
            _current.compareAndSet(connection, null)
            announce()
        }
    }

    /** The live connection, or null after asking the owner for one ([PlayInput.Demand]). */
    fun currentOrAsk(inbox: Inbox): Connection? = synchronized(lock) {
        _current.value ?: null.also { inbox.post(PlayInput.Demand) }
    }
}

/** The live connection, or the next one; asking for it cuts a reconnect backoff short. Unbounded: callers bound it. */
internal suspend fun LiveConnection.await(inbox: Inbox): Connection =
    currentOrAsk(inbox) ?: current.filterNotNull().first()

/** The cause's class and stack, not its message or cause chain: those come from code outside the library. */
internal fun sanitized(what: String, e: Exception) =
    IllegalStateException("$what: ${e::class.java.name}").apply { stackTrace = e.stackTrace }

/** One BillingClient and the id of the connection it serves. */
internal class Connection(val id: Long, val client: BillingClientPort.Client) {
    /** The setup callback and the setup timeout race; the first one decides, once. */
    val setupSettled = AtomicBoolean(false)
    val dead = AtomicBoolean(false)
}

/** Never throws: diagnostics must not change what happens. Messages carry codes and types, never purchase data. */
internal class Diagnostics(private val hooks: EntitlementHooks) {
    fun log(priority: LogPriority, message: () -> String) {
        try {
            hooks.log(priority, TAG, message)
        } catch (_: Exception) {
        }
    }

    fun bug(error: Throwable) {
        try {
            hooks.reportBug(error)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val TAG = "Entitlement.Play"
    }
}

/**
 * Play's effects. Every BillingClient call made here reports back through the inbox exactly once: its own callback, its
 * timeout, or the exception it threw, whichever comes first. Callbacks post synchronously from Play's thread, so
 * the owner sees a query result and a disconnect in the order Play delivered them (EdgeTest).
 */
internal class PlayDriver(
    private val port: BillingClientPort,
    private val scope: CoroutineScope,
    private val inbox: Inbox,
    private val live: LiveConnection,
    private val acks: AckRunner,
    private val diagnostics: Diagnostics,
    private val timings: PlayTimings = PlayTimings(),
    private val reconciling: (ProProduct?) -> Unit = {},
) : ProviderDriver<PlayState> {

    private val connections = ConcurrentHashMap<Long, Connection>()

    private fun post(input: Input) = inbox.post(input)

    override fun run(effect: Effect, state: PlayState, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt): Boolean {
        when (effect) {
            is PlayEffect.Connect -> connect(effect.connId)
            is PlayEffect.Disconnect -> disconnect(effect.connId)
            is PlayEffect.StartQueries -> startQueries(effect.lookupId, state.connId)
            is PlayEffect.ScheduleReconnect -> this.scope.launch {
                delay(effect.delayMs)
                post(PlayInput.ReconnectDue(effect.connId))
            }
            is PlayEffect.Acknowledge -> acks.enqueue(effect.purchase, state.seq, effect.rescueFromMs)
            is PlayEffect.PurchaseFlowResult -> Unit // an OutwardEvent: see EntitlementStore.outward
            is PlayEffect.Reconciling -> reconciling(effect.product)
            else -> return false
        }
        return true
    }

    private fun connect(connId: Long) {
        val client = try {
            // Purchase updates are facts whatever connection delivers them: they always reach the owner.
            port.newClient { result, purchases -> post(PlayInput.PurchasesUpdated(result, purchases)) }
        } catch (e: Exception) {
            post(PlayInput.ConnectionLost(connId, threw("client creation", e)))
            return
        }
        val connection = Connection(connId, client)
        connections[connId] = connection
        val timeout = scope.launch {
            delay(timings.setupMs)
            if (connection.setupSettled.compareAndSet(false, true)) {
                post(PlayInput.ConnectionLost(connId, PlayResult.timeout("billing setup")))
            }
        }
        try {
            client.startConnection(
                onSetupFinished = { result -> onSetupFinished(connection, timeout, result) },
                onDisconnected = { onDisconnected(connection, timeout) },
            )
        } catch (e: Exception) {
            if (connection.setupSettled.compareAndSet(false, true)) {
                timeout.cancel()
                post(PlayInput.ConnectionLost(connId, threw("startConnection", e)))
            }
        }
    }

    private fun onSetupFinished(connection: Connection, timeout: Job, result: PlayResult) {
        // A late answer for an attempt that already timed out is ignored; the backoff has taken over.
        if (!connection.setupSettled.compareAndSet(false, true)) return
        timeout.cancel()
        // Live only once the owner accepts it (its lookup starts): until then no acknowledgement may use it.
        if (result.outcome == Outcome.OK) {
            post(PlayInput.ConnectionUp(connection.id))
        } else {
            post(PlayInput.ConnectionLost(connection.id, result))
        }
    }

    private fun onDisconnected(connection: Connection, timeout: Job) {
        connection.setupSettled.set(true)
        timeout.cancel()
        live.dead(connection) {
            post(PlayInput.ConnectionLost(connection.id, PlayResult(Codes.SERVICE_DISCONNECTED, "billing service disconnected")))
        }
    }

    private fun disconnect(connId: Long) {
        val connection = connections.remove(connId) ?: return
        connection.setupSettled.set(true)
        live.dead(connection)
        try {
            connection.client.endConnection()
        } catch (e: Exception) {
            diagnostics.log(LogPriority.WARN) { "endConnection threw ${e::class.java.name}" }
        }
    }

    private fun startQueries(lookupId: Long, connId: Long) {
        val connection = connections[connId]
        connection?.let { live.up(it) }
        ProductType.entries.forEach { type ->
            if (connection == null) {
                post(PlayInput.QueryDone(lookupId, type, TypeResult.Failed(PlayResult(Codes.SERVICE_DISCONNECTED, "no client"))))
                return@forEach
            }
            val done = AtomicBoolean(false)
            val timeout = scope.launch {
                delay(timings.queryMs)
                if (done.compareAndSet(false, true)) {
                    post(PlayInput.QueryDone(lookupId, type, TypeResult.Failed(PlayResult.timeout("query $type"))))
                }
            }
            try {
                connection.client.queryPurchases(type) { result, purchases ->
                    // A callback after the timeout, or a second one, is a no-op.
                    if (done.compareAndSet(false, true)) {
                        timeout.cancel()
                        val answer = if (result.outcome == Outcome.OK) {
                            TypeResult.Answered(purchases)
                        } else {
                            TypeResult.Failed(result)
                        }
                        post(PlayInput.QueryDone(lookupId, type, answer))
                    }
                }
            } catch (e: Exception) {
                if (done.compareAndSet(false, true)) {
                    timeout.cancel()
                    post(PlayInput.QueryDone(lookupId, type, TypeResult.Failed(threw("query $type", e))))
                }
            }
        }
    }

    companion object {
        /** A call that threw: a temporary failure, described by the exception's class only. */
        fun threw(call: String, e: Exception) = PlayResult(Codes.ERROR, "$call threw ${e::class.java.name}")
    }
}
