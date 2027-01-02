package eu.darken.entitlement.android

import android.content.Context
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.InertEntitlements
import eu.darken.entitlement.core.RecordStorage
import eu.darken.entitlement.server.FailureKind
import eu.darken.entitlement.server.RecheckResult
import eu.darken.entitlement.server.ServerEntitlements
import eu.darken.entitlement.server.ServerReport
import eu.darken.entitlement.server.ServerSource
import kotlinx.coroutines.CoroutineScope

/**
 * The server provider for an Android app. Call once; [appScope] must live as long as the process. In the main process
 * the store starts at once and revalidates on every foreground; in any other one this is an inert instance
 * ([InertEntitlements]) that never calls [source] or reads [storage]. [storage] is usually
 * [RecordStorages.dataStore] with [RecordFile.SERVER], or the app's wrapper around it.
 */
fun ServerEntitlements.Companion.create(
    context: Context,
    appScope: CoroutineScope,
    config: EntitlementConfig,
    hooks: EntitlementHooks,
    source: ServerSource,
    storage: RecordStorage,
    sourceName: Source = Source("server"),
): ServerEntitlements {
    val check = MainProcess.check(context.applicationContext)
    return serverEntitlements(check != ProcessCheck.SECONDARY, sourceName, hooks) {
        ServerEntitlements.create(appScope, config, hooks, source, storage, sourceName, ProcessForeground())
    }.also {
        if (check == ProcessCheck.UNKNOWN) {
            try {
                hooks.log(LogPriority.WARN, "Entitlement") { "process name unknown; treating this as the main process" }
            } catch (_: Exception) {
            }
        }
    }
}

internal fun serverEntitlements(
    isMain: Boolean,
    sourceName: Source,
    hooks: EntitlementHooks,
    create: () -> ServerEntitlements,
): ServerEntitlements = if (isMain) create() else InertServer(InertEntitlements(sourceName, hooks))

private class InertServer(private val inert: InertEntitlements) : ServerEntitlements, ProDisplay by inert, ProGate by inert {
    override fun revalidate() = inert.warnOnce()

    /** Nothing is asked outside the main process: answered at once, as a source that can't ask yet would be. */
    override suspend fun recheck(timeoutMs: Long): RecheckResult = RecheckResult.Failed(inert.snapshot(), FailureKind.NOT_READY)

    override fun demand() = inert.warnOnce()

    override fun report(report: ServerReport) = inert.warnOnce()

    override suspend fun diagnostics(): String = "ServerEntitlements(inert: not the app's main process)".also { inert.warnOnce() }
}
