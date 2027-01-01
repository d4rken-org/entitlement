package eu.darken.entitlement.play

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.UnfetchedProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.core.Outcome
import com.android.billingclient.api.Purchase as PlayPurchase

/** The BillingClient boundary, as thin as BillingClient itself: callbacks, not suspension (see [PlayDriver]). */
internal interface BillingClientPort {
    /** A new client; [onPurchasesUpdated] receives every purchase update of its lifetime. */
    fun newClient(onPurchasesUpdated: (PlayResult, List<Purchase>) -> Unit): Client

    interface Client {
        fun startConnection(onSetupFinished: (PlayResult) -> Unit, onDisconnected: () -> Unit)
        fun endConnection()
        fun queryPurchases(type: ProductType, onResult: (PlayResult, List<Purchase>) -> Unit)
        fun acknowledge(token: String, onResult: (PlayResult) -> Unit)

        /** Details for [productIds], all of [type]: PBL 8.3 rejects a query that mixes product types. */
        fun queryProductDetails(type: ProductType, productIds: List<String>, onResult: (PlayResult, DetailsAnswer) -> Unit)

        /** Main thread only. Returns whether the sheet could open; how the purchase ends arrives as a purchase update. */
        fun launchBillingFlow(activity: Activity, details: Details, offerToken: String?): PlayResult

        /** Main thread only. False for an Activity that is finishing or destroyed. */
        fun canHost(activity: Activity): Boolean
    }
}

/** The real port: one BillingClient per [newClient]. */
internal class PlayBillingClientPort(private val context: Context) : BillingClientPort {

    override fun newClient(onPurchasesUpdated: (PlayResult, List<Purchase>) -> Unit): BillingClientPort.Client {
        val client = BillingClient.newBuilder(context)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .setListener { result, purchases -> onPurchasesUpdated(result.toPlayResult(), purchases.toPurchases()) }
            .build()
        return Client(client)
    }

    private class Client(private val client: BillingClient) : BillingClientPort.Client {
        override fun startConnection(onSetupFinished: (PlayResult) -> Unit, onDisconnected: () -> Unit) {
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) = onSetupFinished(result.toPlayResult())
                override fun onBillingServiceDisconnected() = onDisconnected()
            })
        }

        override fun endConnection() = client.endConnection()

        override fun queryPurchases(type: ProductType, onResult: (PlayResult, List<Purchase>) -> Unit) {
            val params = QueryPurchasesParams.newBuilder().setProductType(type.playType).build()
            client.queryPurchasesAsync(params) { result, purchases -> onResult(result.toPlayResult(), purchases.toPurchases()) }
        }

        override fun acknowledge(token: String, onResult: (PlayResult) -> Unit) {
            val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
            client.acknowledgePurchase(params) { result -> onResult(result.toPlayResult()) }
        }

        override fun queryProductDetails(
            type: ProductType,
            productIds: List<String>,
            onResult: (PlayResult, DetailsAnswer) -> Unit,
        ) {
            val products = productIds.map {
                QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type.playType).build()
            }
            val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()
            client.queryProductDetailsAsync(params) { result, answer ->
                val playResult = result.toPlayResult()
                // Nothing to map for a failure, and nothing that may hide its code.
                if (playResult.outcome != Outcome.OK) {
                    onResult(playResult, DetailsAnswer(emptyList()))
                    return@queryProductDetailsAsync
                }
                // On Play's callback thread: a mapping failure must end this call, not the app.
                val mapped = try {
                    DetailsAnswer(
                        answer.productDetailsList.orEmpty().map { it.toDetails() },
                        answer.unfetchedProductList.orEmpty().map {
                            Unfetched(
                                productId = it.productId,
                                type = it.productType.toProductType(),
                                invalidIdFormat = it.statusCode == UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT,
                                status = it.statusCode,
                            )
                        },
                    )
                } catch (e: Exception) {
                    onResult(PlayDriver.threw("product details mapping", e), DetailsAnswer(emptyList()))
                    return@queryProductDetailsAsync
                }
                onResult(playResult, mapped)
            }
        }

        override fun launchBillingFlow(activity: Activity, details: Details, offerToken: String?): PlayResult {
            val product = BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(details.handle as ProductDetails)
                .apply { if (offerToken != null) setOfferToken(offerToken) }
                .build()
            val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(product)).build()
            return client.launchBillingFlow(activity, params).toPlayResult()
        }

        override fun canHost(activity: Activity): Boolean = !activity.isFinishing && !activity.isDestroyed
    }

    private companion object {
        fun BillingResult.toPlayResult() = PlayResult(responseCode, debugMessage.orEmpty())

        val ProductType.playType: String
            get() = when (this) {
                ProductType.ONE_TIME -> BillingClient.ProductType.INAPP
                ProductType.SUBSCRIPTION -> BillingClient.ProductType.SUBS
            }

        fun String?.toProductType(): ProductType? = when (this) {
            BillingClient.ProductType.INAPP -> ProductType.ONE_TIME
            BillingClient.ProductType.SUBS -> ProductType.SUBSCRIPTION
            else -> null
        }

        fun ProductDetails.toDetails() = Details(
            productId = productId,
            type = productType.toProductType(),
            oneTimePrice = oneTimePurchaseOfferDetails?.formattedPrice,
            offers = subscriptionOfferDetails.orEmpty().map { offer ->
                OfferDetails(
                    basePlanId = offer.basePlanId,
                    offerId = offer.offerId,
                    offerToken = offer.offerToken,
                    phases = offer.pricingPhases.pricingPhaseList.map {
                        PricingPhase(it.formattedPrice, it.billingPeriod, it.priceAmountMicros)
                    },
                )
            },
            handle = this,
        )

        /** Copies everything it keeps: nothing BillingClient hands over stays shared with it. */
        fun List<PlayPurchase>?.toPurchases(): List<Purchase> = orEmpty().map { p ->
            Purchase(
                token = p.purchaseToken,
                productIds = p.products.toList(),
                state = when (p.purchaseState) {
                    PlayPurchase.PurchaseState.PURCHASED -> PurchaseState.PURCHASED
                    PlayPurchase.PurchaseState.PENDING -> PurchaseState.PENDING
                    else -> PurchaseState.OTHER
                },
                purchaseTime = p.purchaseTime,
                acknowledged = p.isAcknowledged,
                autoRenewing = p.isAutoRenewing,
            )
        }
    }
}
