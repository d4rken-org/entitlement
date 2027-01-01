package eu.darken.entitlement

import kotlin.test.Test
import kotlin.test.assertFailsWith

class EntitlementConfigTest {
    @Test
    fun `a product configured twice or a negative window is rejected, no products is allowed`() {
        assertFailsWith<IllegalArgumentException> {
            EntitlementConfig(listOf(ProProduct("pro", ProductType.ONE_TIME), ProProduct("pro", ProductType.SUBSCRIPTION)))
        }
        assertFailsWith<IllegalArgumentException> { EntitlementConfig(emptyList(), graceSubscriptionMs = -1L) }
        EntitlementConfig(emptyList(), graceSubscriptionMs = 0L, graceOneTimeMs = 0L) // FOSS: no products, no grace
    }

    @Test
    fun `only a subscription has offers, each once`() {
        assertFailsWith<IllegalArgumentException> { ProProduct("pro", ProductType.ONE_TIME, listOf(Offer("base"))) }
        assertFailsWith<IllegalArgumentException> {
            ProProduct("pro", ProductType.SUBSCRIPTION, listOf(Offer("base"), Offer("base")))
        }
        ProProduct("pro", ProductType.SUBSCRIPTION, listOf(Offer("base"), Offer("base", "trial")))
    }
}
