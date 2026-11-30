package app.hushcast.automute.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class CloudEntitlementRepositoryTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    private val authCalls = AtomicInteger(0)
    private var currentToken = "jwt-token-1"
    private var failNextEntitlementWith401 = false
    private var currentEntitlementJson = """
        {
          "planId": "free",
          "status": "EXPIRED",
          "provider": "NONE",
          "periodEndEpochSec": null,
          "includedSeconds": 0,
          "usedSeconds": 0,
          "topupSeconds": 0,
          "remainingSeconds": 0
        }
    """.trimIndent()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/auth/device") { ex ->
            authCalls.incrementAndGet()
            val body = ex.requestBody.bufferedReader().readText()
            assertTrue(body.contains("device-uuid-123"))
            val resp = """{"accessToken":"$currentToken","userId":"usr_1","expiresAtEpochSec":2000000000}"""
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/me/entitlement") { ex ->
            if (failNextEntitlementWith401) {
                failNextEntitlementWith401 = false
                val bytes = """{"error":"UNAUTHORIZED"}""".toByteArray()
                ex.sendResponseHeaders(401, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
                return@createContext
            }
            val auth = ex.requestHeaders.getFirst("Authorization")
            assertEquals("Bearer $currentToken", auth)
            val bytes = currentEntitlementJson.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/me/trial") { ex ->
            assertEquals("POST", ex.requestMethod)
            val resp = """
                {
                  "planId": "trial",
                  "status": "ACTIVE",
                  "provider": "TRIAL",
                  "periodEndEpochSec": 1900000000,
                  "includedSeconds": 14400,
                  "usedSeconds": 0,
                  "topupSeconds": 0,
                  "remainingSeconds": 14400
                }
            """.trimIndent()
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/billing/play/verify") { ex ->
            val body = ex.requestBody.bufferedReader().readText()
            assertTrue(body.contains("play-tok-999"))
            assertTrue(body.contains("hushcast_plus_monthly"))
            val resp = """
                {
                  "planId": "plus",
                  "status": "ACTIVE",
                  "provider": "PLAY",
                  "periodEndEpochSec": 1900000000,
                  "includedSeconds": 90000,
                  "usedSeconds": 0,
                  "topupSeconds": 0,
                  "remainingSeconds": 90000
                }
            """.trimIndent()
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/billing/stripe/checkout") { ex ->
            val body = ex.requestBody.bufferedReader().readText()
            assertTrue(body.contains("pro"))
            val resp = """{"checkoutUrl":"https://checkout.stripe.com/c/pay/cs_test_123"}"""
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/me") { ex ->
            assertEquals("DELETE", ex.requestMethod)
            val resp = """{"deleted":true}"""
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private class InMemoryAuthStore(private val url: String) : CloudAuthStore {
        private var jwt = ""
        private var exp = 0L
        private var cachedJson: String? = null
        override fun getBaseUrl(): String = url
        override fun getDeviceId(): String = "device-uuid-123"
        override fun getJwt(): String = jwt
        override fun getJwtExpiresEpochSec(): Long = exp
        override fun setJwt(token: String, expiresAtEpochSec: Long) {
            jwt = token
            exp = expiresAtEpochSec
        }
        override fun getCachedEntitlementJson(): String? = cachedJson
        override fun setCachedEntitlementJson(json: String?) {
            cachedJson = json
        }
        override fun clearAuth() {
            jwt = ""
            exp = 0L
            cachedJson = null
        }
    }

    @Test
    fun `device auth, trial activation, play verify, stripe checkout, and delete account`() = runBlocking {
        val store = InMemoryAuthStore(baseUrl)
        val repo = CloudEntitlementRepository(store = store, clockEpochSec = { 1_700_000_000L })

        val initial = repo.refreshEntitlement().getOrThrow()
        assertEquals("free", initial.planId)
        assertFalse(initial.hasActiveCloudAccess)
        assertEquals(1, authCalls.get())

        val trial = repo.activateTrialIfEligible().getOrThrow()
        assertEquals("trial", trial.planId)
        assertEquals(14400, trial.remainingSeconds)
        assertTrue(trial.hasActiveCloudAccess)

        val verified = repo.verifyPlayPurchase("play-tok-999", "hushcast_plus_monthly").getOrThrow()
        assertEquals("plus", verified.planId)
        assertEquals("PLAY", verified.provider)
        assertEquals(90000, verified.includedSeconds)

        val checkoutUrl = repo.createStripeCheckoutUrl("pro").getOrThrow()
        assertEquals("https://checkout.stripe.com/c/pay/cs_test_123", checkoutUrl)

        repo.deleteCloudAccount().getOrThrow()
        assertEquals("", store.getJwt())
        assertNull(store.getCachedEntitlementJson())
        assertEquals("free", repo.entitlementState.value.planId)
        assertFalse(repo.entitlementState.value.hasActiveCloudAccess)
    }

    @Test
    fun `401 triggers re-auth and retry once`() = runBlocking {
        val store = InMemoryAuthStore(baseUrl)
        store.setJwt("stale-jwt", 2_000_000_000L)
        failNextEntitlementWith401 = true
        currentToken = "fresh-jwt-2"

        val repo = CloudEntitlementRepository(store = store, clockEpochSec = { 1_700_000_000L })
        val res = repo.refreshEntitlement().getOrThrow()
        assertEquals("free", res.planId)
        assertEquals(1, authCalls.get())
        assertEquals("fresh-jwt-2", store.getJwt())
    }

    @Test
    fun `network failure preserves active cached entitlement with stale grace flag`() = runBlocking {
        val store = InMemoryAuthStore(baseUrl)
        val failingTransport = object : CloudHttpTransport {
            override suspend fun request(
                method: String,
                url: String,
                bearerToken: String?,
                jsonBody: String?
            ): CloudHttpTransport.HttpResponse {
                throw java.io.IOException("Offline")
            }
        }
        store.setJwt("jwt-ok", 2_000_000_000L)
        store.setCachedEntitlementJson(
            """{"planId":"plus","status":"ACTIVE","provider":"PLAY","periodEndEpochSec":1700010000,"includedSeconds":90000,"usedSeconds":1000,"topupSeconds":0,"remainingSeconds":89000}"""
        )

        val repo = CloudEntitlementRepository(
            store = store,
            transport = failingTransport,
            clockEpochSec = { 1_700_020_000L } // 10_000s past periodEnd -> within 72h grace
        )
        val result = repo.refreshEntitlement()
        assertTrue(result.isFailure)
        assertTrue(repo.entitlementState.value.isStale)
        assertEquals("GRACE", repo.entitlementState.value.status)
        assertTrue(repo.entitlementState.value.hasActiveCloudAccess)
    }

    @Test
    fun `network failure past 72h grace window transitions active entitlement to EXPIRED`() = runBlocking {
        val store = InMemoryAuthStore(baseUrl)
        val failingTransport = object : CloudHttpTransport {
            override suspend fun request(
                method: String,
                url: String,
                bearerToken: String?,
                jsonBody: String?
            ): CloudHttpTransport.HttpResponse {
                throw java.io.IOException("Offline")
            }
        }
        store.setJwt("jwt-ok", 2_000_000_000L)
        store.setCachedEntitlementJson(
            """{"planId":"plus","status":"ACTIVE","provider":"PLAY","periodEndEpochSec":1700010000,"includedSeconds":90000,"usedSeconds":1000,"topupSeconds":0,"remainingSeconds":89000}"""
        )

        val pastGraceEpoch = 1_700_010_000L + (72L * 3600L) + 1L
        val repo = CloudEntitlementRepository(
            store = store,
            transport = failingTransport,
            clockEpochSec = { pastGraceEpoch }
        )
        val result = repo.refreshEntitlement()
        assertTrue(result.isFailure)
        assertEquals("EXPIRED", repo.entitlementState.value.status)
        assertTrue(repo.entitlementState.value.isStale)
        assertFalse(repo.entitlementState.value.hasActiveCloudAccess)
        assertTrue(store.getCachedEntitlementJson()?.contains("\"status\":\"EXPIRED\"") == true)
    }
}
