package eu.darken.entitlement.play

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.Verdict
import kotlinx.coroutines.flow.first

/** The pre-library apps' reader and writers of the legacy keys, in memory and as DataStore transactions. */
internal object LegacyApp {
    private val catalog = PolicyCatalog.from(CONFIG)

    /** The pre-library reading: Pro history iff `lastProAt > 0 && lastAbsentAt < lastProAt`, windowed by product. */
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
            lastProAt = it[StoredKeys.LAST_PRO_AT] ?: 0L,
            lastProSku = it[StoredKeys.LAST_PRO_SKU] ?: "",
            lastAbsentAt = it[StoredKeys.LAST_ABSENT_AT] ?: 0L,
            proUnconfirmedAt = it[StoredKeys.PRO_UNCONFIRMED_AT] ?: 0L,
        )
    }

    suspend fun confirm(store: DataStore<Preferences>, sku: String, at: Long) {
        store.edit { prefs ->
            prefs[StoredKeys.LAST_PRO_SKU] = sku
            prefs[StoredKeys.LAST_PRO_AT] = at
            val episodeStart = prefs[StoredKeys.PRO_UNCONFIRMED_AT] ?: 0L
            if (episodeStart in 1..at) prefs[StoredKeys.PRO_UNCONFIRMED_AT] = 0L
        }
    }

    suspend fun absent(store: DataStore<Preferences>, at: Long) {
        store.edit { prefs ->
            if ((prefs[StoredKeys.LAST_ABSENT_AT] ?: 0L) < at) prefs[StoredKeys.LAST_ABSENT_AT] = at
        }
    }
}

/** Both products and an absence, at now and with the clock jumped back and forward. */
internal fun verdictsWithClockJumps(now: Long): List<Verdict> =
    listOf(now, now - 3 * DAY, now + 2 * DAY, now - 40 * DAY)
        .flatMap { t -> listOf(Verdict.Confirmed(t, SUB_ID), Verdict.Confirmed(t, IAP_ID), Verdict.Absent(t)) }
