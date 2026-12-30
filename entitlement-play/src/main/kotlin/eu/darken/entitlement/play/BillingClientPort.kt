package eu.darken.entitlement.play

import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.QueryPurchasesParams
import eu.darken.entitlement.ProductType
import com.android.billingclient.api.Purchase as PlayPurchase

/**
 * The BillingClient boundary, as thin as BillingClient itself: callbacks, not suspension, so the driver can post each
 * answer from Play's own callback thread and the owner sees query results and disconnects in Play's order.
 */
internal interface BillingClientPort {
    /** A new client; [onPurchasesUpdated] receives every purchase update of its lifetime. */
    fun newClient(onPurchasesUpdated: (PlayResult, List<Purchase>) -> Unit): Client

    interface Client {
        fun startConnection(onSetupFinished: (PlayResult) -> Unit, onDisconnected: () -> Unit)
        fun endConnection()
        fun queryPurchases(type: ProductType, onResult: (PlayResult, List<Purchase>) -> Unit)
        fun acknowledge(token: String, onResult: (PlayResult) -> Unit)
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
            val params = QueryPurchasesParams.newBuilder()
                .setProductType(
                    when (type) {
                        ProductType.ONE_TIME -> BillingClient.ProductType.INAPP
                        ProductType.SUBSCRIPTION -> BillingClient.ProductType.SUBS
                    },
                )
                .build()
            client.queryPurchasesAsync(params) { result, purchases -> onResult(result.toPlayResult(), purchases.toPurchases()) }
        }

        override fun acknowledge(token: String, onResult: (PlayResult) -> Unit) {
            val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
            client.acknowledgePurchase(params) { result -> onResult(result.toPlayResult()) }
        }
    }

    private companion object {
        fun BillingResult.toPlayResult() = PlayResult(responseCode, debugMessage.orEmpty())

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
