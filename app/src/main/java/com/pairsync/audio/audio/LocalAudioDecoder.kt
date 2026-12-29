package com.pairsync.audio.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Decodes any local audio file (MP3, M4A/AAC, FLAC, WAV, OGG) into clean,
 * lossless 48 kHz stereo 16-bit PCM chunks using Android MediaExtractor + MediaCodec.
 */
class LocalAudioDecoder(
    private val context: Context,
    private val uri: Uri,
    private val targetSampleRate: Int = 48_000,
    private val chunkFrames: Int = 240,
) {
    private val stopRequested = AtomicBoolean(false)

    fun requestStop() {
        stopRequested.set(true)
    }

    /**
     * Streams decoded 48 kHz stereo PCM chunks to [onChunk] until EOF or [requestStop].
     * Calls [onTrackInfo] once the track metadata is read.
     */
    fun decodeLoop(
        onTrackInfo: (sampleRate: Int, channels: Int, durationMs: Long) -> Unit = { _, _, _ -> },
        onChunk: (stereoShorts: ShortArray, frameCount: Int) -> Unit,
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = f
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) return

            extractor.selectTrack(audioTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return
            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION) / 1000L
            } else 0L

            onTrackInfo(srcRate, srcChannels, durationMs)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            val outShorts = ShortArray(chunkFrames * 2)
            var outFrames = 0
            val sincConverter = StreamingSincConverter(channels = 2)

            var inputDone = false
            var outputDone = false

            while (!outputDone && !stopRequested.get()) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val nf = codec.outputFormat
                        if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }

                    outIdx >= 0 -> {
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 && !stopRequested.get()) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val totalShorts = shortBuf.remaining()
                            val framesIn = totalShorts / srcChannels.coerceAtLeast(1)
                            val ratio = srcRate.toDouble() / targetSampleRate.toDouble()

                            var f = 0
                            while (f < framesIn && !stopRequested.get()) {
                                val l = shortBuf.get(f * srcChannels) / 32768f
                                val r = if (srcChannels >= 2) shortBuf.get(f * srcChannels + 1) / 32768f else l

                                if (srcRate == targetSampleRate) {
                                    // Bit-exact passthrough when source is already 48 kHz!
                                    outShorts[outFrames * 2] = shortBuf.get(f * srcChannels)
                                    outShorts[outFrames * 2 + 1] = if (srcChannels >= 2) {
                                        shortBuf.get(f * srcChannels + 1)
                                    } else {
                                        shortBuf.get(f * srcChannels)
                                    }
                                    outFrames++
                                    if (outFrames >= chunkFrames) {
                                        onChunk(outShorts, outFrames)
                                        outFrames = 0
                                    }
                                } else {
                                    // 16-tap Blackman-windowed sinc FIR SRC + TPDF dithered quantization.
                                    sincConverter.processFrame(l, r, ratio) { sl, sr ->
                                        outShorts[outFrames * 2] = DriftController.floatToPcm16Dithered(sl)
                                        outShorts[outFrames * 2 + 1] = DriftController.floatToPcm16Dithered(sr)
                                        outFrames++
                                        if (outFrames >= chunkFrames) {
                                            onChunk(outShorts, outFrames)
                                            outFrames = 0
                                        }
                                    }
                                }
                                f++
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                }
            }

            if (outFrames > 0 && !stopRequested.get()) {
                val padFrom = outFrames * 2
                java.util.Arrays.fill(outShorts, padFrom, min(outShorts.size, chunkFrames * 2), 0.toShort())
                onChunk(outShorts, chunkFrames)
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
