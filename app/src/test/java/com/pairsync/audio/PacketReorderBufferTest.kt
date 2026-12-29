package com.pairsync.audio

import com.pairsync.audio.net.PacketReorderBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketReorderBufferTest {

    private fun pkt(value: Float, count: Int = 4) = FloatArray(count) { value }

    @Test
    fun reordersOutOfOrderPacketsWithoutLoss() {
        val buf = PacketReorderBuffer(slotCount = 16, samplesPerPacket = 4, maxReorderWaitPackets = 3)
        val emitted = mutableListOf<Float>()
        val emit: (FloatArray, Int) -> Unit = { arr, _ -> emitted.add(arr[0]) }

        buf.push(0, 0, 10, pkt(10f), 4, emit)
        buf.push(2, 10, 20, pkt(30f), 4, emit)
        buf.push(1, 5, 22, pkt(20f), 4, emit)
        buf.push(3, 15, 25, pkt(40f), 4, emit)

        assertEquals(listOf(10f, 20f, 30f, 40f), emitted)
        val stats = buf.stats()
        assertEquals(4L, stats.receivedPackets)
        assertEquals(0L, stats.lostPackets)
        assertEquals(1L, stats.reorderedPackets)
        assertEquals(0.0, stats.lossPercent, 0.001)
    }

    @Test
    fun dropsDuplicateAndLatePackets() {
        val buf = PacketReorderBuffer(slotCount = 16, samplesPerPacket = 4, maxReorderWaitPackets = 3)
        val emitted = mutableListOf<Float>()
        val emit: (FloatArray, Int) -> Unit = { arr, _ -> emitted.add(arr[0]) }

        buf.push(10, 0, 10, pkt(1f), 4, emit)
        buf.push(9, 0, 12, pkt(99f), 4, emit) // late
        buf.push(12, 10, 20, pkt(3f), 4, emit)
        buf.push(12, 10, 21, pkt(3f), 4, emit) // duplicate queued
        buf.push(11, 5, 22, pkt(2f), 4, emit)

        assertEquals(listOf(1f, 2f, 3f), emitted)
        val stats = buf.stats()
        assertEquals(1L, stats.latePackets)
        assertEquals(1L, stats.duplicatePackets)
        assertEquals(0L, stats.lostPackets)
    }

    @Test
    fun concealsPermanentPacketLossWithContinuousMirrorFadeAndSmoothRecovery() {
        val buf = PacketReorderBuffer(slotCount = 16, samplesPerPacket = 8, maxReorderWaitPackets = 2, channels = 2)
        val emitted = mutableListOf<FloatArray>()
        val emit: (FloatArray, Int) -> Unit = { arr, len -> emitted.add(arr.copyOf(len)) }

        // Packet 0 ends at (0.8, -0.8).
        buf.push(0, 0, 0, floatArrayOf(0.2f, -0.2f, 0.4f, -0.4f, 0.6f, -0.6f, 0.8f, -0.8f), 8, emit)
        // Packet 1 missing forever; pushing 2, 3, 4 triggers mirror-fold PLC concealment of 1.
        buf.push(2, 10, 10, pkt(0.5f, 8), 8, emit)
        buf.push(3, 15, 15, pkt(0.5f, 8), 8, emit)
        buf.push(4, 20, 20, pkt(0.5f, 8), 8, emit)

        assertEquals(5, emitted.size)
        // First sample of concealed packet 1 matches exact final sample of packet 0 (0.8f -> zero boundary click!).
        assertEquals(0.8f, emitted[1][0], 0.001f)
        assertEquals(-0.8f, emitted[1][1], 0.001f)
        // Decays smoothly toward end of concealed packet.
        assertTrue(emitted[1][6] < emitted[1][0])
        // Packet 2 recovers smoothly (no hard step jump).
        assertTrue(emitted[2][0] < 0.5f)
        val stats = buf.stats()
        assertEquals(1L, stats.lostPackets)
        assertTrue(stats.lossPercent > 0.0)
    }

    @Test
    fun handlesIntSequenceWrapAroundCleanly() {
        val buf = PacketReorderBuffer(slotCount = 16, samplesPerPacket = 4, maxReorderWaitPackets = 3)
        val emitted = mutableListOf<Float>()
        val emit: (FloatArray, Int) -> Unit = { arr, _ -> emitted.add(arr[0]) }

        buf.push(Int.MAX_VALUE - 1, 0, 0, pkt(1f), 4, emit)
        buf.push(Int.MAX_VALUE, 5, 5, pkt(2f), 4, emit)
        buf.push(Int.MIN_VALUE + 1, 15, 15, pkt(4f), 4, emit)
        buf.push(Int.MIN_VALUE, 10, 17, pkt(3f), 4, emit)

        assertEquals(listOf(1f, 2f, 3f, 4f), emitted)
        assertEquals(0L, buf.stats().lostPackets)
    }

    @Test
    fun resetsCleanlyOnHostRestartJumpAndTracksJitter() {
        val buf = PacketReorderBuffer(slotCount = 16, samplesPerPacket = 4, maxReorderWaitPackets = 3)
        val emitted = mutableListOf<Float>()
        val emit: (FloatArray, Int) -> Unit = { arr, _ -> emitted.add(arr[0]) }

        buf.push(0, 0, 10, pkt(1f), 4, emit)
        buf.push(1, 5, 25, pkt(2f), 4, emit) // +10 ms jitter spike
        buf.push(500, 1000, 1015, pkt(7f), 4, emit) // big restart jump

        assertEquals(listOf(1f, 2f, 7f), emitted)
        assertTrue(buf.stats().jitterMs > 0.0)
    }
}
