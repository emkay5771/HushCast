package app.podiumpodcasts.podium.billing

import android.app.Activity
import android.content.Context
import app.hushcast.automute.desktop.CloudEntitlementRepository
import app.hushcast.automute.desktop.CloudEntitlementState
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Google Play Billing Library (9.1.0) [BillingProvider] implementation.
 */
class PlayBillingProvider(
    context: Context,
    private val entitlementRepository: CloudEntitlementRepository
) : BillingProvider, PurchasesUpdatedListener {

    private val appContext = context.applicationContext
    private val _availablePlans = MutableStateFlow(HushCastPlans.defaultPlans)
    override val availablePlans: StateFlow<List<SubscriptionPlan>> = _availablePlans.asStateFlow()

    private val connectMutex = Mutex()
    private val purchaseMutex = Mutex()
    private var pendingPurchase: CompletableDeferred<Pair<BillingResult, List<Purchase>?>>? = null
    private var cachedProducts: Map<String, ProductDetails> = emptyMap()

    private val billingClient: BillingClient by lazy {
        BillingClient.newBuilder(appContext)
            .setListener(this)
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .build()
            )
            .build()
    }

    override fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
        pendingPurchase?.complete(billingResult to purchases?.toList())
    }

    override suspend fun refreshCatalog() {
        runCatching {
            ensureConnected()
            val details = queryAllProductDetails()
            cachedProducts = details.associateBy { it.productId }
            _availablePlans.value = HushCastPlans.defaultPlans.map { plan ->
                val pd = plan.playProductId?.let { cachedProducts[it] } ?: return@map plan
                val formattedPrice = when (plan.kind) {
                    BillingKind.SUBSCRIPTION -> pd.subscriptionOfferDetails
                        ?.firstOrNull()
                        ?.pricingPhases
                        ?.pricingPhaseList
                        ?.firstOrNull()
                        ?.formattedPrice
                    BillingKind.TOPUP -> pd.oneTimePurchaseOfferDetails?.formattedPrice
                    else -> null
                }
                if (formattedPrice.isNullOrBlank()) plan
                else plan.copy(
                    priceLabel = if (plan.kind == BillingKind.SUBSCRIPTION) "$formattedPrice/mo" else formattedPrice
                )
            }
        }
    }

    override suspend fun launchPurchase(activity: Activity, planId: String): PurchaseResult {
        return try {
            when (planId) {
                HushCastPlans.PLAN_FREE -> PurchaseResult.Success(entitlementRepository.entitlementState.value)
                HushCastPlans.PLAN_TRIAL -> {
                    entitlementRepository.activateTrialIfEligible().fold(
                        onSuccess = { PurchaseResult.Success(it) },
                        onFailure = { PurchaseResult.Failure(it.message ?: "Trial activation failed", it) }
                    )
                }
                else -> purchaseMutex.withLock {
                    launchPlayBillingFlow(activity, planId)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            PurchaseResult.Failure(t.message ?: "Google Play purchase failed", t)
        }
    }

    private suspend fun launchPlayBillingFlow(activity: Activity, planId: String): PurchaseResult {
        val plan = HushCastPlans.defaultPlans.firstOrNull { it.id == planId }
            ?: return PurchaseResult.Failure("Unknown plan: $planId")
        val productId = plan.playProductId
            ?: return PurchaseResult.Failure("Plan $planId is not purchasable on Google Play")

        ensureConnected()
        if (cachedProducts[productId] == null) {
            val details = queryAllProductDetails()
            cachedProducts = details.associateBy { it.productId }
        }
        val productDetails = cachedProducts[productId]
            ?: return PurchaseResult.Failure("Product $productId is not available in Play Store yet")

        val productParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(productDetails)
        if (plan.kind == BillingKind.SUBSCRIPTION) {
            val offerToken = productDetails.subscriptionOfferDetails?.firstOrNull()?.offerToken
                ?: return PurchaseResult.Failure("No active subscription offer for $productId")
            productParamsBuilder.setOfferToken(offerToken)
        }

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParamsBuilder.build()))
            .build()

        val deferred = CompletableDeferred<Pair<BillingResult, List<Purchase>?>>()
        pendingPurchase = deferred
        val launchResult = withContext(Dispatchers.Main) {
            billingClient.launchBillingFlow(activity, flowParams)
        }
        if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
            pendingPurchase = null
            return if (launchResult.responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
                PurchaseResult.Cancelled
            } else {
                PurchaseResult.Failure("Play Billing error (${launchResult.responseCode}): ${launchResult.debugMessage}")
            }
        }

        val (result, purchases) = try {
            deferred.await()
        } finally {
            pendingPurchase = null
        }

        return when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val purchase = purchases?.firstOrNull { productId in it.products }
                    ?: return PurchaseResult.Failure("Purchase completed without matching product")
                handleVerifiedPurchase(purchase, productId, isConsumable = plan.kind == BillingKind.TOPUP)
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> PurchaseResult.Cancelled
            else -> PurchaseResult.Failure("Play Billing error (${result.responseCode}): ${result.debugMessage}")
        }
    }

    private suspend fun handleVerifiedPurchase(
        purchase: Purchase,
        productId: String,
        isConsumable: Boolean
    ): PurchaseResult {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) {
            return PurchaseResult.Failure("Purchase is pending confirmation in Google Play")
        }
        val verified = entitlementRepository.verifyPlayPurchase(
            purchaseToken = purchase.purchaseToken,
            productId = productId
        ).getOrElse { err ->
            return PurchaseResult.Failure(err.message ?: "Server purchase verification failed", err)
        }
        if (isConsumable) {
            billingClient.consumePurchase(
                ConsumeParams.newBuilder()
                    .setPurchaseToken(purchase.purchaseToken)
                    .build()
            )
        } else if (!purchase.isAcknowledged) {
            billingClient.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder()
                    .setPurchaseToken(purchase.purchaseToken)
                    .build()
            )
        }
        return PurchaseResult.Success(verified)
    }

    internal data class RestorablePurchase(
        val purchaseToken: String,
        val products: List<String>,
        val isPurchased: Boolean,
        val isAcknowledged: Boolean
    )

    internal data class QueryPurchasesOutcome(
        val responseCode: Int,
        val debugMessage: String,
        val purchases: List<RestorablePurchase>
    )

    internal interface RestoreGateway {
        suspend fun ensureConnected()
        suspend fun queryPurchases(productType: String): QueryPurchasesOutcome
        suspend fun consumePurchase(purchaseToken: String)
        suspend fun acknowledgePurchase(purchaseToken: String)
    }

    private val defaultRestoreGateway = object : RestoreGateway {
        override suspend fun ensureConnected() = this@PlayBillingProvider.ensureConnected()

        override suspend fun queryPurchases(productType: String): QueryPurchasesOutcome {
            val res = billingClient.queryPurchasesAsync(
                QueryPurchasesParams.newBuilder()
                    .setProductType(productType)
                    .build()
            )
            return QueryPurchasesOutcome(
                responseCode = res.billingResult.responseCode,
                debugMessage = res.billingResult.debugMessage,
                purchases = res.purchasesList.map {
                    RestorablePurchase(
                        purchaseToken = it.purchaseToken,
                        products = it.products,
                        isPurchased = it.purchaseState == Purchase.PurchaseState.PURCHASED,
                        isAcknowledged = it.isAcknowledged
                    )
                }
            )
        }

        override suspend fun consumePurchase(purchaseToken: String) {
            billingClient.consumePurchase(
                ConsumeParams.newBuilder().setPurchaseToken(purchaseToken).build()
            )
        }

        override suspend fun acknowledgePurchase(purchaseToken: String) {
            billingClient.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()
            )
        }
    }

    override suspend fun restorePurchases(): Result<CloudEntitlementState> =
        restoreVerifiedPurchases(entitlementRepository, defaultRestoreGateway)

    companion object {
        internal suspend fun restoreVerifiedPurchases(
            entitlementRepository: CloudEntitlementRepository,
            gateway: RestoreGateway
        ): Result<CloudEntitlementState> {
            return try {
                gateway.ensureConnected()
                val subs = gateway.queryPurchases(BillingClient.ProductType.SUBS)
                if (subs.responseCode != BillingClient.BillingResponseCode.OK) {
                    return Result.failure(
                        IllegalStateException("Play Billing queryPurchases(SUBS) failed (${subs.responseCode}): ${subs.debugMessage}")
                    )
                }
                val inapp = gateway.queryPurchases(BillingClient.ProductType.INAPP)
                if (inapp.responseCode != BillingClient.BillingResponseCode.OK) {
                    return Result.failure(
                        IllegalStateException("Play Billing queryPurchases(INAPP) failed (${inapp.responseCode}): ${inapp.debugMessage}")
                    )
                }
                val allPurchases = (subs.purchases + inapp.purchases).filter { it.isPurchased }

                var firstVerificationFailure: Throwable? = null
                for (purchase in allPurchases) {
                    val productId = purchase.products.firstOrNull() ?: continue
                    val isConsumable = productId == HushCastPlans.PLAY_PRODUCT_TOPUP_20H
                    val verifyResult = entitlementRepository.verifyPlayPurchase(purchase.purchaseToken, productId)
                    if (verifyResult.isFailure) {
                        if (firstVerificationFailure == null) {
                            firstVerificationFailure = verifyResult.exceptionOrNull()
                                ?: IllegalStateException("Server verification failed for $productId")
                        }
                        continue
                    }
                    if (isConsumable) {
                        gateway.consumePurchase(purchase.purchaseToken)
                    } else if (!purchase.isAcknowledged) {
                        gateway.acknowledgePurchase(purchase.purchaseToken)
                    }
                }
                if (firstVerificationFailure != null) {
                    return Result.failure(firstVerificationFailure)
                }
                entitlementRepository.refreshEntitlement()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    private suspend fun queryAllProductDetails(): List<ProductDetails> {
        val subsParams = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(HushCastPlans.PLAY_PRODUCT_PLUS, HushCastPlans.PLAY_PRODUCT_PRO).map { id ->
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(id)
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build()
                }
            )
            .build()
        val inappParams = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(HushCastPlans.PLAY_PRODUCT_TOPUP_20H)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build()
                )
            )
            .build()
        val subsRes = billingClient.queryProductDetails(subsParams)
        val inappRes = billingClient.queryProductDetails(inappParams)
        return (subsRes.productDetailsList.orEmpty() + inappRes.productDetailsList.orEmpty())
    }

    private suspend fun ensureConnected() = connectMutex.withLock {
        if (billingClient.isReady) return@withLock
        suspendCancellableCoroutine<Unit> { cont ->
            billingClient.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(billingResult: BillingResult) {
                    if (!cont.isActive) return
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        cont.resume(Unit)
                    } else {
                        cont.resumeWith(
                            Result.failure(
                                IllegalStateException("Play Billing setup failed (${billingResult.responseCode}): ${billingResult.debugMessage}")
                            )
                        )
                    }
                }

                override fun onBillingServiceDisconnected() {
                    if (cont.isActive) {
                        cont.resumeWith(Result.failure(IllegalStateException("Play Billing service disconnected")))
                    }
                }
            })
        }
    }
}
