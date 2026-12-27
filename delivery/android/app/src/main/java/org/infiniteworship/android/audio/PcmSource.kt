package org.infiniteworship.android.audio

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * File-backed or in-memory interleaved stereo 16-bit PCM source. Frames are
 * stereo sample pairs; all offsets are sample frames, never whole-song heap
 * PCM arrays.
 */
interface PcmSource : Closeable {
    val sampleRate: Int
    val frameCount: Long

    /**
     * Read [frames] stereo frames starting at [startFrame] into [out] at
     * [offsetSamples] (in shorts). Out-of-range frames are zero-filled. Returns
     * the number of in-range frames copied (<= [frames]); [out] always receives
     * the full zero-filled request.
     */
    fun readFrames(startFrame: Long, out: ShortArray, offsetSamples: Int, frames: Int): Int

    override fun close() {}
}

/** In-memory stereo PCM source (unit tests and synthetic sources). */
class MemoryPcmSource(
    override val sampleRate: Int,
    private val samples: ShortArray,
    override val frameCount: Long = samples.size / 2L,
) : PcmSource {

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(frameCount >= 0L && frameCount * 2L <= samples.size) {
            "frameCount $frameCount exceeds samples (${samples.size} shorts)"
        }
    }

    override fun readFrames(startFrame: Long, out: ShortArray, offsetSamples: Int, frames: Int): Int {
        require(frames >= 0) { "frames must be non-negative" }
        require(offsetSamples >= 0 && offsetSamples + frames * 2 <= out.size) {
            "out too small for $frames frames at $offsetSamples"
        }
        java.util.Arrays.fill(out, offsetSamples, offsetSamples + frames * 2, 0)
        val validStart = maxOf(0L, startFrame)
        val validEnd = minOf(frameCount, startFrame + frames.toLong())
        if (validEnd <= validStart) return 0
        val copyFrames = (validEnd - validStart).toInt()
        val destFrame = (validStart - startFrame).toInt()
        System.arraycopy(
            samples,
            (validStart * 2L).toInt(),
            out,
            offsetSamples + destFrame * 2,
            copyFrames * 2,
        )
        return copyFrames
    }
}

/**
 * Production PCM source backed by a decoded little-endian interleaved stereo
 * 16-bit file. Reads use positional `pread` into a small reusable direct
 * buffer (512-frame blocks), so no whole-song mapping or heap array is kept.
 */
class FilePcmSource(
    file: File,
    override val sampleRate: Int,
) : PcmSource {

    private val channel: FileChannel
    private val byteBuffer: ByteBuffer
    private var closed = false

    override val frameCount: Long

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        if (!file.isFile) throw IOException("PCM file not found: ${file.absolutePath}")
        val bytes = file.length()
        if (bytes < 0L || bytes % 4L != 0L) {
            throw IOException("PCM file length $bytes is not a multiple of 4 bytes: ${file.absolutePath}")
        }
        frameCount = bytes / 4L
        channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
        byteBuffer = ByteBuffer.allocateDirect(DEFAULT_READ_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    }

    @Synchronized
    override fun readFrames(startFrame: Long, out: ShortArray, offsetSamples: Int, frames: Int): Int {
        if (closed) throw IllegalStateException("PcmSource is closed")
        require(frames >= 0) { "frames must be non-negative" }
        require(offsetSamples >= 0 && offsetSamples + frames * 2 <= out.size) {
            "out too small for $frames frames at $offsetSamples"
        }
        java.util.Arrays.fill(out, offsetSamples, offsetSamples + frames * 2, 0)
        val validStart = maxOf(0L, startFrame)
        val validEnd = minOf(frameCount, startFrame + frames.toLong())
        if (validEnd <= validStart) return 0
        val validFrames = (validEnd - validStart).toInt()
        val destBaseFrame = (validStart - startFrame).toInt()

        var framesRemaining = validFrames
        var sourceFrame = validStart
        var destFrame = destBaseFrame
        while (framesRemaining > 0) {
            val chunkFrames = minOf(framesRemaining, byteBuffer.capacity() / 4)
            byteBuffer.clear()
            byteBuffer.limit(chunkFrames * 4)
            var filePosition = sourceFrame * 4L
            while (byteBuffer.hasRemaining()) {
                val read = channel.read(byteBuffer, filePosition)
                if (read <= 0) break
                filePosition += read
            }
            byteBuffer.flip()
            val shorts = byteBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val destOffset = offsetSamples + destFrame * 2
            val count = shorts.remaining()
            var i = 0
            while (i < count) {
                out[destOffset + i] = shorts.get(i)
                i++
            }
            val copiedFrames = count / 2
            framesRemaining -= copiedFrames
            sourceFrame += copiedFrames.toLong()
            destFrame += copiedFrames
            if (copiedFrames < chunkFrames) break
        }
        return validFrames
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            channel.close()
        } catch (_: IOException) {
        }
    }

    private companion object {
        const val DEFAULT_READ_BYTES = 512 * 4
    }
}
