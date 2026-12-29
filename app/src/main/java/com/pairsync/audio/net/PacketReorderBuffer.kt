package com.pairsync.audio.net

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

data class ReorderStats(
    val receivedPackets: Long = 0,
    val lostPackets: Long = 0,
    val latePackets: Long = 0,
    val duplicatePackets: Long = 0,
    val reorderedPackets: Long = 0,
    val jitterMs: Double = 0.0,
) {
    val lossPercent: Double
        get() {
            val total = receivedPackets + lostPackets
            return if (total <= 0L) 0.0 else (lostPackets * 100.0) / total
        }
}

/**
 * Modular sequence-number reorder & continuous Packet Loss Concealment (PLC) buffer.
 * - 64-slot buffer, 60 ms default reorder window (12 x 5 ms packets)
 * - On packet loss: cosine-mirror-folds the tail of the last valid packet starting at
 *   exact continuity (gain = 1.0 -> smooth decay), preventing boundary clicks/pops!
 * - On recovery after loss: applies a short raised-cosine fade-in so re-entry is seamless.
 */
class PacketReorderBuffer(
    private val slotCount: Int = 64,
    private val samplesPerPacket: Int = PairSyncProtocol.PACKET_FRAMES * PairSyncProtocol.CHANNELS,
    private val maxReorderWaitPackets: Int = 12,
    private val channels: Int = PairSyncProtocol.CHANNELS,
) {
    private val slots = Array(slotCount) { FloatArray(samplesPerPacket) }
    private val occupied = BooleanArray(slotCount)
    private val slotSeq = IntArray(slotCount)
    private val slotSampleCount = IntArray(slotCount)
    private val lastGoodPacket = FloatArray(samplesPerPacket)
    private val plcBuf = FloatArray(samplesPerPacket)
    private val recoverBuf = FloatArray(samplesPerPacket)
    private val framesPerPacket = samplesPerPacket / channels.coerceAtLeast(1)

    private var initialized = false
    private var expectedSeq = 0
    private var lastSenderTsMs = 0L
    private var lastArrivalMs = 0L
    private var jitterMs = 0.0
    private var consecutiveLosses = 0
    private var lastEmittedSampleL = 0f
    private var lastEmittedSampleR = 0f

    var receivedPackets: Long = 0
        private set
    var lostPackets: Long = 0
        private set
    var latePackets: Long = 0
        private set
    var duplicatePackets: Long = 0
        private set
    var reorderedPackets: Long = 0
        private set

    fun reset() {
        occupied.fill(false)
        lastGoodPacket.fill(0f)
        initialized = false
        expectedSeq = 0
        lastSenderTsMs = 0L
        lastArrivalMs = 0L
        jitterMs = 0.0
        consecutiveLosses = 0
        lastEmittedSampleL = 0f
        lastEmittedSampleR = 0f
        receivedPackets = 0
        lostPackets = 0
        latePackets = 0
        duplicatePackets = 0
        reorderedPackets = 0
    }

    fun stats(): ReorderStats = ReorderStats(
        receivedPackets = receivedPackets,
        lostPackets = lostPackets,
        latePackets = latePackets,
        duplicatePackets = duplicatePackets,
        reorderedPackets = reorderedPackets,
        jitterMs = jitterMs,
    )

    fun push(
        seq: Int,
        senderTimestampMs: Long,
        arrivalMs: Long,
        samples: FloatArray,
        sampleCount: Int,
        onEmit: (FloatArray, Int) -> Unit,
    ) {
        updateJitter(senderTimestampMs, arrivalMs)

        if (!initialized) {
            initialized = true
            expectedSeq = seq
        }

        val delta = seq - expectedSeq
        if (delta < 0) {
            latePackets++
            return
        }

        receivedPackets++
        if (delta > 0) {
            reorderedPackets++
        }

        if (delta >= slotCount * 2) {
            occupied.fill(false)
            consecutiveLosses = 0
            expectedSeq = seq
            emitGood(samples, sampleCount, onEmit)
            expectedSeq = seq + 1
            return
        }

        while ((seq - expectedSeq) >= slotCount) {
            flushExpectedOrConceal(onEmit)
        }

        if (delta == 0) {
            emitGood(samples, sampleCount, onEmit)
            expectedSeq++
            drainConsecutiveReady(onEmit)
            return
        }

        val idx = ((seq % slotCount) + slotCount) % slotCount
        if (occupied[idx] && slotSeq[idx] == seq) {
            duplicatePackets++
            receivedPackets--
            return
        }

        val copyLen = sampleCount.coerceAtMost(samplesPerPacket)
        System.arraycopy(samples, 0, slots[idx], 0, copyLen)
        if (copyLen < samplesPerPacket) {
            java.util.Arrays.fill(slots[idx], copyLen, samplesPerPacket, 0f)
        }
        occupied[idx] = true
        slotSeq[idx] = seq
        slotSampleCount[idx] = copyLen

        while ((seq - expectedSeq) > maxReorderWaitPackets) {
            flushExpectedOrConceal(onEmit)
        }
    }

    private fun emitGood(samples: FloatArray, sampleCount: Int, onEmit: (FloatArray, Int) -> Unit) {
        val len = sampleCount.coerceAtMost(samplesPerPacket)
        val outArr: FloatArray
        if (consecutiveLosses > 0 && len >= channels) {
            // Smooth crossfade from last concealed sample into the recovered good packet.
            val blendFrames = (len / channels).coerceAtMost(48) // ~1 ms cosine blend
            System.arraycopy(samples, 0, recoverBuf, 0, len)
            for (f in 0 until blendFrames) {
                val t = 0.5f * (1f - cos(PI * f.toDouble() / blendFrames).toFloat())
                val base = f * channels
                recoverBuf[base] = lastEmittedSampleL * (1f - t) + samples[base] * t
                if (channels >= 2) {
                    recoverBuf[base + 1] = lastEmittedSampleR * (1f - t) + samples[base + 1] * t
                }
            }
            outArr = recoverBuf
        } else {
            outArr = samples
        }

        System.arraycopy(samples, 0, lastGoodPacket, 0, len)
        if (len < samplesPerPacket) {
            java.util.Arrays.fill(lastGoodPacket, len, samplesPerPacket, 0f)
        }
        if (len >= channels) {
            lastEmittedSampleL = outArr[len - channels]
            if (channels >= 2) lastEmittedSampleR = outArr[len - channels + 1]
        }
        consecutiveLosses = 0
        onEmit(outArr, len)
    }

    private fun emitConcealed(onEmit: (FloatArray, Int) -> Unit) {
        lostPackets++
        consecutiveLosses++
        if (consecutiveLosses > 3) {
            java.util.Arrays.fill(plcBuf, 0f)
            lastEmittedSampleL = 0f
            lastEmittedSampleR = 0f
            onEmit(plcBuf, samplesPerPacket)
            return
        }

        // Start from the exact final frame of lastGoodPacket (mirror-fold backwards)
        // with a smooth raised-cosine attenuation envelope -> zero boundary click!
        val startGain = when (consecutiveLosses) {
            1 -> 1.0f
            2 -> 0.45f
            else -> 0.16f
        }
        val endGain = startGain * 0.45f
        val denom = (framesPerPacket - 1).coerceAtLeast(1).toDouble()

        for (f in 0 until framesPerPacket) {
            // Mirror-reverse lastGoodPacket for smooth C0 continuity at frame 0.
            val srcFrame = (framesPerPacket - 1 - f).coerceIn(0, framesPerPacket - 1)
            val env = startGain + (endGain - startGain) * (0.5f * (1f - cos(PI * f / denom).toFloat()))
            val outBase = f * channels
            val srcBase = srcFrame * channels
            for (c in 0 until channels) {
                plcBuf[outBase + c] = lastGoodPacket[srcBase + c] * env
            }
        }
        if (samplesPerPacket >= channels) {
            lastEmittedSampleL = plcBuf[samplesPerPacket - channels]
            if (channels >= 2) lastEmittedSampleR = plcBuf[samplesPerPacket - channels + 1]
        }
        onEmit(plcBuf, samplesPerPacket)
    }

    private fun drainConsecutiveReady(onEmit: (FloatArray, Int) -> Unit) {
        while (true) {
            val idx = ((expectedSeq % slotCount) + slotCount) % slotCount
            if (!occupied[idx] || slotSeq[idx] != expectedSeq) break
            occupied[idx] = false
            emitGood(slots[idx], slotSampleCount[idx], onEmit)
            expectedSeq++
        }
    }

    private fun flushExpectedOrConceal(onEmit: (FloatArray, Int) -> Unit) {
        val idx = ((expectedSeq % slotCount) + slotCount) % slotCount
        if (occupied[idx] && slotSeq[idx] == expectedSeq) {
            occupied[idx] = false
            emitGood(slots[idx], slotSampleCount[idx], onEmit)
        } else {
            emitConcealed(onEmit)
        }
        expectedSeq++
        drainConsecutiveReady(onEmit)
    }

    private fun updateJitter(senderTimestampMs: Long, arrivalMs: Long) {
        if (lastArrivalMs != 0L) {
            val transitDelta = (arrivalMs - senderTimestampMs) - (lastArrivalMs - lastSenderTsMs)
            val d = abs(transitDelta).toDouble()
            jitterMs += (d - jitterMs) / 16.0
        }
        lastArrivalMs = arrivalMs
        lastSenderTsMs = senderTimestampMs
    }
}
