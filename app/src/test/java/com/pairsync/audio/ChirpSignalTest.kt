package com.pairsync.audio

import com.pairsync.audio.audio.ChirpSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class ChirpSignalTest {

    private val sr = 48_000
    private val template = ChirpSignal.generate(sampleRate = sr, durationMs = 30, amplitude = 0.7)

    private fun overlay(dst: FloatArray, src: FloatArray, startIdx: Int, gain: Float = 1f) {
        for (i in src.indices) {
            val pos = startIdx + i
            if (pos in dst.indices) dst[pos] += src[i] * gain
        }
    }

    @Test
    fun solveTwoChirpOffset_recoversPositiveReceiverDelayWithRoomNoise() {
        // Scenario: Host BT = 260 ms, Receiver BT = 140 ms, Wi-Fi = 10 ms, wait = 900 ms.
        // Expected target buffer on Receiver = 260 - (10 + 140) = 110 ms.
        val triggerMs = 250
        val waitMs = 900
        val totalMs = triggerMs + waitMs + 650
        val recording = FloatArray((totalMs * sr) / 1000)

        // Add steady random room noise.
        val rng = Random(42)
        for (i in recording.indices) {
            recording[i] = (rng.nextDouble(-1.0, 1.0) * 0.03).toFloat()
        }

        val triggerIdx = (triggerMs * sr) / 1000
        val hostChirpIdx = triggerIdx + ((260 - 10) * sr) / 1000
        val rxChirpIdx = triggerIdx + ((waitMs + 140) * sr) / 1000

        overlay(recording, template, hostChirpIdx, gain = 0.5f)
        overlay(recording, template, rxChirpIdx, gain = 0.45f)

        val result = ChirpSignal.solveTwoChirpOffset(
            recording = recording,
            template = template,
            sampleRate = sr,
            triggerSampleIndex = triggerIdx,
            waitMs = waitMs,
        )

        assertNotNull(result)
        result!!
        assertEquals(110.0, result.recommendedTargetBufferMs, 0.5)
        assertTrue("Expected high SNR, got ${result.confidenceSnr}", result.confidenceSnr >= ChirpSignal.MIN_CONFIDENCE_SNR)
    }

    @Test
    fun solveTwoChirpOffset_detectsWhenReceiverIsSlowerThanHost() {
        // Scenario: Host BT = 140 ms, Receiver BT = 260 ms, Wi-Fi = 10 ms.
        // Receiver is slower by 130 ms -> recommendedTargetBufferMs = -130 ms.
        val triggerMs = 250
        val waitMs = 900
        val totalMs = triggerMs + waitMs + 650
        val recording = FloatArray((totalMs * sr) / 1000)
        val triggerIdx = (triggerMs * sr) / 1000

        overlay(recording, template, triggerIdx + ((140 - 10) * sr) / 1000, gain = 0.6f)
        overlay(recording, template, triggerIdx + ((waitMs + 260) * sr) / 1000, gain = 0.6f)

        val result = ChirpSignal.solveTwoChirpOffset(
            recording = recording,
            template = template,
            sampleRate = sr,
            triggerSampleIndex = triggerIdx,
            waitMs = waitMs,
        )

        assertNotNull(result)
        assertTrue(result!!.recommendedTargetBufferMs < 0.0)
        assertEquals(-130.0, result.recommendedTargetBufferMs, 0.5)
    }

    @Test
    fun solveTwoChirpOffset_handlesPreRollHostArrival() {
        // Scenario: Host arrives 20 ms BEFORE CHIRP_GO (huge Wi-Fi spike) and Receiver BT = 50 ms.
        val triggerMs = 250
        val waitMs = 900
        val totalMs = triggerMs + waitMs + 650
        val recording = FloatArray((totalMs * sr) / 1000)
        val triggerIdx = (triggerMs * sr) / 1000

        overlay(recording, template, triggerIdx - (20 * sr) / 1000, gain = 0.5f)
        overlay(recording, template, triggerIdx + ((waitMs + 50) * sr) / 1000, gain = 0.5f)

        val result = ChirpSignal.solveTwoChirpOffset(
            recording = recording,
            template = template,
            sampleRate = sr,
            triggerSampleIndex = triggerIdx,
            waitMs = waitMs,
        )

        assertNotNull(result)
        assertEquals(-70.0, result!!.recommendedTargetBufferMs, 0.5)
    }

    @Test
    fun solveTwoChirpOffset_rejectsSilenceAndNoiseOnly() {
        val triggerIdx = (250 * sr) / 1000
        val silence = FloatArray((1800 * sr) / 1000)
        assertNull(ChirpSignal.solveTwoChirpOffset(silence, template, sr, triggerIdx, waitMs = 900))

        val rng = Random(7)
        val noiseOnly = FloatArray((1800 * sr) / 1000) { (rng.nextDouble(-1.0, 1.0) * 0.1).toFloat() }
        assertNull(ChirpSignal.solveTwoChirpOffset(noiseOnly, template, sr, triggerIdx, waitMs = 900))
    }

    @Test
    fun median_rejectsSingleOutlier() {
        val med = ChirpSignal.median(listOf(112.0, 110.0, 420.0))
        assertNotNull(med)
        assertTrue(abs(med!! - 112.0) < 1e-6)
        assertNull(ChirpSignal.median(emptyList()))
    }

    @Test
    fun findBestPeak_selectsDirectPathOverLouderLateWallEcho() {
        val recording = FloatArray((600 * sr) / 1000)
        val directIdx = (200 * sr) / 1000
        val echoIdx = (228 * sr) / 1000 // +28 ms later wall bounce, louder!

        overlay(recording, template, directIdx, gain = 0.8f)
        overlay(recording, template, echoIdx, gain = 1.0f)

        val peak = ChirpSignal.findBestPeak(recording, template)
        assertNotNull(peak)
        val detectedMs = peak!!.sampleIndex * 1000.0 / sr
        assertEquals("Should lock onto direct path (200 ms), not louder echo (228 ms)", 200.0, detectedMs, 0.5)
    }

    @Test
    fun robustClusterEstimate_rejectsOutliersAndReportsSpread() {
        val est = ChirpSignal.robustClusterEstimate(listOf(108.0, 109.5, 110.5, 390.0), maxDeviationMs = 15.0)
        assertNotNull(est)
        est!!
        assertEquals(3, est.inlierCount)
        assertEquals(4, est.totalCount)
        assertEquals(109.333, est.valueMs, 0.05)
        assertEquals(2.5, est.spreadMs, 0.05)
    }
}
