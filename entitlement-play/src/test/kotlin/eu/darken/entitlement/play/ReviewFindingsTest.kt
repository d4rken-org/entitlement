package eu.darken.entitlement.play

import eu.darken.entitlement.*
import eu.darken.entitlement.core.*
import eu.darken.entitlement.ProductType.ONE_TIME
import eu.darken.entitlement.ProductType.SUBSCRIPTION
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Lookup and connection races, history recovery and held confirmations, against the pure reducer. */
class ReviewFindingsTest {

    @Test
    fun `a disconnect mid-lookup keeps the half that already answered`(): Unit = with(Harness()) {
        hydrate()
        up()
        answer(ONE_TIME, owned(IAP_ID, acknowledged = false))
        lose(NET) // before SUBS answered
        assertEquals(Verdict.Confirmed(now, IAP_ID), record.verdict)
        assertEquals(1, all<PlayEffect.Acknowledge>().size)
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a disconnect mid-lookup keeps a definitive BILLING_UNAVAILABLE`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        fail(SUBSCRIPTION, BU)
        lose(NET)
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
    }

    @Test
    fun `a complete answer with only unknown products spends the history`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned("legacy.unknown", autoRenewing = true))
        assertTrue(view.hasAutoRenewing) // still listed for the double-billing gate
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        assertEquals(listOf(ProState.FREE), proStates())
        lose()
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        assertIs<Verdict.Absent>(record.verdict)
    }

    @Test
    fun `a known purchase event racing a complete lookup confirms, an unknown one doesn't block absence`() {
        with(Harness()) {
            hydrate()
            up()
            event(owned(SUB_ID))
            answer(ONE_TIME)
            answer(SUBSCRIPTION) // query started before the purchase
            assertIs<Verdict.Confirmed>(record.verdict)
        }
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            up()
            event(owned("legacy.unknown", token = "u"))
            answer(ONE_TIME)
            answer(SUBSCRIPTION)
            assertIs<Verdict.Absent>(record.verdict)
            lose()
            assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement) // free while connected and after
        }
    }

    @Test
    fun `a stale SERVICE_DISCONNECTED from the previous connection doesn't kill its replacement`(): Unit =
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            val oldConn = state.connId
            val ackStarted = state.seq
            lose()
            feed(PlayInput.ReconnectDue(oldConn))
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID))
            feed(PlayInput.ActionFailed(DISCONNECTED, startSeq = ackStarted, connId = oldConn))
            assertTrue(state.connUp)
        }

    @Test
    fun `a dead connection is seen whichever query reports it`() {
        for (order in listOf(listOf(ONE_TIME, SUBSCRIPTION), listOf(SUBSCRIPTION, ONE_TIME))) with(Harness()) {
            ready()
            refresh()
            val results = mapOf(ONE_TIME to NET, SUBSCRIPTION to DISCONNECTED)
            order.forEach { fail(it, results.getValue(it)) }
            assertFalse(state.connUp, "order $order")
        }
    }

    @Test
    fun `a late setup success for a failed attempt is ignored`(): Unit = with(Harness()) {
        hydrate()
        val conn = state.connId
        feed(PlayInput.ConnectionLost(conn, NET))
        feed(PlayInput.ConnectionUp(conn))
        assertFalse(state.connUp)
        assertTrue(all<PlayEffect.StartQueries>().isEmpty())
    }

    @Test
    fun `a pending payment of the failed type stays visible, also after a disconnect`(): Unit = with(Harness()) {
        ready(sub = listOf(pending(SUB_ID)))
        refresh()
        answer(ONE_TIME)
        fail(SUBSCRIPTION, NET)
        assertEquals(listOf(SUB_ID), view.pending.flatMap { it.productIds })
        lose()
        assertEquals(listOf(SUB_ID), view.pending.flatMap { it.productIds })
    }

    @Test
    fun `a pending payment disappears once its type answers without it`(): Unit = with(Harness()) {
        ready(sub = listOf(pending(SUB_ID)))
        refresh()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertTrue(view.pending.isEmpty())
    }

    @Test
    fun `a withdrawn refresh doesn't start another lookup`(): Unit = with(Harness()) {
        ready()
        refresh(id = 1)
        refresh(id = 2)
        feed(Input.RefreshCancelled(2))
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertNull(state.lookup)
        assertEquals(listOf(1L), all<Effect.Reply>().map { it.requestId })
    }

    @Test
    fun `non-OK purchase callbacks reach the purchase flow`(): Unit = with(Harness()) {
        ready()
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.USER_CANCELED), emptyList()))
        assertEquals(listOf(Codes.USER_CANCELED), all<PlayEffect.PurchaseFlowResult>().map { it.result.code })
    }

    @Test
    fun `history read after a failed hydration applies unless Play already decided`() {
        with(Harness()) {
            feed(Input.Hydrated(Record(), readFailed = true))
            feed(Input.HistoryRecovered(confirmedAt(now - DAY)))
            assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
        }
        with(Harness()) {
            feed(Input.Hydrated(Record(), readFailed = true))
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION) // Play said: no purchase
            feed(Input.HistoryRecovered(confirmedAt(now - DAY)))
            assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
            assertIs<Verdict.Absent>(record.verdict)
        }
    }

    @Test
    fun `a reducer failure abandons the lookup and reconnects instead of waiting forever`(): Unit = with(Harness()) {
        ready()
        refresh(id = 3)
        val effects = recover()
        assertNull(state.lookup)
        assertTrue(effects.any { it is Effect.Reply && it.requestId == 3L })
        assertTrue(effects.any { it is PlayEffect.ScheduleReconnect })
    }

    @Test
    fun `the returning-buyer banner keeps its data after a no-purchase answer`(): Unit = with(Harness()) {
        hydrate(LegacyCodec.decode(LegacyKeys(lastProAt = now - 40 * DAY, lastProSku = SUB_ID)))
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertEquals(now - 40 * DAY, view.everProAtMs)
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
    }

    @Test
    fun `an established connection clears an earlier BILLING_UNAVAILABLE`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        feed(PlayInput.ConnectionLost(state.connId, BU))
        feed(PlayInput.ReconnectDue(state.connId))
        up()
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION, owned("legacy.unknown")) // keeps the connection, says nothing about availability
        assertFalse(state.unavailable)
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a refresh waiting for a connection is answered when the attempt fails`(): Unit = with(Harness()) {
        hydrate()
        lose(BU)
        refresh(id = 5) // Demand reconnects
        lose(BU)
        val reply = all<Effect.Reply>().single { it.requestId == 5L }.report
        assertEquals(Codes.BILLING_UNAVAILABLE, reply.failure!!.code)
        assertTrue(state.queuedRequests.isEmpty())
    }

    @Test
    fun `a long-lived process re-checks Play once a day`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID)))
        clear()
        feed(Input.Tick)
        assertTrue(all<PlayEffect.StartQueries>().isEmpty())
        now += Policy.REVALIDATE_MS
        feed(Input.Tick)
        assertEquals(1, all<PlayEffect.StartQueries>().size)
    }

    // ---- the policy/provider contract ----

    @Test
    fun `a partial confirmation while the history is unreadable doesn't overwrite a stored one-time class`() {
        with(Harness()) {
            feed(Input.Hydrated(Record(), readFailed = true))
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertTrue(all<Effect.Persist>().isEmpty()) // held: it can't know what it would overwrite
            feed(Input.HistoryRecovered(confirmedAt(now - DAY, IAP_ID)))
            assertEquals(Verdict.Confirmed(now, IAP_ID), all<Effect.Persist>().single().record.verdict)
        }
        with(Harness()) {
            feed(Input.Hydrated(Record(), readFailed = true))
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            feed(Input.HistoryUnrecoverable)
            assertEquals(Verdict.Confirmed(now, SUB_ID), all<Effect.Persist>().single().record.verdict)
        }
    }

    @Test
    fun `once the history read is given up on, a later partial confirmation is written`(): Unit = with(Harness()) {
        feed(Input.Hydrated(Record(), readFailed = true))
        feed(Input.HistoryUnrecoverable)
        up()
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION, owned(SUB_ID))
        assertEquals(Verdict.Confirmed(now, SUB_ID), all<Effect.Persist>().single().record.verdict)
    }

    @Test
    fun `a held confirmation is written when a complete answer ends the hold, even with the same record`(): Unit =
        with(Harness()) {
            feed(Input.Hydrated(Record(), readFailed = true))
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertTrue(all<Effect.Persist>().isEmpty())
            refresh()
            answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID)) // same record, same millisecond
            assertEquals(Verdict.Confirmed(now, SUB_ID), all<Effect.Persist>().single().record.verdict)
        }

    @Test
    fun `after a complete answer, a recovered history doesn't lend its one-time class to a later purchase`(): Unit =
        with(Harness()) {
            feed(Input.Hydrated(Record(), readFailed = true))
            ready() // complete, no purchase: the stored history is spent
            event(owned(SUB_ID))
            feed(Input.HistoryRecovered(confirmedAt(now - DAY, IAP_ID)))
            assertEquals(Verdict.Confirmed(now, SUB_ID), record.verdict)
            assertEquals(Verdict.Confirmed(now, SUB_ID), all<Effect.Persist>().last().record.verdict)
        }

    @Test
    fun `restore reports what its own lookup found, even if the connection dropped right after`(): Unit = with(Harness()) {
        ready()
        refresh(id = 4)
        answer(ONE_TIME, owned(IAP_ID))
        fail(SUBSCRIPTION, DISCONNECTED)
        val reply = all<Effect.Reply>().single { it.requestId == 4L }.report
        assertEquals(listOf(IAP_ID), reply.confirmedProducts)
        assertIs<ProBasis.Grace>((reply.view.entitlement as Entitlement.Pro).basis) // the gates' view: connection gone
    }

    @Test
    fun `an offer lookup's BILLING_UNAVAILABLE next to a live purchase starts no grace-hint clock`(): Unit = with(Harness()) {
        ready(record = confirmedAt(now - DAY), sub = listOf(owned(SUB_ID)))
        val checkedAt = engineState.policy.lastOwnershipCheckAt
        clear()
        now += 60 * 60 * 1000L
        feed(PlayInput.ActionFailed(BU, startSeq = state.seq, connId = state.connId))
        assertEquals(0L, record.unconfirmedSince)
        assertTrue(all<Effect.Persist>().isEmpty())
        assertEquals(checkedAt, engineState.policy.lastOwnershipCheckAt) // not an ownership check
    }
}

