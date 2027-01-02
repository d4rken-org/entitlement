package eu.darken.entitlement

/** The published state: the entitlement plus what the upgrade screen and purchase checks need, from the same commit. */
data class EntitlementView(
    val entitlement: Entitlement,
    /** The provider answered or definitively failed at least once in this process. */
    val settled: Boolean,
    /**
     * The Pro history is known: read from storage, or replaced in this process by a verdict the provider gave or by an
     * owner change the stored history can't undo. False while the history couldn't be read: "unreadable" is not "no
     * history", so a gate won't deny on it. False too while a confirmation dated after now would otherwise grant grace.
     */
    val historyKnown: Boolean,
    /** Owned purchases in the provider's current answer, unknown products included, newest first. */
    val owned: List<OwnedPurchase> = emptyList(),
    /** Payments the provider is still processing, newest first. They grant nothing. */
    val pending: List<PendingPayment> = emptyList(),
    /** Newest known owned purchase (FOSS: the unlock record's date). */
    val upgradedAtMs: Long? = null,
    /** Latest Pro confirmation ever on this install, kept through a "no purchase" answer: the returning-buyer banner. */
    val everProAtMs: Long? = null,
    /** Start of the current unconfirmed episode, for the upgrade screen's delayed grace hint. */
    val graceHintSinceMs: Long? = null,
    val source: Source,
) {
    /** Over raw owned purchases, unknown product ids included: a renewing legacy subscription still bills. */
    val hasAutoRenewing: Boolean get() = owned.any { it.autoRenewing }
}

data class OwnedPurchase(
    val productIds: List<String>,
    /** The configured product among [productIds], or null for a product the app doesn't know. */
    val product: ProProduct?,
    val purchaseTimeMs: Long,
    val autoRenewing: Boolean,
    val acknowledged: Boolean,
)

data class PendingPayment(
    val productIds: List<String>,
    val product: ProProduct?,
)

/** Which provider a view comes from. Open, so a provider outside the library can name itself. */
data class Source(val id: String) {
    companion object {
        val PLAY = Source("play")
        val FOSS = Source("foss")
    }
}
