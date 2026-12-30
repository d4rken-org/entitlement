package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The record round-trips through the legacy keys, and the pre-library reader and writers agree with it both ways. */
class LegacyCodecTest {
    private val catalog = PolicyCatalog.from(CONFIG)
    private val now = 100 * DAY

    /** The pre-library apps' reading of the keys. */
    private fun legacyGrace(k: LegacyKeys, at: Long): Boolean =
        k.lastProAt > 0 && k.lastAbsentAt < k.lastProAt && at - k.lastProAt < catalog.graceMs(k.lastProSku)

    /** The pre-library apps' writers: the confirmation stamp and the forward-only absence stamp. */
    private fun legacyConfirm(k: LegacyKeys, sku: String, at: Long) = k.copy(
        lastProAt = at,
        lastProSku = sku,
        proUnconfirmedAt = if (k.proUnconfirmedAt in 1..at) 0L else k.proUnconfirmedAt,
    )

    private fun legacyAbsent(k: LegacyKeys, at: Long) = k.copy(lastAbsentAt = maxOf(k.lastAbsentAt, at))

    private fun newGrace(r: Record, at: Long): Boolean =
        (r.verdict as? Verdict.Confirmed)?.let { at - it.at < catalog.graceMs(it.productId) } == true

    @Test
    fun `decoding the legacy keys`() {
        assertEquals(Verdict.None, LegacyCodec.decode(LegacyKeys()).verdict)
        assertEquals(Verdict.Confirmed(5, SUB_ID), LegacyCodec.decode(LegacyKeys(5, SUB_ID)).verdict) // old backup, no lastAbsentAt
        assertEquals(Verdict.Absent(5), LegacyCodec.decode(LegacyKeys(5, SUB_ID, lastAbsentAt = 5)).verdict) // equal = spent
        assertEquals(Verdict.Absent(9), LegacyCodec.decode(LegacyKeys(lastAbsentAt = 9)).verdict)
        assertEquals(Verdict.Confirmed(5, "renamed"), LegacyCodec.decode(LegacyKeys(5, "renamed")).verdict)
    }

    @Test
    fun `every sequence of verdicts, clock jumps included, decodes to the last one and the legacy reader agrees`() {
        val times = listOf(now, now - 3 * DAY, now + 2 * DAY, now - 40 * DAY)
        val verdicts = times.flatMap { t -> listOf(Verdict.Confirmed(t, SUB_ID), Verdict.Confirmed(t, IAP_ID), Verdict.Absent(t)) }
        for (first in verdicts) for (second in verdicts) {
            var keys = LegacyKeys()
            keys = LegacyCodec.encode(Record(first), keys)
            keys = LegacyCodec.encode(Record(second), keys)
            val decoded = LegacyCodec.decode(keys).verdict
            when (second) {
                is Verdict.Confirmed -> assertEquals(second, decoded, "$first then $second")
                is Verdict.Absent -> assertIs<Verdict.Absent>(decoded, "$first then $second")
                Verdict.None -> Unit
            }
            assertEquals(newGrace(Record(decoded), now), legacyGrace(keys, now), "$first then $second")
        }
    }

    @Test
    fun `the legacy writer after the new one, and the new one after the legacy one`() {
        val absentByNew = LegacyCodec.encode(Record(Verdict.Absent(now)), LegacyCodec.encode(Record(Verdict.Confirmed(now - DAY, SUB_ID)), LegacyKeys()))
        assertEquals(Verdict.Confirmed(now + DAY, SUB_ID), LegacyCodec.decode(legacyConfirm(absentByNew, SUB_ID, now + DAY)).verdict)

        val confirmedByNew = LegacyCodec.encode(Record(Verdict.Confirmed(now, IAP_ID)), LegacyKeys())
        assertIs<Verdict.Absent>(LegacyCodec.decode(legacyAbsent(confirmedByNew, now + DAY)).verdict)

        val absentByOld = legacyAbsent(legacyConfirm(LegacyKeys(), SUB_ID, now - DAY), now)
        assertEquals(Verdict.Confirmed(now + 1, SUB_ID), LegacyCodec.decode(LegacyCodec.encode(Record(Verdict.Confirmed(now + 1, SUB_ID)), absentByOld)).verdict)
    }

    @Test
    fun `lastProAt survives an absence for the returning-buyer banner`() {
        val keys = LegacyCodec.encode(Record(Verdict.Absent(now)), LegacyCodec.encode(Record(Verdict.Confirmed(now - DAY, SUB_ID)), LegacyKeys()))
        assertEquals(now - DAY, keys.lastProAt)
    }

    @Test
    fun `an absence written after a confirmation that never reached disk keeps the purchase date`() {
        val record = Record(Verdict.Absent(now), everProAt = now - DAY) // the Confirmed write was conflated away
        val keys = LegacyCodec.encode(record, LegacyKeys())
        assertEquals(now - DAY, LegacyCodec.decode(keys).everProAt)
        assertIs<Verdict.Absent>(LegacyCodec.decode(keys).verdict)
        assertEquals(false, legacyGrace(keys, now))
    }
}
