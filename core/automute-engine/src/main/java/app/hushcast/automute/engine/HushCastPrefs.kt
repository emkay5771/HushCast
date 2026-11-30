package app.hushcast.automute.engine

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.hushcast.automute.matcher.BuiltInFilters
import app.hushcast.automute.matcher.FilterSettings
import app.hushcast.automute.matcher.ProfanityLevel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persisted preferences for HushCast on-device analysis & desktop/cloud worker pairing.
 * Desktop worker tokens are encrypted with an Android Keystore AES-256-GCM key (E18).
 */
object HushCastPrefs {
    private const val PREFS_NAME = "hushcast_engine_prefs"
    private const val KEY_FAST_MODEL = "fast_model_tiny_en"
    private const val KEY_FAST_ATTENTION = "fast_attention_mode"
    private const val KEY_CHARGING_ONLY = "analyze_only_while_charging"

    private const val KEY_DESKTOP_ENABLED = "desktop_worker_enabled"
    private const val KEY_DESKTOP_URL = "desktop_worker_url"
    private const val KEY_DESKTOP_TOKEN_ENC = "desktop_worker_token_enc"
    private const val KEY_DESKTOP_TOKEN_LEGACY = "desktop_worker_token"
    private const val KEY_DESKTOP_FINGERPRINT = "desktop_worker_cert_fp"
    private const val KEY_AUTO_DOWNLOAD_METHOD = "auto_download_analysis_method"
    private const val KEY_MUTE_TIMING_PRECISION = "mute_timing_precision"

    private const val KEY_WORKER_MODE = "worker_mode_v1"
    private const val KEY_CLOUD_BASE_URL = "cloud_base_url"
    private const val KEY_CLOUD_DEVICE_ID = "cloud_device_id"
    private const val KEY_CLOUD_JWT_ENC = "cloud_jwt_enc"
    private const val KEY_CLOUD_JWT_EXPIRES_EPOCH_SEC = "cloud_jwt_expires_epoch_sec"
    private const val KEY_CLOUD_ENTITLEMENT_JSON = "cloud_entitlement_json"

    const val DEFAULT_CLOUD_BASE_URL = "https://api.hushcast.app"

    private const val KEY_FILTER_PROFANITY = "filter_profanity_level"
    private const val KEY_FILTER_EXPLICIT = "filter_explicit"
    private const val KEY_FILTER_RELIGIOUS = "filter_religious"
    private const val PREFIX_PODCAST_LEVEL = "filter_podcast_level::"
    private const val KEY_FILTERS_MIGRATED = "filters_migrated_1_0_45"

    private const val KEYSTORE_ALIAS = "hushcast_worker_token_aes"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val AES_GCM = "AES/GCM/NoPadding"

