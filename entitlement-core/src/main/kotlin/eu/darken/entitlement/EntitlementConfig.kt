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
     * Play flavor: also sweep for unacknowledged purchases every 12 hours, which covers purchases made outside the app
     * (a Play Store resubscribe) that no in-process check would see before Play refunds them.
     */
    val periodicAckSweep: Boolean = false,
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

data class ProProduct(val id: String, val type: ProductType)

enum class ProductType { ONE_TIME, SUBSCRIPTION }
