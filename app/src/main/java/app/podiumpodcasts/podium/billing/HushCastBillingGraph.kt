package app.podiumpodcasts.podium.billing

import android.content.Context
import app.hushcast.automute.desktop.CloudEntitlementRepository
import app.hushcast.automute.desktop.DesktopWorkerClient
import app.hushcast.automute.engine.HushCastPrefs
import app.hushcast.automute.engine.WorkerMode
import app.podiumpodcasts.podium.BuildConfig

/**
 * Lazy singleton wiring for HushCast Cloud entitlement and billing providers.
 */
object HushCastBillingGraph {
    @Volatile
    private var repository: CloudEntitlementRepository? = null

    @Volatile
    private var provider: BillingProvider? = null

    fun entitlementRepository(context: Context): CloudEntitlementRepository {
        return repository ?: synchronized(this) {
            repository ?: run {
                val appContext = context.applicationContext
                if (BuildConfig.HUSHCAST_CLOUD_URL.isNotBlank()) {
                    HushCastPrefs.setCloudBaseUrl(appContext, BuildConfig.HUSHCAST_CLOUD_URL)
                }
                CloudEntitlementRepository(appContext).also { repo ->
                    repository = repo
                    DesktopWorkerClient.cloudTokenRefresher = {
                        if (HushCastPrefs.getWorkerMode(appContext) == WorkerMode.HUSHCAST_CLOUD) {
                            repo.ensureValidToken(forceRefresh = true).getOrNull()
                        } else {
                            null
                        }
                    }
                }
            }
        }
    }

    /**
     * The one billing provider this build has: Google Play Billing in the Play build, Stripe
     * web checkout in the GitHub build (see each flavor's `BillingFlavor`).  A Play build never
     * contains another payment method.
     */
    fun billingProvider(context: Context): BillingProvider {
        return provider ?: synchronized(this) {
            provider ?: BillingFlavor.createProvider(
                context = context.applicationContext,
                entitlementRepository = entitlementRepository(context)
            ).also { provider = it }
        }
    }

    /** Whether "Manage subscription" should open Google Play's subscriptions page. */
    val managesSubscriptionsInPlay: Boolean get() = BillingFlavor.MANAGES_SUBSCRIPTIONS_IN_PLAY
}

/**
 * HushCast Cloud is built but not launched: the server still needs the fixes in the release
 * review (quota, purchase checks, renewals, cache access).  While this is false, no screen
 * offers the cloud and the app never contacts the cloud server.  Turn it on for a build with
 * `-PhushcastCloudEnabled=true`.
 */
object HushCastCloudFeature {
    val enabled: Boolean get() = BuildConfig.HUSHCAST_CLOUD_ENABLED
}
