package app.podiumpodcasts.podium.billing

import app.hushcast.automute.desktop.CloudAuthStore
import app.hushcast.automute.desktop.CloudEntitlementRepository
import app.hushcast.automute.desktop.CloudHttpTransport
import com.android.billingclient.api.BillingClient
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayBillingProviderTest {

    private class FakeAuthStore : CloudAuthStore {
        private var jwt = "jwt-ok"
        private var exp = 2_000_000_000L
        private var cached: String? = null
        override fun getBaseUrl(): String = "https://api.hushcast.app"
        override fun getDeviceId(): String = "dev-1"
        override fun getJwt(): String = jwt
        override fun getJwtExpiresEpochSec(): Long = exp
        override fun setJwt(token: String, expiresAtEpochSec: Long) {
            jwt = token
            exp = expiresAtEpochSec
        }
        override fun getCachedEntitlementJson(): String? = cached
        override fun setCachedEntitlementJson(json: String?) {
            cached = json
        }
        override fun clearAuth() {
            jwt = ""
            exp = 0L
            cached = null
        }
    }

    private fun repoWithVerifyStatus(verifyCode: Int): CloudEntitlementRepository {
        val transport = object : CloudHttpTransport {
            override suspend fun request(
                method: String,
                url: String,
                bearerToken: String?,
                jsonBody: String?
            ): CloudHttpTransport.HttpResponse {
                return when {
                    url.endsWith("/v1/billing/play/verify") -> {
                        if (verifyCode in 200..299) {
                            CloudHttpTransport.HttpResponse(
                                code = verifyCode,
                                body = """{"planId":"plus","status":"ACTIVE","provider":"PLAY","includedSeconds":90000,"usedSeconds":0,"topupSeconds":72000,"remainingSeconds":162000}"""
                            )
                        } else {
                            CloudHttpTransport.HttpResponse(
                                code = verifyCode,
                                body = """{"error":"INVALID_PURCHASE"}"""
                            )
                        }
                    }
                    url.endsWith("/v1/me/entitlement") -> CloudHttpTransport.HttpResponse(
                        code = 200,
                        body = """{"planId":"plus","status":"ACTIVE","provider":"PLAY","includedSeconds":90000,"usedSeconds":0,"topupSeconds":72000,"remainingSeconds":162000}"""
                    )
                    else -> CloudHttpTransport.HttpResponse(code = 404, body = "")
                }
            }
        }
        return CloudEntitlementRepository(
            store = FakeAuthStore(),
            transport = transport,
            clockEpochSec = { 1_700_000_000L }
        )
    }

    @Test
    fun `restorePurchases does not consume or acknowledge when verifyPlayPurchase fails`() = runTest {
        val consumed = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        val gateway = object : PlayBillingProvider.RestoreGateway {
            override suspend fun ensureConnected() {}
            override suspend fun queryPurchases(productType: String): PlayBillingProvider.QueryPurchasesOutcome {
                return when (productType) {
                    BillingClient.ProductType.SUBS -> PlayBillingProvider.QueryPurchasesOutcome(
                        responseCode = BillingClient.BillingResponseCode.OK,
                        debugMessage = "",
                        purchases = listOf(
                            PlayBillingProvider.RestorablePurchase(
                                purchaseToken = "sub-tok",
                                products = listOf(HushCastPlans.PLAY_PRODUCT_PLUS),
                                isPurchased = true,
                                isAcknowledged = false
                            )
                        )
                    )
                    else -> PlayBillingProvider.QueryPurchasesOutcome(
                        responseCode = BillingClient.BillingResponseCode.OK,
                        debugMessage = "",
                        purchases = listOf(
                            PlayBillingProvider.RestorablePurchase(
                                purchaseToken = "topup-tok",
                                products = listOf(HushCastPlans.PLAY_PRODUCT_TOPUP_20H),
                                isPurchased = true,
                                isAcknowledged = false
                            )
                        )
                    )
                }
            }
            override suspend fun consumePurchase(purchaseToken: String) {
                consumed += purchaseToken
            }
            override suspend fun acknowledgePurchase(purchaseToken: String) {
                acknowledged += purchaseToken
            }
        }

        val result = PlayBillingProvider.restoreVerifiedPurchases(
            entitlementRepository = repoWithVerifyStatus(400),
            gateway = gateway
        )
        assertTrue(result.isFailure)
        assertTrue("Must not consume unverified topup", consumed.isEmpty())
        assertTrue("Must not acknowledge unverified sub", acknowledged.isEmpty())
    }

    @Test
    fun `restorePurchases consumes topup and acknowledges sub only after verifyPlayPurchase succeeds`() = runTest {
        val consumed = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        val gateway = object : PlayBillingProvider.RestoreGateway {
            override suspend fun ensureConnected() {}
            override suspend fun queryPurchases(productType: String): PlayBillingProvider.QueryPurchasesOutcome {
                return when (productType) {
                    BillingClient.ProductType.SUBS -> PlayBillingProvider.QueryPurchasesOutcome(
                        responseCode = BillingClient.BillingResponseCode.OK,
                        debugMessage = "",
                        purchases = listOf(
                            PlayBillingProvider.RestorablePurchase(
                                purchaseToken = "sub-tok",
                                products = listOf(HushCastPlans.PLAY_PRODUCT_PLUS),
                                isPurchased = true,
                                isAcknowledged = false
                            )
                        )
                    )
                    else -> PlayBillingProvider.QueryPurchasesOutcome(
                        responseCode = BillingClient.BillingResponseCode.OK,
                        debugMessage = "",
                        purchases = listOf(
                            PlayBillingProvider.RestorablePurchase(
                                purchaseToken = "topup-tok",
                                products = listOf(HushCastPlans.PLAY_PRODUCT_TOPUP_20H),
                                isPurchased = true,
                                isAcknowledged = false
                            )
                        )
                    )
                }
            }
            override suspend fun consumePurchase(purchaseToken: String) {
                consumed += purchaseToken
            }
            override suspend fun acknowledgePurchase(purchaseToken: String) {
                acknowledged += purchaseToken
            }
        }

        val result = PlayBillingProvider.restoreVerifiedPurchases(
            entitlementRepository = repoWithVerifyStatus(200),
            gateway = gateway
        )
        assertTrue(result.isSuccess)
        assertEquals(listOf("topup-tok"), consumed)
        assertEquals(listOf("sub-tok"), acknowledged)
    }

    @Test
    fun `restorePurchases propagates queryPurchasesAsync failure instead of swallowing`() = runTest {
        val gateway = object : PlayBillingProvider.RestoreGateway {
            override suspend fun ensureConnected() {}
            override suspend fun queryPurchases(productType: String): PlayBillingProvider.QueryPurchasesOutcome {
                return PlayBillingProvider.QueryPurchasesOutcome(
                    responseCode = BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                    debugMessage = "Billing unavailable",
                    purchases = emptyList()
                )
            }
            override suspend fun consumePurchase(purchaseToken: String) {}
            override suspend fun acknowledgePurchase(purchaseToken: String) {}
        }

        val result = PlayBillingProvider.restoreVerifiedPurchases(
            entitlementRepository = repoWithVerifyStatus(200),
            gateway = gateway
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("queryPurchases") == true)
    }
}
