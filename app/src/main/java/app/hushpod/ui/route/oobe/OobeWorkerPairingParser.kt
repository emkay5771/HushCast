package app.hushpod.ui.route.oobe

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class ParsedWorkerPairing(
    val url: String,
    val token: String = ""
)

/**
 * Pure JVM-testable parser for QR codes, deep links, JSON payloads, and manual URLs
 * used to pair a desktop or Modal companion worker during OOBE.
 *
 * Supported formats:
 * 1. `hushpod://pair?url=https%3A%2F%2F...&token=...` (or legacy `hushcast://` URI with `url` param)
 * 2. JSON object `{"url": "http://...", "token": "..."}`
 * 3. Direct `http://...` or `https://...` URL
 */
object OobeWorkerPairingParser {

    @Serializable
    private data class JsonPairingPayload(
        val url: String = "",
        val token: String = ""
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(rawInput: String): ParsedWorkerPairing? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        // 1. JSON payload: {"url": "...", "token": "..."}
        if (trimmed.startsWith("{")) {
            val payload = runCatching { json.decodeFromString<JsonPairingPayload>(trimmed) }.getOrNull()
                ?: return null
            val normalizedUrl = normalizeHttpUrl(payload.url) ?: return null
            return ParsedWorkerPairing(url = normalizedUrl, token = payload.token.trim())
        }

        // 2. hushpod:// (or legacy hushcast://) deep-link URI
        if (trimmed.startsWith("hushpod://", ignoreCase = true) ||
            trimmed.startsWith("hushcast://", ignoreCase = true)
        ) {
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val rawUrl = params["url"] ?: return null
            val normalizedUrl = normalizeHttpUrl(rawUrl) ?: return null
            val token = params["token"].orEmpty().trim()
            return ParsedWorkerPairing(url = normalizedUrl, token = token)
        }

        // 3. Direct http:// or https:// URL
        val normalizedUrl = normalizeHttpUrl(trimmed) ?: return null
        return ParsedWorkerPairing(url = normalizedUrl, token = "")
    }

    private fun normalizeHttpUrl(raw: String): String? {
        val candidate = raw.trim().trimEnd('/')
        if (candidate.isEmpty()) return null
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) return null
        return candidate
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val key = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val value = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            val decodedKey = runCatching { URLDecoder.decode(key, StandardCharsets.UTF_8.name()) }.getOrDefault(key)
            val decodedValue = runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrDefault(value)
            if (decodedKey.isNotEmpty()) {
                result[decodedKey] = decodedValue
            }
        }
        return result
    }
}
