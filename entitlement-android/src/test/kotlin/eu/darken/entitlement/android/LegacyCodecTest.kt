package eu.darken.entitlement.android

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The record round-trips through the legacy keys, and the pre-library reader and writers agree with it both ways. */
class LegacyCodecTest {
    private val catalog = PolicyCatalog.from(CONFIG)
    private val now = 100 * DAY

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
        val verdicts = verdictsWithClockJumps(now)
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
            assertEquals(newGrace(Record(decoded), now), LegacyApp.grace(keys, now), "$first then $second")
        }
    }

    @Test
    fun `the legacy writer after the new one, and the new one after the legacy one`() {
        val absentByNew = LegacyCodec.encode(Record(Verdict.Absent(now)), LegacyCodec.encode(Record(Verdict.Confirmed(now - DAY, SUB_ID)), LegacyKeys()))
        assertEquals(Verdict.Confirmed(now + DAY, SUB_ID), LegacyCodec.decode(LegacyApp.confirm(absentByNew, SUB_ID, now + DAY)).verdict)

        val confirmedByNew = LegacyCodec.encode(Record(Verdict.Confirmed(now, IAP_ID)), LegacyKeys())
        assertIs<Verdict.Absent>(LegacyCodec.decode(LegacyApp.absent(confirmedByNew, now + DAY)).verdict)

        val absentByOld = LegacyApp.absent(LegacyApp.confirm(LegacyKeys(), SUB_ID, now - DAY), now)
        assertEquals(Verdict.Confirmed(now + 1, SUB_ID), LegacyCodec.decode(LegacyCodec.encode(Record(Verdict.Confirmed(now + 1, SUB_ID)), absentByOld)).verdict)
    }

    @Test
    fun `lastProAt survives an absence for the returning-buyer banner`() {
        val keys = LegacyCodec.encode(Record(Verdict.Absent(now)), LegacyCodec.encode(Record(Verdict.Confirmed(now - DAY, SUB_ID)), LegacyKeys()))
        assertEquals(now - DAY, keys.lastProAt)
    }

    @Test
    fun `lastAbsentAt never moves back`() {
        val keys = LegacyCodec.encode(Record(Verdict.Absent(now - DAY)), LegacyCodec.encode(Record(Verdict.Absent(now)), LegacyKeys()))
        assertEquals(now, keys.lastAbsentAt)
    }

    @Test
    fun `an absence written after a confirmation that never reached disk keeps the purchase date`() {
        val record = Record(Verdict.Absent(now), everProAt = now - DAY) // the Confirmed write was conflated away
        val keys = LegacyCodec.encode(record, LegacyKeys())
        assertEquals(now - DAY, LegacyCodec.decode(keys).everProAt)
        assertIs<Verdict.Absent>(LegacyCodec.decode(keys).verdict)
        assertEquals(false, LegacyApp.grace(keys, now))
    }

    @Test
    fun `an absence never keeps a confirmation date after its own time`() {
        val tomorrow = LegacyCodec.encode(Record(Verdict.Confirmed(now + DAY, SUB_ID)), LegacyKeys())
        // stored, record's everProAt -> lastProAt after Absent(now)
        val cases = listOf(
            tomorrow to (now - DAY) to (now - DAY),
            tomorrow to 0L to now,
            tomorrow to (now + 2 * DAY) to now,
            LegacyKeys() to (now + DAY) to now,
            LegacyKeys() to 0L to 0L,
            LegacyCodec.encode(Record(Verdict.Confirmed(now, SUB_ID)), LegacyKeys()) to 0L to now,
        )
        for ((input, expected) in cases) {
            val (stored, everProAt) = input
            val keys = LegacyCodec.encode(Record(Verdict.Absent(now), everProAt = everProAt), stored)
            assertEquals(expected, keys.lastProAt, "stored ${stored.lastProAt}, record $everProAt")
            assertIs<Verdict.Absent>(LegacyCodec.decode(keys).verdict)
            assertEquals(false, LegacyApp.grace(keys, now))
        }
        // A clock reading 0 dates nothing: the bit stays, and so does the absence.
        val zeroClock = LegacyCodec.encode(Record(Verdict.Absent(0L)), tomorrow)
        assertEquals(now + DAY, zeroClock.lastProAt)
        assertIs<Verdict.Absent>(LegacyCodec.decode(zeroClock).verdict)
    }

    @Test
    fun `the owner round-trips, and a new owner's record starts from no keys`() {
        val a = LegacyCodec.encode(Record(Verdict.Confirmed(now - DAY, SUB_ID), everProAt = now - DAY, owner = "a"), LegacyKeys())
        assertEquals("a", LegacyCodec.decode(a).owner)

        assertEquals(LegacyKeys(owner = "b"), LegacyCodec.encode(Record(owner = "b"), a))
        val absentForB = LegacyCodec.encode(Record(Verdict.Absent(now), owner = "b"), a)
        assertEquals(Record(Verdict.Absent(now), owner = "b"), LegacyCodec.decode(absentForB))

        // An owner's record is its whole history; a record without one adds to what is stored and keeps the owner.
        assertEquals(LegacyKeys(owner = "a"), LegacyCodec.encode(Record(owner = "a"), a))
        assertEquals(
            Record(Verdict.Absent(now), everProAt = now - DAY, owner = "a"),
            LegacyCodec.decode(LegacyCodec.encode(Record(Verdict.Absent(now)), a)),
        )
    }
}
