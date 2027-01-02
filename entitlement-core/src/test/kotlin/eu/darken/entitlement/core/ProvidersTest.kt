package eu.darken.entitlement.core

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.Source
import eu.darken.entitlement.foss.FossInput
import eu.darken.entitlement.foss.FossRecord
import eu.darken.entitlement.foss.FossReducer
import eu.darken.entitlement.foss.fossStore

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The same policy behind every provider: FOSS here; Play and the server provider in their own test files. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProvidersTest {
    private val now = 100 * DAY
    private val fossCatalog = PolicyCatalog(mapOf(FossReducer.UNLOCK_ID to Kind.PERMANENT))

    private fun foss() = Engine(Policy(fossCatalog, Source.FOSS), FossReducer())

    private fun TestScope.fossStore(read: suspend () -> FossRecord) =
        fossStore(backgroundScope, FOSS_CONFIG, TestHooks(), records(read), clock = { now }, dispatcher = EmptyCoroutineContext)

    private fun <S> Engine<S>.run(vararg inputs: Input): EngineState<S> =
        inputs.fold(initial()) { s, i -> reduce(s, i, now).state }

    // ---- FOSS ----

    @Test
    fun `FOSS - a record, readable or not, is Pro`() {
        for (record in listOf(FossRecord.Present(1L), FossRecord.Undecodable)) {
            val e = foss()
            val s = e.run(Input.Hydrated(Record()), FossInput.Read(0, record))
            assertEquals(Entitlement.Pro(ProBasis.Unlocked), e.derive(s, now).entitlement)
            assertEquals(true, e.derive(s, now).settled)
        }
    }

    @Test
    fun `FOSS - no record is free and settled`() {
        val e = foss()
        val s = e.run(Input.Hydrated(Record()), FossInput.Read(0, FossRecord.Absent))
        assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), e.derive(s, now).entitlement)
    }

    @Test
    fun `FOSS - a failed read keeps Pro only if the record was seen`() {
        val e = foss()
        val seen = e.run(Input.Hydrated(Record()), FossInput.Read(0, FossRecord.Present(1L)), FossInput.Read(0, null))
        assertEquals(Entitlement.Pro(ProBasis.Unlocked), e.derive(seen, now).entitlement)

        val never = e.run(Input.Hydrated(Record()), FossInput.Read(0, null))
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), e.derive(never, now).entitlement)
        assertEquals(false, e.derive(never, now).settled) // so a gate waits and ends Unresolved, never Denied
    }

    @Test
    fun `FOSS - a failed reread after no record withdraws the answer instead of keeping it`() {
        val e = foss()
        val s = e.run(Input.Hydrated(Record()), FossInput.Read(0, FossRecord.Absent), FossInput.Read(0, null))
        assertEquals(false, e.derive(s, now).settled)
        val back = e.reduce(s, FossInput.Read(0, FossRecord.Present(1L)), now).state
        assertEquals(Entitlement.Pro(ProBasis.Unlocked), e.derive(back, now).entitlement)
    }

    @Test
    fun `FOSS - absent, then a failed reread, is unresolved at the gate`() = runTest {
        var reads = 0
        val store = fossStore { if (reads++ == 0) FossRecord.Absent else throw java.io.IOException("locked") }
        store.start()
        runCurrent()
        store.revalidate()
        runCurrent()
        assertIs<ProDecision.Unresolved>(store.decide())
    }

    @Test
    fun `FOSS - the first frame waits for the record, and shows its date`() = runTest {
        val store = fossStore { delay(100L); FossRecord.Present(upgradedAtMs = 42L) }
        store.start()
        val frame = store.firstFrame()
        assertEquals(Entitlement.Pro(ProBasis.Unlocked), frame.entitlement)
        assertEquals(42L, frame.upgradedAtMs)
    }

    @Test
    fun `FOSS - a read issued before an unlock can't revoke it`() {
        val e = foss()
        var s = e.run(Input.Hydrated(Record())) // Start issued read generation 0
        s = e.reduce(s, FossInput.Created(1L, now, FossRecord.Present(5L)), now).state
        s = e.reduce(s, FossInput.Read(0, FossRecord.Absent), now).state // the slow read from before
        assertEquals(Entitlement.Pro(ProBasis.Unlocked), e.derive(s, now).entitlement)
    }

    @Test
    fun `FOSS - a first read that fails is unresolved at the gate`() = runTest {
        val store = fossStore { throw java.io.IOException("locked") }
        store.start()
        runCurrent()
        assertIs<ProDecision.Unresolved>(store.decide())
    }

    @Test
    fun `FOSS - a record read grants at once`() = runTest {
        val store = fossStore { FossRecord.Present(1L) }
        store.start()
        runCurrent()
        assertIs<ProDecision.Granted>(store.decide())
    }

    // ---- the contract ----

    @Test
    fun `the policy, not the provider, prefers the one-time purchase's 30-day class`() {
        val policy = Policy(PolicyCatalog.from(PLAY_CONFIG), Source.PLAY)
        var s = policy.reduce(PolicyState(), Input.Hydrated(Record()), now).state
        val status = ProviderStatus(liveProducts = listOf(SUB_ID, IAP_ID), settled = true)
        s = policy.reduce(s, Input.Update(ProviderUpdate(ProviderAnswer.Confirmed(listOf(SUB_ID, IAP_ID), true), status)), now).state
        assertEquals(Verdict.Confirmed(now, IAP_ID), s.record.verdict)
    }

    @Test
    fun `an answer that contradicts its status is a contract violation`() {
        assertFailsWith<IllegalStateException> {
            ProviderUpdate(ProviderAnswer.Absent, ProviderStatus(liveProducts = listOf(SUB_ID))).checkCoherent()
        }
        assertFailsWith<IllegalStateException> {
            ProviderUpdate(ProviderAnswer.Unavailable, ProviderStatus(unavailable = false)).checkCoherent()
        }
    }
}
