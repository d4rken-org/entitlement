package eu.darken.entitlement.play

import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.Offer
import eu.darken.entitlement.ProProduct

/** Whether buying a product now is safe, from a fresh, complete lookup. */
sealed interface PurchaseCheck {
    data object Clear : PurchaseCheck

    /**
     * Owned in the current answer: for a one-time target any known one-time product (a legacy one included), for a
     * subscription target any known Pro product.
     */
    data class AlreadyPro(val view: EntitlementView) : PurchaseCheck

    /** A subscription, known or not, still renews: buying the target as well bills twice. */
    data object RenewingSubscription : PurchaseCheck

    /** Play is still processing a payment for a Pro product; it refuses to sell another meanwhile. */
    data object PaymentPending : PurchaseCheck

    /** No complete answer in time: nothing is sold on a guess. */
    data class CouldNotVerify(val cause: BillingFailure) : PurchaseCheck
}

sealed interface OffersResult {
    /**
     * [unavailable]: configured products with nothing to offer here (pulled, not in this region, no eligible offer, or
     * not asked about because their product type failed). [failure]: why a product type failed, if one did.
     */
    data class Loaded(
        val offers: List<ProductOffer>,
        val unavailable: List<ProProduct>,
        val failure: BillingFailure? = null,
    ) : OffersResult

    /** Play couldn't be asked about any product type. */
    data class Failed(val cause: BillingFailure) : OffersResult
}

/** Something the upgrade screen can sell, as Play prices it for this user. */
data class ProductOffer(
    val product: ProProduct,
    /** The subscription offer; null for a one-time product. */
    val offer: Offer?,
    /** Play's formatted price; for a subscription, the recurring one (after any trial or intro phase). */
    val formattedPrice: String,
    /** ISO 8601 period of [formattedPrice] ("P1M"); null for a one-time product. */
    val billingPeriod: String?,
    /** The offer starts with a free phase. */
    val freeTrial: Boolean,
)

sealed interface LaunchResult {
    /** The sheet is open. How it ends arrives through the views and [PlayBilling.purchaseOutcomes], with [launchId]. */
    data class SheetShown(val launchId: Long) : LaunchResult

    /** [PlayBilling.busy] isn't [BusyState.Idle]: another launch is in flight, or a silent restore runs. */
    data object AlreadyBusy : LaunchResult

    /** The check inside the launch said no. */
    data class Blocked(val check: PurchaseCheck) : LaunchResult

    /** Play said the product is already owned, and a silent restore found it. */
    data class AlreadyOwnedRestored(val view: EntitlementView) : LaunchResult

    /** Play said already owned because it is still processing a payment for it. */
    data object AlreadyOwnedPending : LaunchResult

    /** Play said already owned, and the silent restore didn't find it: [cause] says why. */
    data class AlreadyOwnedUnreconciled(val cause: BillingFailure) : LaunchResult

    /**
     * Play cancelled the launch, or the screen it started from closed before the sheet could open. Nothing to tell the
     * user.
     */
    data object Cancelled : LaunchResult

    data class Failed(val cause: BillingFailure) : LaunchResult
}

/**
 * How a sheet ended without a purchase. [launchId]: the open sheet's launch, else the latest launch whose sheet opened
 * in this process, also for a callback Play sends after that sheet ended; null if none opened yet. Play's callbacks
 * name no launch: this is the latest sheet when the library processed the callback, not proof of where it came from.
 */
data class PurchaseOutcome(val launchId: Long?, val kind: Kind) {
    sealed interface Kind {
        data object Cancelled : Kind

        /**
         * Play said the product is already owned, and the silent lookup that followed found it, owned or with a
         * pending payment. The views show the current state, which a connection lost since can have withdrawn again.
         * The outcome arrives once that lookup finished, and outcomes Play reports meanwhile follow it; while it runs,
         * [PlayBilling.busy] is [BusyState.Restoring] with the named launch's product, unless another launch is in
         * flight or [PurchaseOutcome.launchId] is null. If the lookup didn't find it, the outcome is [Failed] instead:
         * [BillingFailure.OwnershipMismatch] after a complete answer without it (typically another Google account), else
         * why the lookup failed.
         */
        data object AlreadyOwned : Kind

        /**
         * Play ended a purchase attempt with BILLING_UNAVAILABLE in the purchase callback. Billing availability is
         * unchanged. With Play Billing Library 8.3, a declined test card ends this way after Play's own "Declined"
         * sheet; the code alone doesn't name the cause.
         */
        data object PaymentDeclined : Kind

        data class Failed(val cause: BillingFailure) : Kind
    }
}

/** What the purchase flow is doing, process-wide: every screen pauses its purchase actions while it isn't [Idle]. */
sealed interface BusyState {
    data object Idle : BusyState

    /** A launch for [product] is checking Play or opening the sheet. */
    data class Launching(val product: ProProduct) : BusyState

    /**
     * Play said [product] is already owned, and the library is restoring it silently: inside [PlayBilling.launch] before
     * it returns, or after a sheet ended that way ([PurchaseOutcome.Kind.AlreadyOwned]) until the lookup finishes.
     */
    data class Restoring(val product: ProProduct) : BusyState
}
