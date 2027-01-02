package eu.darken.entitlement.android

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.ProviderReducer
import eu.darken.entitlement.core.ProviderStatus
import eu.darken.entitlement.core.ProviderStep

internal const val SUB_ID = "upgrade.pro"
internal const val IAP_ID = "eu.darken.app.iap.upgrade.pro"
internal const val DAY = EntitlementConfig.DAY_MS
internal val CONFIG = EntitlementConfig(listOf(ProProduct(SUB_ID, SUBSCRIPTION), ProProduct(IAP_ID, ONE_TIME)))

/** Play's file, spelled out: the Play module maps its storage options onto it (StorageOptionsTest there). */
internal const val PLAY_PREFIX = "gplay.cache"
internal val PLAY_FILE = RecordFile("settings_gplay", PLAY_PREFIX)

/** The provider's start, as an effect: it comes only once the policy has the history. */
internal data object Started : Effect

/** A provider that answers nothing and only says that it started. */
internal object StartOnly : ProviderReducer<Boolean> {
    override fun initial() = false
    override fun reduce(state: Boolean, input: Input, now: Long) =
        if (input == Input.Start) ProviderStep(true, effects = listOf(Started)) else ProviderStep(state)

    override fun recover(state: Boolean, now: Long) = ProviderStep(state)
    override fun status(state: Boolean) = ProviderStatus()
}
