package eu.darken.entitlement.play

import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.RecordStorage
import eu.darken.entitlement.core.Verdict

/**
 * The four existing `settings_gplay` keys, as today's BillingCache reads them (0 / "" when absent):
 * `gplay.cache.lastProAt`, `gplay.cache.lastProSku`, `gplay.cache.lastAbsentAt`, `gplay.cache.proUnconfirmedAt`.
 */
internal data class LegacyKeys(
    val lastProAt: Long = 0L,
    val lastProSku: String = "",
    val lastAbsentAt: Long = 0L,
    val proUnconfirmedAt: Long = 0L,
)

/**
 * Stores the record in the legacy keys, so backups, rollbacks and today's reader all keep working.
 *
 * Today's reader: Pro history exists iff `lastProAt > 0 && lastAbsentAt < lastProAt`, and its window comes from
 * `lastProSku`. The encoder keeps that comparison equal to the verdict whatever the clock did:
 *
 * | verdict          | lastProAt / lastProSku | lastAbsentAt                          |
 * |------------------|------------------------|---------------------------------------|
 * | Confirmed(t, id) | t / id                 | unchanged if < t, else t - 1          |
 * | Absent(t)        | unchanged              | max(t, lastProAt), never below before |
 * | None             | unchanged              | unchanged                             |
 *
 * lastProAt survives an absence on purpose: it is the "this install once confirmed Pro" bit that the upgrade screen's
 * returning-buyer banner and the debug-log header read.
 */
internal object LegacyCodec {

    fun decode(keys: LegacyKeys): Record {
        val verdict = when {
            keys.lastProAt > 0 && keys.lastAbsentAt < keys.lastProAt -> Verdict.Confirmed(keys.lastProAt, keys.lastProSku)
            keys.lastAbsentAt > 0 -> Verdict.Absent(keys.lastAbsentAt)
            else -> Verdict.None
        }
        return Record(verdict, keys.proUnconfirmedAt, everProAt = keys.lastProAt)
    }

    fun encode(record: Record, previous: LegacyKeys): LegacyKeys {
        val base = previous.copy(proUnconfirmedAt = record.unconfirmedSince)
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

/** A [RecordStorage] over the legacy keys; [edit] is one transaction (DataStore's `edit {}` in the app). */
internal class LegacyRecordStorage(
    private val read: suspend () -> LegacyKeys,
    private val edit: suspend ((LegacyKeys) -> LegacyKeys) -> Unit,
) : RecordStorage {
    override suspend fun read(): Record = LegacyCodec.decode(read.invoke())
    override suspend fun write(record: Record) = edit { previous -> LegacyCodec.encode(record, previous) }
}
