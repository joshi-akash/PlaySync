package com.pairsync.audio.audio

import kotlin.math.min

/**
 * Bounded, thread-safe circular buffer for interleaved float PCM audio.
 * Pre-allocates all storage up front so real-time audio threads avoid GC pauses.
 */
class RingBuffer(
    val capacityFrames: Int,
    val channels: Int = 2,
) {
    init {
        require(capacityFrames > 0) { "capacityFrames must be positive" }
        require(channels > 0) { "channels must be positive" }
    }

    private val data = FloatArray(capacityFrames * channels)
    private val fadeTail = FloatArray(MAX_CROSSFADE_FRAMES * channels)
    private val lock = Any()

    private var readPos = 0
    private var writePos = 0
    private var available = 0

    @Volatile
    var overruns: Long = 0
        private set

    @Volatile
    var underruns: Long = 0
        private set

    val availableFrames: Int
        get() = synchronized(lock) { available }

    fun clear() = synchronized(lock) {
        readPos = 0
        writePos = 0
        available = 0
        overruns = 0
        underruns = 0
    }

    fun write(src: FloatArray, frameCount: Int, srcOffsetFrames: Int = 0) {
        if (frameCount <= 0) return
        synchronized(lock) {
            val framesToWrite = if (frameCount > capacityFrames) {
                overruns++
                capacityFrames
            } else {
                frameCount
            }
            val startSrcFrame = srcOffsetFrames + (frameCount - framesToWrite)

            // If incoming frames exceed free space, advance readPos to drop oldest samples.
            val overflow = (available + framesToWrite) - capacityFrames
            if (overflow > 0) {
                readPos = (readPos + overflow) % capacityFrames
                available -= overflow
                overruns++
            }

            var remaining = framesToWrite
            var srcIdx = startSrcFrame * channels
            while (remaining > 0) {
                val contig = min(remaining, capacityFrames - writePos)
                val count = contig * channels
                System.arraycopy(src, srcIdx, data, writePos * channels, count)
                writePos = (writePos + contig) % capacityFrames
                srcIdx += count
                remaining -= contig
            }
            available += framesToWrite
        }
    }

    /**
     * Reads up to [frameCount] frames into [dst]. If fewer frames are available,
     * fills the remainder with silence and increments [underruns].
     *
     * @return the number of non-padded frames read from the buffer.
     */
    fun read(dst: FloatArray, frameCount: Int, dstOffsetFrames: Int = 0): Int {
        if (frameCount <= 0) return 0
        synchronized(lock) {
            val toRead = min(frameCount, available)
            var remaining = toRead
            var dstIdx = dstOffsetFrames * channels

            while (remaining > 0) {
                val contig = min(remaining, capacityFrames - readPos)
                val count = contig * channels
                System.arraycopy(data, readPos * channels, dst, dstIdx, count)
                readPos = (readPos + contig) % capacityFrames
                dstIdx += count
                remaining -= contig
            }
            available -= toRead

            if (toRead < frameCount) {
                val padStart = (dstOffsetFrames + toRead) * channels
                val padEnd = (dstOffsetFrames + frameCount) * channels
                java.util.Arrays.fill(dst, padStart, padEnd, 0f)
                underruns++
            }
            return toRead
        }
    }

    fun primeSilence(frameCount: Int) {
        if (frameCount <= 0) return
        synchronized(lock) {
            val free = capacityFrames - available
            val toPrime = min(frameCount, free)
            var remaining = toPrime
            while (remaining > 0) {
                val contig = min(remaining, capacityFrames - writePos)
                val start = writePos * channels
                java.util.Arrays.fill(data, start, start + contig * channels, 0f)
                writePos = (writePos + contig) % capacityFrames
                remaining -= contig
            }
            available += toPrime
            if (toPrime < frameCount) {
                overruns++
            }
        }
    }

    fun discard(frameCount: Int): Int {
        if (frameCount <= 0) return 0
        synchronized(lock) {
            val toDrop = min(frameCount, available)
            readPos = (readPos + toDrop) % capacityFrames
            available -= toDrop
            return toDrop
        }
    }

    /**
     * Adjusts the buffer fill immediately by [deltaFrames] while applying a short
     * linear crossfade when shortening the delay to prevent clicks/pops.
     *
     * Positive delta adds silence headroom (increases latency).
     * Negative delta skips older frames (reduces latency).
     */
    fun adjustDelay(deltaFrames: Int, crossfadeFrames: Int = DEFAULT_CROSSFADE_FRAMES) {
        if (deltaFrames == 0) return
        synchronized(lock) {
            if (deltaFrames > 0) {
                val free = capacityFrames - available
                val toInsert = min(deltaFrames, free)
                if (toInsert <= 0) return

                // Fade the tail at writePos gently? Safer: insert silence at readPos
                // (so playback smoothly drops to silence instead of jumping ahead),
                // ramping down the old head sample first.
                val fade = min(min(crossfadeFrames, MAX_CROSSFADE_FRAMES), toInsert)
                // Move readPos backwards by toInsert and fill with silence.
                readPos = (readPos - toInsert + capacityFrames) % capacityFrames
                var rem = toInsert
                var pos = readPos
                while (rem > 0) {
                    val contig = min(rem, capacityFrames - pos)
                    java.util.Arrays.fill(data, pos * channels, (pos + contig) * channels, 0f)
                    pos = (pos + contig) % capacityFrames
                    rem -= contig
                }
                available += toInsert

                // Ramp-in over the first frames of real audio after the inserted silence.
                val ramp = min(fade, available - toInsert)
                if (ramp > 0) {
                    val audioStart = (readPos + toInsert) % capacityFrames
                    for (f in 0 until ramp) {
                        val gain = f.toFloat() / ramp.toFloat()
                        val idx = ((audioStart + f) % capacityFrames) * channels
                        for (c in 0 until channels) {
                            data[idx + c] *= gain
                        }
                    }
                }
            } else {
                val requestedDrop = -deltaFrames
                if (available <= 0) return
                val fade = min(min(crossfadeFrames, MAX_CROSSFADE_FRAMES), available)

                // Copy the current head frames before dropping so we can crossfade into the new head.
                for (f in 0 until fade) {
                    val idx = ((readPos + f) % capacityFrames) * channels
                    val dstIdx = f * channels
                    for (c in 0 until channels) {
                        fadeTail[dstIdx + c] = data[idx + c]
                    }
                }

                val actualDrop = min(requestedDrop, available)
                readPos = (readPos + actualDrop) % capacityFrames
                available -= actualDrop

                val blend = min(fade, available)
                for (f in 0 until blend) {
                    val t = f.toFloat() / blend.toFloat()
                    val oldGain = 1f - t
                    val idx = ((readPos + f) % capacityFrames) * channels
                    val tailIdx = f * channels
                    for (c in 0 until channels) {
                        data[idx + c] = fadeTail[tailIdx + c] * oldGain + data[idx + c] * t
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_CROSSFADE_FRAMES = 128
        const val MAX_CROSSFADE_FRAMES = 512
    }
}
