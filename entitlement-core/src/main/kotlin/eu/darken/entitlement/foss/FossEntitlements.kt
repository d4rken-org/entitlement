package eu.darken.entitlement.foss

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.ForegroundSource
import eu.darken.entitlement.core.Engine
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.InMemoryStorage
import eu.darken.entitlement.core.Kind
import eu.darken.entitlement.core.Policy
import eu.darken.entitlement.core.PolicyCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/**
 * The FOSS flavor: the shared policy with the app's unlock record as its provider. A present or undecodable record is
 * `Pro(Unlocked)`. The policy's history lives in memory only; the record is the durable source.
 */
interface FossEntitlements : ProDisplay, ProGate {
    /** The sponsor-return unlock: stores a record unless one exists, readable or not. */
    suspend fun persistUpgrade(): FossUnlockResult

    companion object {
        /** Call once per process; the store starts at once. */
        fun create(
            scope: CoroutineScope,
            config: EntitlementConfig,
            hooks: EntitlementHooks,
            recordStore: FossRecordStore,
            /** Re-reads the record whenever the app comes to the foreground. */
            foreground: ForegroundSource = ForegroundSource.NONE,
        ): FossEntitlements =
            create(scope, config, hooks, recordStore, System::currentTimeMillis, Dispatchers.Default, foreground)

        internal fun create(
            scope: CoroutineScope,
            config: EntitlementConfig,
            hooks: EntitlementHooks,
            recordStore: FossRecordStore,
            clock: () -> Long,
            dispatcher: CoroutineContext,
            foreground: ForegroundSource = ForegroundSource.NONE,
        ): FossEntitlements {
            val store = fossStore(scope, config, hooks, recordStore, clock, dispatcher)
            store.start()
            foreground.register(store::revalidate)
            return FossEntitlementsImpl(store)
        }
    }
}

sealed interface FossUnlockResult {
    /** A new record was stored by this call. */
    data object Created : FossUnlockResult

    /** A record was already stored, readable or not, and was kept. */
    data object AlreadyUnlocked : FossUnlockResult

    /**
     * The record store failed or didn't answer in time: a record may or may not have been written. Calling again is
     * safe, an existing record is kept.
     */
    data object NotConfirmed : FossUnlockResult
}

private class FossEntitlementsImpl(
    private val store: EntitlementStore<FossState>,
) : FossEntitlements, ProDisplay by store, ProGate by store {
    override suspend fun persistUpgrade(): FossUnlockResult =
        store.request(CREATE_TIMEOUT_MS) { FossInput.Create(it) }?.detail as? FossUnlockResult
            ?: FossUnlockResult.NotConfirmed

    private companion object {
        /** Outer bound only: the driver already bounds the create itself. */
        const val CREATE_TIMEOUT_MS = 10_000L
    }
}

/** Not started: the caller calls [EntitlementStore.start]. */
internal fun fossStore(
    scope: CoroutineScope,
    config: EntitlementConfig,
    hooks: EntitlementHooks,
    recordStore: FossRecordStore,
    clock: () -> Long,
    dispatcher: CoroutineContext = Dispatchers.Default,
) = EntitlementStore(
    scope,
    Engine(Policy(PolicyCatalog(mapOf(FossReducer.UNLOCK_ID to Kind.PERMANENT)), Source.FOSS), FossReducer()),
    FossDriver(recordStore),
    InMemoryStorage(),
    clock,
    hooks,
    decisionTimeoutMs = config.decisionDeadlineMs,
    firstFrameTimeoutMs = config.firstFrameTimeoutMs,
    dispatcher = dispatcher,
)
