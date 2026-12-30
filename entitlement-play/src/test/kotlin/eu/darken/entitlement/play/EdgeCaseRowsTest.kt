package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Ordering and lifecycle edge cases, numbered as in the billing redesign's edge-case table, against the pure reducer. */
class EdgeCaseRowsTest {

    @Test
    fun `row 1 - restore while a payment completes and one query fails reports the purchase`(): Unit = with(Harness()) {
        ready()
        refresh(id = 7)
        event(owned(SUB_ID))
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION) // started before the payment completed
        val reply = all<Effect.Reply>().single { it.requestId == 7L }.report
        assertIs<ProBasis.Confirmed>((reply.view.entitlement as Entitlement.Pro).basis)
        assertEquals(view, reply.view)
    }

    @Test
    fun `row 2 - half-failed cold start keeps a purchase known only from a racing event`(): Unit = with(Harness()) {
        hydrate()
        up()
        event(owned(SUB_ID))
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        assertTrue(state.connUp)
        assertTrue(all<PlayEffect.ScheduleReconnect>().isEmpty())
        assertIs<Entitlement.Pro>(entitlement)
    }

    @Test
    fun `row 3 - BILLING_UNAVAILABLE from another call before the first answer does not settle the gate`(): Unit =
        with(Harness()) {
            hydrate()
            up()
            feed(PlayInput.ActionFailed(BU, startSeq = state.seq, connId = state.connId))
            assertFalse(view.settled) // a one-shot gate keeps waiting instead of taking "free"
            answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertTrue(view.settled)
            assertIs<Entitlement.Pro>(entitlement)
        }

    @Test
    fun `row 4 - a pending payment stays visible while billing is unavailable`(): Unit = with(Harness()) {
        ready()
        refresh()
        feed(PlayInput.ActionFailed(BU, startSeq = state.seq, connId = state.connId))
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION, pending(SUB_ID))
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
        assertEquals(listOf(SUB_ID), view.pending.flatMap { it.productIds })
    }

    @Test
    fun `row 5 - a purchase event during a half-failed lookup records no false grace`(): Unit = with(Harness()) {
        ready(record = confirmedAt(now - DAY), sub = listOf(owned(SUB_ID)))
        refresh()
        event(owned(SUB_ID))
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        assertEquals(listOf(ProState.PURCHASED), proStates())
    }

    @Test
    fun `row 6 - a half-failed lookup whose failed half said BILLING_UNAVAILABLE records no grace`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        fail(ONE_TIME, BU)
        answer(SUBSCRIPTION)
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
        assertFalse(ProState.GRACE in proStates())
    }

    @Test
    fun `row 7 - a cold start whose first lookup half-fails records grace`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
        assertEquals(listOf(ProState.GRACE), proStates())
    }

    @Test
    fun `row 8 - restore under the unavailable flag agrees with the gates`(): Unit = with(Harness()) {
        ready(record = confirmedAt(now - DAY), sub = listOf(owned(SUB_ID)))
        feed(PlayInput.ActionFailed(BU, startSeq = state.seq, connId = state.connId)) // offer lookup
        refresh(id = 9)
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        val reply = all<Effect.Reply>().single { it.requestId == 9L }.report
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), reply.view.entitlement)
        assertEquals(view, reply.view)
    }

    @Test
    fun `row 9 - one token is never both owned and pending, whatever the arrival order`(): Unit = with(Harness()) {
        ready()
        refresh()
        event(pending("legacy.unknown", token = "x"))
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned("legacy.unknown", token = "x"))
        assertEquals(listOf("x"), status.owned.map { it.id })
        assertTrue(view.pending.isEmpty())
    }

    @Test
    fun `row 10 - a confirmation delivered after the connection dropped is recorded`(): Unit = with(Harness()) {
        ready()
        lose()
        clear()
        event(owned(SUB_ID))
        assertEquals(Verdict.Confirmed(now, SUB_ID), record.verdict)
        assertEquals(1, all<Effect.Persist>().size)
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `row 10 - a complete no-purchase answer followed by a drop is recorded`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        lose()
        assertEquals(Verdict.Absent(now), record.verdict)
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
    }

    @Test
    fun `row 11 - verdicts are ordered by arrival, not by the device clock`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID)))
        now -= 10 * DAY // clock moved back, then a refund
        refresh()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        lose()
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
    }

    @Test
    fun `row 11 - a stale BILLING_UNAVAILABLE from a call older than the latest lookup is ignored`(): Unit = with(Harness()) {
        hydrate()
        up()
        val ackStartedAt = state.seq
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned(SUB_ID))
        feed(PlayInput.ActionFailed(BU, startSeq = ackStartedAt, connId = state.connId))
        assertFalse(state.unavailable)
    }

    @Test
    fun `row 12 - a hanging query does not hide its sibling's BILLING_UNAVAILABLE`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        fail(ONE_TIME, PlayResult.timeout("query ONE_TIME"))
        fail(SUBSCRIPTION, BU)
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
    }

    @Test
    fun `row 13 - a failed absence write keeps the decision in memory and is retried`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        val write = all<Effect.Persist>().last()
        feed(Input.PersistFailed(write.version))
        assertTrue(all<Effect.SchedulePersistRetry>().isNotEmpty())
        lose()
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        clear()
        feed(Input.PersistRetryDue)
        assertEquals(Effect.Persist(write.record, write.version), all<Effect.Persist>().single())
    }
}
