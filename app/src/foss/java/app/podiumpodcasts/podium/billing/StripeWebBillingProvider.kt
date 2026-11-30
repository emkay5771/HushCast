package app.podiumpodcasts.podium.billing

import android.app.Activity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import app.hushcast.automute.desktop.CloudEntitlementRepository
import app.hushcast.automute.desktop.CloudEntitlementState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI

/**
 * Alternate / Stripe Web Billing provider opening Stripe Checkout in Chrome Custom Tabs.
 */
class StripeWebBillingProvider(
    private val entitlementRepository: CloudEntitlementRepository
) : BillingProvider {

    private val _availablePlans = MutableStateFlow(HushCastPlans.defaultPlans)
    override val availablePlans: StateFlow<List<SubscriptionPlan>> = _availablePlans.asStateFlow()

    override suspend fun launchPurchase(activity: Activity, planId: String): PurchaseResult {
        return try {
            when (planId) {
                HushCastPlans.PLAN_FREE -> PurchaseResult.Success(entitlementRepository.entitlementState.value)
                HushCastPlans.PLAN_TRIAL -> {
                    val res = entitlementRepository.activateTrialIfEligible()
                    res.fold(
                        onSuccess = { PurchaseResult.Success(it) },
                        onFailure = { PurchaseResult.Failure(it.message ?: "Trial activation failed", it) }
                    )
                }
                else -> executeExternalCheckout(planId) { validUrl ->
                    CustomTabsIntent.Builder()
                        .setShowTitle(true)
                        .build()
                        .launchUrl(activity, validUrl.toUri())
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            PurchaseResult.Failure(t.message ?: "Unable to start web checkout", t)
        }
    }

    internal suspend fun executeExternalCheckout(
        planId: String,
        launchTab: (String) -> Unit
    ): PurchaseResult {
        val rawUrl = entitlementRepository.createStripeCheckoutUrl(planId).getOrThrow()
        val validUrl = validateCheckoutUrl(rawUrl).getOrElse { err ->
            return PurchaseResult.Failure(err.message ?: "Invalid checkout URL", err)
        }
        launchTab(validUrl)
        return PurchaseResult.PendingExternalCheckout(validUrl)
    }

    internal fun validateCheckoutUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Checkout URL must use https://"))
        }
        val uri = runCatching { URI(trimmed) }.getOrElse {
            return Result.failure(IllegalArgumentException("Invalid checkout URL", it))
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("Checkout URL must have a valid https host"))
        }
        return Result.success(trimmed)
    }

    override suspend fun restorePurchases(): Result<CloudEntitlementState> =
        entitlementRepository.refreshEntitlement()
}
