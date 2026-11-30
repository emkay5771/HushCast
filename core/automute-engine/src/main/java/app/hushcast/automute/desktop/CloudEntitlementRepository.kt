package app.hushcast.automute.desktop

import android.content.Context
import app.hushcast.automute.engine.HushCastPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL

@Serializable
data class CloudEntitlementState(
    val planId: String = "free",
    val status: String = "EXPIRED",
    val provider: String = "NONE",
    val periodEndEpochSec: Long? = null,
    val includedSeconds: Int = 0,
    val usedSeconds: Int = 0,
    val topupSeconds: Int = 0,
    val remainingSeconds: Int = 0,
    val isStale: Boolean = false,
    val lastSyncedEpochSec: Long = 0L,
    val errorMessage: String? = null
) {
    val totalAvailableSeconds: Int
        get() = (includedSeconds + topupSeconds).coerceAtLeast(0)

    val hasActiveCloudAccess: Boolean
        get() = (status == "ACTIVE" || status == "GRACE") && remainingSeconds > 0

    val isGrace: Boolean
        get() = status == "GRACE"

    val isQuotaExhausted: Boolean
        get() = (status == "ACTIVE" || status == "GRACE") && remainingSeconds <= 0
}

@Serializable
data class DeviceAuthRequest(
    val deviceId: String,
    val integrityToken: String? = null
)

@Serializable
data class DeviceAuthResponse(
    val accessToken: String,
    val userId: String,
    val expiresAtEpochSec: Long
)

@Serializable
data class EntitlementResponseDto(
    val planId: String = "free",
    val status: String = "EXPIRED",
    val provider: String = "NONE",
    val periodEndEpochSec: Long? = null,
    val includedSeconds: Int = 0,
    val usedSeconds: Int = 0,
    val topupSeconds: Int = 0,
    val remainingSeconds: Int = 0
)

@Serializable
data class PlayVerifyRequest(
    val purchaseToken: String,
    val productId: String
)

@Serializable
data class StripeCheckoutRequest(
    val planId: String
)

@Serializable
data class StripeCheckoutResponse(
    val checkoutUrl: String
)

@Serializable
data class DeleteAccountResponse(
    val deleted: Boolean = false
)

class CloudApiException(
    val statusCode: Int,
    message: String
) : IllegalStateException(message)

interface CloudAuthStore {
    fun getBaseUrl(): String
    fun getDeviceId(): String
    fun getJwt(): String
    fun getJwtExpiresEpochSec(): Long
    fun setJwt(token: String, expiresAtEpochSec: Long)
    fun getCachedEntitlementJson(): String?
    fun setCachedEntitlementJson(json: String?)
    fun clearAuth()
}

class PrefsCloudAuthStore(context: Context) : CloudAuthStore {
    private val appContext = context.applicationContext

    override fun getBaseUrl(): String = HushCastPrefs.getCloudBaseUrl(appContext)
    override fun getDeviceId(): String = HushCastPrefs.getDeviceId(appContext)
    override fun getJwt(): String = HushCastPrefs.getCloudJwt(appContext)
    override fun getJwtExpiresEpochSec(): Long = HushCastPrefs.getCloudJwtExpiresEpochSec(appContext)
    override fun setJwt(token: String, expiresAtEpochSec: Long) =
        HushCastPrefs.setCloudJwt(appContext, token, expiresAtEpochSec)

    override fun getCachedEntitlementJson(): String? = HushCastPrefs.getCachedEntitlementJson(appContext)
    override fun setCachedEntitlementJson(json: String?) = HushCastPrefs.setCachedEntitlementJson(appContext, json)
    override fun clearAuth() = HushCastPrefs.clearCloudAuth(appContext, clearDeviceId = false)
}

interface CloudHttpTransport {
    data class HttpResponse(val code: Int, val body: String)

