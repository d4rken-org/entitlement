package eu.darken.entitlement.core

import eu.darken.entitlement.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Owner resets while the stored history is unreadable, on the policy alone. */
class PolicyResetTest {
    private val now = 100 * DAY
    private val policy = Policy(PolicyCatalog.from(PLAY_CONFIG), Source("test"))

    private fun PolicyState.step(input: Input) = policy.reduce(this, input, now)

    private fun Policy.Step.persisted() = effects.filterIsInstance<Effect.Persist>().map { it.record }

    private fun partial(owner: String?) = Input.Update(
        ProviderUpdate(
            ProviderAnswer.Confirmed(listOf(SUB_ID), complete = false),
            ProviderStatus(liveProducts = listOf(SUB_ID), settled = true),
            owner,
        ),
    )

    @Test
    fun `a reset drops the replaced owner's held partial confirmation and is written at once`() {
        val unread = PolicyState().step(Input.Hydrated(Record(), readFailed = true)).state
        val held = unread.step(partial("A"))
        assertTrue(held.state.heldPartial)
        assertEquals(emptyList(), held.persisted())

        val reset = held.state.step(partial("B"))
        assertFalse(reset.state.heldPartial)
        assertFalse(reset.state.storedClassPending)
        val mine = Record(Verdict.Confirmed(now, SUB_ID), everProAt = now, owner = "B")
        assertEquals(listOf(mine), reset.persisted())
        assertEquals(now, reset.state.knownEverProAt)

        // B's stored one-time class doesn't apply: the file holds the reset once its write lands.
        val stored = Record(Verdict.Confirmed(now - DAY, IAP_ID), everProAt = now - DAY, owner = "B")
        val recovered = reset.state.step(Input.HistoryRecovered(stored))
        assertEquals(mine, recovered.state.record)
        assertEquals(listOf(mine), recovered.persisted())
    }

    @Test
    fun `a reset without an answer drops the held partial confirmation and is written at once`() {
        val unread = PolicyState().step(Input.Hydrated(Record(), readFailed = true)).state
        val held = unread.step(partial("A")).state
        val reset = held.step(Input.Update(ProviderUpdate(ProviderAnswer.TemporaryFailure, ProviderStatus(settled = true), "B")))
        assertFalse(reset.state.heldPartial)
        assertTrue(reset.state.storedSuperseded)
        assertEquals(listOf(Record(owner = "B")), reset.persisted())
        // Known to be empty, though the file is still unread.
        assertEquals(0L, reset.state.knownEverProAt)
        assertTrue(policy.derive(reset.state, now).historyKnown)
        assertEquals(emptyList(), reset.state.step(Input.HistoryUnrecoverable).persisted())
    }

    @Test
    fun `a recovered history dated after this process's confirmation doesn't replace it`() {
        val unread = PolicyState().step(Input.Hydrated(Record(), readFailed = true)).state
        val held = unread.step(partial(null)).state
        assertEquals(now, held.knownEverProAt)
        val stored = Record(Verdict.Confirmed(now + DAY, SUB_ID), everProAt = now + DAY)
        assertEquals(now, held.step(Input.HistoryRecovered(stored)).state.knownEverProAt)
    }

    @Test
    fun `an untouched placeholder's history still applies after it took an owner`() {
        val unread = PolicyState().step(Input.Hydrated(Record(), readFailed = true)).state
        val named = unread.step(Input.Update(ProviderUpdate(ProviderAnswer.TemporaryFailure, ProviderStatus(settled = true), "A")))
        assertEquals(emptyList(), named.persisted())
        assertFalse(named.state.storedSuperseded)
        assertEquals(null, named.state.knownEverProAt)

        val stored = Record(Verdict.Confirmed(now - DAY, SUB_ID), everProAt = now - DAY, owner = "A")
        assertEquals(stored.verdict, named.state.step(Input.HistoryRecovered(stored)).state.record.verdict)
    }
}
