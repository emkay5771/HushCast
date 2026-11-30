package app.podiumpodcasts.podium.ui.route.oobe

import org.junit.Assert.assertEquals
import org.junit.Test

class OobeDownloadGateTest {

    private val plentyStorage = 2_000L * 1024L * 1024L
    private val lowStorage = 400L * 1024L * 1024L

    @Test
    fun `returns ALREADY_DOWNLOADED regardless of storage or network when models are ready`() {
        val eval = OobeDownloadGate.evaluate(
            availableStorageBytes = lowStorage,
            isUnmeteredWifi = false,
            allowCellularOverride = false,
            modelsAlreadyReady = true
        )
        assertEquals(OobeDownloadGate.Status.ALREADY_DOWNLOADED, eval.status)
    }

    @Test
    fun `returns LOW_STORAGE when available bytes below required threshold`() {
        val eval = OobeDownloadGate.evaluate(
            availableStorageBytes = OobeDownloadGate.REQUIRED_STORAGE_BYTES - 1L,
            isUnmeteredWifi = true,
            allowCellularOverride = true,
            modelsAlreadyReady = false
        )
        assertEquals(OobeDownloadGate.Status.LOW_STORAGE, eval.status)
        assertEquals(550L, eval.requiredMb)
    }

    @Test
    fun `returns WAITING_FOR_WIFI when metered and no cellular override`() {
        val eval = OobeDownloadGate.evaluate(
            availableStorageBytes = plentyStorage,
            isUnmeteredWifi = false,
            allowCellularOverride = false,
            modelsAlreadyReady = false
        )
        assertEquals(OobeDownloadGate.Status.WAITING_FOR_WIFI, eval.status)
    }

    @Test
    fun `returns READY_TO_DOWNLOAD on unmetered wifi or cellular override`() {
        val wifiEval = OobeDownloadGate.evaluate(
            availableStorageBytes = OobeDownloadGate.REQUIRED_STORAGE_BYTES,
            isUnmeteredWifi = true,
            allowCellularOverride = false,
            modelsAlreadyReady = false
        )
        assertEquals(OobeDownloadGate.Status.READY_TO_DOWNLOAD, wifiEval.status)

        val cellularOverrideEval = OobeDownloadGate.evaluate(
            availableStorageBytes = plentyStorage,
            isUnmeteredWifi = false,
            allowCellularOverride = true,
            modelsAlreadyReady = false
        )
        assertEquals(OobeDownloadGate.Status.READY_TO_DOWNLOAD, cellularOverrideEval.status)
    }

    @Test
    fun `formatMb formats small and large sizes cleanly`() {
        assertEquals("455 MB", OobeDownloadGate.formatMb(455L * 1024L * 1024L))
        assertEquals("12.5 MB", OobeDownloadGate.formatMb((12.5 * 1024 * 1024).toLong()))
    }
}
