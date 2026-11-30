package app.podiumpodcasts.podium.ui.route.oobe

/**
 * Pure JVM-testable storage & Wi-Fi gating logic for the On-Device AI model download step.
 */
object OobeDownloadGate {
    /** ~550 MB free space required to safely download & unpack ~455 MB of quantized models. */
    const val REQUIRED_STORAGE_BYTES: Long = 550L * 1024L * 1024L

    /** Approximate combined download size of Whisper + Silero VAD + Ad Tagger + Qwen3 Embedder. */
    const val ESTIMATED_MODEL_DOWNLOAD_BYTES: Long = 455L * 1024L * 1024L

    enum class Status {
        ALREADY_DOWNLOADED,
        LOW_STORAGE,
        WAITING_FOR_WIFI,
        READY_TO_DOWNLOAD
    }

    data class Evaluation(
        val status: Status,
        val availableMb: Long,
        val requiredMb: Long = REQUIRED_STORAGE_BYTES / (1024L * 1024L)
    )

    fun evaluate(
        availableStorageBytes: Long,
        isUnmeteredWifi: Boolean,
        allowCellularOverride: Boolean,
        modelsAlreadyReady: Boolean
    ): Evaluation {
        val availableMb = (availableStorageBytes.coerceAtLeast(0L)) / (1024L * 1024L)
        val status = when {
            modelsAlreadyReady -> Status.ALREADY_DOWNLOADED
            availableStorageBytes < REQUIRED_STORAGE_BYTES -> Status.LOW_STORAGE
            !isUnmeteredWifi && !allowCellularOverride -> Status.WAITING_FOR_WIFI
            else -> Status.READY_TO_DOWNLOAD
        }
        return Evaluation(status = status, availableMb = availableMb)
    }

    fun formatMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (mb >= 100.0) "${mb.toInt()} MB" else String.format(java.util.Locale.US, "%.1f MB", mb)
    }
}
