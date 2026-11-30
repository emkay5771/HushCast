package app.hushcast.automute.desktop

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import app.hushcast.automute.engine.HushCastPrefs
import app.hushcast.automute.engine.WorkerMode
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class M2ChallengerProbeTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    private val persistent401Hits = AtomicInteger(0)
    private val refreshCalls = AtomicInteger(0)
    private val audio401Hits = AtomicInteger(0)
    private val deviceAuthHits = AtomicInteger(0)
    private val audioBytes = "hello-hushcast-cloud-audio".toByteArray()
    private val audioSha256 = MessageDigest.getInstance("SHA-256")
        .digest(audioBytes)
        .joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        DesktopWorkerClient.cloudTokenRefresher = null
        persistent401Hits.set(0)
        refreshCalls.set(0)
        audio401Hits.set(0)
        deviceAuthHits.set(0)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        // Always returns 401 to probe infinite-loop prevention
        server.createContext("/always401/v1/jobs") { ex ->
            persistent401Hits.incrementAndGet()
            val payload = """{"error":"UNAUTHORIZED"}""".toByteArray()
            ex.sendResponseHeaders(401, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        // 401 on first call, 402 on second call (after token refresh)
        server.createContext("/401then402/v1/jobs") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer refreshed-jwt") {
                val payload = """{"error":"UNAUTHORIZED"}""".toByteArray()
                ex.sendResponseHeaders(401, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            } else {
                val payload = """{"error":"QUOTA_EXCEEDED","remainingSeconds":0,"message":"Out of hours"}""".toByteArray()
                ex.sendResponseHeaders(402, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }

        // Non-JSON 402 body
        server.createContext("/malformed402/v1/jobs") { ex ->
            val payload = "Payment Required".toByteArray()
            ex.sendResponseHeaders(402, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        // Audio download 401 -> refresh -> 200
        server.createContext("/audio-refresh/v1/episodes/$audioSha256/audio") { ex ->
            audio401Hits.incrementAndGet()
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer fresh-audio-jwt") {
                val payload = """{"error":"UNAUTHORIZED"}""".toByteArray()
                ex.sendResponseHeaders(401, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            } else {
                ex.sendResponseHeaders(200, audioBytes.size.toLong())
                ex.responseBody.use { it.write(audioBytes) }
            }
        }

        // Audio download persistent 401
        server.createContext("/audio-always401/v1/episodes/$audioSha256/audio") { ex ->
            audio401Hits.incrementAndGet()
            val payload = """{"error":"UNAUTHORIZED"}""".toByteArray()
            ex.sendResponseHeaders(401, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        // Slow device auth for concurrency test
        server.createContext("/v1/auth/device") { ex ->
            deviceAuthHits.incrementAndGet()
            Thread.sleep(40)
            val resp = """{"accessToken":"concurrent-jwt","userId":"usr_c","expiresAtEpochSec":2000000000}"""
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        DesktopWorkerClient.cloudTokenRefresher = null
        HushCastPrefs.testEncryptOverride = null
        HushCastPrefs.testDecryptOverride = null
        server.stop(0)
    }

    private class InMemoryAuthStore(private val url: String) : CloudAuthStore {
        private var jwt = ""
        private var exp = 0L
        private var cachedJson: String? = null
        override fun getBaseUrl(): String = url
        override fun getDeviceId(): String = "probe-device-id"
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

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private fun testContext(): Context {
        val prefs = InMemorySharedPreferences()
        HushCastPrefs.testEncryptOverride = { "enc:$it" }
        HushCastPrefs.testDecryptOverride = { it.removePrefix("enc:") }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    @Test
    fun `grace window boundary - exact 72h stays GRACE, 72h+1s becomes EXPIRED with isStale true`() = runBlocking {
        val offlineTransport = object : CloudHttpTransport {
            override suspend fun request(method: String, url: String, bearerToken: String?, jsonBody: String?) =
                throw IOException("Offline")
        }
        val periodEnd = 1_700_010_000L
        val cachedActive = """{"planId":"plus","status":"ACTIVE","provider":"PLAY","periodEndEpochSec":$periodEnd,"includedSeconds":90000,"usedSeconds":0,"topupSeconds":0,"remainingSeconds":90000}"""

        // Exact 72h boundary -> GRACE
        val storeBoundary = InMemoryAuthStore(baseUrl).apply {
            setJwt("jwt-1", 2_000_000_000L)
            setCachedEntitlementJson(cachedActive)
        }
        val repoBoundary = CloudEntitlementRepository(storeBoundary, offlineTransport, clockEpochSec = { periodEnd + 72L * 3600L })
        assertTrue(repoBoundary.refreshEntitlement().isFailure)
        assertEquals("GRACE", repoBoundary.entitlementState.value.status)
        assertTrue(repoBoundary.entitlementState.value.isStale)
        assertTrue(repoBoundary.entitlementState.value.hasActiveCloudAccess)

        // 72h + 1s -> EXPIRED
        val storeExpired = InMemoryAuthStore(baseUrl).apply {
            setJwt("jwt-1", 2_000_000_000L)
            setCachedEntitlementJson(cachedActive)
        }
        val repoExpired = CloudEntitlementRepository(storeExpired, offlineTransport, clockEpochSec = { periodEnd + 72L * 3600L + 1L })
        assertTrue(repoExpired.refreshEntitlement().isFailure)
        assertEquals("EXPIRED", repoExpired.entitlementState.value.status)
        assertTrue(repoExpired.entitlementState.value.isStale)
        assertFalse(repoExpired.entitlementState.value.hasActiveCloudAccess)
        assertTrue(storeExpired.getCachedEntitlementJson()?.contains("\"status\":\"EXPIRED\"") == true)
    }

    @Test
    fun `corrupted cached entitlement json falls back safely to default EXPIRED state`() {
        val store = InMemoryAuthStore(baseUrl).apply {
            setCachedEntitlementJson("{not-valid-json!!!")
        }
        val repo = CloudEntitlementRepository(store)
        assertEquals("free", repo.entitlementState.value.planId)
        assertEquals("EXPIRED", repo.entitlementState.value.status)
        assertFalse(repo.entitlementState.value.hasActiveCloudAccess)
    }

    @Test
    fun `concurrent ensureValidToken calls coalesce to single device auth request`() = runBlocking {
        val store = InMemoryAuthStore(baseUrl)
        val repo = CloudEntitlementRepository(store, clockEpochSec = { 1_700_000_000L })
        val tokens = (1..8).map {
            async { repo.ensureValidToken().getOrThrow() }
        }.awaitAll()
        assertEquals(List(8) { "concurrent-jwt" }, tokens)
        assertEquals(1, deviceAuthHits.get())
    }

    @Test
    fun `persistent 401 on submitJob and getJob retries at most once without infinite loop`() = runBlocking {
        DesktopWorkerClient.cloudTokenRefresher = {
            refreshCalls.incrementAndGet()
            "still-bad-jwt"
        }

        val submitErr = runCatching {
            DesktopWorkerClient.submitJob(
                baseUrl = "$baseUrl/always401",
                token = "expired-jwt",
                request = DesktopJobRequest(episodeId = "ep1", audioUrl = "https://example.com/a.mp3")
            )
        }.exceptionOrNull()
        assertTrue(submitErr is IllegalStateException)
        assertTrue(submitErr?.message?.contains("HTTP 401") == true)
        assertEquals(1, refreshCalls.get())
        assertEquals(2, persistent401Hits.get())

        val getErr = runCatching {
            DesktopWorkerClient.getJob(
                baseUrl = "$baseUrl/always401",
                token = "expired-jwt",
                jobId = "job-1"
            )
        }.exceptionOrNull()
        assertTrue(getErr is IllegalStateException)
        assertTrue(getErr?.message?.contains("HTTP 401") == true)
        assertEquals(2, refreshCalls.get())
        assertEquals(4, persistent401Hits.get())
    }

    @Test
    fun `401 refresher returning null or throwing does not retry or loop`() = runBlocking {
        DesktopWorkerClient.cloudTokenRefresher = {
            refreshCalls.incrementAndGet()
            throw RuntimeException("refresh failed")
        }
        val err = runCatching {
            DesktopWorkerClient.getJob(
                baseUrl = "$baseUrl/always401",
                token = "expired-jwt",
                jobId = "job-1"
            )
        }.exceptionOrNull()
        assertTrue(err?.message?.contains("HTTP 401") == true)
        assertEquals(1, refreshCalls.get())
        assertEquals(1, persistent401Hits.get())
    }

    @Test
    fun `401 refresh followed by 402 surfaces QuotaExceededException with retryable false`() = runBlocking {
        DesktopWorkerClient.cloudTokenRefresher = {
            refreshCalls.incrementAndGet()
            "refreshed-jwt"
        }
        val err = runCatching {
            DesktopWorkerClient.submitJob(
                baseUrl = "$baseUrl/401then402",
                token = "expired-jwt",
                request = DesktopJobRequest(episodeId = "ep1", audioUrl = "https://example.com/a.mp3")
            )
        }.exceptionOrNull()
        assertTrue(err is DesktopWorkerClient.QuotaExceededException)
        assertTrue(err is DesktopWorkerClient.DesktopWorkerJobException)
        val jobEx = err as DesktopWorkerClient.DesktopWorkerJobException
        assertFalse(jobEx.retryable)
        assertEquals("QUOTA_EXCEEDED", jobEx.errorCode)
        assertEquals("Out of hours", jobEx.reason)
        assertEquals(1, refreshCalls.get())
    }

    @Test
    fun `malformed 402 body still throws non-retryable QuotaExceededException`() = runBlocking {
        val err = runCatching {
            DesktopWorkerClient.submitJob(
                baseUrl = "$baseUrl/malformed402",
                token = "jwt",
                request = DesktopJobRequest(episodeId = "ep1", audioUrl = "https://example.com/a.mp3")
            )
        }.exceptionOrNull()
        assertTrue(err is DesktopWorkerClient.QuotaExceededException)
        assertFalse((err as DesktopWorkerClient.DesktopWorkerJobException).retryable)
        assertEquals(0, (err as DesktopWorkerClient.QuotaExceededException).remainingSeconds)
    }

    @Test
    fun `downloadAudioAndVerifySha256 retries once on 401 and stops on persistent 401`() = runBlocking {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "hushcast-probe-${System.nanoTime()}").apply { mkdirs() }
        try {
            DesktopWorkerClient.cloudTokenRefresher = {
                refreshCalls.incrementAndGet()
                "fresh-audio-jwt"
            }
            val okDest = File(tmpDir, "ok.mp3")
            DesktopWorkerClient.downloadAudioAndVerifySha256(
                baseUrl = "$baseUrl/audio-refresh",
                token = "stale-jwt",
                expectedSha256 = audioSha256,
                destFile = okDest
            )
            assertEquals(audioBytes.toList(), okDest.readBytes().toList())
            assertEquals(1, refreshCalls.get())
            assertEquals(2, audio401Hits.get())

            audio401Hits.set(0)
            val failDest = File(tmpDir, "fail.mp3")
            val err = runCatching {
                DesktopWorkerClient.downloadAudioAndVerifySha256(
                    baseUrl = "$baseUrl/audio-always401",
                    token = "stale-jwt",
                    expectedSha256 = audioSha256,
                    destFile = failDest
                )
            }.exceptionOrNull()
            assertTrue(err?.message?.contains("HTTP 401") == true)
            assertEquals(2, refreshCalls.get())
            assertEquals(2, audio401Hits.get())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `HushCastPrefs Cloud mode isolates fingerprint and switches cleanly between OFF, CLOUD, and SELF_HOSTED`() {
        val ctx = testContext()
        HushCastPrefs.setSelfHostedWorkerUrl(ctx, "http://192.168.1.10:8765/")
        HushCastPrefs.setSelfHostedWorkerToken(ctx, "byo-tok")
        HushCastPrefs.setDesktopWorkerFingerprint(ctx, "AA:BB:CC")

        // Switch to HUSHCAST_CLOUD: fingerprint must be empty, URL defaults to DEFAULT_CLOUD_BASE_URL
        HushCastPrefs.setWorkerMode(ctx, WorkerMode.HUSHCAST_CLOUD)
        assertTrue(HushCastPrefs.isWorkerActive(ctx))
        assertEquals(HushCastPrefs.DEFAULT_CLOUD_BASE_URL, HushCastPrefs.getDesktopWorkerUrl(ctx))
        assertEquals("", HushCastPrefs.getDesktopWorkerFingerprint(ctx))
        assertEquals("", HushCastPrefs.getDesktopWorkerToken(ctx))

        // Switch to SELF_HOSTED: BYO fields preserved
        HushCastPrefs.setWorkerMode(ctx, WorkerMode.SELF_HOSTED)
        assertEquals("http://192.168.1.10:8765", HushCastPrefs.getDesktopWorkerUrl(ctx))
        assertEquals("aa:bb:cc", HushCastPrefs.getDesktopWorkerFingerprint(ctx))
        assertEquals("byo-tok", HushCastPrefs.getDesktopWorkerToken(ctx))

        // Switch to OFF
        HushCastPrefs.setWorkerMode(ctx, WorkerMode.OFF)
        assertFalse(HushCastPrefs.isWorkerActive(ctx))
        assertFalse(HushCastPrefs.isDesktopWorkerEnabled(ctx))

        // Enable on fresh context without BYO URL -> the user's own worker, never HushCast Cloud
        // (pairing and backup restore enable first; their episodes must not go to the cloud).
        val freshCtx = testContext()
        HushCastPrefs.setDesktopWorkerEnabled(freshCtx, true)
        assertEquals(WorkerMode.SELF_HOSTED, HushCastPrefs.getWorkerMode(freshCtx))
        assertFalse(HushCastPrefs.isWorkerActive(freshCtx))
    }
}
