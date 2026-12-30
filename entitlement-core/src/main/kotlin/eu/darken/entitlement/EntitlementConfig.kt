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
) {
    companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}

data class ProProduct(val id: String, val type: ProductType)

enum class ProductType { ONE_TIME, SUBSCRIPTION }
