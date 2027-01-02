package eu.darken.entitlement.android

import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.Verdict

/**
 * The record's keys under a file's prefix (0 / "" / null when absent): `<prefix>.lastProAt`, `.lastProSku`,
 * `.lastAbsentAt`, `.proUnconfirmedAt`, and `.owner` in a file that stores owners.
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
 * | verdict          | lastProAt / lastProSku                | lastAbsentAt                          |
 * |------------------|---------------------------------------|---------------------------------------|
 * | Confirmed(t, id) | t / id                                | unchanged if < t, else t - 1          |
 * | Absent(t)        | kept (at most t if t > 0) / unchanged | max(t, lastProAt), never below before |
 * | None             | unchanged                             | unchanged                             |
 *
 * lastProAt survives an absence on purpose: it is the "this install once confirmed Pro" bit (`everProAt`).
 *
 * That table is for a record without an owner, which adds to what is stored and keeps the stored owner. A record with an
 * owner is that owner's whole history and is encoded from no keys: after a reset to owner B nothing of A's shows, and a
 * reset whose write never landed (conflated, failed) can't leave an older confirmation behind.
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
        val previous = if (record.owner == null) stored else LegacyKeys()
        val base = previous.copy(proUnconfirmedAt = record.unconfirmedSince, owner = record.owner ?: stored.owner)
        return when (val v = record.verdict) {
            Verdict.None -> base
            is Verdict.Confirmed -> base.copy(
                lastProAt = v.at,
                lastProSku = v.productId,
                lastAbsentAt = if (previous.lastAbsentAt < v.at) previous.lastAbsentAt else v.at - 1,
            )
            is Verdict.Absent -> {
                // The stored date survives for a record that never read it, and the record's own reaches disk when its
                // confirmation's write was conflated away. A date after the absence itself (a clock set back, a
                // restored or edited file) would otherwise outlive every later write: the latest one not after it
                // counts, and if there are only later ones, the absence's time keeps the bit. E.g. stored now + 1 day,
                // record now - 1 hour, absence now: now - 1 hour. Stored now + 1 day, record 0: now. A clock reading 0
                // or less dates nothing, so then the latest date counts.
                val dates = listOf(previous.lastProAt, record.everProAt).filter { it > 0L }
                val everPro = dates.filter { it <= v.at }.maxOrNull()
                    ?: dates.maxOrNull()?.let { if (v.at > 0L) v.at else it }
                    ?: 0L
                base.copy(
                    lastProAt = everPro,
                    lastAbsentAt = maxOf(v.at, everPro, previous.lastAbsentAt),
                )
            }
        }
    }
}
