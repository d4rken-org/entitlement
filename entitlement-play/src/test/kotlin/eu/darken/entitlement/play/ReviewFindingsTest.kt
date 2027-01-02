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

/**
 * Lookup and connection races, partial lookups, purchase events and pending payments, history recovery and held
 * confirmations, and the grace-hint clock, against the pure reducer.
 */
class ReviewFindingsTest {
    private val hour = 60 * 60 * 1000L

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
        hydrate(Record(Verdict.Confirmed(now - 40 * DAY, SUB_ID), everProAt = now - 40 * DAY))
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

    @Test
    fun `a daily re-check is due at once when the last check is dated after now`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID)))
        clear()
        now -= DAY // the clock was set back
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

    // ---- the grace-hint clock ----

    @Test
    fun `a failed connection attempt within grace starts the grace-hint clock and writes it`() {
        for (result in listOf(NET, BU)) with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            lose(result)
            assertEquals(now, record.unconfirmedSince, "$result")
            assertEquals(now, view.graceHintSinceMs, "$result")
            assertEquals(now, all<Effect.Persist>().single().record.unconfirmedSince, "$result")
            if (result == BU) assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
        }
    }

    @Test
    fun `a failing lookup or a dead connection within grace starts the grace-hint clock`() {
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            up()
            fail(ONE_TIME, NET)
            fail(SUBSCRIPTION, NET)
            assertEquals(now, record.unconfirmedSince)
            assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
        }
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            now += hour
            refresh()
            answer(ONE_TIME)
            fail(SUBSCRIPTION, NET)
            assertEquals(now, record.unconfirmedSince)
        }
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            now += hour
            feed(PlayInput.ActionFailed(DISCONNECTED, startSeq = state.seq, connId = state.connId))
            assertEquals(now, record.unconfirmedSince)
        }
    }

    @Test
    fun `without a grace window to hint at, a failure leaves the grace-hint clock alone`() {
        // No history, history past the window, a confirmation from the future.
        for (confirmedIn in listOf(null, -8 * DAY, DAY)) with(Harness()) {
            hydrate(confirmedIn?.let { confirmedAt(now + it) } ?: Record())
            lose()
            assertEquals(0L, record.unconfirmedSince, "confirmed in $confirmedIn")
            assertTrue(all<Effect.Persist>().isEmpty(), "confirmed in $confirmedIn")
        }
    }

    @Test
    fun `the grace-hint clock keeps the start of its episode`() {
        with(Harness()) {
            hydrate(Record(Verdict.Confirmed(now - DAY, SUB_ID), unconfirmedSince = now - hour))
            lose()
            assertEquals(now - hour, record.unconfirmedSince)
            assertTrue(all<Effect.Persist>().isEmpty())
        }
        for (stale in listOf(-2 * DAY, hour)) with(Harness()) {
            hydrate(Record(Verdict.Confirmed(now - DAY, SUB_ID), unconfirmedSince = now + stale)) // before the confirmation, or ahead
            lose()
            assertEquals(now, record.unconfirmedSince, "stale $stale")
        }
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            lose()
            val first = now
            now += hour
            feed(PlayInput.ReconnectDue(state.connId))
            lose()
            assertEquals(first, record.unconfirmedSince)
            assertEquals(1, all<Effect.Persist>().size)
        }
    }

    @Test
    fun `a confirmation ends the grace-hint episode in the same write, a partial one never starts it`() {
        for (partial in listOf(false, true)) with(Harness()) {
            hydrate(Record(Verdict.Confirmed(now - DAY, SUB_ID), unconfirmedSince = now - hour))
            up()
            if (partial) fail(ONE_TIME, NET) else answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertEquals(
                Record(Verdict.Confirmed(now, SUB_ID), unconfirmedSince = 0L, everProAt = now),
                all<Effect.Persist>().single().record,
                "partial $partial",
            )
        }
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertEquals(0L, record.unconfirmedSince)
        }
    }

    @Test
    fun `a pending payment during grace starts no grace-hint clock`(): Unit = with(Harness()) {
        hydrate(confirmedAt(now - DAY))
        clear()
        event(pending(SUB_ID))
        assertEquals(0L, record.unconfirmedSince)
        assertTrue(all<Effect.Persist>().isEmpty())
    }

    // ---- lookups, snapshots and events ----

    @Test
    fun `a refresh with a BILLING_UNAVAILABLE half and no purchase is unavailable, whatever the other half said`() {
        for (order in listOf(listOf(ONE_TIME, SUBSCRIPTION), listOf(SUBSCRIPTION, ONE_TIME))) with(Harness()) {
            ready()
            refresh(id = 7)
            val results = mapOf(ONE_TIME to BU, SUBSCRIPTION to NET)
            order.forEach { fail(it, results.getValue(it)) }
            val reply = all<Effect.Reply>().single().report
            assertEquals(Codes.BILLING_UNAVAILABLE, reply.failure!!.code, "order $order")
            assertTrue(state.unavailable, "order $order")
        }
        with(Harness()) {
            ready()
            refresh(id = 7)
            fail(ONE_TIME, BU)
            answer(SUBSCRIPTION)
            val reply = all<Effect.Reply>().single().report
            assertEquals(Codes.BILLING_UNAVAILABLE, reply.failure!!.code)
            assertTrue(state.unavailable)
            assertEquals(RestoreResult.Inconclusive(reply.view, BillingFailure.Unavailable, partial = true), restoreResult(reply) { error("unused") })
        }
    }

    @Test
    fun `a purchase next to a BILLING_UNAVAILABLE half keeps billing available`() {
        with(Harness()) {
            hydrate()
            up()
            fail(ONE_TIME, BU)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertFalse(state.unavailable)
            lose()
            assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
        }
        with(Harness()) {
            ready()
            refresh(id = 7)
            event(owned(SUB_ID))
            fail(ONE_TIME, BU)
            answer(SUBSCRIPTION) // started before the payment completed
            val reply = all<Effect.Reply>().single().report
            assertEquals(listOf(SUB_ID), reply.confirmedProducts)
            assertEquals(RestoreResult.Restored(reply.view), restoreResult(reply) { error("unused") })
            assertFalse(state.unavailable)
        }
    }

    @Test
    fun `a dropped connection's purchase counts for nothing once billing is unavailable or its window passed`() {
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            lose()
            feed(PlayInput.ReconnectDue(state.connId))
            feed(PlayInput.ConnectionLost(state.connId, BU))
            assertEquals(Entitlement.Free(FreeBasis.Unavailable), entitlement)
            assertTrue(view.owned.isEmpty())
        }
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            lose()
            now += 7 * DAY
            assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), entitlement)
            assertTrue(view.owned.isEmpty())
        }
    }

    @Test
    fun `a partial lookup vouches only for the types that answered`() {
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            val confirmed = record.verdict
            now += hour
            refresh(id = 7)
            answer(ONE_TIME)
            fail(SUBSCRIPTION, NET)
            assertTrue(view.owned.isEmpty())
            assertTrue(status.owned.isEmpty())
            assertTrue(status.liveProducts.isEmpty())
            assertEquals(listOf(owned(SUB_ID)), state.snapshots[SUBSCRIPTION])
            assertTrue(all<Effect.Reply>().single().report.confirmedProducts.isEmpty())
            assertEquals(confirmed, record.verdict)
        }
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            refresh(id = 7)
            answer(ONE_TIME, owned(IAP_ID))
            fail(SUBSCRIPTION, NET)
            assertEquals(listOf(listOf(IAP_ID)), view.owned.map { it.productIds })
            assertEquals(listOf(IAP_ID), all<Effect.Reply>().single().report.confirmedProducts)
        }
        with(Harness()) {
            ready(sub = listOf(owned(SUB_ID)))
            refresh()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION) // verified gone
            assertEquals(emptyList<Purchase>(), state.snapshots[SUBSCRIPTION])
            assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
        }
    }

    @Test
    fun `a partial lookup's reply shows raced events and what answered, not the failed type's old snapshot`() {
        for ((eventTime, answerTime) in listOf(3L to 2L, 2L to 3L)) with(Harness()) {
            ready(sub = listOf(owned(SUB_ID, token = "old", purchaseTime = 1L), pending(SUB_ID, token = "p")))
            refresh(id = 7)
            event(owned(SUB_ID, token = "new", purchaseTime = eventTime))
            answer(ONE_TIME, owned(IAP_ID, purchaseTime = answerTime))
            fail(SUBSCRIPTION, NET)
            val reply = all<Effect.Reply>().single().report
            val newestFirst = listOf(SUB_ID to eventTime, IAP_ID to answerTime).sortedByDescending { it.second }
            assertEquals(newestFirst, reply.view.owned.map { it.productIds.single() to it.purchaseTimeMs })
            assertEquals(listOf(listOf(SUB_ID)), reply.view.pending.map { it.productIds })
            assertEquals(view, reply.view)
        }
    }

    @Test
    fun `a half-failed first lookup keeps the connection only for an owned purchase or a known pending payment`() {
        with(Harness()) {
            hydrate()
            up()
            answer(ONE_TIME)
            fail(SUBSCRIPTION, NET)
            assertFalse(state.connUp)
            assertEquals(listOf(PlayEffect.ScheduleReconnect(state.connId, 2_000L)), all<PlayEffect.ScheduleReconnect>())
        }
        with(Harness()) {
            hydrate()
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, pending("legacy.unknown"))
            assertFalse(state.connUp)
            assertTrue(all<PlayEffect.ScheduleReconnect>().isNotEmpty())
        }
        with(Harness()) {
            hydrate()
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertTrue(state.connUp)
            assertTrue(all<PlayEffect.ScheduleReconnect>().isEmpty())
        }
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            up()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, pending(SUB_ID))
            assertTrue(state.connUp)
            assertTrue(all<PlayEffect.ScheduleReconnect>().isEmpty())
            assertEquals(listOf(listOf(SUB_ID)), view.pending.map { it.productIds })
            assertEquals(now, record.unconfirmedSince)
            clear()
            refresh()
            answer(ONE_TIME, owned(IAP_ID))
            answer(SUBSCRIPTION, pending(SUB_ID))
            assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(IAP_ID))), entitlement)
            assertTrue(all<PlayEffect.Connect>().isEmpty())
        }
    }

    @Test
    fun `purchase events are typed when they arrive, in arrival order`(): Unit = with(Harness()) {
        ready()
        event(owned(IAP_ID))
        event(owned(SUB_ID))
        event(owned("legacy.unknown", token = "u"))
        assertEquals(listOf(ONE_TIME, SUBSCRIPTION, null), state.events.map { it.type })
        val seqs = state.events.map { it.seq }
        assertTrue(seqs.zipWithNext().all { (a, b) -> a < b }, "$seqs")
    }

    @Test
    fun `an answered type drops its own older events, untyped ones only fall to a complete answer`(): Unit =
        with(Harness()) {
            ready()
            event(owned(SUB_ID))
            event(owned("legacy.unknown", token = "u"))
            refresh()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertEquals(listOf("u"), state.events.map { it.purchase.token })
            refresh()
            answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID))
            assertTrue(state.events.isEmpty())
        }

    @Test
    fun `a newer event for a snapshot's purchase replaces it`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID, acknowledged = false)))
        event(owned(SUB_ID, acknowledged = true))
        assertEquals(listOf(true), status.owned.map { it.acknowledged })
        assertEquals(listOf(true), view.owned.map { it.acknowledged })
    }

    @Test
    fun `a purchase found next to a failed half is current, and the reply says incomplete`(): Unit = with(Harness()) {
        ready()
        refresh(id = 7)
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION, owned(SUB_ID))
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUB_ID))), entitlement)
        assertEquals(listOf("t-$SUB_ID"), status.owned.map { it.id })
        val reply = all<Effect.Reply>().single().report
        assertFalse(reply.isComplete)
        assertEquals(view, reply.view)
    }

    @Test
    fun `partial lookups that failed different types never add up to a complete one`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID)))
        refresh(id = 1)
        fail(ONE_TIME, NET)
        answer(SUBSCRIPTION)
        refresh(id = 2)
        answer(ONE_TIME)
        fail(SUBSCRIPTION, NET)
        assertFalse(status.liveAbsent)
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
        assertEquals(listOf(false, false), all<Effect.Reply>().map { it.report.isComplete })
        refresh(id = 3)
        answer(ONE_TIME)
        answer(SUBSCRIPTION)
        assertTrue(status.liveAbsent)
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        assertTrue(all<Effect.Reply>().last().report.isComplete)
    }

    @Test
    fun `a purchase event is current unless a later lookup failed its type`() {
        with(Harness()) {
            ready()
            refresh()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION)
            event(owned(IAP_ID))
            assertEquals(listOf(IAP_ID), status.liveProducts)
            assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(IAP_ID))), entitlement)
        }
        with(Harness()) {
            ready()
            event(owned(IAP_ID))
            refresh()
            fail(ONE_TIME, NET)
            answer(SUBSCRIPTION)
            assertEquals(listOf(listOf(IAP_ID)), state.events.map { it.purchase.productIds }) // kept
            assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis) // but not current
        }
    }

    @Test
    fun `a lookup's first half alone changes nothing visible`(): Unit = with(Harness()) {
        ready()
        val before = view
        clear()
        refresh()
        answer(SUBSCRIPTION, owned(SUB_ID))
        assertEquals(before, view)
        assertTrue(all<Effect.Persist>().isEmpty())
        assertTrue(all<Effect.RecordProState>().isEmpty())
        answer(ONE_TIME)
        assertIs<Entitlement.Pro>(entitlement)
    }

    @Test
    fun `a failed payment callback after a purchase leaves the purchase owned`(): Unit = with(Harness()) {
        ready()
        event(owned(SUB_ID))
        feed(PlayInput.PurchasesUpdated(PlayResult(Codes.USER_CANCELED), emptyList()))
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUB_ID))), entitlement)
        assertEquals(1, view.owned.size)
    }

    @Test
    fun `a pending payment that completes is one owned purchase, written once`(): Unit = with(Harness()) {
        ready()
        clear()
        event(pending(SUB_ID))
        assertTrue(all<Effect.Persist>().isEmpty())
        event(owned(SUB_ID))
        assertEquals(1, view.owned.size)
        assertTrue(view.pending.isEmpty())
        assertEquals(1, all<Effect.Persist>().size)
    }

    @Test
    fun `purchases in an unspecified state are never owned, pending or acknowledged`(): Unit = with(Harness()) {
        val unspecified = Purchase("o", listOf(SUB_ID), PurchaseState.OTHER, acknowledged = false)
        ready(sub = listOf(unspecified))
        event(unspecified.copy(token = "o2"))
        assertTrue(view.owned.isEmpty())
        assertTrue(view.pending.isEmpty())
        assertTrue(all<PlayEffect.Acknowledge>().isEmpty())
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
    }

    @Test
    fun `pending payments are listed apart from what is owned, once per purchase, known or not`() {
        with(Harness()) {
            ready(iap = listOf(pending(IAP_ID)), sub = listOf(owned(SUB_ID)))
            assertEquals(listOf(listOf(SUB_ID)), view.owned.map { it.productIds })
            assertEquals(listOf(listOf(IAP_ID)), view.pending.map { it.productIds })
            assertIs<Entitlement.Pro>(entitlement)
        }
        with(Harness()) {
            ready(sub = listOf(pending(SUB_ID)))
            event(pending(SUB_ID))
            assertEquals(1, view.pending.size)
        }
        with(Harness()) {
            ready(sub = listOf(pending("legacy.unknown")))
            assertEquals(listOf(null), view.pending.map { it.product })
            assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), entitlement)
        }
    }

    @Test
    fun `a known pending payment racing a complete empty lookup still ends grace and stays visible`(): Unit =
        with(Harness()) {
            hydrate(confirmedAt(now - DAY))
            up()
            event(pending(SUB_ID))
            answer(ONE_TIME)
            answer(SUBSCRIPTION)
            assertEquals(Verdict.Absent(now), record.verdict)
            assertEquals(listOf(listOf(SUB_ID)), view.pending.map { it.productIds })
        }

    @Test
    fun `a pending payment next to a failed half shows with grace and restores as pending`(): Unit = with(Harness()) {
        ready(sub = listOf(owned(SUB_ID)))
        refresh(id = 7)
        answer(ONE_TIME, pending(IAP_ID))
        fail(SUBSCRIPTION, NET)
        assertIs<ProBasis.Grace>((entitlement as Entitlement.Pro).basis)
        assertEquals(listOf(listOf(IAP_ID)), view.pending.map { it.productIds })
        val reply = all<Effect.Reply>().single().report
        assertEquals(RestoreResult.PaymentPending(reply.view), restoreResult(reply) { error("unused") })
        assertIs<ProBasis.Grace>((reply.view.entitlement as Entitlement.Pro).basis)
    }

    @Test
    fun `a disconnect a call reports during a refresh tears down, and the next refresh reconnects at once`(): Unit =
        with(Harness()) {
            ready()
            refresh(id = 1)
            feed(PlayInput.ActionFailed(DISCONNECTED, startSeq = state.seq, connId = state.connId))
            assertFalse(state.connUp)
            assertFalse(all<Effect.Reply>().single { it.requestId == 1L }.report.isComplete)
            val dropped = state.connId
            clear()
            refresh(id = 2)
            assertEquals(listOf(PlayEffect.Connect(dropped + 1)), all<PlayEffect.Connect>())
            up()
            answer(ONE_TIME)
            answer(SUBSCRIPTION, owned(SUB_ID))
            val reply = all<Effect.Reply>().single { it.requestId == 2L }.report
            assertTrue(reply.isComplete)
            assertEquals(listOf(SUB_ID), reply.confirmedProducts)
        }
}
