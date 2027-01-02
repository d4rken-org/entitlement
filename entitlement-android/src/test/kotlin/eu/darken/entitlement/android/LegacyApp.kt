package eu.darken.entitlement.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.Verdict
import kotlinx.coroutines.flow.first

/**
 * A model of the pre-library apps' reader and writers of the legacy keys, in memory and as DataStore transactions.
 * Its keys are spelled out here, not derived from [StoredKeys], so a renamed key fails the compatibility tests.
 */
internal object LegacyApp {
    private val catalog = PolicyCatalog.from(CONFIG)

    val LAST_PRO_AT = longPreferencesKey("gplay.cache.lastProAt")
    val LAST_PRO_SKU = stringPreferencesKey("gplay.cache.lastProSku")
    val LAST_ABSENT_AT = longPreferencesKey("gplay.cache.lastAbsentAt")
    val PRO_UNCONFIRMED_AT = longPreferencesKey("gplay.cache.proUnconfirmedAt")
    val RECOVERED_AT = longPreferencesKey("gplay.cache.recoveredAt")

    /** Pro history iff `lastProAt > 0 && lastAbsentAt < lastProAt`, windowed by product. */
    fun grace(k: LegacyKeys, at: Long): Boolean =
        k.lastProAt > 0 && k.lastAbsentAt < k.lastProAt && at - k.lastProAt < catalog.graceMs(k.lastProSku)

    /** The confirmation stamp: closes an unconfirmed episode that began at or before it. */
    fun confirm(k: LegacyKeys, sku: String, at: Long) = k.copy(
        lastProAt = at,
        lastProSku = sku,
        proUnconfirmedAt = if (k.proUnconfirmedAt in 1..at) 0L else k.proUnconfirmedAt,
    )

    /** The absence stamp: forward only. */
    fun absent(k: LegacyKeys, at: Long) = k.copy(lastAbsentAt = maxOf(k.lastAbsentAt, at))

    suspend fun read(store: DataStore<Preferences>): LegacyKeys = store.data.first().let {
        LegacyKeys(
            lastProAt = it[LAST_PRO_AT] ?: 0L,
            lastProSku = it[LAST_PRO_SKU] ?: "",
            lastAbsentAt = it[LAST_ABSENT_AT] ?: 0L,
            proUnconfirmedAt = it[PRO_UNCONFIRMED_AT] ?: 0L,
        )
    }

    suspend fun confirm(store: DataStore<Preferences>, sku: String, at: Long) {
        store.edit { prefs ->
            prefs[LAST_PRO_SKU] = sku
            prefs[LAST_PRO_AT] = at
            val episodeStart = prefs[PRO_UNCONFIRMED_AT] ?: 0L
            if (episodeStart in 1..at) prefs[PRO_UNCONFIRMED_AT] = 0L
        }
    }

    suspend fun absent(store: DataStore<Preferences>, at: Long) {
        store.edit { prefs ->
            if ((prefs[LAST_ABSENT_AT] ?: 0L) < at) prefs[LAST_ABSENT_AT] = at
        }
    }
}

/** Both products and an absence, at now and with the clock jumped back and forward. */
internal fun verdictsWithClockJumps(now: Long): List<Verdict> =
    listOf(now, now - 3 * DAY, now + 2 * DAY, now - 40 * DAY)
        .flatMap { t -> listOf(Verdict.Confirmed(t, SUB_ID), Verdict.Confirmed(t, IAP_ID), Verdict.Absent(t)) }
