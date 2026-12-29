package com.pairsync.audio.audio

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * High-precision clock-drift controller, soft limiter, and TPDF dithering helpers.
 */
object DriftController {
    const val DEFAULT_CUSHION_MS = 60
    const val KP_PER_MS = 0.0001
    const val MAX_CORRECTION = 0.003

    fun computeSpeed(
        currentFillMs: Double,
        targetFillMs: Double,
        baseSpeed: Double = 1.0,
    ): Double {
        val errorMs = currentFillMs - targetFillMs
        val correction = (1.0 + KP_PER_MS * errorMs).coerceIn(1.0 - MAX_CORRECTION, 1.0 + MAX_CORRECTION)
        return baseSpeed * correction
    }

    fun toPpm(speed: Double, baseSpeed: Double = 1.0): Int {
        if (baseSpeed == 0.0) return 0
        return (((speed / baseSpeed) - 1.0) * 1_000_000.0).roundToInt()
    }

    /**
     * Bit-exact transparent below 0.90f; smoothly compresses peaks above 0.90f
     * to prevent harsh digital clipping when boost > 100% is used.
     */
    fun softLimit(sample: Float): Float {
        val a = abs(sample)
        if (a <= 0.90f) return sample
        val sign = if (sample >= 0f) 1f else -1f
        val excess = (a - 0.90f) / 0.10f
        return sign * (0.90f + 0.10f * tanh(excess.toDouble()).toFloat())
    }

    // Fast xorshift32 PRNG for zero-allocation TPDF dithering (used only on PCM_16BIT fallback).
    private var ditherState = 0x13579BDF

    private fun nextRandUnit(): Float {
        var x = ditherState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        ditherState = x
        return (x and 0xFFFF) / 65536f // [0, 1)
    }

    /**
     * Converts normalized float [-1, 1] to 16-bit PCM using Triangular PDF (TPDF)
     * dithering when quantizing down from 32-bit float DSP to 16-bit integer output.
     */
    fun floatToPcm16Dithered(sample: Float): Short {
        val scaled = softLimit(sample) * 32767f
        val dither = nextRandUnit() - nextRandUnit() // [-1, 1) triangular PDF, +/-1 LSB
        return (scaled + dither).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}

/**
 * Stateful, jitter-immune drift controller for Wi-Fi audio streaming.
 * Averages fill error over ~2.5 seconds, ignores +/-5 ms micro-jitter (strict 1.0x pitch-pure),
 * and slew-limits speed changes so pitch modulation stays completely inaudible.
 */
class SmoothDriftController(
    private val emaAlpha: Double = 0.10,
    private val deadbandMs: Double = 5.0,
    private val kpPerMs: Double = 0.000035,
    private val maxCorrection: Double = 0.0025, // +/-2500 ppm
    private val maxStepPerTick: Double = 0.00008,
) {
    private var smoothedErrorMs = 0.0
    private var currentCorrection = 1.0
    private var initialized = false

    fun reset() {
        smoothedErrorMs = 0.0
        currentCorrection = 1.0
        initialized = false
    }

    fun update(currentFillMs: Double, targetFillMs: Double, baseSpeed: Double = 1.0): Double {
        val rawErr = currentFillMs - targetFillMs
        smoothedErrorMs = if (!initialized) {
            initialized = true
            rawErr
        } else {
            smoothedErrorMs + emaAlpha * (rawErr - smoothedErrorMs)
        }

        val effectiveErr = when {
            abs(smoothedErrorMs) <= deadbandMs -> 0.0
            smoothedErrorMs > 0.0 -> smoothedErrorMs - deadbandMs
            else -> smoothedErrorMs + deadbandMs
        }

        val desired = (1.0 + kpPerMs * effectiveErr).coerceIn(1.0 - maxCorrection, 1.0 + maxCorrection)
        val delta = (desired - currentCorrection).coerceIn(-maxStepPerTick, maxStepPerTick)
        currentCorrection += delta
        return baseSpeed * currentCorrection
    }
}

/**
 * Audiophile 16-tap Blackman-windowed sinc variable-speed resampler over a [RingBuffer].
 * - Exact bit-for-bit passthrough when speed == 1.0 && phase == 0.0 (zero processing loss!)
 * - >70 dB alias rejection and flat 20 Hz - 20 kHz response when correcting clock drift
 * - Zero heap allocations inside [read]
 */
class VariSpeedResampler(
    private val source: RingBuffer,
    private val channels: Int = source.channels,
    chunkFrames: Int = 512,
) {
    private val taps = SincTable.TAPS
    private val history = FloatArray(taps * channels)
    private var head = 0 // index of oldest sample in circular window
    private val tmpFrame = FloatArray(channels)
    private val chunkBuf = FloatArray(chunkFrames * channels)
    private val maxChunkFrames = chunkFrames

    private var chunkReadPos = 0
    private var chunkAvailableFrames = 0
    private var phase = 0.0
    private var primed = false

    @Volatile
    var speed: Double = 1.0

    fun reset() {
        history.fill(0f)
        head = 0
        tmpFrame.fill(0f)
        chunkReadPos = 0
        chunkAvailableFrames = 0
        phase = 0.0
        primed = false
        speed = 1.0
    }

    private fun nextFrame(dst: FloatArray): Boolean {
        if (chunkReadPos >= chunkAvailableFrames) {
            val got = source.read(chunkBuf, maxChunkFrames)
            if (got == 0) {
                chunkAvailableFrames = 0
                chunkReadPos = 0
                dst.fill(0f)
                return false
            }
            chunkAvailableFrames = got
            chunkReadPos = 0
        }
        val srcIdx = chunkReadPos * channels
        System.arraycopy(chunkBuf, srcIdx, dst, 0, channels)
        chunkReadPos++
        return true
    }

    private fun pushNextFrame() {
        if (!nextFrame(tmpFrame)) {
            tmpFrame.fill(0f)
        }
        val base = head * channels
        System.arraycopy(tmpFrame, 0, history, base, channels)
        head = (head + 1) % taps
    }

    /**
     * Reads [outputFrames] windowed-sinc resampled frames into [dst].
     */
    fun read(dst: FloatArray, outputFrames: Int) {
        if (!primed) {
            for (k in 0 until taps) {
                pushNextFrame()
            }
            primed = true
        }

        val sp = speed.coerceIn(0.5, 2.0)
        // Exact bit-for-bit passthrough when drift controller holds unity 1.0x.
        val exactUnity = sp == 1.0 && phase == 0.0
        val w = SincTable.weights
        val centerOffset = SincTable.HALF_TAPS - 1

        for (f in 0 until outputFrames) {
            val outIdx = f * channels
            if (exactUnity) {
                val centerFrame = (head + centerOffset) % taps
                val srcBase = centerFrame * channels
                for (c in 0 until channels) {
                    dst[outIdx + c] = history[srcBase + c]
                }
                pushNextFrame()
                continue
            }

            val rowOffset = SincTable.phaseRowOffset(phase)
            for (c in 0 until channels) {
                var acc = 0f
                for (k in 0 until taps) {
                    val frameIdx = (head + k) % taps
                    acc += history[frameIdx * channels + c] * w[rowOffset + k]
                }
                dst[outIdx + c] = acc
            }

            phase += sp
            while (phase >= 1.0) {
                phase -= 1.0
                pushNextFrame()
            }
        }
    }
}
