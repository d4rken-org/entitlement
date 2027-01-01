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

/** The user-decided "benefit of the doubt only with Pro history" rule and the Play quirks it rests on. */
class PolicyTest {

    @Test
    fun `before Play answers, history within the window is Pro and no history is free`() {
        with(Harness()) {
            hydrate(confirmedAt(now - 6 * DAY))
            assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
            assertEquals(false, view.settled)
        }
        with(Harness()) {
            hydrate()
            assertEquals(Entitlement.Free(FreeBasis.NoHistory), entitlement)
        }
        with(Harness()) {
            assertEquals(Entitlement.Free(FreeBasis.Loading), entitlement)
        }
    }

    @Test
    fun `grace lasts 7 days after a subscription and 30 after a one-time purchase`() {
        with(Harness()) {
            hydrate(confirmedAt(now - 7 * DAY))
            assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), entitlement)
        }
        with(Harness()) {
            hydrate(confirmedAt(now - 29 * DAY, IAP_ID))
            assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + DAY)), entitlement)
        }
        with(Harness()) {
            hydrate(confirmedAt(now - DAY, "legacy.unknown"))
            assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 6 * DAY)), entitlement)
        }
    }

    @Test
    fun `without history every failure is free and settled`(): Unit = with(Harness()) {
        hydrate()
        up()
        fail(ONE_TIME, NET)
        fail(SUBSCRIPTION, NET)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), entitlement)
        assertTrue(view.settled)
    }

    @Test
    fun `a complete no-purchase answer is free and stays free through later outages`(): Unit = with(Harness()) {
        ready(record = confirmedAt(now - DAY))
        lose()
        fail(ONE_TIME, NET, lookupId = -1) // stale, ignored
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
    }

    @Test
    fun `BILLING_UNAVAILABLE is free even with history, but a current purchase beats it`() {
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            feed(PlayInput.ConnectionLost(state.connId, BU))
            assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
        }
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            feed(PlayInput.ActionFailed(BU, startSeq = state.seq, connId = state.connId))
            assertIs<ProBasis.Confirmed>((entitlement as Entitlement.Pro).basis)
        }
    }

    @Test
    fun `the latest connection failure decides availability`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        feed(PlayInput.ConnectionLost(state.connId, BU))
        feed(PlayInput.ReconnectDue(state.connId))
        feed(PlayInput.ConnectionLost(state.connId, NET))
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a partial answer never shrinks a stored one-time purchase to the subscription window`() {
        with(Harness()) {
            hydrate(confirmedAt(now - DAY, IAP_ID))
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertEquals(Verdict.Confirmed(now, IAP_ID), record.verdict)
        }
        with(Harness()) {
            hydrate(confirmedAt(now - DAY, IAP_ID))
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertEquals(Verdict.Confirmed(now, SUB_ID), record.verdict)
        }
    }

    @Test
    fun `a spent one-time purchase does not lend its class to a later subscription`(): Unit = with(Harness()) {
        ready(record = confirmedAt(now - DAY, IAP_ID)) // complete, empty: Absent
        event(owned(SUB_ID))
        assertEquals(Verdict.Confirmed(now, SUB_ID), record.verdict)
    }

    @Test
    fun `pending payments are shown but never grant Pro or get acknowledged`(): Unit = with(Harness()) {
        ready(sub = listOf(pending(SUB_ID)))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        assertEquals(1, view.pending.size)
        assertTrue(all<PlayEffect.Acknowledge>().isEmpty())
    }

    @Test
    fun `a refunded purchase seen only in an old event is superseded by a complete answer`(): Unit = with(Harness()) {
        hydrate()
        up()
        event(owned(SUB_ID))
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned(SUB_ID))
        refresh()
        answer(ONE_TIME)
        answer(SUBSCRIPTION) // refunded
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
    }

    @Test
    fun `unknown products never grant Pro but keep a cold start connection`(): Unit = with(Harness()) {
        hydrate()
        up()
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION, owned("legacy.unknown"))
        assertTrue(state.connUp)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), entitlement)
        assertEquals(1, view.owned.size) // still listed, for the double-billing purchase gate
    }

    @Test
    fun `an initial lookup that learns nothing fails the connection with the connect-loop backoff`(): Unit = with(Harness()) {
        hydrate()
        up()
        fail(ONE_TIME, NET)
        fail(SUBSCRIPTION, NET)
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
        feed(PlayInput.ConnectionLost(state.connId, NET)) // late duplicate from the edge
        feed(PlayInput.ReconnectDue(state.connId))
        feed(PlayInput.ConnectionLost(state.connId, NET))
        assertEquals(8_000L, all<PlayEffect.ScheduleReconnect>().last().delayMs)
    }

    @Test
    fun `demand cuts a pending reconnect backoff short, an old timer does not`(): Unit = with(Harness()) {
        hydrate()
        lose()
        val oldConn = state.connId
        clear()
        feed(PlayInput.Demand)
        assertEquals(listOf(PlayEffect.Connect(oldConn + 1)), all<PlayEffect.Connect>())
        lose()
        clear()
        feed(PlayInput.ReconnectDue(oldConn))
        assertTrue(all<PlayEffect.Connect>().isEmpty())
    }

    @Test
    fun `a demand during a connection attempt skips that attempt's backoff if it fails`() {
        for (demand in listOf(PlayInput.Demand, Input.RefreshRequested(7L), Input.Foreground)) with(Harness()) {
            hydrate()
            val attempt = state.connId
            feed(demand)
            clear()
            lose()
            assertEquals(listOf(PlayEffect.Connect(attempt + 1)), all<PlayEffect.Connect>(), "$demand")
            assertTrue(all<PlayEffect.ScheduleReconnect>().isEmpty(), "$demand")
        }
    }

    @Test
    fun `a failed attempt nobody waited for backs off, and a demand skips only one failure`(): Unit = with(Harness()) {
        hydrate()
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
        assertTrue(all<PlayEffect.Connect>().isEmpty())
        feed(PlayInput.ReconnectDue(state.connId))
        feed(PlayInput.Demand)
        lose() // reconnects at once
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 32_000L)), all<PlayEffect.ScheduleReconnect>())
        assertTrue(all<PlayEffect.Connect>().isEmpty())
    }

    @Test
    fun `a demand the attempt served doesn't cut a later loss's backoff short`(): Unit = with(Harness()) {
        hydrate()
        feed(PlayInput.Demand)
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertFalse(state.demandWhileConnecting)
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
        assertTrue(all<PlayEffect.Connect>().isEmpty())
    }

    @Test
    fun `the backoff starts over after a connection that worked`(): Unit = with(Harness()) {
        hydrate()
        lose()
        feed(PlayInput.ReconnectDue(state.connId))
        lose()
        assertEquals(listOf(2_000L, 8_000L), all<PlayEffect.ScheduleReconnect>().map { it.delayMs })
        feed(PlayInput.ReconnectDue(state.connId))
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        refresh()
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        clear()
        lose()
        assertEquals(listOf(2_000L), all<PlayEffect.ScheduleReconnect>().map { it.delayMs })
        assertTrue(all<PlayEffect.Connect>().isEmpty())
    }

    @Test
    fun `SERVICE_DISCONNECTED from any call tears the connection down`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID)))
        feed(PlayInput.ActionFailed(DISCONNECTED, startSeq = state.seq, connId = state.connId))
        assertTrue(!state.connUp)
        assertTrue(all<PlayEffect.Disconnect>().isNotEmpty())
    }

    @Test
    fun `a refresh asked during a running lookup is served by the next one`(): Unit = with(Harness()) {
        ready()
        refresh(id = 1)
        val first = lookupId()
        refresh(id = 2)
        answer(ONE_TIME, lookupId = first)
        answer(SUBSCRIPTION, lookupId = first)
        assertEquals(listOf(1L), all<Effect.Reply>().map { it.requestId })
        assertTrue(lookupId() != first)
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertEquals(listOf(1L, 2L), all<Effect.Reply>().map { it.requestId })
    }

    @Test
    fun `async ITEM_ALREADY_OWNED starts a silent lookup, other endings don't`(): Unit = with(Harness()) {
        ready()
        clear()
        listOf(Codes.USER_CANCELED, Codes.ERROR, Codes.BILLING_UNAVAILABLE).forEach {
            feed(PlayInput.PurchasesUpdated(PlayResult(it), emptyList()))
        }
        assertTrue(all<PlayEffect.StartQueries>().isEmpty())
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.ITEM_ALREADY_OWNED), emptyList()))
        assertEquals(1, all<PlayEffect.StartQueries>().size)
    }

    @Test
    fun `acks re-fire on fresh sightings but not while one is in flight`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID, acknowledged = false)))
        refresh()
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned(SUB_ID, acknowledged = false))
        assertEquals(1, all<PlayEffect.Acknowledge>().size)
        feed(PlayInput.AckFinished("t-$SUB_ID"))
        refresh()
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned(SUB_ID, acknowledged = false)) // Purchase.isAcknowledged is stale until a requery
        assertEquals(2, all<PlayEffect.Acknowledge>().size)
    }

    @Test
    fun `cold start replay does not fake a Pro-state round trip`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        up()
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned(SUB_ID))
        assertEquals(listOf(ProState.PURCHASED), proStates())
        assertEquals(0L, record.unconfirmedSince)
    }

    @Test
    fun `the Pro-state history skips failures without history, and a purchase seen twice is recorded once`() {
        with(Harness()) {
            hydrate()
            lose()
            feed(PlayInput.ReconnectDue(state.connId))
            up()
            fail(ONE_TIME, NET)
            fail(SUBSCRIPTION, NET)
            assertEquals(emptyList(), proStates())
        }
        with(Harness()) {
            hydrate()
            up()
            event(owned(SUB_ID))
            answer(ONE_TIME)
            answer(SUBSCRIPTION)
            assertEquals(listOf(ProState.PURCHASED), proStates())
        }
    }

    @Test
    fun `owned and pending purchases are listed newest first, whatever their product type`(): Unit = with(Harness()) {
        ready(
            iap = listOf(owned(IAP_ID, purchaseTime = 1_000L), Purchase("p-iap", listOf(IAP_ID), PurchaseState.PENDING, 1_000L)),
            sub = listOf(owned(SUB_ID, purchaseTime = 2_000L), Purchase("p-sub", listOf(SUB_ID), PurchaseState.PENDING, 2_000L)),
        )
        assertEquals(listOf(listOf(SUB_ID), listOf(IAP_ID)), view.owned.map { it.productIds })
        assertEquals(2_000L, view.upgradedAtMs)
        assertEquals(listOf(listOf(SUB_ID), listOf(IAP_ID)), view.pending.map { it.productIds })
    }

    @Test
    fun `coming to the foreground re-checks Play and coalesces with a running lookup`(): Unit = with(Harness()) {
        ready()
        clear()
        feed(Input.Foreground)
        feed(Input.Foreground)
        assertEquals(1, all<PlayEffect.StartQueries>().size)
        answer(ONE_TIME)
        answer(SUBSCRIPTION, owned(SUB_ID)) // a false-empty earlier answer is corrected without a restart
        assertIs<Entitlement.Pro>(entitlement)
        assertEquals(1, all<PlayEffect.StartQueries>().size) // no second lookup queued behind the first
        assertEquals(null, state.lookup)
    }

    @Test
    fun `BILLING_UNAVAILABLE in the purchase callback is a failed payment, not an availability verdict`(): Unit =
        with(Harness()) {
            ready(record = confirmedAt(now - DAY), sub = listOf(owned(SUB_ID)))
            feed(PlayInput.PurchasesUpdated(BU, emptyList()))
            assertEquals(false, state.unavailable)
            feed(PlayInput.ActionFailed(BU, startSeq = state.seq, connId = state.connId)) // launchBillingFlow returned it
            assertEquals(true, state.unavailable)
        }

    @Test
    fun `classification table`() {
        val expected = mapOf(
            Codes.OK to Outcome.OK,
            Codes.USER_CANCELED to Outcome.CANCELLED,
            Codes.SERVICE_UNAVAILABLE to Outcome.TEMPORARY,
            Codes.BILLING_UNAVAILABLE to Outcome.UNAVAILABLE,
            Codes.ITEM_UNAVAILABLE to Outcome.ITEM_UNAVAILABLE,
            Codes.DEVELOPER_ERROR to Outcome.PERMANENT,
            Codes.ERROR to Outcome.TEMPORARY,
            Codes.ITEM_ALREADY_OWNED to Outcome.ALREADY_OWNED,
            Codes.ITEM_NOT_OWNED to Outcome.PERMANENT,
            Codes.NETWORK_ERROR to Outcome.TEMPORARY,
            Codes.SERVICE_DISCONNECTED to Outcome.TEMPORARY,
            Codes.FEATURE_NOT_SUPPORTED to Outcome.PERMANENT,
            Codes.SERVICE_TIMEOUT to Outcome.TEMPORARY,
            Codes.LOCAL_TIMEOUT to Outcome.TEMPORARY,
            99 to Outcome.TEMPORARY,
        )
        expected.forEach { (code, outcome) -> assertEquals(outcome, PlayResult.classify(code), "code $code") }
        assertTrue(PlayResult(Codes.SERVICE_TIMEOUT).killsConnection)
    }

    @Test
    fun `purchase tokens stay out of every printed input and effect`() {
        val purchase = owned(SUB_ID, token = "SECRET-TOKEN", acknowledged = false)
        val printed = listOf(
            PlayInput.PurchasesUpdated(PlayResult.OK, listOf(purchase)),
            PlayInput.QueryDone(1L, SUBSCRIPTION, TypeResult.Answered(listOf(purchase))),
            PlayInput.AckFinished(purchase.token),
            PlayEffect.Acknowledge(purchase),
            purchase.toHolding(),
        ).joinToString()
        assertFalse("SECRET-TOKEN" in printed, printed)
        listOf(purchase.toString(), purchase.toHolding().toString()).forEach {
            assertTrue(SUB_ID in it && "acknowledged=false" in it, it)
        }
    }
}
