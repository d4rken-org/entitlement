package eu.darken.entitlement.server

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.DAY
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Engine
import eu.darken.entitlement.core.EngineState
import eu.darken.entitlement.core.EngineStep
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.Policy
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The server provider and the policy, stepped by hand. */
class ServerReducerTest {
    private val now = 100 * DAY
    private val engine = Engine(
        Policy(PolicyCatalog.from(SERVER_CONFIG), Source("server")),
        ServerReducer(setOf(FEEDER, SUBSCRIBER)),
    )

    private fun run(vararg inputs: Input, from: EngineState<ServerState> = engine.initial()): EngineState<ServerState> =
        inputs.fold(from) { s, i -> engine.reduce(s, i, now).state }

    private fun EngineState<ServerState>.view(at: Long = now): EntitlementView = engine.derive(this, at)
    private fun EngineState<ServerState>.entitlement(at: Long = now) = view(at).entitlement

    private fun confirmedBy(owner: String?, at: Long = now - DAY) =
        Record(Verdict.Confirmed(at, SUBSCRIBER), everProAt = at, owner = owner)

    private fun EngineStep<ServerState>.replies() = effects.filterIsInstance<Effect.Reply>()

    // ---- the four answers ----

    @Test
    fun `a grant is Pro and settled, for either tier, and names the tier`() {
        for (tier in listOf(FEEDER, SUBSCRIBER)) {
            val s = run(Input.Hydrated(Record()), reported(1, grants(tier)))
            assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(tier))), s.entitlement())
            assertTrue(s.view().settled)
            assertEquals(listOf(listOf(tier)), s.view().owned.map { it.productIds })
        }
    }

    @Test
    fun `a complete answer without a configured product is Free and ends grace`() {
        for (outcome in listOf(grants(), grants("platinum-legacy"))) {
            val s = run(Input.Hydrated(confirmedBy("A")), reported(1, outcome))
            assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), s.entitlement())
            assertTrue(s.view().settled)
        }
    }

    @Test
    fun `a free answer stays free through later failures`() {
        val s = run(
            Input.Hydrated(confirmedBy("A")),
            reported(1, grants()),
            reported(2, TEMPORARY),
            reported(3, NOT_READY),
        )
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), s.entitlement())
    }

    @Test
    fun `a failure after a confirmation is grace from that confirmation, and settled`() {
        for (failure in listOf(TEMPORARY, NOT_READY)) {
            val s = run(Input.Hydrated(Record()), reported(1, grants(SUBSCRIBER)), reported(2, failure))
            assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 7 * DAY)), s.entitlement())
            assertTrue(s.view().settled)
        }
    }

    @Test
    fun `a revoked installation is free at once, and stays free until the server grants`() {
        var s = run(Input.Hydrated(confirmedBy("A")), reported(1, REVOKED))
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), s.entitlement())
        assertTrue(s.view().settled)

        s = run(reported(2, NOT_READY), reported(3, TEMPORARY), from = s)
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), s.entitlement())

        s = run(reported(4, grants(SUBSCRIBER)), from = s)
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), s.entitlement())
    }

    @Test
    fun `a revocation ends the stored grace, so a restart doesn't revive it`() {
        val step = engine.reduce(run(Input.Hydrated(confirmedBy("A"))), reported(1, REVOKED), now)
        val stored = step.effects.filterIsInstance<Effect.Persist>().last().record
        assertEquals(Verdict.Absent(now), stored.verdict)

        val restarted = run(Input.Hydrated(stored), reported(1, TEMPORARY))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), restarted.entitlement())
    }

    @Test
    fun `a revocation is a decided Free, also while the stored history can't be read`() {
        val s = run(Input.Hydrated(Record(), readFailed = true), reported(1, REVOKED))
        assertEquals(Entitlement.Free(FreeBasis.Unavailable), s.entitlement())
        assertTrue(s.view().settled)
        assertTrue(s.view().historyKnown)
    }

    @Test
    fun `a revocation counts as the day's ownership check`() {
        val s = run(Input.Hydrated(Record()), reported(1, REVOKED))
        assertEquals(emptyList(), engine.reduce(s, Input.Tick, now + DAY - 1).effects)
        assertEquals(listOf<Effect>(ServerEffect.Revalidate), engine.reduce(s, Input.Tick, now + DAY).effects)
    }

    // ---- ordering ----

    @Test
    fun `the newest attempt wins, whatever order the reports arrive in`() {
        val older = run(Input.Hydrated(Record()), reported(2, grants()), reported(1, grants(SUBSCRIBER)))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), older.entitlement())

        // Every step here runs at the same clock reading: only the ids order them.
        val newer = run(Input.Hydrated(Record()), reported(5, grants(SUBSCRIBER)), reported(6, grants()))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), newer.entitlement())

        // A repeated id is the same attempt: the second report is dropped.
        val repeated = run(Input.Hydrated(Record()), reported(5, grants(SUBSCRIBER)), reported(5, grants()))
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), repeated.entitlement())
    }

    @Test
    fun `only configured grants count, each once, and both tiers together are both named`() {
        val mixed = run(Input.Hydrated(Record()), reported(1, grants("platinum-legacy", SUBSCRIBER, SUBSCRIBER)))
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), mixed.entitlement())

        val both = run(Input.Hydrated(Record()), reported(1, grants(FEEDER, SUBSCRIBER)))
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(FEEDER, SUBSCRIBER))), both.entitlement())
        assertEquals(listOf(listOf(FEEDER), listOf(SUBSCRIBER)), both.view().owned.map { it.productIds })
    }

    @Test
    fun `reports before the history is read replay in order at start, each one counting`() {
        // A complete Free answer and then a failure: grace from the stored confirmation ends.
        val freeThenFailure = run(reported(1, grants()), reported(2, TEMPORARY), Input.Hydrated(confirmedBy("A")))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), freeThenFailure.entitlement())

        // A confirmation and then a failure: grace from that confirmation.
        val proThenFailure = run(reported(1, grants(SUBSCRIBER)), reported(2, TEMPORARY), Input.Hydrated(Record()))
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 7 * DAY)), proThenFailure.entitlement())

        // Out of order before start: the older one is dropped as after start.
        val late = run(reported(2, grants()), reported(1, grants(SUBSCRIBER)), Input.Hydrated(Record()))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), late.entitlement())
    }

    @Test
    fun `replayed reports win over a history that could only be read later`() {
        val free = run(
            reported(1, grants()),
            reported(2, TEMPORARY),
            Input.Hydrated(Record(), readFailed = true),
            Input.HistoryRecovered(confirmedBy("A")),
        )
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), free.entitlement())

        val pro = run(
            reported(1, grants(SUBSCRIBER)),
            reported(2, TEMPORARY),
            Input.Hydrated(Record(), readFailed = true),
            Input.HistoryRecovered(Record(Verdict.Absent(now - DAY), owner = "A")),
        )
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 7 * DAY)), pro.entitlement())
    }

    @Test
    fun `the source is asked to revalidate only once the history is read, then on every foreground`() {
        assertEquals(emptyList(), engine.reduce(engine.initial(), Input.Foreground, now).effects)
        val start = engine.reduce(engine.initial(), Input.Hydrated(Record()), now)
        assertEquals(listOf<Effect>(ServerEffect.Revalidate), start.effects.filterIsInstance<ServerEffect>())
        assertEquals(listOf<Effect>(ServerEffect.Revalidate), engine.reduce(start.state, Input.Foreground, now).effects)
    }

    // ---- owners ----

    @Test
    fun `a new installation whose first report fails gets no grace from the previous one`() {
        val s = run(Input.Hydrated(Record()), reported(1, grants(SUBSCRIBER), "A"), reported(2, TEMPORARY, "B"))
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), s.entitlement())
        assertEquals(Record(owner = "B"), s.policy.record)
    }

    @Test
    fun `a late report for the previous installation is dropped`() {
        val s = run(Input.Hydrated(Record()), reported(2, grants(), "B"), reported(1, grants(SUBSCRIBER), "A"))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), s.entitlement())
        assertEquals("B", s.policy.record.owner)
    }

    @Test
    fun `a restart with another installation's stored history resets it and stores the new owner`() {
        val hydrated = run(Input.Hydrated(confirmedBy("A")))
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 6 * DAY)), hydrated.entitlement())

        val step = engine.reduce(hydrated, reported(1, TEMPORARY, "B"), now)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), step.state.entitlement())
        assertEquals(listOf(Record(owner = "B")), step.effects.filterIsInstance<Effect.Persist>().map { it.record })
    }

    @Test
    fun `the same installation keeps its history, and a report without an owner doesn't reset it`() {
        for (owner in listOf("A", null)) {
            val s = run(Input.Hydrated(confirmedBy("A")), reported(1, NOT_READY, owner))
            assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 6 * DAY)), s.entitlement())
            assertEquals("A", s.policy.record.owner)
        }
    }

    @Test
    fun `an update without an answer still resets and stores another installation's history`() {
        // While A is revoked, B's failure carries no answer, only its status.
        val s = run(Input.Hydrated(confirmedBy("A")), reported(1, REVOKED, "A"))
        val step = engine.reduce(s, reported(2, TEMPORARY, "B"), now)
        assertEquals(listOf(Record(owner = "B")), step.effects.filterIsInstance<Effect.Persist>().map { it.record })
    }

    @Test
    fun `a new installation's daily re-check doesn't wait on the previous one's answer`() {
        val s = run(Input.Hydrated(Record()), reported(1, grants(SUBSCRIBER), "A"), reported(2, TEMPORARY, "B"))
        assertEquals(listOf<Effect>(ServerEffect.Revalidate), engine.reduce(s, Input.Tick, now + 60_000L).effects)

        val same = run(Input.Hydrated(Record()), reported(1, grants(SUBSCRIBER), "A"), reported(2, TEMPORARY, "A"))
        assertEquals(emptyList(), engine.reduce(same, Input.Tick, now + 60_000L).effects)
    }

    @Test
    fun `a history recovered for another installation than the live one is discarded`() {
        var s = run(Input.Hydrated(Record(), readFailed = true), reported(1, TEMPORARY, "B"))
        assertFalse(s.view().historyKnown) // B's own history may still be on disk

        s = run(Input.HistoryRecovered(confirmedBy("A")), from = s)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), s.entitlement())
        assertTrue(s.view().historyKnown)
        assertEquals(Record(owner = "B"), s.policy.record)
    }

    @Test
    fun `an unread history isn't overwritten by a report that only names its owner, and applies once read`() {
        val s = run(Input.Hydrated(Record(), readFailed = true))
        val step = engine.reduce(s, reported(1, TEMPORARY, "B"), now)
        assertEquals(emptyList(), step.effects.filterIsInstance<Effect.Persist>())

        val recovered = run(Input.HistoryRecovered(confirmedBy("B")), from = step.state)
        assertEquals(Entitlement.Pro(ProBasis.Grace(untilMs = now + 6 * DAY)), recovered.entitlement())
        assertEquals("B", recovered.policy.record.owner)
    }

    @Test
    fun `an owner back after a reset gets nothing from its older unread history`() {
        // The file holds A's confirmation from yesterday; none of the writes below land.
        val s = run(
            Input.Hydrated(Record(), readFailed = true),
            reported(1, grants(), "A"),
            reported(2, TEMPORARY, "B"),
        )
        val back = engine.reduce(s, reported(3, TEMPORARY, "A"), now)
        assertEquals(listOf(Record(owner = "A")), back.effects.filterIsInstance<Effect.Persist>().map { it.record })
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), back.state.entitlement())
        assertTrue(back.state.view().historyKnown)

        val recovered = engine.reduce(back.state, Input.HistoryRecovered(confirmedBy("A")), now)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), recovered.state.entitlement())
        assertEquals(listOf(Record(owner = "A")), recovered.effects.filterIsInstance<Effect.Persist>().map { it.record })
    }

    @Test
    fun `an owner back after another named one gets nothing from its unread history, as if it had been read`() {
        val read = run(Input.Hydrated(confirmedBy("A")), reported(1, TEMPORARY, "B"), reported(2, TEMPORARY, "A"))
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), read.entitlement())

        val s = run(Input.Hydrated(Record(), readFailed = true), reported(1, TEMPORARY, "B"))
        val back = engine.reduce(s, reported(2, TEMPORARY, "A"), now)
        assertEquals(listOf(Record(owner = "A")), back.effects.filterIsInstance<Effect.Persist>().map { it.record })
        val recovered = run(Input.HistoryRecovered(confirmedBy("A")), from = back.state)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), recovered.entitlement())
    }

    @Test
    fun `a stored confirmation dated after now grants no grace, and no gate denies on it`() {
        val s = run(Input.Hydrated(confirmedBy("A", at = now + DAY)), reported(1, TEMPORARY, "A"))
        assertEquals(Entitlement.Free(FreeBasis.HistoryExpired), s.entitlement())
        assertTrue(s.view().settled)
        assertFalse(s.view().historyKnown)
        // Expired the usual way, it is history.
        assertTrue(run(Input.Hydrated(confirmedBy("A", at = now - 8 * DAY)), reported(1, TEMPORARY, "A")).view().historyKnown)
    }

    // ---- requests ----

    @Test
    fun `a request is answered by the first attempt above its floor, success or failure`() {
        val cases = listOf(
            Triple(grants(SUBSCRIBER), null, null),
            Triple(TEMPORARY, FailureKind.TEMPORARY, Outcome.TEMPORARY),
            Triple(NOT_READY, FailureKind.NOT_READY, Outcome.TEMPORARY),
            Triple(REVOKED, FailureKind.REVOKED, Outcome.UNAVAILABLE),
        )
        for ((outcome, failure, classified) in cases) {
            var s = run(Input.Hydrated(Record()))
            val asked = engine.reduce(s, Input.RefreshRequested(7), now)
            assertEquals(listOf<Effect>(ServerEffect.DemandFresh(7)), asked.effects)
            // Attempt 3 is the floor itself: it started before the demand.
            s = run(reported(3, grants()), ServerInput.Demanded(7, floor = 3), from = asked.state)
            assertEquals(emptyList(), engine.reduce(s, Input.Foreground, now).replies())

            val answer = engine.reduce(s, reported(4, outcome), now)
            val reply = answer.replies().single()
            assertEquals(7, reply.requestId)
            assertEquals(ServerReplyDetail(failure), reply.report.detail)
            assertEquals(classified, reply.report.failure?.outcome)
            assertEquals(answer.state.view(), reply.report.view)
        }
    }

    @Test
    fun `a request withdrawn before start is still demanded at start, without a waiter`() {
        val s = run(Input.RefreshRequested(7), Input.RefreshCancelled(7))
        val start = engine.reduce(s, Input.Hydrated(Record()), now)
        assertEquals(
            listOf(ServerEffect.Revalidate, ServerEffect.DemandFresh(null)),
            start.effects.filterIsInstance<ServerEffect>(),
        )
    }

    @Test
    fun `the source's answer to a withdrawn request is ignored`() {
        for (late in listOf(ServerInput.Demanded(7, 3), ServerInput.DemandFailed(7))) {
            val s = run(Input.Hydrated(Record()), Input.RefreshRequested(7), reported(4, grants()), Input.RefreshCancelled(7))
            val step = engine.reduce(s, late, now)
            assertEquals(emptyList(), step.replies())
            assertEquals(emptyList(), engine.reduce(step.state, reported(5, grants(SUBSCRIBER)), now).replies())
        }
    }

    @Test
    fun `after a defect, open requests are failed instead of left waiting`() {
        val s = run(Input.Hydrated(Record()), Input.RefreshRequested(7), ServerInput.Demanded(7, 3), Input.RefreshRequested(8))
        val recovered = engine.recover(s, now)
        assertEquals(setOf(7L, 8L), recovered.replies().map { it.requestId }.toSet())
        assertTrue(recovered.replies().all { it.report.detail == ServerReplyDetail(FailureKind.TEMPORARY) })
        assertEquals(emptyList(), engine.reduce(recovered.state, reported(4, grants(SUBSCRIBER)), now).replies())
    }

    @Test
    fun `a demand the source confirms after a newer attempt was applied is answered at once`() {
        val s = run(Input.Hydrated(Record()), Input.RefreshRequested(7), reported(5, grants(SUBSCRIBER)))
        val reply = engine.reduce(s, ServerInput.Demanded(7, floor = 4), now).replies().single()
        assertEquals(ServerReplyDetail(null), reply.report.detail)
        assertEquals(listOf(SUBSCRIBER), reply.report.confirmedProducts)
    }

    @Test
    fun `a withdrawn request isn't answered`() {
        val s = run(Input.Hydrated(Record()), Input.RefreshRequested(7), ServerInput.Demanded(7, 3), Input.RefreshCancelled(7))
        assertEquals(emptyList(), engine.reduce(s, reported(4, grants(SUBSCRIBER)), now).replies())
    }

    @Test
    fun `a demand without a waiter asks the source and answers nobody`() {
        val step = engine.reduce(run(Input.Hydrated(Record())), ServerInput.Demand, now)
        assertEquals(listOf<Effect>(ServerEffect.DemandFresh(null)), step.effects)
    }

    @Test
    fun `requests before start are demanded at start, after the replay`() {
        val s = run(Input.RefreshRequested(7), ServerInput.Demand, reported(1, grants(SUBSCRIBER)))
        assertEquals(emptyList(), engine.reduce(s, Input.Foreground, now).effects)

        val start = engine.reduce(s, Input.Hydrated(Record()), now)
        assertEquals(
            listOf(ServerEffect.Revalidate, ServerEffect.DemandFresh(7), ServerEffect.DemandFresh(null)),
            start.effects.filterIsInstance<ServerEffect>(),
        )
        // The replay applied the early report in the same step; it started before the demand, so it answers nothing.
        assertEquals(Entitlement.Pro(ProBasis.Confirmed(listOf(SUBSCRIBER))), start.state.entitlement())
        assertEquals(emptyList(), start.replies())
    }

    @Test
    fun `a source that throws on a demand fails the request at once`() {
        val s = run(Input.Hydrated(Record()), Input.RefreshRequested(7))
        val reply = engine.reduce(s, ServerInput.DemandFailed(7), now).replies().single()
        assertEquals(ServerReplyDetail(FailureKind.TEMPORARY), reply.report.detail)
    }
}
