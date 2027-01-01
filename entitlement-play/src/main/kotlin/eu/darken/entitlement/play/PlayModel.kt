package eu.darken.entitlement.play

import eu.darken.entitlement.ProductType
import eu.darken.entitlement.core.Holding
import eu.darken.entitlement.core.Outcome
import eu.darken.entitlement.core.ProviderFailure

internal enum class PurchaseState { PURCHASED, PENDING, OTHER }

/** A Play purchase, reduced to what entitlement needs. The edge maps BillingClient's Purchase into this. */
internal data class Purchase(
    val token: String,
    val productIds: List<String>,
    val state: PurchaseState,
    val purchaseTime: Long = 0L,
    val acknowledged: Boolean = true,
    val autoRenewing: Boolean = false,
) {
    /** Without the token: purchase tokens must not reach logs or bug reports. */
    override fun toString() = "Purchase(productIds=$productIds, state=$state, purchaseTime=$purchaseTime, " +
        "acknowledged=$acknowledged, autoRenewing=$autoRenewing)"
}

/** BillingClient.BillingResponseCode values. */
internal object Codes {
    const val OK = 0
    const val USER_CANCELED = 1
    const val SERVICE_UNAVAILABLE = 2
    const val BILLING_UNAVAILABLE = 3
    const val ITEM_UNAVAILABLE = 4
    const val DEVELOPER_ERROR = 5
    const val ERROR = 6
    const val ITEM_ALREADY_OWNED = 7
    const val ITEM_NOT_OWNED = 8
    const val NETWORK_ERROR = 12
    const val SERVICE_DISCONNECTED = -1
    const val FEATURE_NOT_SUPPORTED = -2
    const val SERVICE_TIMEOUT = -3

    /** Not a Play code: our own bound ran out (setup, query, ack) before Play called back. */
    const val LOCAL_TIMEOUT = Int.MIN_VALUE
}

/** One Play answer, classified once, here. Everything downstream switches on [outcome]. */
internal data class PlayResult(val code: Int, val debugMessage: String = "") {
    val outcome: Outcome = classify(code)

    /** The binder is gone. Play does not always call onBillingServiceDisconnected for these. */
    val killsConnection: Boolean = code == Codes.SERVICE_DISCONNECTED || code == Codes.SERVICE_TIMEOUT

    companion object {
        val OK = PlayResult(Codes.OK)
        fun timeout(what: String) = PlayResult(Codes.LOCAL_TIMEOUT, "$what timed out")

        fun classify(code: Int): Outcome = when (code) {
            Codes.OK -> Outcome.OK
            Codes.USER_CANCELED -> Outcome.CANCELLED
            Codes.BILLING_UNAVAILABLE -> Outcome.UNAVAILABLE
            Codes.ITEM_ALREADY_OWNED -> Outcome.ALREADY_OWNED
            Codes.ITEM_UNAVAILABLE -> Outcome.ITEM_UNAVAILABLE
            Codes.DEVELOPER_ERROR, Codes.FEATURE_NOT_SUPPORTED, Codes.ITEM_NOT_OWNED -> Outcome.PERMANENT
            // SERVICE_UNAVAILABLE, SERVICE_DISCONNECTED, SERVICE_TIMEOUT, ERROR, NETWORK_ERROR, local timeouts and
            // codes newer than this table: an outage to ride out, never a verdict.
            else -> Outcome.TEMPORARY
        }
    }
}

internal fun PlayResult.toFailure() = ProviderFailure(outcome, code, debugMessage)

internal fun Purchase.toHolding() = Holding(token, productIds, autoRenewing, purchaseTime, acknowledged)

/** One product's details from Play, reduced to what offers and launches need. */
internal data class Details(
    val productId: String,
    /** Null for a product type this library doesn't sell. */
    val type: ProductType?,
    /** One-time products: the price Play shows. */
    val oneTimePrice: String?,
    /** Subscriptions: every offer Play returned. */
    val offers: List<OfferDetails>,
    /** BillingClient's ProductDetails, handed back to launchBillingFlow. */
    val handle: Any,
) {
    /** Without the raw details and offer tokens, like [Purchase]. */
    override fun toString() = "Details(productId=$productId, type=$type, oneTimePrice=$oneTimePrice, offers=$offers)"
}

internal data class OfferDetails(
    val basePlanId: String,
    val offerId: String?,
    val offerToken: String,
    val phases: List<PricingPhase>,
) {
    override fun toString() = "OfferDetails(basePlanId=$basePlanId, offerId=$offerId, phases=$phases)"
}

internal data class PricingPhase(val formattedPrice: String, val billingPeriod: String, val priceMicros: Long)

/** A product Play didn't return details for, and why (UnfetchedProduct.StatusCode). */
internal data class Unfetched(val productId: String, val type: ProductType?, val invalidIdFormat: Boolean, val status: Int)

internal data class DetailsAnswer(val details: List<Details>, val unfetched: List<Unfetched> = emptyList())
