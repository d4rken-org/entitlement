package eu.darken.entitlement.android

import android.content.Context
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.foss.FossEntitlements
import eu.darken.entitlement.foss.FossRecordStore
import eu.darken.entitlement.foss.FossUnlockResult
import kotlinx.coroutines.CoroutineScope

/**
 * The FOSS flavor for an Android app. Call once; [appScope] must live as long as the process. In the main process the
 * store starts at once and re-reads the record on every foreground; in any other one this is an inert instance
 * ([InertEntitlements]).
 */
fun FossEntitlements.Companion.create(
    context: Context,
    appScope: CoroutineScope,
    config: EntitlementConfig,
    hooks: EntitlementHooks,
    recordStore: FossRecordStore,
): FossEntitlements {
    val check = MainProcess.check(context.applicationContext)
    return fossEntitlements(check != ProcessCheck.SECONDARY, hooks) {
        FossEntitlements.create(appScope, config, hooks, recordStore, ProcessForeground())
    }.also {
        if (check == ProcessCheck.UNKNOWN) {
            try {
                hooks.log(LogPriority.WARN, "Entitlement") { "process name unknown; treating this as the main process" }
            } catch (_: Exception) {
            }
        }
    }
}

internal fun fossEntitlements(isMain: Boolean, hooks: EntitlementHooks, create: () -> FossEntitlements): FossEntitlements =
    if (isMain) create() else InertFoss(InertEntitlements(Source.FOSS, hooks))

private class InertFoss(private val inert: InertEntitlements) : FossEntitlements, ProDisplay by inert, ProGate by inert {
    /** Nothing is written outside the main process; calling it there, in the main process, works. */
    override suspend fun persistUpgrade(): FossUnlockResult = FossUnlockResult.NotConfirmed.also { inert.warnOnce() }
}
