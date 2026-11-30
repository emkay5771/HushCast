package app.podiumpodcasts.podium.billing

import app.hushcast.automute.desktop.CloudAuthStore
import app.hushcast.automute.desktop.CloudEntitlementRepository
import app.hushcast.automute.desktop.CloudHttpTransport
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StripeWebBillingProviderTest {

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

    private fun providerReturningUrl(checkoutUrl: String): StripeWebBillingProvider {
        val transport = object : CloudHttpTransport {
            override suspend fun request(
                method: String,
                url: String,
                bearerToken: String?,
                jsonBody: String?
            ): CloudHttpTransport.HttpResponse {
                return CloudHttpTransport.HttpResponse(
                    code = 200,
                    body = """{"checkoutUrl":"$checkoutUrl"}"""
                )
            }
        }
        val repo = CloudEntitlementRepository(
            store = FakeAuthStore(),
            transport = transport,
            clockEpochSec = { 1_700_000_000L }
        )
        return StripeWebBillingProvider(repo)
    }

    @Test
    fun `rejects non-https and invalid checkout URLs without launching custom tab`() = runTest {
        val invalidUrls = listOf(
            "http://checkout.stripe.com/c/pay/cs_test_123",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://",
            "",
            "not-a-url"
        )
        for (url in invalidUrls) {
            var launched = false
            val provider = providerReturningUrl(url)
            val result = provider.executeExternalCheckout(HushCastPlans.PLAN_PLUS) {
                launched = true
            }
            assertFalse("Should not launch custom tab for invalid URL: $url", launched)
            assertTrue("Expected Failure for URL: $url, got $result", result is PurchaseResult.Failure)
        }
    }

    @Test
    fun `accepts valid https checkout URL and launches custom tab`() = runTest {
        var launchedUrl: String? = null
        val provider = providerReturningUrl("HTTPS://checkout.stripe.com/c/pay/cs_test_123")
        val result = provider.executeExternalCheckout(HushCastPlans.PLAN_PLUS) {
            launchedUrl = it
        }
        assertEquals("HTTPS://checkout.stripe.com/c/pay/cs_test_123", launchedUrl)
        assertTrue(result is PurchaseResult.PendingExternalCheckout)
        assertEquals(
            "HTTPS://checkout.stripe.com/c/pay/cs_test_123",
            (result as PurchaseResult.PendingExternalCheckout).checkoutUrl
        )
    }
}
