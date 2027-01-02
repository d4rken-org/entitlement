package eu.darken.entitlement.android

import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.Verdict

/**
 * The record's keys under a file's prefix (0 / "" / null when absent), e.g. for Play's `settings_gplay`:
 * `gplay.cache.lastProAt`, `gplay.cache.lastProSku`, `gplay.cache.lastAbsentAt`, `gplay.cache.proUnconfirmedAt`, and
 * `gplay.cache.owner`, which a provider without owners never writes.
 */
internal data class LegacyKeys(
    val lastProAt: Long = 0L,
    val lastProSku: String = "",
    val lastAbsentAt: Long = 0L,
    val proUnconfirmedAt: Long = 0L,
    val owner: String? = null,
)

/**
 * Stores the record in the legacy keys, so backups and rollbacks to app versions from before the library keep working.
 * Those versions read Pro history as `lastProAt > 0 && lastAbsentAt < lastProAt`, with the window from `lastProSku`
 * (reimplemented in LegacyApp, test sources). The encoder keeps that comparison equal to the verdict whatever the clock did:
 *
 * | verdict          | lastProAt / lastProSku | lastAbsentAt                          |
 * |------------------|------------------------|---------------------------------------|
 * | Confirmed(t, id) | t / id                 | unchanged if < t, else t - 1          |
 * | Absent(t)        | unchanged              | max(t, lastProAt), never below before |
 * | None             | unchanged              | unchanged                             |
 *
 * lastProAt survives an absence on purpose: it is the "this install once confirmed Pro" bit (`everProAt`). The owner is
 * stored as it is.
 */
internal object LegacyCodec {

    fun decode(keys: LegacyKeys): Record {
        val verdict = when {
            keys.lastProAt > 0 && keys.lastAbsentAt < keys.lastProAt -> Verdict.Confirmed(keys.lastProAt, keys.lastProSku)
            keys.lastAbsentAt > 0 -> Verdict.Absent(keys.lastAbsentAt)
            else -> Verdict.None
        }
        return Record(verdict, keys.proUnconfirmedAt, everProAt = keys.lastProAt, owner = keys.owner)
    }

    fun encode(record: Record, stored: LegacyKeys): LegacyKeys {
        // Another owner's keys are not this record's history: B's empty record must not decode as A's confirmation.
        val previous = if (record.owner == stored.owner) stored else LegacyKeys()
        val base = previous.copy(proUnconfirmedAt = record.unconfirmedSince, owner = record.owner)
        return when (val v = record.verdict) {
            Verdict.None -> base
            is Verdict.Confirmed -> base.copy(
                lastProAt = v.at,
                lastProSku = v.productId,
                lastAbsentAt = if (previous.lastAbsentAt < v.at) previous.lastAbsentAt else v.at - 1,
            )
            is Verdict.Absent -> {
                // The record's own history counts too: a confirmation whose write was conflated away still reaches disk.
                val everPro = maxOf(previous.lastProAt, record.everProAt)
                base.copy(
                    lastProAt = everPro,
                    lastAbsentAt = maxOf(v.at, everPro, previous.lastAbsentAt),
                )
            }
        }
    }
}