    suspend fun request(
        method: String,
        url: String,
        bearerToken: String? = null,
        jsonBody: String? = null
    ): HttpResponse
}

object HttpUrlConnectionCloudTransport : CloudHttpTransport {
    override suspend fun request(
        method: String,
        url: String,
        bearerToken: String?,
        jsonBody: String?
    ): CloudHttpTransport.HttpResponse = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            CloudHttpTransport.HttpResponse(code = code, body = body)
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Manages anonymous device JWT authentication, entitlement syncing, trial activation,
 * Play/Stripe verification calls, local grace cache, and cloud account deletion.
 */
class CloudEntitlementRepository(
    private val store: CloudAuthStore,
    private val transport: CloudHttpTransport = HttpUrlConnectionCloudTransport,
    private val clockEpochSec: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    constructor(context: Context) : this(PrefsCloudAuthStore(context))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val authMutex = Mutex()

    private val _entitlementState = MutableStateFlow(loadInitialCachedState())
    val entitlementState: StateFlow<CloudEntitlementState> = _entitlementState.asStateFlow()

    private fun loadInitialCachedState(): CloudEntitlementState {
        val raw = store.getCachedEntitlementJson() ?: return CloudEntitlementState()
        return runCatching { json.decodeFromString<CloudEntitlementState>(raw) }
            .getOrDefault(CloudEntitlementState())
    }

    suspend fun ensureValidToken(
        forceRefresh: Boolean = false,
        integrityToken: String? = null
    ): Result<String> = authMutex.withLock {
        val now = clockEpochSec()
        val existing = store.getJwt()
        val expires = store.getJwtExpiresEpochSec()
        if (!forceRefresh && existing.isNotBlank() && expires > now + TOKEN_EXPIRY_LEEWAY_SEC) {
            return@withLock Result.success(existing)
        }
        return@withLock runCatching {
            val baseUrl = store.getBaseUrl().trim().trimEnd('/')
            val req = DeviceAuthRequest(
                deviceId = store.getDeviceId(),
                integrityToken = integrityToken
            )
            val resp = transport.request(
                method = "POST",
                url = "$baseUrl/v1/auth/device",
                bearerToken = null,
                jsonBody = json.encodeToString(req)
            )
            if (resp.code !in 200..299) {
                throw CloudApiException(resp.code, "Device auth failed (HTTP ${resp.code}): ${resp.body}")
            }
            val parsed = json.decodeFromString<DeviceAuthResponse>(resp.body)
            store.setJwt(parsed.accessToken, parsed.expiresAtEpochSec)
            parsed.accessToken
        }
    }

    suspend fun refreshEntitlement(): Result<CloudEntitlementState> {
        return try {
            val resp = executeAuthenticated("GET", "/v1/me/entitlement")
            if (resp.code !in 200..299) {
                throw CloudApiException(resp.code, "Entitlement refresh failed (HTTP ${resp.code}): ${resp.body}")
            }
            val dto = json.decodeFromString<EntitlementResponseDto>(resp.body)
            val fresh = dto.toState(clockEpochSec())
            persistState(fresh)
            Result.success(fresh)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val fallback = applyGraceFallback(_entitlementState.value, t.message)
            if (fallback != null) {
                persistState(fallback)
            }
            Result.failure(t)
        }
    }

    suspend fun activateTrialIfEligible(): Result<CloudEntitlementState> = runCatchingCancellable {
        val resp = executeAuthenticated("POST", "/v1/me/trial", jsonBody = "{}")
        if (resp.code !in 200..299) {
            throw CloudApiException(resp.code, "Trial activation failed (HTTP ${resp.code}): ${resp.body}")
        }
        val dto = json.decodeFromString<EntitlementResponseDto>(resp.body)
        val fresh = dto.toState(clockEpochSec())
        persistState(fresh)
        fresh
    }

    suspend fun verifyPlayPurchase(
        purchaseToken: String,
        productId: String
    ): Result<CloudEntitlementState> = runCatchingCancellable {
        val body = json.encodeToString(PlayVerifyRequest(purchaseToken = purchaseToken, productId = productId))
        val resp = executeAuthenticated("POST", "/v1/billing/play/verify", jsonBody = body)
        if (resp.code !in 200..299) {
            throw CloudApiException(resp.code, "Play purchase verification failed (HTTP ${resp.code}): ${resp.body}")
        }
        val dto = json.decodeFromString<EntitlementResponseDto>(resp.body)
        val fresh = dto.toState(clockEpochSec())
        persistState(fresh)
        fresh
    }

    suspend fun createStripeCheckoutUrl(planId: String): Result<String> = runCatchingCancellable {
        val body = json.encodeToString(StripeCheckoutRequest(planId = planId))
        val resp = executeAuthenticated("POST", "/v1/billing/stripe/checkout", jsonBody = body)
        if (resp.code !in 200..299) {
            throw CloudApiException(resp.code, "Stripe checkout failed (HTTP ${resp.code}): ${resp.body}")
        }
        val parsed = json.decodeFromString<StripeCheckoutResponse>(resp.body)
        parsed.checkoutUrl
    }

    suspend fun deleteCloudAccount(): Result<Unit> = runCatchingCancellable {
        val resp = executeAuthenticated("DELETE", "/v1/me")
        if (resp.code !in 200..299) {
            throw CloudApiException(resp.code, "Account deletion failed (HTTP ${resp.code}): ${resp.body}")
        }
        store.clearAuth()
        _entitlementState.value = CloudEntitlementState()
    }

    private suspend fun executeAuthenticated(
        method: String,
        path: String,
        jsonBody: String? = null
    ): CloudHttpTransport.HttpResponse {
        val baseUrl = store.getBaseUrl().trim().trimEnd('/')
        var token = ensureValidToken(forceRefresh = false).getOrThrow()
        var resp = transport.request(method, "$baseUrl$path", bearerToken = token, jsonBody = jsonBody)
        if (resp.code == 401) {
            token = ensureValidToken(forceRefresh = true).getOrThrow()
            resp = transport.request(method, "$baseUrl$path", bearerToken = token, jsonBody = jsonBody)
        }
        return resp
    }

    private fun persistState(state: CloudEntitlementState) {
        _entitlementState.value = state
        store.setCachedEntitlementJson(json.encodeToString(state))
    }

    private fun applyGraceFallback(
        cached: CloudEntitlementState,
        errorMessage: String?
    ): CloudEntitlementState? {
        if (cached.status != "ACTIVE" && cached.status != "GRACE") return null
        val now = clockEpochSec()
        val end = cached.periodEndEpochSec
        val withinGrace = end == null || now <= end + OFFLINE_GRACE_WINDOW_SEC
        if (!withinGrace) {
            return cached.copy(
                status = "EXPIRED",
                isStale = true,
                errorMessage = errorMessage
            )
        }
        val nextStatus = if (end != null && now > end) "GRACE" else cached.status
        return cached.copy(
            status = nextStatus,
            isStale = true,
            errorMessage = errorMessage
        )
    }

    private fun EntitlementResponseDto.toState(nowEpochSec: Long): CloudEntitlementState =
        CloudEntitlementState(
            planId = planId,
            status = status,
            provider = provider,
            periodEndEpochSec = periodEndEpochSec,
            includedSeconds = includedSeconds,
            usedSeconds = usedSeconds,
            topupSeconds = topupSeconds,
            remainingSeconds = remainingSeconds,
            isStale = false,
            lastSyncedEpochSec = nowEpochSec,
            errorMessage = null
        )

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Result.failure(t)
    }

    companion object {
        private const val TOKEN_EXPIRY_LEEWAY_SEC = 60L
        private const val OFFLINE_GRACE_WINDOW_SEC = 72L * 3600L
    }
}
