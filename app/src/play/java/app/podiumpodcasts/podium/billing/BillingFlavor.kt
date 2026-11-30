package app.podiumpodcasts.podium.billing

import android.content.Context
import app.hushcast.automute.desktop.CloudEntitlementRepository

/**
 * Play build: Google Play Billing only.  Google Play's Payments policy bars in-app buttons or
 * links to any other payment method, so this source set has no Stripe code at all.
 */
internal object BillingFlavor {
    fun createProvider(context: Context, entitlementRepository: CloudEntitlementRepository): BillingProvider =
        PlayBillingProvider(
            context = context.applicationContext,
            entitlementRepository = entitlementRepository
        )

    /** Subscriptions bought here are managed on Google Play's subscriptions page. */
    const val MANAGES_SUBSCRIPTIONS_IN_PLAY: Boolean = true
}
