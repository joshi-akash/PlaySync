package com.pairsync.audio

import com.pairsync.audio.audio.DriftController
import com.pairsync.audio.audio.RingBuffer
import com.pairsync.audio.audio.SincTable
import com.pairsync.audio.audio.SmoothDriftController
import com.pairsync.audio.audio.StreamingSincConverter
import com.pairsync.audio.audio.VariSpeedResampler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class VariSpeedResamplerTest {

    @Test
    fun sincTable_allPhasesHaveUnityDcGain() {
        val w = SincTable.weights
        for (p in 0 until SincTable.PHASES) {
            var sum = 0.0
            val base = p * SincTable.TAPS
            for (k in 0 until SincTable.TAPS) sum += w[base + k]
            assertEquals("Phase $p DC gain drift", 1.0, sum, 1e-5)
        }
    }

    @Test
    fun driftController_returnsUnityAtTarget() {
        val speed = DriftController.computeSpeed(currentFillMs = 240.0, targetFillMs = 240.0)
        assertEquals(1.0, speed, 1e-9)
        assertEquals(0, DriftController.toPpm(speed))
    }

    @Test
    fun driftController_speedsUpWhenOverfilledAndSlowsWhenUnderfilled() {
        val fast = DriftController.computeSpeed(currentFillMs = 250.0, targetFillMs = 240.0)
        assertEquals(1.001, fast, 1e-9)
        assertEquals(1000, DriftController.toPpm(fast))

        val slow = DriftController.computeSpeed(currentFillMs = 230.0, targetFillMs = 240.0)
        assertEquals(0.999, slow, 1e-9)
        assertEquals(-1000, DriftController.toPpm(slow))
    }

    @Test
    fun driftController_clampsToMaxCorrection() {
        val maxFast = DriftController.computeSpeed(currentFillMs = 1000.0, targetFillMs = 100.0)
        assertEquals(1.003, maxFast, 1e-9)
        assertEquals(3000, DriftController.toPpm(maxFast))

        val maxSlow = DriftController.computeSpeed(currentFillMs = 0.0, targetFillMs = 500.0)
        assertEquals(0.997, maxSlow, 1e-9)
        assertEquals(-3000, DriftController.toPpm(maxSlow))
    }

    @Test
    fun smoothDriftController_ignoresSmallJitterAndSlewLimitsLargeErrors() {
        val ctrl = SmoothDriftController(deadbandMs = 5.0, maxStepPerTick = 0.00008)
        assertEquals(1.0, ctrl.update(84.0, 80.0), 1e-9)
        assertEquals(1.0, ctrl.update(76.0, 80.0), 1e-9)

        val firstStep = ctrl.update(220.0, 80.0)
        assertTrue(firstStep > 1.0 && firstStep <= 1.000081)
    }

    @Test
    fun softLimitAndTpdfDither_preserveCleanRangeWithoutClipping() {
        assertEquals(0.5f, DriftController.softLimit(0.5f), 0f)
        assertEquals(-0.85f, DriftController.softLimit(-0.85f), 0f)
        val high = DriftController.softLimit(1.5f)
        assertTrue(high > 0.90f && high < 1.0f)

        assertEquals(Short.MAX_VALUE, DriftController.floatToPcm16Dithered(3.0f))
        assertEquals(Short.MIN_VALUE, DriftController.floatToPcm16Dithered(-3.0f))
    }

    @Test
    fun resampler_unitySpeedPassesFramesBitExactWithFixedGroupDelay() {
        val buf = RingBuffer(capacityFrames = 128, channels = 2)
        val input = FloatArray(64 * 2) { idx -> (idx / 2) / 64f }
        buf.write(input, frameCount = 64)

        val resampler = VariSpeedResampler(buf, channels = 2, chunkFrames = 16)
        val out = FloatArray(16 * 2)
        resampler.read(out, outputFrames = 16)

        val groupDelay = SincTable.HALF_TAPS - 1
        for (f in 0 until 16) {
            assertEquals(input[(f + groupDelay) * 2], out[f * 2], 0f)
            assertEquals(input[(f + groupDelay) * 2 + 1], out[f * 2 + 1], 0f)
        }
    }

    @Test
    fun resampler_windowedSincAchievesHighSnrAtFractionalSpeed() {
        val buf = RingBuffer(capacityFrames = 512, channels = 2)
        val freq = 8000.0 // High treble test!
        val sr = 48_000.0
        val input = FloatArray(256 * 2)
        for (f in 0 until 256) {
            val s = (sin(2.0 * PI * freq * f / sr) * 0.8).toFloat()
            input[f * 2] = s
            input[f * 2 + 1] = s
        }
        buf.write(input, frameCount = 256)

        val resampler = VariSpeedResampler(buf, channels = 2, chunkFrames = 64)
        val sp = 1.0025
        resampler.speed = sp

        val out = FloatArray(128 * 2)
        resampler.read(out, outputFrames = 128)

        val groupDelay = SincTable.HALF_TAPS - 1
        var sigSq = 0.0
        var errSq = 0.0
        for (f in 12 until 110) {
            val ideal = sin(2.0 * PI * freq * (groupDelay + f * sp) / sr) * 0.8
            val err = out[f * 2] - ideal
            sigSq += ideal * ideal
            errSq += err * err
        }
        val snrDb = 20.0 * kotlin.math.log10(sqrt(sigSq / errSq))
        assertTrue("Expected >45 dB SNR at 8 kHz treble, got $snrDb dB", snrDb > 45.0)
    }

    @Test
    fun streamingSincConverter_resamples44100To48000Cleanly() {
        val conv = StreamingSincConverter(channels = 2)
        val srcRate = 44_100
        val dstRate = 48_000
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val inFrames = 4410 // 100 ms
        var outFrames = 0
        for (f in 0 until inFrames) {
            val s = sin(2.0 * PI * 1000.0 * f / srcRate).toFloat()
            conv.processFrame(s, s, ratio) { _, _ -> outFrames++ }
        }
        // Expect ~4800 frames (100 ms at 48 kHz) within +/- 4 frames.
        assertTrue("Expected ~4800 output frames, got $outFrames", abs(outFrames - 4800) <= 4)
    }

    @Test
    fun resampler_doubleSpeedConsumesTwiceAsFast() {
        val buf = RingBuffer(capacityFrames = 256, channels = 2)
        val input = FloatArray(128 * 2) { idx -> (idx / 2).toFloat() }
        buf.write(input, frameCount = 128)

        val resampler = VariSpeedResampler(buf, channels = 2, chunkFrames = 32)
        resampler.speed = 2.0

        val out = FloatArray(20 * 2)
        resampler.read(out, outputFrames = 20)

        assertTrue(buf.availableFrames < 96)
        assertTrue("Output should increase monotonically", out[20] > out[0])
    }
}
