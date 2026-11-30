package app.hushcast.automute.engine

import app.hushcast.automute.storage.AdSegmentEntity
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * On-device parity port of desktop-worker's `ad_tagger.py` post-processing:
 * 1. Editorial-safe asymmetric word-gap boundary snapping (never crosses an editorial word or overlaps neighbors)
 * 2. Back-to-back sponsor ad bridging (short pauses or silent bumpers)
 * 3. Runaway auto-skip safety circuit breakers (overlap-union total cap + duration-scaled single-ad cap)
 */
object AdPostProcessor {

    private data class WordGap(val startSec: Double, val endSec: Double) {
        val width: Double get() = endSec - startSec
    }

    private fun wordGaps(words: List<Word>, durationSec: Double? = null): List<WordGap> {
        if (words.isEmpty()) return emptyList()
        val gaps = ArrayList<WordGap>(words.size + 1)
        if (words.first().start > 0.05) {
            gaps.add(WordGap(0.0, words.first().start))
        }
        for (i in 0 until words.size - 1) {
            val gStart = words[i].end
            val gEnd = words[i + 1].start
            if (gEnd > gStart) {
                gaps.add(WordGap(gStart, gEnd))
            }
        }
        val lastEnd = words.last().end
        if (durationSec != null && durationSec > lastEnd + 0.05) {
            gaps.add(WordGap(lastEnd, durationSec))
        }
        return gaps
    }

    private fun bestGap(
        gaps: List<WordGap>,
        boundary: Double,
        windowSec: Double,
        minGapSec: Double,
        outward: Double
    ): Double? {
        val tau = max(0.25, windowSec * 0.45)
        var best: Double? = null
        var bestScore = -1.0
        var bestDist = Double.POSITIVE_INFINITY

        for (g in gaps) {
            if (g.width < minGapSec) continue
            val d = when {
                g.endSec < boundary -> boundary - g.endSec
                g.startSec > boundary -> g.startSec - boundary
                else -> 0.0
            }
            if (d > windowSec) continue
            val mid = 0.5 * (g.startSec + g.endSec)
            val target = min(max(mid, boundary - windowSec), boundary + windowSec)
            val t = if ((target - boundary) * outward > 0.0) tau / 2.0 else tau
            val effWidth = min(g.width, 2.0)
            val score = effWidth * exp(-d / t)
            if (best == null || score > bestScore || (score == bestScore && d < bestDist)) {
                best = target
                bestScore = score
                bestDist = d
            }
        }
        return best
    }

    /**
     * Snaps ad start/end boundaries to nearby inter-word silence pauses without clipping
     * editorial words or overlapping adjacent ad spans.
     */
    fun refineBoundaries(
        ads: List<AdSegmentEntity>,
        words: List<Word>,
        durationSec: Double? = null,
        windowSec: Double = 1.5,
        minGapSec: Double = 0.12
    ): List<AdSegmentEntity> {
        if (ads.isEmpty() || words.isEmpty()) return ads
        val gaps = wordGaps(words, durationSec)
        if (gaps.isEmpty()) return ads

        val ordered = ads.sortedWith(compareBy<AdSegmentEntity> { it.startMs }.thenBy { it.endMs })
        val out = ArrayList<AdSegmentEntity>(ordered.size)

        for (ad in ordered) {
            val startS = ad.startMs / 1000.0
            val endS = ad.endMs / 1000.0

            // Never expand outward across an editorial word: cap outward search to nearest editorial word edge
            var prevWordEnd = 0.0
            var nextWordStart = durationSec ?: (endS + windowSec)
            for (w in words) {
                if (w.end <= startS + 0.02 && w.end > prevWordEnd) {
                    prevWordEnd = w.end
                }
                if (w.start >= endS - 0.02 && w.start < nextWordStart) {
                    nextWordStart = w.start
                }
            }

            val newStart = bestGap(gaps, startS, windowSec, minGapSec, outward = -1.0)
            val newEnd = bestGap(gaps, endS, windowSec, minGapSec, outward = +1.0)
            var sFinal = if (newStart != null) max(prevWordEnd, newStart) else startS
            val eFinal = if (newEnd != null) min(nextWordStart, newEnd) else endS

            // Prevent overlapping with the previous refined ad
            if (out.isNotEmpty() && sFinal < out.last().endMs / 1000.0) {
                val prev = out.last()
                val midS = 0.5 * (prev.endMs / 1000.0 + sFinal)
                if (midS > prev.startMs / 1000.0 + 0.25 && eFinal > midS + 0.25) {
                    out[out.lastIndex] = prev.copy(endMs = (midS * 1000.0).roundToLong())
                    sFinal = midS
                } else {
                    sFinal = prev.endMs / 1000.0
                }
            }

            if (eFinal > sFinal + 0.25) {
                out.add(
                    ad.copy(
                        startMs = (sFinal * 1000.0).roundToLong(),
                        endMs = (eFinal * 1000.0).roundToLong()
                    )
                )
            } else {
                out.add(ad)
            }
        }
        return out
    }

