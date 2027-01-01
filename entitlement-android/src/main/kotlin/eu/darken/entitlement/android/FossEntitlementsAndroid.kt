package eu.darken.entitlement.android

import android.content.Context
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.foss.FossEntitlements
import eu.darken.entitlement.foss.FossRecordStore
import eu.darken.entitlement.foss.FossUnlockResult
import kotlinx.coroutines.CoroutineScope

/**
 * The FOSS flavor for an Android app. Call once, from the app's DI graph. In the main process the store starts at once
 * and re-reads the record on every foreground; in any other process this is an inert instance ([InertEntitlements]).
 */
fun FossEntitlements.Companion.create(
    context: Context,
    scope: CoroutineScope,
    config: EntitlementConfig,
    hooks: EntitlementHooks,
    recordStore: FossRecordStore,
): FossEntitlements = fossEntitlements(MainProcess.isMain(context), hooks) {
    FossEntitlements.create(scope, config, hooks, recordStore, ProcessForeground())
}

internal fun fossEntitlements(isMain: Boolean, hooks: EntitlementHooks, create: () -> FossEntitlements): FossEntitlements =
    if (isMain) create() else InertFoss(InertEntitlements(Source.FOSS, hooks))

private class InertFoss(private val inert: InertEntitlements) : FossEntitlements, ProDisplay by inert, ProGate by inert {
    /** Nothing is written outside the main process; the unlock is safe to retry there. */
    override suspend fun persistUpgrade(): FossUnlockResult = FossUnlockResult.NotConfirmed.also { inert.warnOnce() }
}
