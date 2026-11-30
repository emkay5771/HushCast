package app.podiumpodcasts.podium.billing

import android.content.Context
import app.hushcast.automute.desktop.CloudEntitlementRepository

/**
 * GitHub (foss) build: web checkout through Stripe.  No Google Play Billing library: the
 * GitHub APK must work on phones without Play services, and Restore just re-reads the
 * entitlement from HushCast Cloud.
 */
internal object BillingFlavor {
    @Suppress("UNUSED_PARAMETER")
    fun createProvider(context: Context, entitlementRepository: CloudEntitlementRepository): BillingProvider =
        StripeWebBillingProvider(entitlementRepository)

    /** Stripe subscriptions are not on Google Play's subscriptions page. */
    const val MANAGES_SUBSCRIPTIONS_IN_PLAY: Boolean = false
}