    /**
     * Merges back-to-back (or overlapping) high-confidence sponsor ads separated by a tiny pause
     * or silent bumper.
     */
    fun bridgeAdjacentAds(
        ads: List<AdSegmentEntity>,
        frames: Frames? = null,
        maxGapSec: Double = 2.0,
        maxSilenceGapSec: Double = 4.5
    ): List<AdSegmentEntity> {
        if (ads.size < 2) return ads

        val ordered = ads.sortedWith(compareBy<AdSegmentEntity> { it.startMs }.thenBy { it.endMs })
        val merged = ArrayList<AdSegmentEntity>(ordered.size)
        merged.add(ordered.first())

        for (idx in 1 until ordered.size) {
            val nxt = ordered[idx]
            val prev = merged.last()
            val gapSec = (nxt.startMs - prev.endMs) / 1000.0
            val sameHighSponsor =
                prev.adClass == "sponsor_ad" &&
                    nxt.adClass == "sponsor_ad" &&
                    prev.isHighConfidence &&
                    nxt.isHighConfidence

            var shouldBridge = false
            if (sameHighSponsor && gapSec <= maxGapSec) {
                shouldBridge = true
            } else if (
                sameHighSponsor &&
                gapSec > maxGapSec &&
                gapSec <= maxSilenceGapSec &&
                frames != null &&
                frames.n > 0
            ) {
                val f0 = max(0, ((prev.endMs / 1000.0) * 10.0).toInt())
                val f1 = min(frames.n, ((nxt.startMs / 1000.0) * 10.0).toInt())
                if (f1 > f0) {
                    var quietCount = 0
                    for (f in f0 until f1) {
                        if (frames.rms[f] < -42.0f) quietCount++
                    }
                    val quietRatio = quietCount.toDouble() / (f1 - f0).toDouble()
                    if (quietRatio >= 0.65) {
                        shouldBridge = true
                    }
                }
            }

            if (shouldBridge) {
                val durPrev = max(1L, prev.endMs - prev.startMs)
                val durNxt = max(1L, nxt.endMs - nxt.startMs)
                val avgConf = ((prev.confidence * durPrev + nxt.confidence * durNxt) / (durPrev + durNxt)).toFloat()
                val label = if (prev.label != "Sponsor / Ad") prev.label else nxt.label
                merged[merged.lastIndex] = prev.copy(
                    endMs = max(prev.endMs, nxt.endMs),
                    confidence = avgConf,
                    label = label
                )
            } else {
                merged.add(nxt)
            }
        }
        return merged
    }

    /**
     * Safety circuit breakers to prevent runaway auto-skips:
     * - Demotes single auto-skip spans exceeding `min(720s, max(120s, duration * 20%))`
     * - Unions overlapping auto-skip spans and demotes lowest-confidence spans if total auto-skip > 28%
     */
    fun applyCircuitBreakers(
        ads: List<AdSegmentEntity>,
        durationSec: Double,
        words: List<Word> = emptyList(),
        maxTotalFraction: Double = 0.28
    ): List<AdSegmentEntity> {
        if (ads.isEmpty()) return ads
        val effDuration = when {
            durationSec > 0.0 -> durationSec
            words.isNotEmpty() -> words.last().end
            else -> return ads
        }
        if (effDuration <= 0.0) return ads

        val maxSingleSec = min(720.0, max(120.0, effDuration * 0.20))
        val out = ads.mapTo(ArrayList(ads.size)) { ad ->
            val durS = (ad.endMs - ad.startMs) / 1000.0
            if (ad.isHighConfidence && durS > maxSingleSec) {
                ad.copy(isHighConfidence = false)
            } else {
                ad
            }
        }

        fun totalAutoSkipSec(): Double {
            val spans = out
                .filter { it.isHighConfidence && it.endMs > it.startMs }
                .sortedWith(compareBy<AdSegmentEntity> { it.startMs }.thenBy { it.endMs })
            if (spans.isEmpty()) return 0.0
            var totalMs = 0L
            var curS = spans.first().startMs
            var curE = spans.first().endMs
            for (i in 1 until spans.size) {
                val s = spans[i]
                if (s.startMs <= curE) {
                    curE = max(curE, s.endMs)
                } else {
                    totalMs += (curE - curS)
                    curS = s.startMs
                    curE = s.endMs
                }
            }
            totalMs += (curE - curS)
            return totalMs / 1000.0
        }

        val maxTotalSec = effDuration * maxTotalFraction
        if (totalAutoSkipSec() > maxTotalSec) {
            val highIndices = out.indices
                .filter { out[it].isHighConfidence }
                .sortedBy { out[it].confidence }
            for (idx in highIndices) {
                if (totalAutoSkipSec() <= maxTotalSec) break
                out[idx] = out[idx].copy(isHighConfidence = false)
            }
        }
        return out
    }

    /** Full post-processing pipeline: boundary refinement -> bridging -> safety circuit breakers. */
    fun postprocess(
        ads: List<AdSegmentEntity>,
        words: List<Word>,
        durationSec: Double,
        frames: Frames? = null
    ): List<AdSegmentEntity> {
        if (ads.isEmpty()) return ads
        val refined = refineBoundaries(ads, words, durationSec = durationSec)
        val bridged = bridgeAdjacentAds(refined, frames = frames)
        return applyCircuitBreakers(bridged, durationSec = durationSec, words = words)
    }
}
