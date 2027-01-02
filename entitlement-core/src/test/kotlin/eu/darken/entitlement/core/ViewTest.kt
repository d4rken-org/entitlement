package eu.darken.entitlement.core

import eu.darken.entitlement.OwnedPurchase
import eu.darken.entitlement.PendingPayment
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the policy's view shows the screens, beyond the entitlement itself. */
class ViewTest {
    private val now = 100 * DAY
    private val policy = Policy(PolicyCatalog.from(PLAY_CONFIG), Source.PLAY)
    private val hydrated = policy.reduce(PolicyState(), Input.Hydrated(Record()), now).state

    @Test
    fun `purchases name the configured product and leave unknown ones unnamed`() {
        val status = ProviderStatus(
            liveProducts = listOf(SUB_ID),
            settled = true,
            owned = listOf(
                Holding("t1", listOf(SUB_ID), autoRenewing = true, since = 5L, acknowledged = false),
                Holding("t2", listOf("legacy.pro")),
            ),
            pending = listOf(Holding("t3", listOf(IAP_ID))),
        )
        val s = policy.reduce(hydrated, Input.Update(ProviderUpdate(ProviderAnswer.Confirmed(listOf(SUB_ID), true), status)), now).state
        val view = policy.derive(s, now)
        assertEquals(
            listOf(
                OwnedPurchase(listOf(SUB_ID), ProProduct(SUB_ID, ProductType.SUBSCRIPTION), 5L, autoRenewing = true, acknowledged = false),
                OwnedPurchase(listOf("legacy.pro"), null, 0L, autoRenewing = false, acknowledged = true),
            ),
            view.owned,
        )
        assertEquals(listOf(PendingPayment(listOf(IAP_ID), ProProduct(IAP_ID, ProductType.ONE_TIME))), view.pending)
        assertTrue(view.hasAutoRenewing)
        assertEquals(now, view.everProAtMs)
        assertEquals(Source.PLAY, view.source)
    }

    @Test
    fun `the last Pro confirmation is known once the history is read or Pro is confirmed here`() {
        assertNull(PolicyState().knownEverProAt)
        assertEquals(0L, hydrated.knownEverProAt)
        val stored = policy.reduce(PolicyState(), Input.Hydrated(Record(everProAt = 5L)), now).state
        assertEquals(5L, stored.knownEverProAt)

        val unreadable = policy.reduce(PolicyState(), Input.Hydrated(Record(), readFailed = true), now).state
        assertNull(unreadable.knownEverProAt)
        val absent = ProviderUpdate(ProviderAnswer.Absent, ProviderStatus(settled = true))
        assertNull(policy.reduce(unreadable, Input.Update(absent), now).state.knownEverProAt)
        val confirmed = ProviderUpdate(ProviderAnswer.Confirmed(listOf(SUB_ID), true), ProviderStatus(liveProducts = listOf(SUB_ID)))
        assertEquals(now, policy.reduce(unreadable, Input.Update(confirmed), now).state.knownEverProAt)
        val recovered = policy.reduce(unreadable, Input.HistoryRecovered(Record(everProAt = 5L)), now).state
        assertEquals(5L, recovered.knownEverProAt)
    }

    @Test
    fun `times the record doesn't have are null, not zero`() {
        val view = policy.derive(hydrated, now)
        assertNull(view.everProAtMs)
        assertNull(view.graceHintSinceMs)
        assertNull(view.upgradedAtMs)
    }
}
