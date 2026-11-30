package app.hushcast.automute.engine

import app.hushcast.automute.storage.AdSegmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdPostProcessorTest {

    private fun makeAd(
        startMs: Long,
        endMs: Long,
        conf: Float = 0.95f,
        isHigh: Boolean = conf >= 0.7f,
        adClass: String = "sponsor_ad"
    ) = AdSegmentEntity(
        fileSha256 = "sha",
        episodeId = "ep",
        startMs = startMs,
        endMs = endMs,
        confidence = conf,
        isHighConfidence = isHigh,
        label = "Sponsor / Ad",
        adClass = adClass
    )

    @Test
    fun refineBoundaries_neverCrossesEditorialOrOverlaps() {
        val words = listOf(
            Word(9.0, 9.6, "editorial"),
            Word(10.0, 11.0, "sponsor"),
            Word(29.0, 30.0, "code"),
            Word(30.2, 30.8, "back")
        )
        val ads = listOf(
            makeAd(10_000L, 30_000L),
            makeAd(30_100L, 50_000L)
        )
        val refined = AdPostProcessor.refineBoundaries(ads, words, durationSec = 100.0)
        assertEquals(2, refined.size)
        assertTrue("Start ${refined[0].startMs} crossed editorial word end 9600", refined[0].startMs >= 9600L)
        assertTrue("Adjacent ads overlapped: ${refined[0].endMs} > ${refined[1].startMs}", refined[0].endMs <= refined[1].startMs)
    }

    @Test
    fun bridgeAdjacentAds_mergesCloseOrOverlappingSponsors() {
        val ads = listOf(
            makeAd(10_000L, 30_500L, conf = 0.90f),
            makeAd(30_000L, 60_000L, conf = 0.85f)
        )
        val bridged = AdPostProcessor.bridgeAdjacentAds(ads)
        assertEquals(1, bridged.size)
        assertEquals(10_000L, bridged[0].startMs)
        assertEquals(60_000L, bridged[0].endMs)
    }

    @Test
    fun applyCircuitBreakers_unionsOverlapsAndScalesForLongShows() {
        // Two overlapping 100s ads on 600s episode -> union is 120s (20% < 28% cap), NOT 200s (33%)
        val overlapping = listOf(
            makeAd(100_000L, 200_000L),
            makeAd(120_000L, 220_000L)
        )
        val out = AdPostProcessor.applyCircuitBreakers(overlapping, durationSec = 600.0)
        assertTrue(out.all { it.isHighConfidence })

        // On a 4-hour (14400s) show, a 500s ad read is within the 20% / 720s single-ad cap
        val longShow = listOf(makeAd(100_000L, 600_000L))
        val outLong = AdPostProcessor.applyCircuitBreakers(longShow, durationSec = 14400.0)
        assertTrue(outLong[0].isHighConfidence)

        // Runaway 40% total auto-skip demotes lowest-confidence span first
        val runaway = listOf(
            makeAd(10_000L, 130_000L, conf = 0.72f),
            makeAd(200_000L, 320_000L, conf = 0.96f)
        )
        val outRunaway = AdPostProcessor.applyCircuitBreakers(runaway, durationSec = 600.0)
        assertFalse(outRunaway[0].isHighConfidence)
        assertTrue(outRunaway[1].isHighConfidence)
    }
}