    /** Test-only hook for pure JVM unit tests where AndroidKeyStore is unavailable. */
    internal var testEncryptOverride: ((String) -> String)? = null
    internal var testDecryptOverride: ((String) -> String?)? = null

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isFastModelEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FAST_MODEL, false)

    fun setFastModelEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FAST_MODEL, enabled).apply()
    }

    fun isFastAttentionEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FAST_ATTENTION, false)

    fun setFastAttentionEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FAST_ATTENTION, enabled).apply()
    }

    fun isAnalyzeOnlyWhileCharging(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CHARGING_ONLY, false)

    fun setAnalyzeOnlyWhileCharging(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CHARGING_ONLY, enabled).apply()
    }

    fun getWorkerMode(context: Context): WorkerMode {
        val p = prefs(context)
        val raw = p.getString(KEY_WORKER_MODE, null)
        if (raw != null) {
            runCatching { WorkerMode.valueOf(raw) }.getOrNull()?.let { return it }
        }
        // Backward-compatible migration: legacy desktop worker enabled + URL -> SELF_HOSTED
        return if (p.getBoolean(KEY_DESKTOP_ENABLED, false) && getSelfHostedWorkerUrl(context).isNotBlank()) {
            WorkerMode.SELF_HOSTED
        } else {
            WorkerMode.OFF
        }
    }

    fun setWorkerMode(context: Context, mode: WorkerMode) {
        prefs(context).edit()
            .putString(KEY_WORKER_MODE, mode.name)
            .putBoolean(KEY_DESKTOP_ENABLED, mode != WorkerMode.OFF)
            .apply()
    }

    fun workerModeFlow(context: Context): Flow<WorkerMode> = prefsFlow(context) { getWorkerMode(context) }

    fun isDesktopWorkerEnabled(context: Context): Boolean =
        getWorkerMode(context) != WorkerMode.OFF

    /**
     * Legacy on/off switch for "use a worker".  Turning it on from OFF always means the user's
     * own (self-hosted) worker, even before its URL is saved: pairing and backup restore call
     * this, and they must never route episodes to HushCast Cloud.  Cloud is only ever chosen
     * explicitly with [setWorkerMode].
     */
    fun setDesktopWorkerEnabled(context: Context, enabled: Boolean) {
        val nextMode = if (!enabled) {
            WorkerMode.OFF
        } else {
            val current = getWorkerMode(context)
            if (current != WorkerMode.OFF) current else WorkerMode.SELF_HOSTED
        }
        setWorkerMode(context, nextMode)
    }

    /** A worker is used when HushCast Cloud is selected or Self-Hosted has a URL. */
    fun isWorkerActive(context: Context): Boolean = when (getWorkerMode(context)) {
        WorkerMode.OFF -> false
        WorkerMode.HUSHCAST_CLOUD -> getCloudBaseUrl(context).isNotBlank()
        WorkerMode.SELF_HOSTED -> getSelfHostedWorkerUrl(context).isNotBlank()
    }

    fun isRuleModeMigrated(context: Context): Boolean =
        prefs(context).getBoolean("rule_mode_default_migrated_v1", false)

    fun setRuleModeMigrated(context: Context) {
        prefs(context).edit().putBoolean("rule_mode_default_migrated_v1", true).apply()
    }

    /** The WordMatcher.MATCHER_VERSION that analyzed episodes were last matched with (0 = before 1.0.45). */
    fun getMatcherVersion(context: Context): Int =
        prefs(context).getInt("word_matcher_version", 0)

    fun setMatcherVersion(context: Context, version: Int) {
        prefs(context).edit().putInt("word_matcher_version", version).apply()
    }

    // ---- Built-in word filters (1.0.45).  All off on a new install. ----

    fun getFilterSettings(context: Context): FilterSettings {
        val p = prefs(context)
        return FilterSettings(
            profanity = p.getString(KEY_FILTER_PROFANITY, null)
                ?.let { runCatching { ProfanityLevel.valueOf(it) }.getOrNull() } ?: ProfanityLevel.OFF,
            explicit = p.getBoolean(KEY_FILTER_EXPLICIT, false),
            religious = p.getBoolean(KEY_FILTER_RELIGIOUS, false)
        )
    }

    fun setFilterSettings(context: Context, settings: FilterSettings) {
        prefs(context).edit()
            .putString(KEY_FILTER_PROFANITY, settings.profanity.name)
            .putBoolean(KEY_FILTER_EXPLICIT, settings.explicit)
            .putBoolean(KEY_FILTER_RELIGIOUS, settings.religious)
            .apply()
    }

    /** A podcast's own profanity level, or null to follow the global one. */
    fun getPodcastProfanityLevel(context: Context, origin: String): ProfanityLevel? =
        prefs(context).getString(PREFIX_PODCAST_LEVEL + origin, null)
            ?.let { runCatching { ProfanityLevel.valueOf(it) }.getOrNull() }

    fun setPodcastProfanityLevel(context: Context, origin: String, level: ProfanityLevel?) {
        prefs(context).edit().apply {
            if (level == null) remove(PREFIX_PODCAST_LEVEL + origin) else putString(PREFIX_PODCAST_LEVEL + origin, level.name)
        }.apply()
    }

    private fun podcastProfanityLevels(context: Context): Map<String, ProfanityLevel> =
        prefs(context).all.mapNotNull { (key, value) ->
            if (!key.startsWith(PREFIX_PODCAST_LEVEL) || value !is String) return@mapNotNull null
            val level = runCatching { ProfanityLevel.valueOf(value) }.getOrNull() ?: return@mapNotNull null
            key.removePrefix(PREFIX_PODCAST_LEVEL) to level
        }.toMap()

    /** What the built-in filters mute for one episode: the global settings, with its podcast's own level. */
    fun effectiveFilterSettings(context: Context, episodeId: String): FilterSettings =
        BuiltInFilters.effective(getFilterSettings(context), podcastProfanityLevels(context), episodeId)

    /** The global filter settings, updated as they change. */
    fun filterSettingsFlow(context: Context): Flow<FilterSettings> = prefsFlow(context) { getFilterSettings(context) }

    fun podcastProfanityLevelFlow(context: Context, origin: String): Flow<ProfanityLevel?> =
        prefsFlow(context) { getPodcastProfanityLevel(context, origin) }

    private fun <T> prefsFlow(context: Context, read: () -> T): Flow<T> = callbackFlow {
        val p = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(read()) }
        p.registerOnSharedPreferenceChangeListener(listener)
        trySend(read())
        awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun isFilterMigrationDone(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FILTERS_MIGRATED, false)

    fun setFilterMigrationDone(context: Context) {
        prefs(context).edit().putBoolean(KEY_FILTERS_MIGRATED, true).apply()
    }

    /** One-time removal of checkpoint rows leaked by 1.0.30 and earlier (see AutoMuteAnalyzer). */
    fun isCheckpointPruneDone(context: Context): Boolean =
        prefs(context).getBoolean("checkpoint_orphan_prune_v1", false)

    fun setCheckpointPruneDone(context: Context) {
        prefs(context).edit().putBoolean("checkpoint_orphan_prune_v1", true).apply()
    }

    /** Remote job id per episode, so a retried download re-attaches instead of starting over. */
    fun getWorkerJobId(context: Context, episodeId: String): String? =
        prefs(context).getString("worker_job_${episodeId.hashCode()}", null)?.takeIf { it.isNotBlank() }

    fun setWorkerJobId(context: Context, episodeId: String, jobId: String?) {
        prefs(context).edit().apply {
            if (jobId.isNullOrBlank()) remove("worker_job_${episodeId.hashCode()}")
            else putString("worker_job_${episodeId.hashCode()}", jobId)
        }.apply()
    }

    // ---- Self-Hosted (BYO Desktop / Modal) & Managed HushCast Cloud ----

    fun getSelfHostedWorkerUrl(context: Context): String =
        prefs(context).getString(KEY_DESKTOP_URL, "").orEmpty()

    fun setSelfHostedWorkerUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_DESKTOP_URL, url.trim().trimEnd('/')).apply()
    }

    fun getSelfHostedWorkerToken(context: Context): String {
        val p = prefs(context)
        val enc = p.getString(KEY_DESKTOP_TOKEN_ENC, null)
        if (!enc.isNullOrBlank()) {
            return decryptToken(enc).orEmpty()
        }
        // Migrate legacy plaintext token if present
        val legacy = p.getString(KEY_DESKTOP_TOKEN_LEGACY, "").orEmpty()
        if (legacy.isNotBlank()) {
            setSelfHostedWorkerToken(context, legacy)
            p.edit().remove(KEY_DESKTOP_TOKEN_LEGACY).apply()
        }
        return legacy
    }

    fun setSelfHostedWorkerToken(context: Context, token: String) {
        val trimmed = token.trim()
        val p = prefs(context)
        if (trimmed.isEmpty()) {
            p.edit().remove(KEY_DESKTOP_TOKEN_ENC).remove(KEY_DESKTOP_TOKEN_LEGACY).apply()
            return
        }
        val encrypted = encryptToken(trimmed)
        if (encrypted != null) {
            p.edit().putString(KEY_DESKTOP_TOKEN_ENC, encrypted).remove(KEY_DESKTOP_TOKEN_LEGACY).apply()
        }
    }

    fun getCloudBaseUrl(context: Context): String =
        prefs(context).getString(KEY_CLOUD_BASE_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CLOUD_BASE_URL

    fun setCloudBaseUrl(context: Context, url: String) {
        val normalized = url.trim().trimEnd('/')
        prefs(context).edit().apply {
            if (normalized.isEmpty()) remove(KEY_CLOUD_BASE_URL)
            else putString(KEY_CLOUD_BASE_URL, normalized)
        }.apply()
    }

    fun getDeviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_CLOUD_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val created = java.util.UUID.randomUUID().toString()
        p.edit().putString(KEY_CLOUD_DEVICE_ID, created).apply()
        return created
    }

    fun getCloudJwt(context: Context): String {
        val enc = prefs(context).getString(KEY_CLOUD_JWT_ENC, null) ?: return ""
        return decryptToken(enc).orEmpty()
    }

    fun getCloudJwtExpiresEpochSec(context: Context): Long =
        prefs(context).getLong(KEY_CLOUD_JWT_EXPIRES_EPOCH_SEC, 0L)

    fun setCloudJwt(context: Context, token: String, expiresAtEpochSec: Long) {
        val trimmed = token.trim()
        val p = prefs(context)
        if (trimmed.isEmpty()) {
            p.edit()
                .remove(KEY_CLOUD_JWT_ENC)
                .remove(KEY_CLOUD_JWT_EXPIRES_EPOCH_SEC)
                .apply()
            return
        }
        val encrypted = encryptToken(trimmed)
        if (encrypted != null) {
            p.edit()
                .putString(KEY_CLOUD_JWT_ENC, encrypted)
                .putLong(KEY_CLOUD_JWT_EXPIRES_EPOCH_SEC, expiresAtEpochSec)
                .apply()
        }
    }

    fun getCachedEntitlementJson(context: Context): String? =
        prefs(context).getString(KEY_CLOUD_ENTITLEMENT_JSON, null)?.takeIf { it.isNotBlank() }

    fun setCachedEntitlementJson(context: Context, json: String?) {
        prefs(context).edit().apply {
            if (json.isNullOrBlank()) remove(KEY_CLOUD_ENTITLEMENT_JSON)
            else putString(KEY_CLOUD_ENTITLEMENT_JSON, json)
        }.apply()
    }

    fun clearCloudAuth(context: Context, clearDeviceId: Boolean = false) {
        prefs(context).edit().apply {
            remove(KEY_CLOUD_JWT_ENC)
            remove(KEY_CLOUD_JWT_EXPIRES_EPOCH_SEC)
            remove(KEY_CLOUD_ENTITLEMENT_JSON)
            if (clearDeviceId) remove(KEY_CLOUD_DEVICE_ID)
        }.apply()
    }

    /** Effective worker URL for the active mode (Cloud URL in HUSHCAST_CLOUD, BYO URL otherwise). */
    fun getDesktopWorkerUrl(context: Context): String = when (getWorkerMode(context)) {
        WorkerMode.HUSHCAST_CLOUD -> getCloudBaseUrl(context)
        WorkerMode.SELF_HOSTED, WorkerMode.OFF -> getSelfHostedWorkerUrl(context)
    }

    fun setDesktopWorkerUrl(context: Context, url: String) {
        setSelfHostedWorkerUrl(context, url)
    }

    fun getDesktopWorkerFingerprint(context: Context): String = when (getWorkerMode(context)) {
        WorkerMode.HUSHCAST_CLOUD -> ""
        WorkerMode.SELF_HOSTED, WorkerMode.OFF -> prefs(context).getString(KEY_DESKTOP_FINGERPRINT, "").orEmpty()
    }

    fun setDesktopWorkerFingerprint(context: Context, fingerprint: String) {
        prefs(context).edit().putString(KEY_DESKTOP_FINGERPRINT, fingerprint.trim().lowercase()).apply()
    }

    /** Effective bearer token for the active mode (Cloud JWT in HUSHCAST_CLOUD, BYO token otherwise). */
    fun getDesktopWorkerToken(context: Context): String = when (getWorkerMode(context)) {
        WorkerMode.HUSHCAST_CLOUD -> getCloudJwt(context)
        WorkerMode.SELF_HOSTED, WorkerMode.OFF -> getSelfHostedWorkerToken(context)
    }

    fun setDesktopWorkerToken(context: Context, token: String) {
        setSelfHostedWorkerToken(context, token)
    }

    fun getAutoDownloadMethod(context: Context): DownloadAnalysisMethod {
        val raw = prefs(context).getString(KEY_AUTO_DOWNLOAD_METHOD, null)
        return runCatching {
            if (raw != null) DownloadAnalysisMethod.valueOf(raw) else DownloadAnalysisMethod.AUTO
        }.getOrDefault(DownloadAnalysisMethod.AUTO)
    }

    fun setAutoDownloadMethod(context: Context, method: DownloadAnalysisMethod) {
        prefs(context).edit().putString(KEY_AUTO_DOWNLOAD_METHOD, method.name).apply()
    }

    fun getMuteTimingPrecision(context: Context): MuteTimingPrecision {
        val raw = prefs(context).getString(KEY_MUTE_TIMING_PRECISION, null)
        return MuteTimingPrecision.entries.firstOrNull { it.name == raw } ?: MuteTimingPrecision.BALANCED
    }

    fun setMuteTimingPrecision(context: Context, precision: MuteTimingPrecision) {
        prefs(context).edit().putString(KEY_MUTE_TIMING_PRECISION, precision.name).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encryptToken(plain: String): String? {
        testEncryptOverride?.let { return it(plain) }
        return runCatching {
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "$ivB64:$ctB64"
        }.getOrNull()
    }

    private fun decryptToken(encoded: String): String? {
        testDecryptOverride?.let { return it(encoded) }
        return runCatching {
            val parts = encoded.split(':')
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }
}

enum class WorkerMode {
    OFF,
    HUSHCAST_CLOUD,
    SELF_HOSTED
}

enum class DownloadAnalysisMethod {
    AUTO,
    DESKTOP,
    ON_DEVICE,
    SKIP_ANALYSIS
}

enum class MuteTimingPrecision(
    val prePadMs: Long,
    val postPadMs: Long,
    val label: String
) {
    TIGHT(40L, 60L, "Tight (40/60 ms)"),
    BALANCED(80L, 100L, "Balanced (80/100 ms)"),
    WIDE(150L, 180L, "Wide (150/180 ms)")
}
