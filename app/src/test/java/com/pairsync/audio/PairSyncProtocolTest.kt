package com.pairsync.audio

import com.pairsync.audio.net.PairSyncProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairSyncProtocolTest {

    @Test
    fun audioPacketSize_fitsSingleWifiMtuWithoutFragmentation() {
        assertTrue(PairSyncProtocol.MAX_PACKET_BYTES < 1500)
        assertEquals(984, PairSyncProtocol.MAX_PACKET_BYTES)
    }

    @Test
    fun audioPacket_roundTripPreservesHeaderAndPayload() {
        val pcmIn = ByteArray(PairSyncProtocol.AUDIO_PAYLOAD_BYTES) { (it * 31 % 251).toByte() }
        val wire = ByteArray(PairSyncProtocol.MAX_PACKET_BYTES)

        val len = PairSyncProtocol.encodeAudioPacket(
            out = wire,
            seq = 1234567,
            timestampMs = 9876543210L,
            pcmBytes = pcmIn,
            pcmLength = pcmIn.size,
            flags = PairSyncProtocol.FLAG_CALIBRATING,
        )
        assertEquals(PairSyncProtocol.MAX_PACKET_BYTES, len)

        val header = PairSyncProtocol.decodeHeader(wire, len)
        assertNotNull(header)
        header!!
        assertEquals(PairSyncProtocol.TYPE_AUDIO, header.type)
        assertEquals(PairSyncProtocol.FLAG_CALIBRATING, header.flags)
        assertEquals(1234567, header.seq)
        assertEquals(9876543210L, header.timestampMs)
        assertEquals(pcmIn.size, header.payloadLength)

        val extracted = wire.copyOfRange(PairSyncProtocol.HEADER_BYTES, len)
        assertArrayEquals(pcmIn, extracted)
    }

    @Test
    fun decodeHeader_rejectsInvalidAndCorruptedPackets() {
        assertNull(PairSyncProtocol.decodeHeader(ByteArray(4), 4))

        val badMagic = ByteArray(PairSyncProtocol.HEADER_BYTES)
        assertNull(PairSyncProtocol.decodeHeader(badMagic, badMagic.size))

        val valid = PairSyncProtocol.encodeControlPacket(PairSyncProtocol.TYPE_PING, payloadText = "hello")
        // Truncate payload below header-claimed length.
        assertNull(PairSyncProtocol.decodeHeader(valid, valid.size - 1))

        // Corrupt version byte.
        val badVer = valid.copyOf()
        badVer[4] = 99
        assertNull(PairSyncProtocol.decodeHeader(badVer, badVer.size))
    }

    @Test
    fun beaconAndChirpPayloads_roundTripSafely() {
        val encoded = PairSyncProtocol.encodeBeaconPayload(48721, "Xiaomi|14 Civi", true)
        val decoded = PairSyncProtocol.decodeBeaconPayload(encoded)
        assertNotNull(decoded)
        assertEquals(48721, decoded!!.streamPort)
        assertEquals("Xiaomi 14 Civi", decoded.deviceName)
        assertTrue(decoded.hosting)

        val chirpEncoded = PairSyncProtocol.encodeChirpGoPayload(round = 2, totalRounds = 3, waitMs = 900, hostQueuedMs = 47.25)
        val chirpDecoded = PairSyncProtocol.decodeChirpGoPayload(chirpEncoded)
        assertNotNull(chirpDecoded)
        assertEquals(2, chirpDecoded!!.round)
        assertEquals(3, chirpDecoded.totalRounds)
        assertEquals(900, chirpDecoded.waitMs)
        assertEquals(47.25, chirpDecoded.hostQueuedMs, 0.05)

        // Backwards compatibility with legacy 3-field payload.
        val legacyDecoded = PairSyncProtocol.decodeChirpGoPayload("1|5|900")
        assertNotNull(legacyDecoded)
        assertEquals(0.0, legacyDecoded!!.hostQueuedMs, 0.0)

        assertEquals(125, PairSyncProtocol.decodeSetDelayPayload(PairSyncProtocol.encodeSetDelayPayload(125)))
        assertEquals(0, PairSyncProtocol.decodeSetDelayPayload(PairSyncProtocol.encodeSetDelayPayload(-50)))
        assertEquals(500, PairSyncProtocol.decodeSetDelayPayload(PairSyncProtocol.encodeSetDelayPayload(999)))
        assertNull(PairSyncProtocol.decodeSetDelayPayload("not-a-number"))

        val reportPos = PairSyncProtocol.decodeCalibrationReport(
            PairSyncProtocol.encodeCalibrationReport(125, 2.34, 4),
        )
        assertNotNull(reportPos)
        assertEquals(125, reportPos!!.signedDelayMs)
        assertEquals(2.3, reportPos.spreadMs, 0.05)
        assertEquals(4, reportPos.matchedRounds)

        val reportNeg = PairSyncProtocol.decodeCalibrationReport(
            PairSyncProtocol.encodeCalibrationReport(-999, 1.0, 3),
        )
        assertNotNull(reportNeg)
        assertEquals(-500, reportNeg!!.signedDelayMs)
        assertNull(PairSyncProtocol.decodeCalibrationReport("bad"))
    }

    @Test
    fun pcm16LeConversion_roundTripsAccurateFloatSamples() {
        val shorts = shortArrayOf(0, 16384, -16384, Short.MAX_VALUE, Short.MIN_VALUE)
        val bytes = ByteArray(shorts.size * 2)
        PairSyncProtocol.shortsToPcm16LeBytes(shorts, shorts.size, bytes)

        val floats = FloatArray(shorts.size)
        val count = PairSyncProtocol.pcm16LeBytesToFloat(bytes, 0, bytes.size, floats)
        assertEquals(shorts.size, count)
        assertEquals(0f, floats[0], 1e-5f)
        assertEquals(0.5f, floats[1], 1e-4f)
        assertEquals(-0.5f, floats[2], 1e-4f)
        assertEquals(1f, floats[3], 1e-3f)
        assertEquals(-1f, floats[4], 1e-5f)
    }
}
