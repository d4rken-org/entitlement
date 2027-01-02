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
    fun `a confirmation dated after now grants no grace until the clock reaches it`(): Unit = with(Harness()) {
        // A clock set back, or a restored or edited file.
        hydrate(confirmedAt(now + DAY, IAP_ID))
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), entitlement)
        now += DAY
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 30 * DAY)), entitlement)
    }

    @Test
    fun `only a confirmation that would still grant grace waits for its date`() {
        with(Harness()) {
            hydrate(confirmedAt(now + DAY))
            assertFalse(view.historyKnown)
            assertEquals(now + DAY, engine.graceStartsAt(engineState, now))
        }
        // No grace window at all: the date changes nothing.
        with(Harness(config = CONFIG.copy(graceSubscriptionMs = 0L))) {
            hydrate(confirmedAt(now + DAY))
            assertTrue(view.historyKnown)
            assertEquals(null, engine.graceStartsAt(engineState, now))
        }
        // BILLING_UNAVAILABLE decides.
        with(Harness()) {
            hydrate(confirmedAt(now + DAY))
            feed(PlayInput.ConnectionLost(state.connId, BU))
            assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
            assertEquals(null, engine.graceStartsAt(engineState, now))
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
        val payment = pending(SUB_ID)
        assertFalse(payment.acknowledged)
        ready(sub = listOf(payment))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        assertEquals(1, view.pending.size)
        refresh(id = 7L)
        answer(ONE_TIME)
        answer(SUBSCRIPTION, payment)
        assertTrue(all<PlayEffect.Acknowledge>().isEmpty())
        val detail = (all<Effect.Reply>().single().report.detail as LookupDetail).unacknowledged
        assertTrue(detail.purchases.isEmpty())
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
    fun `a demand during a connection attempt skips that attempt's backoff if it fails`(): Unit = with(Harness()) {
        hydrate()
        val attempt = state.connId
        feed(PlayInput.Demand)
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(attempt, 0L)), all<PlayEffect.ScheduleReconnect>())
        assertTrue(all<PlayEffect.Connect>().isEmpty())
        assertFalse(state.demandWhileConnecting)
        feed(PlayInput.ReconnectDue(attempt))
        assertEquals(listOf(PlayEffect.Connect(attempt + 1)), all<PlayEffect.Connect>())
    }

    @Test
    fun `a refresh or a foreground during a connection attempt keeps the backoff`() {
        for (input in listOf(Input.RefreshRequested(7L), Input.Foreground)) with(Harness()) {
            hydrate()
            val attempt = state.connId
            feed(input)
            assertFalse(state.demandWhileConnecting, "$input")
            clear()
            lose()
            assertEquals(listOf(PlayEffect.ScheduleReconnect(attempt, 2_000L)), all<PlayEffect.ScheduleReconnect>(), "$input")
            assertTrue(all<PlayEffect.Connect>().isEmpty(), "$input")
        }
    }

    @Test
    fun `a refresh waiting for a connection attempt gets its failure once, not the next connection's answer`(): Unit =
        with(Harness()) {
            hydrate()
            refresh(id = 7L)
            lose(NET)
            val reply = all<Effect.Reply>().single()
            assertEquals(7L, reply.requestId)
            assertEquals(Codes.NETWORK_ERROR, reply.report.failure!!.code)
            assertTrue(state.queuedRequests.isEmpty())
            feed(PlayInput.ReconnectDue(state.connId))
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION)
            assertEquals(1, all<Effect.Reply>().size)
        }

    @Test
    fun `a refresh and a waiting call during a failing attempt get one failure reply and one reconnect without backoff`(): Unit =
        with(Harness()) {
            hydrate()
            val attempt = state.connId
            refresh(id = 7L)
            feed(PlayInput.Demand)
            clear()
            lose(BU)
            val reply = all<Effect.Reply>().single()
            assertEquals(7L to Codes.BILLING_UNAVAILABLE, reply.requestId to reply.report.failure!!.code)
            assertTrue(state.queuedRequests.isEmpty())
            assertEquals(listOf(PlayEffect.ScheduleReconnect(attempt, 0L)), all<PlayEffect.ScheduleReconnect>())
            assertTrue(all<PlayEffect.Connect>().isEmpty())
            // Another waiting call before the timer fires reconnects; the old timer then starts nothing.
            feed(PlayInput.Demand)
            feed(PlayInput.ReconnectDue(attempt))
            assertEquals(listOf(PlayEffect.Connect(attempt + 1)), all<PlayEffect.Connect>())
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION)
            assertEquals(1, all<Effect.Reply>().size)
        }

    @Test
    fun `a demand while connected leaves a later loss its backoff`(): Unit = with(Harness()) {
        ready()
        feed(PlayInput.Demand)
        assertFalse(state.demandWhileConnecting)
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
    }

    @Test
    fun `a demand before the start is ignored, and the first failure backs off`(): Unit = with(Harness()) {
        feed(PlayInput.Demand)
        assertFalse(state.demandWhileConnecting)
        assertTrue(effects.isEmpty())
        hydrate()
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
    }

    @Test
    fun `a demand skips the backoff of a BILLING_UNAVAILABLE attempt too, which still says unavailable`(): Unit =
        with(Harness()) {
            hydrate()
            feed(PlayInput.Demand)
            clear()
            lose(BU)
            assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 0L)), all<PlayEffect.ScheduleReconnect>())
            assertTrue(state.unavailable)
            assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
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
        clear()
        lose()
        assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 0L)), all<PlayEffect.ScheduleReconnect>())
        feed(PlayInput.ReconnectDue(state.connId))
        assertEquals(listOf(PlayEffect.Connect(state.connId)), all<PlayEffect.Connect>())
        clear()
        lose()
        // The skipped failure still counted: this is the third, 32 s.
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
        clear()
        lose()
        assertEquals(listOf(2_000L), all<PlayEffect.ScheduleReconnect>().map { it.delayMs })
        assertTrue(all<PlayEffect.Connect>().isEmpty())
    }

    @Test
    fun `the reconnect backoff grows to 5 minutes and starts over only after a first lookup that worked`() {
        with(Harness()) {
            hydrate()
            repeat(6) {
                lose()
                feed(PlayInput.ReconnectDue(state.connId))
            }
            assertEquals(
                listOf(2_000L, 8_000L, 32_000L, 128_000L, 300_000L, 300_000L),
                all<PlayEffect.ScheduleReconnect>().map { it.delayMs },
            )
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION)
            clear()
            lose()
            assertEquals(listOf(2_000L), all<PlayEffect.ScheduleReconnect>().map { it.delayMs })
        }
        with(Harness()) {
            hydrate()
            lose()
            feed(PlayInput.ReconnectDue(state.connId))
            up() // came up, but its first lookup learned nothing
            fail(ONE_TIME, NET)
            fail(SUBSCRIPTION, NET)
            feed(PlayInput.ReconnectDue(state.connId))
            up()
            answer(ONE_TIME)
            fail(SUBSCRIPTION, NET)
            assertEquals(listOf(2_000L, 8_000L, 32_000L), all<PlayEffect.ScheduleReconnect>().map { it.delayMs })
        }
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
        for (history in listOf(false, true)) with(Harness()) {
            hydrate(if (history) confirmedAt(now - DAY) else Record())
            lose()
            feed(PlayInput.ReconnectDue(state.connId))
            up()
            fail(ONE_TIME, NET)
            fail(SUBSCRIPTION, NET)
            assertEquals(if (history) listOf(ProState.GRACE) else emptyList(), proStates(), "history: $history")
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
            iap = listOf(
                owned(IAP_ID, token = "iap-old", purchaseTime = 1_000L),
                owned(IAP_ID, token = "iap-new", purchaseTime = 4_000L),
                pending(IAP_ID, token = "p-iap", purchaseTime = 3_000L),
            ),
            sub = listOf(
                owned(SUB_ID, token = "sub", purchaseTime = 2_000L),
                owned("legacy.sub", token = "legacy", purchaseTime = 2_000L), // equal times: Play's order
                pending(SUB_ID, token = "p-sub-old", purchaseTime = 500L),
                pending(SUB_ID, token = "p-sub", purchaseTime = 1_500L),
            ),
        )
        assertEquals(listOf("iap-new", "sub", "legacy", "iap-old"), status.owned.map { it.id })
        assertEquals(
            listOf(IAP_ID to 4_000L, SUB_ID to 2_000L, "legacy.sub" to 2_000L, IAP_ID to 1_000L),
            view.owned.map { it.productIds.single() to it.purchaseTimeMs },
        )
        assertEquals(4_000L, view.upgradedAtMs)
        assertEquals(listOf("p-iap", "p-sub", "p-sub-old"), status.pending.map { it.id })
        assertEquals(listOf(IAP_ID, SUB_ID, SUB_ID), view.pending.map { it.productIds.single() })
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
            assertTrue(SUB_ID in it && "SECRET-TOKEN" !in it, it)
        }
    }
}
