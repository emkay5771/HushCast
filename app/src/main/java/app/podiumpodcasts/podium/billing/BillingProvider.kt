package app.podiumpodcasts.podium.billing

import android.app.Activity
import app.hushcast.automute.desktop.CloudEntitlementState
import kotlinx.coroutines.flow.StateFlow

enum class BillingKind {
    FREE_LOCAL,
    TRIAL,
    SUBSCRIPTION,
    TOPUP
}

data class SubscriptionPlan(
    val id: String,
    val title: String,
    val subtitle: String,
    val priceLabel: String,
    val hoursLabel: String,
    val kind: BillingKind,
    val playProductId: String? = null,
    val isRecommended: Boolean = false,
    val badge: String? = null
)

sealed interface PurchaseResult {
    data class Success(val entitlement: CloudEntitlementState) : PurchaseResult
    data class PendingExternalCheckout(val checkoutUrl: String) : PurchaseResult
    data object Cancelled : PurchaseResult
    data class Failure(val message: String, val cause: Throwable? = null) : PurchaseResult
}

interface BillingProvider {
    val availablePlans: StateFlow<List<SubscriptionPlan>>
    suspend fun launchPurchase(activity: Activity, planId: String): PurchaseResult
    suspend fun restorePurchases(): Result<CloudEntitlementState>

    /** Reloads store prices.  Only the Play provider has a store catalog to load. */
    suspend fun refreshCatalog() {}
}

object HushCastPlans {
    const val PLAN_FREE = "free"
    const val PLAN_TRIAL = "trial"
    const val PLAN_PLUS = "plus"
    const val PLAN_PRO = "pro"
    const val PLAN_TOPUP_20H = "topup_20h"

    const val PLAY_PRODUCT_PLUS = "hushcast_plus_monthly"
    const val PLAY_PRODUCT_PRO = "hushcast_pro_monthly"
    const val PLAY_PRODUCT_TOPUP_20H = "hushcast_topup_20h"

    val defaultPlans: List<SubscriptionPlan> = listOf(
        SubscriptionPlan(
            id = PLAN_TRIAL,
            title = "Free Cloud Trial",
            subtitle = "Try cloud GPU transcription & ad-skipping with zero setup",
            priceLabel = "Free",
            hoursLabel = "4 hours included",
            kind = BillingKind.TRIAL,
            badge = "No card needed"
        ),
        SubscriptionPlan(
            id = PLAN_PLUS,
            title = "HushCast Plus",
            subtitle = "Fast cloud processing for daily podcast listeners",
            priceLabel = "\$4.99/mo",
            hoursLabel = "25 hours / month",
            kind = BillingKind.SUBSCRIPTION,
            playProductId = PLAY_PRODUCT_PLUS,
            isRecommended = true,
            badge = "Most popular"
        ),
        SubscriptionPlan(
            id = PLAN_PRO,
            title = "HushCast Pro",
            subtitle = "High-volume cloud processing for heavy listeners",
            priceLabel = "\$9.99/mo",
            hoursLabel = "65 hours / month",
            kind = BillingKind.SUBSCRIPTION,
            playProductId = PLAY_PRODUCT_PRO
        ),
        SubscriptionPlan(
            id = PLAN_TOPUP_20H,
            title = "20-Hour Top-Up",
            subtitle = "Extra cloud hours that never expire while active",
            priceLabel = "\$2.99",
            hoursLabel = "+20 hours",
            kind = BillingKind.TOPUP,
            playProductId = PLAY_PRODUCT_TOPUP_20H
        ),
        SubscriptionPlan(
            id = PLAN_FREE,
            title = "Free Local / BYO",
            subtitle = "Run on-device AI or connect your own desktop / Modal worker",
            priceLabel = "\$0",
            hoursLabel = "Unlimited local",
            kind = BillingKind.FREE_LOCAL
        )
    )

    fun planIdForPlayProduct(productId: String): String? = when (productId) {
        PLAY_PRODUCT_PLUS -> PLAN_PLUS
        PLAY_PRODUCT_PRO -> PLAN_PRO
        PLAY_PRODUCT_TOPUP_20H -> PLAN_TOPUP_20H
        else -> null
    }
}
