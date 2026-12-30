package eu.darken.entitlement.core

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProState
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.foss.FossRecord
import eu.darken.entitlement.foss.FossRecordStore

internal const val DAY = EntitlementConfig.DAY_MS
internal const val SUB_ID = "upgrade.pro"
internal const val IAP_ID = "eu.darken.app.iap.upgrade.pro"

internal val PLAY_CONFIG = EntitlementConfig(
    listOf(ProProduct(SUB_ID, ProductType.SUBSCRIPTION), ProProduct(IAP_ID, ProductType.ONE_TIME)),
)
internal val FOSS_CONFIG = EntitlementConfig(products = emptyList())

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

/** A record store whose reads run [read] and whose creates run [create]. */
internal fun records(
    read: suspend () -> FossRecord,
    create: suspend (Long) -> FossRecord = { error("no unlock in this test") },
) = object : FossRecordStore {
    override suspend fun read() = read()
    override suspend fun createIfAbsent(nowMs: Long) = create(nowMs)
}
