package com.pairsync.audio.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class ChirpPeak(
    val sampleIndex: Int,
    val score: Double, // Normalized correlation [0..1]
    val snr: Double,   // Peak divided by mean noise floor
)

data class CalibrationMeasurement(
    val hostArrivalMs: Double,
    val receiverArrivalMs: Double,
    /**
     * deltaMs = (L_wifi + L_bt2) - L_bt1.
     * Negative deltaMs means Host is slower, so Receiver should buffer (-deltaMs) ms total.
     */
    val deltaMs: Double,
    val recommendedTargetBufferMs: Double,
    val confidenceSnr: Double,
)

data class RobustEstimate(
    val valueMs: Double,
    val spreadMs: Double,
    val inlierCount: Int,
    val totalCount: Int,
)

/**
 * Pure-JVM deterministic chirp signal generator and direct-path (first-arrival)
 * matched-filter peak detector for accurate acoustic delay calibration.
 */
object ChirpSignal {
    const val DEFAULT_SAMPLE_RATE = 48_000
    const val DEFAULT_DURATION_MS = 30
    const val DEFAULT_START_HZ = 1_200.0
    const val DEFAULT_END_HZ = 4_200.0
    const val MIN_CONFIDENCE_SNR = 5.5

    /**
     * Generates a Hann-windowed linear sine sweep chirp in normalized [-1f, 1f] floats.
     */
    fun generate(
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        durationMs: Int = DEFAULT_DURATION_MS,
        startHz: Double = DEFAULT_START_HZ,
        endHz: Double = DEFAULT_END_HZ,
        amplitude: Double = 0.65,
    ): FloatArray {
        val count = (sampleRate * durationMs) / 1000
        val out = FloatArray(count)
        val durationSec = count.toDouble() / sampleRate.toDouble()
        val k = (endHz - startHz) / durationSec

        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate.toDouble()
            val phase = 2.0 * PI * (startHz * t + 0.5 * k * t * t)
            val window = 0.5 * (1.0 - cos(2.0 * PI * i.toDouble() / (count - 1).coerceAtLeast(1)))
            out[i] = (sin(phase) * window * amplitude).toFloat()
        }
        return out
    }

    fun toStereoPcm16(mono: FloatArray): ShortArray {
        val stereo = ShortArray(mono.size * 2)
        for (i in mono.indices) {
            val s = (mono[i] * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            stereo[i * 2] = s
            stereo[i * 2 + 1] = s
        }
        return stereo
    }

    fun toStereoFloat(mono: FloatArray): FloatArray {
        val stereo = FloatArray(mono.size * 2)
        for (i in mono.indices) {
            stereo[i * 2] = mono[i]
            stereo[i * 2 + 1] = mono[i]
        }
        return stereo
    }

    /**
     * Searches [recording] inside [searchStart, searchEndExclusive] for the **direct-path
     * (first-arrival)** matched-filter peak of [template]:
     *   1. Finds the global max correlation & noise floor.
     *   2. If an earlier peak within the same window reaches >= 72% of global max (rejects
     *      louder wall reflections/echoes arriving slightly after direct sound!), selects that
     *      earliest peak and refines it to 1-sample (0.02 ms) precision.
     */
    fun findBestPeak(
        recording: FloatArray,
        template: FloatArray,
        searchStart: Int = 0,
        searchEndExclusive: Int = recording.size,
    ): ChirpPeak? {
        val m = template.size
        val start = searchStart.coerceAtLeast(0)
        val end = searchEndExclusive.coerceAtMost(recording.size)
        val maxLag = end - m
        if (m <= 0 || maxLag < start) return null

        var templateEnergy = 0.0
        for (j in 0 until m) {
            val v = template[j].toDouble()
            templateEnergy += v * v
        }
        val templateNorm = sqrt(templateEnergy)
        if (templateNorm < 1e-9) return null

        val step = 2
        val numSteps = ((maxLag - start) / step) + 1
        val corr = DoubleArray(numSteps)
        var bestAbsCorr = -1.0
        var bestStepIdx = 0
        var sumAbsCorr = 0.0
        var validCount = 0

        var sIdx = 0
        var i = start
        while (i <= maxLag) {
            var dot = 0.0
            var sigEnergy = 0.0
            var j = 0
            while (j < m) {
                val r = recording[i + j].toDouble()
                dot += r * template[j].toDouble()
                sigEnergy += r * r
                j++
            }
            if (sigEnergy >= 1e-4) {
                val normCorr = abs(dot) / (templateNorm * sqrt(sigEnergy + 1e-9))
                corr[sIdx] = normCorr
                sumAbsCorr += normCorr
                validCount++
                if (normCorr > bestAbsCorr) {
                    bestAbsCorr = normCorr
                    bestStepIdx = sIdx
                }
            }
            i += step
            sIdx++
        }

        if (validCount == 0 || bestAbsCorr <= 0.0) return null
        val meanFloor = (sumAbsCorr / validCount).coerceAtLeast(1e-6)

        // Direct-path (first-arrival) echo rejection:
        // Pick the earliest peak >= 72% of global max (within 60 ms prior to global max),
        // skipping side-lobes immediately adjacent to the global peak itself.
        var chosenStepIdx = bestStepIdx
        val directThreshold = bestAbsCorr * 0.72
        val minEchoGapSteps = (400 / step).coerceAtLeast(1) // ~8 ms min direct-vs-echo gap
        val lookbackLimit = (bestStepIdx - (2_880 / step)).coerceAtLeast(0) // 60 ms lookback
        var k = lookbackLimit
        while (k < bestStepIdx - minEchoGapSteps) {
            if (corr[k] >= directThreshold) {
                // Find the local maximum inside this earlier arrival cluster.
                var clusterBest = k
                val clusterEnd = (k + minEchoGapSteps).coerceAtMost(bestStepIdx - minEchoGapSteps)
                for (c in k..clusterEnd) {
                    if (corr[c] > corr[clusterBest]) clusterBest = c
                }
                chosenStepIdx = clusterBest
                break
            }
            k++
        }

        val coarseBestIdx = start + chosenStepIdx * step
        val refineStart = (coarseBestIdx - 4).coerceAtLeast(start)
        val refineEnd = (coarseBestIdx + 4).coerceAtMost(maxLag)
        var exactBestIdx = coarseBestIdx
        var exactBestCorr = corr[chosenStepIdx]

        for (rIdx in refineStart..refineEnd) {
            var dot = 0.0
            var sigEnergy = 0.0
            for (j in 0 until m) {
                val r = recording[rIdx + j].toDouble()
                dot += r * template[j].toDouble()
                sigEnergy += r * r
            }
            if (sigEnergy < 1e-4) continue
            val normCorr = abs(dot) / (templateNorm * sqrt(sigEnergy + 1e-9))
            if (normCorr > exactBestCorr) {
                exactBestCorr = normCorr
                exactBestIdx = rIdx
            }
        }

        val snr = exactBestCorr / meanFloor
        return ChirpPeak(sampleIndex = exactBestIdx, score = exactBestCorr, snr = snr)
    }

    /**
     * Measures latency difference between Host chirp and Receiver chirp recorded
     * in a single microphone buffer anchored at [triggerSampleIndex] (when CHIRP_GO arrived).
     */
    fun solveTwoChirpOffset(
        recording: FloatArray,
        template: FloatArray,
        sampleRate: Int,
        triggerSampleIndex: Int,
        waitMs: Int,
        minSnr: Double = MIN_CONFIDENCE_SNR,
    ): CalibrationMeasurement? {
        val preRoll = (sampleRate * 250) / 1000
        val waitSamples = (sampleRate * waitMs) / 1000
        val guardSamples = (sampleRate * 120) / 1000
        val rxWindowLen = (sampleRate * 600) / 1000

        val w1Start = (triggerSampleIndex - preRoll).coerceAtLeast(0)
        val w1End = (triggerSampleIndex + waitSamples - guardSamples).coerceAtMost(recording.size)
        val w2Start = (triggerSampleIndex + waitSamples).coerceAtLeast(0)
        val w2End = (triggerSampleIndex + waitSamples + rxWindowLen).coerceAtMost(recording.size)

        val peak1 = findBestPeak(recording, template, w1Start, w1End) ?: return null
        val peak2 = findBestPeak(recording, template, w2Start, w2End) ?: return null

        val confidence = minOf(peak1.snr, peak2.snr)
        if (confidence < minSnr) return null

        val tau1Ms = (peak1.sampleIndex - triggerSampleIndex) * 1000.0 / sampleRate
        val tau2Ms = (peak2.sampleIndex - triggerSampleIndex) * 1000.0 / sampleRate
        val deltaMs = (tau2Ms - tau1Ms) - waitMs
        val recommendedTargetBufferMs = -deltaMs

        return CalibrationMeasurement(
            hostArrivalMs = tau1Ms,
            receiverArrivalMs = tau2Ms,
            deltaMs = deltaMs,
            recommendedTargetBufferMs = recommendedTargetBufferMs,
            confidenceSnr = confidence,
        )
    }

    /**
     * Returns the median of [values] (robust against one-off Wi-Fi spikes).
     */
    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /**
     * Rejects outliers > [maxDeviationMs] from the median and averages the tight cluster
     * for sub-millisecond repeatability, reporting total spread (max - min) across inliers.
     */
    fun robustClusterEstimate(values: List<Double>, maxDeviationMs: Double = 15.0): RobustEstimate? {
        val med = median(values) ?: return null
        val inliers = values.filter { abs(it - med) <= maxDeviationMs }
        val chosen = if (inliers.isNotEmpty()) inliers else listOf(med)
        val mean = chosen.average()
        val spread = (chosen.maxOrNull() ?: mean) - (chosen.minOrNull() ?: mean)
        return RobustEstimate(
            valueMs = mean,
            spreadMs = spread,
            inlierCount = chosen.size,
            totalCount = values.size,
        )
    }
}
