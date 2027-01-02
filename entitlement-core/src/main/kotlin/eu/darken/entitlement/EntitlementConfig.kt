package eu.darken.entitlement

/** Per-app configuration. */
data class EntitlementConfig(
    /** Every product that grants Pro, legacy ids included. */
    val products: List<ProProduct>,
    val graceSubscriptionMs: Long = 7 * DAY_MS,
    val graceOneTimeMs: Long = 30 * DAY_MS,
    /** How long [ProGate.decide] may wait for the provider's first answer, the history read included. */
    val decisionDeadlineMs: Long = 2_000L,
    /** How long [ProDisplay.firstFrame] waits for the local history read. */
    val firstFrameTimeoutMs: Long = 500L,
    /**
     * Play flavor: also sweep for unacknowledged purchases every 12 hours. A purchase made outside the app (e.g. a
     * resubscribe in the Play Store) is refunded if it isn't acknowledged within 3 days (Play Billing docs, "Process
     * purchases"), and the user may not open the app in that time. `false` opts out; the next start then cancels a sweep
     * an earlier start armed.
     */
    val periodicAckSweep: Boolean = true,
) {
    init {
        val duplicates = products.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Products configured more than once: $duplicates" }
        require(graceSubscriptionMs >= 0 && graceOneTimeMs >= 0) { "Grace windows can't be negative" }
        require(decisionDeadlineMs >= 0 && firstFrameTimeoutMs >= 0) { "Timeouts can't be negative" }
    }

    companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}

data class ProProduct(
    val id: String,
    val type: ProductType,
    /** Subscriptions: the offers the app sells. Empty for a product the app no longer sells, and for one-time products. */
    val offers: List<Offer> = emptyList(),
) {
    init {
        require(type == ProductType.SUBSCRIPTION || offers.isEmpty()) { "Only a subscription has offers: $id" }
        require(offers.distinct().size == offers.size) { "Offers configured more than once for $id" }
    }
}

/** A subscription offer, as Play names it: the base plan, and the offer on it (null for the base plan itself). */
data class Offer(val basePlanId: String, val offerId: String? = null)

enum class ProductType { ONE_TIME, SUBSCRIPTION }
