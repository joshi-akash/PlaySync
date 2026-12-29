package com.pairsync.audio

import com.pairsync.audio.audio.RingBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RingBufferTest {

    @Test
    fun writeAndRead_preservesInterleavedOrderAcrossWrapAround() {
        val buf = RingBuffer(capacityFrames = 8, channels = 2)
        val first = floatArrayOf(1f, -1f, 2f, -2f, 3f, -3f, 4f, -4f, 5f, -5f)
        buf.write(first, frameCount = 5)
        assertEquals(5, buf.availableFrames)

        val out1 = FloatArray(3 * 2)
        val read1 = buf.read(out1, frameCount = 3)
        assertEquals(3, read1)
        assertEquals(1f, out1[0], 0f)
        assertEquals(-1f, out1[1], 0f)
        assertEquals(3f, out1[4], 0f)
        assertEquals(-3f, out1[5], 0f)

        // Wrap around the 8-frame boundary.
        val second = floatArrayOf(6f, -6f, 7f, -7f, 8f, -8f, 9f, -9f, 10f, -10f)
        buf.write(second, frameCount = 5)
        assertEquals(7, buf.availableFrames)

        val out2 = FloatArray(7 * 2)
        val read2 = buf.read(out2, frameCount = 7)
        assertEquals(7, read2)
        assertEquals(4f, out2[0], 0f)
        assertEquals(-4f, out2[1], 0f)
        assertEquals(10f, out2[12], 0f)
        assertEquals(-10f, out2[13], 0f)
        assertEquals(0L, buf.overruns)
        assertEquals(0L, buf.underruns)
    }

    @Test
    fun read_padsSilenceAndCountsUnderrun() {
        val buf = RingBuffer(capacityFrames = 8, channels = 2)
        buf.write(floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f), frameCount = 2)

        val out = FloatArray(4 * 2) { 9f }
        val read = buf.read(out, frameCount = 4)
        assertEquals(2, read)
        assertEquals(0.5f, out[0], 0f)
        assertEquals(-0.25f, out[3], 0f)
        assertEquals(0f, out[4], 0f)
        assertEquals(0f, out[7], 0f)
        assertEquals(1L, buf.underruns)
    }

    @Test
    fun write_dropsOldestFramesOnOverflow() {
        val buf = RingBuffer(capacityFrames = 4, channels = 2)
        val data = FloatArray(6 * 2) { idx -> (idx / 2 + 1).toFloat() }
        buf.write(data, frameCount = 6)

        assertEquals(4, buf.availableFrames)
        assertEquals(1L, buf.overruns)

        val out = FloatArray(4 * 2)
        buf.read(out, frameCount = 4)
        assertEquals(3f, out[0], 0f)
        assertEquals(6f, out[6], 0f)
    }

    @Test
    fun adjustDelay_positiveInsertsSilenceAndRampsIn() {
        val buf = RingBuffer(capacityFrames = 64, channels = 2)
        val ones = FloatArray(16 * 2) { 1f }
        buf.write(ones, frameCount = 16)

        buf.adjustDelay(deltaFrames = 10, crossfadeFrames = 4)
        assertEquals(26, buf.availableFrames)

        val out = FloatArray(26 * 2)
        buf.read(out, frameCount = 26)
        // First 10 frames should be inserted silence.
        for (i in 0 until 20) {
            assertEquals("Expected silence at sample $i", 0f, out[i], 0f)
        }
        // Frame 10 starts ramp from 0 -> 1.
        assertEquals(0f, out[20], 0f)
        assertTrue(out[22] > 0f && out[22] < 1f)
        assertEquals(1f, out[28], 0f)
    }

    @Test
    fun adjustDelay_negativeDropsFramesWithCrossfade() {
        val buf = RingBuffer(capacityFrames = 64, channels = 2)
        val data = FloatArray(40 * 2) { idx -> if (idx / 2 < 20) 1f else 0f }
        buf.write(data, frameCount = 40)

        buf.adjustDelay(deltaFrames = -20, crossfadeFrames = 4)
        assertEquals(20, buf.availableFrames)

        val out = FloatArray(20 * 2)
        buf.read(out, frameCount = 20)
        // First frame blends old head (1.0) -> new head (0.0), so starts at 1.0 then falls to 0.0.
        assertEquals(1f, out[0], 0.001f)
        assertTrue(out[2] > 0f && out[2] < 1f)
        assertEquals(0f, out[10], 0f)
    }
}
