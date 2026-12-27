package org.infiniteworship.android.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

const val TARGET_SAMPLE_RATE = 48000
const val TARGET_CHANNELS = 2
const val BYTES_PER_FRAME = 4

/** Result of a completed decode: a file-backed 48 kHz stereo 16-bit PCM source. */
data class DecodedPcm(
    val file: File,
    val sampleRate: Int,
    val frameCount: Long,
)

/** Visible decode failure; the service surfaces this as an ERROR state. */
class PcmDecodeException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Raised when an in-flight decode was superseded/cancelled. */
class PcmDecodeCancelledException : Exception("PCM decode cancelled")

internal data class StreamFormat(
    val sampleRate: Int,
    val channels: Int,
    val encoding: Int,
) {
    val isSet: Boolean get() = sampleRate > 0 && channels > 0
}

/**
 * Streaming linear stereo resampler to [TARGET_SAMPLE_RATE]. Keeps only the
 * unconsumed carry (bounded by the decoder chunk plus one frame) and emits
 * interpolated output slices; never buffers a whole song.
 */
class LinearStereoResampler(
    val inputRate: Int,
    val outputRate: Int = TARGET_SAMPLE_RATE,
) {
    init {
        require(inputRate > 0) { "inputRate must be positive" }
        require(outputRate > 0) { "outputRate must be positive" }
    }

    private var buffer = ShortArray(4096 * 2)
    private var bufferFrames = 0
    private var bufferStartFrame = 0L
    private var outBuffer = ShortArray(4096 * 2)
    private var outFrames = 0

    var totalInputFrames: Long = 0L
        private set
    var emittedFrames: Long = 0L
        private set
    private var nextOutputFrame = 0L

    /** Append input frames and emit all output frames whose interpolation pair is available. */
    fun accept(
        input: ShortArray,
        offsetSamples: Int,
        frames: Int,
        sink: (ShortArray, Int) -> Unit,
    ) {
        require(frames >= 0) { "frames must be non-negative" }
        require(offsetSamples >= 0 && offsetSamples + frames * 2 <= input.size) {
            "input slice out of bounds"
        }
        if (frames == 0) return
        if (inputRate == outputRate) {
            if (offsetSamples == 0) {
                sink(input, frames)
            } else {
                val copy = ShortArray(frames * 2)
                System.arraycopy(input, offsetSamples, copy, 0, frames * 2)
                sink(copy, frames)
            }
            totalInputFrames += frames
            emittedFrames += frames
            nextOutputFrame = emittedFrames
            return
        }
        ensureBufferCapacity(bufferFrames + frames)
        System.arraycopy(input, offsetSamples, buffer, bufferFrames * 2, frames * 2)
        bufferFrames += frames
        totalInputFrames += frames
        emitAvailable(sink)
        dropConsumedInput()
    }

    /**
     * Flush exactly the rounded expected output frame count; the final output
     * frame holds the last input frame at the tail.
     */
    fun finish(sink: (ShortArray, Int) -> Unit) {
        if (inputRate == outputRate) {
            flushOutBuffer(sink, force = true)
            return
        }
        if (totalInputFrames == 0L) {
            flushOutBuffer(sink, force = true)
            return
        }
        val expected = round(
            totalInputFrames.toDouble() * outputRate.toDouble() / inputRate.toDouble(),
        ).toLong()
        while (nextOutputFrame < expected) {
            val src = nextOutputFrame.toDouble() * inputRate.toDouble() / outputRate.toDouble()
            val last = totalInputFrames - 1L
            val i0 = floor(src).toLong().coerceIn(0L, last.coerceAtLeast(0L))
            val i1 = min(i0 + 1L, last)
            val frac = if (i0 >= last) 0.0 else src - floor(src)
            emitInterpolated(i0, i1, frac, sink)
            nextOutputFrame++
        }
        flushOutBuffer(sink, force = true)
    }

    private fun emitAvailable(sink: (ShortArray, Int) -> Unit) {
        if (totalInputFrames == 0L) return
        while (true) {
            val src = nextOutputFrame.toDouble() * inputRate.toDouble() / outputRate.toDouble()
            val i0 = floor(src).toLong()
            if (i0 + 1L >= totalInputFrames) break
            emitInterpolated(i0, i0 + 1L, src - floor(src), sink)
            nextOutputFrame++
        }
    }

    private fun emitInterpolated(
        i0: Long,
        i1: Long,
        frac: Double,
        sink: (ShortArray, Int) -> Unit,
    ) {
        if (outFrames == OUT_CHUNK_FRAMES) flushOutBuffer(sink, force = true)
        val aIndex = (i0 - bufferStartFrame).toInt()
        val bIndex = (i1 - bufferStartFrame).toInt()
        val aL = buffer[aIndex * 2].toInt()
        val aR = buffer[aIndex * 2 + 1].toInt()
        val bL = buffer[bIndex * 2].toInt()
        val bR = buffer[bIndex * 2 + 1].toInt()
        outBuffer[outFrames * 2] = round(aL + (bL - aL) * frac).toInt().coerceIn(-32768, 32767).toShort()
        outBuffer[outFrames * 2 + 1] = round(aR + (bR - aR) * frac).toInt().coerceIn(-32768, 32767).toShort()
        outFrames++
    }

    private fun flushOutBuffer(sink: (ShortArray, Int) -> Unit, force: Boolean) {
        if (outFrames == 0 && !force) return
        if (outFrames == 0) return
        sink(outBuffer, outFrames)
        emittedFrames += outFrames
        outFrames = 0
    }

    private fun ensureBufferCapacity(neededFrames: Int) {
        if (neededFrames * 2 <= buffer.size) return
        val newFrames = maxOf(neededFrames, bufferFrames * 2, 4096)
        val newBuffer = ShortArray(newFrames * 2)
        System.arraycopy(buffer, 0, newBuffer, 0, bufferFrames * 2)
        buffer = newBuffer
    }

    private fun dropConsumedInput() {
        if (bufferFrames == 0) return
        val src = nextOutputFrame.toDouble() * inputRate.toDouble() / outputRate.toDouble()
        val needed = floor(src).toLong()
        val dropFrames = (needed - bufferStartFrame).coerceIn(0L, bufferFrames.toLong()).toInt()
        if (dropFrames <= 0) return
        if (dropFrames >= bufferFrames) {
            bufferFrames = 0
            bufferStartFrame += dropFrames
            return
        }
        val remaining = bufferFrames - dropFrames
        System.arraycopy(buffer, dropFrames * 2, buffer, 0, remaining * 2)
        bufferFrames = remaining
        bufferStartFrame += dropFrames
    }

    private companion object {
        const val OUT_CHUNK_FRAMES = 4096
    }
}

/** Buffered little-endian stereo 16-bit file sink with fsync on finish. */
private class PcmFileSink(file: File) : Closeable {
    private val out = FileOutputStream(file)
    private val bytes = ByteArray(4096 * BYTES_PER_FRAME)
    private var closed = false

    fun write(samples: ShortArray, offsetSamples: Int, frames: Int) {
        var writtenFrames = 0
        while (writtenFrames < frames) {
            val chunkFrames = min(4096, frames - writtenFrames)
            var b = 0
            var s = offsetSamples + writtenFrames * 2
            val end = s + chunkFrames * 2
            while (s < end) {
                val sample = samples[s].toInt()
                bytes[b] = (sample and 0xFF).toByte()
                bytes[b + 1] = ((sample shr 8) and 0xFF).toByte()
                b += 2
                s++
            }
            out.write(bytes, 0, chunkFrames * BYTES_PER_FRAME)
            writtenFrames += chunkFrames
        }
    }

    fun finish() {
        if (closed) return
        out.flush()
        out.fd.sync()
        out.close()
        closed = true
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            out.close()
        } catch (_: IOException) {
        }
    }
}

/**
 * Streams MediaExtractor + MediaCodec output into a file-backed, interleaved
 * stereo 16-bit 48 kHz PCM cache under `cacheDir/pcm` via `.part` + atomic
 * rename. The whole decoded song never lives in a heap array.
 */
class PcmDecoder(
    private val cacheDir: File,
) {

    /** Ensure the cache directory exists and return it. */
    fun ensureCacheDir(): File {
        if (!cacheDir.isDirectory && !cacheDir.mkdirs() && !cacheDir.isDirectory) {
            throw IOException("Cannot create PCM cache dir ${cacheDir.absolutePath}")
        }
        return cacheDir
    }

    /** Deterministic cache file path for [contentHash] at 48 kHz. */
    fun pcmFile(contentHash: String): File =
        File(ensureCacheDir(), "${sanitize(contentHash)}-$TARGET_SAMPLE_RATE.pcm")

    /**
     * Synchronously decode [audioFile] to 48 kHz stereo 16-bit PCM. Reuses an
     * existing complete cache file (non-zero length multiple of 4 bytes).
     */
    fun decode(
        audioFile: File,
        contentHash: String,
        isCancelled: () -> Boolean = { false },
    ): DecodedPcm {
        ensureCacheDir()
        if (isCancelled()) throw PcmDecodeCancelledException()
        val finalFile = pcmFile(contentHash)
        if (finalFile.isFile) {
            val length = finalFile.length()
            if (length > 0L && length % BYTES_PER_FRAME == 0L) {
                if (isCancelled()) throw PcmDecodeCancelledException()
                return DecodedPcm(finalFile, TARGET_SAMPLE_RATE, length / BYTES_PER_FRAME)
            }
            if (!finalFile.delete()) {
                throw PcmDecodeException("Cannot delete invalid PCM cache ${finalFile.absolutePath}")
            }
        }
        val localAudio = resolveLocalFile(audioFile)
        if (!localAudio.isFile) {
            throw PcmDecodeException("Audio file not found: ${localAudio.absolutePath}")
        }
        val partFile = File(finalFile.parentFile, "${finalFile.name}.part")
        if (partFile.exists() && !partFile.delete()) {
            throw PcmDecodeException("Cannot delete stale part file ${partFile.absolutePath}")
        }
        var sink: PcmFileSink? = null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            val ex = MediaExtractor()
            extractor = ex
            try {
                ex.setDataSource(localAudio.absolutePath)
            } catch (e: IOException) {
                throw PcmDecodeException("Cannot open audio ${localAudio.absolutePath}", e)
            }
            val trackIndex = selectAudioTrack(ex)
            if (trackIndex < 0) throw PcmDecodeException("No audio track in ${localAudio.name}")
            ex.selectTrack(trackIndex)
            val inputFormat = ex.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw PcmDecodeException("Audio track has no MIME type")
            val decoder = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw PcmDecodeException("No decoder for $mime", e)
            }
            codec = decoder
            try {
                decoder.configure(inputFormat, null, null, 0)
                decoder.start()
            } catch (e: Exception) {
                throw PcmDecodeException("Decoder configure failed for $mime", e)
            }

            val fileSink = PcmFileSink(partFile)
            sink = fileSink
            var outputFormat: StreamFormat? = null
            var resampler: LinearStereoResampler? = null
            var outputFrames = 0L
            val scratchStereo = ShortArray(CONVERT_CHUNK_FRAMES * 2)
            var inputDone = false
            var outputDone = false
            var lastProgressNs = System.nanoTime()

            val directSink: (ShortArray, Int) -> Unit = { samples, frames ->
                fileSink.write(samples, 0, frames)
                outputFrames += frames
            }

            while (!outputDone) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw PcmDecodeCancelledException()
                }
                if (!inputDone) {
                    // Non-blocking input poll: when the codec's input ring is full,
                    // block on the output dequeue below instead of paying another
                    // timeout per pass.
                    val inIndex = decoder.dequeueInputBuffer(0L)
                    if (inIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inIndex)
                            ?: throw PcmDecodeException("Decoder returned null input buffer")
                        inputBuffer.clear()
                        val sampleSize = ex.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                ex.sampleTime,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, ex.sampleTime, 0)
                            ex.advance()
                        }
                        lastProgressNs = System.nanoTime()
                    }
                }

                val info = MediaCodec.BufferInfo()
                val outIndex = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val parsed = parseOutputFormat(decoder.outputFormat)
                        val previous = outputFormat
                        if (previous != null && previous.isSet && parsed != previous) {
                            throw PcmDecodeException("Decoder output format changed mid-stream: $previous -> $parsed")
                        }
                        outputFormat = parsed
                        resampler = if (parsed.sampleRate == TARGET_SAMPLE_RATE) {
                            null
                        } else {
                            LinearStereoResampler(parsed.sampleRate, TARGET_SAMPLE_RATE)
                        }
                        lastProgressNs = System.nanoTime()
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (System.nanoTime() - lastProgressNs > STALL_TIMEOUT_NS) {
                            throw PcmDecodeException("Decoder stalled with no progress")
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                        // Deprecated notification; buffers are fetched per index.
                    }
                    outIndex >= 0 -> {
                        lastProgressNs = System.nanoTime()
                        val fmt = outputFormat ?: parseOutputFormat(decoder.outputFormat).also {
                            outputFormat = it
                            resampler = if (it.sampleRate == TARGET_SAMPLE_RATE) {
                                null
                            } else {
                                LinearStereoResampler(it.sampleRate, TARGET_SAMPLE_RATE)
                            }
                        }
                        val buffer = decoder.getOutputBuffer(outIndex)
                            ?: throw PcmDecodeException("Decoder returned null output buffer")
                        if (info.size > 0) {
                            val bytesPerSample = if (fmt.encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                            val bytesPerFrame = fmt.channels * bytesPerSample
                            if (info.size % bytesPerFrame != 0) {
                                throw PcmDecodeException(
                                    "Decoder output size ${info.size} is not frame-aligned ($bytesPerFrame bytes/frame)",
                                )
                            }
                            val totalFrames = info.size / bytesPerFrame
                            val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                            dup.position(info.offset)
                            dup.limit(info.offset + info.size)
                            var consumedFrames = 0
                            while (consumedFrames < totalFrames) {
                                if (isCancelled() || Thread.currentThread().isInterrupted) {
                                    throw PcmDecodeCancelledException()
                                }
                                val chunkFrames = min(CONVERT_CHUNK_FRAMES, totalFrames - consumedFrames)
                                convertChunk(dup, fmt, chunkFrames, scratchStereo)
                                val r = resampler
                                if (r == null) {
                                    directSink(scratchStereo, chunkFrames)
                                } else {
                                    r.accept(scratchStereo, 0, chunkFrames, directSink)
                                }
                                consumedFrames += chunkFrames
                            }
                        }
                        decoder.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                    else -> throw PcmDecodeException("Decoder error code $outIndex")
                }
            }

            resampler?.finish(directSink)
            fileSink.finish()

            if (outputFrames <= 0L) throw PcmDecodeException("Decoded audio contains no PCM frames")
            val expectedBytes = outputFrames * BYTES_PER_FRAME
            if (partFile.length() != expectedBytes) {
                throw PcmDecodeException(
                    "Decoded PCM size ${partFile.length()} != expected $expectedBytes",
                )
            }
            if (!moveAtomically(partFile, finalFile)) {
                throw PcmDecodeException("Atomic rename failed: ${partFile.absolutePath} -> ${finalFile.absolutePath}")
            }
            if (finalFile.length() != expectedBytes) {
                finalFile.delete()
                throw PcmDecodeException("Final PCM size mismatch after rename")
            }
            return DecodedPcm(finalFile, TARGET_SAMPLE_RATE, outputFrames)
        } catch (e: PcmDecodeCancelledException) {
            safeClose(sink)
            partFile.delete()
            throw e
        } catch (e: PcmDecodeException) {
            safeClose(sink)
            partFile.delete()
            throw e
        } catch (e: Exception) {
            safeClose(sink)
            partFile.delete()
            throw PcmDecodeException("PCM decode failed: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            safeClose(sink)
            if (codec != null) {
                try {
                    codec.stop()
                } catch (_: Exception) {
                }
                try {
                    codec.release()
                } catch (_: Exception) {
                }
            }
            if (extractor != null) {
                try {
                    extractor.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val STALL_TIMEOUT_NS = 5_000_000_000L
        const val CONVERT_CHUNK_FRAMES = 4096

        private fun sanitize(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "unknown"
            val out = StringBuilder(trimmed.length)
            for (ch in trimmed) {
                out.append(
                    if ((ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-')) {
                        ch
                    } else {
                        '_'
                    },
                )
            }
            return out.toString().trim('_').ifEmpty { "unknown" }
        }

        fun resolveLocalFile(fileOrUrl: File): File {
            val path = fileOrUrl.path
            return if (path.startsWith("file://")) File(path.removePrefix("file://")) else fileOrUrl
        }

        private fun selectAudioTrack(extractor: MediaExtractor): Int {
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) return i
            }
            return -1
        }

        private fun parseOutputFormat(format: MediaFormat): StreamFormat {
            val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                throw PcmDecodeException("Decoder output has no sample rate")
            }
            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                throw PcmDecodeException("Decoder output has no channel count")
            }
            val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            if (sampleRate <= 0) throw PcmDecodeException("Invalid decoder sample rate $sampleRate")
            if (channels != 1 && channels != 2) {
                throw PcmDecodeException("Unsupported decoder channel count $channels")
            }
            if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) {
                throw PcmDecodeException("Unsupported decoder PCM encoding $encoding")
            }
            return StreamFormat(sampleRate, channels, encoding)
        }

        internal fun convertChunk(
            buffer: ByteBuffer,
            format: StreamFormat,
            frames: Int,
            out: ShortArray,
            outOffsetSamples: Int = 0,
        ) {
            if (format.encoding == AudioFormat.ENCODING_PCM_16BIT) {
                if (format.channels == 1) {
                    for (i in 0 until frames) {
                        val s = buffer.short
                        out[outOffsetSamples + i * 2] = s
                        out[outOffsetSamples + i * 2 + 1] = s
                    }
                } else {
                    for (i in 0 until frames) {
                        out[outOffsetSamples + i * 2] = buffer.short
                        out[outOffsetSamples + i * 2 + 1] = buffer.short
                    }
                }
            } else {
                if (format.channels == 1) {
                    for (i in 0 until frames) {
                        val s = floatToPcm16(buffer.float)
                        out[outOffsetSamples + i * 2] = s
                        out[outOffsetSamples + i * 2 + 1] = s
                    }
                } else {
                    for (i in 0 until frames) {
                        out[outOffsetSamples + i * 2] = floatToPcm16(buffer.float)
                        out[outOffsetSamples + i * 2 + 1] = floatToPcm16(buffer.float)
                    }
                }
            }
        }

        internal fun convertMono16ToStereo(
            mono: ShortArray,
            monoOffset: Int,
            frames: Int,
            out: ShortArray,
            outOffset: Int = 0,
        ) {
            for (i in 0 until frames) {
                val s = mono[monoOffset + i]
                out[outOffset + i * 2] = s
                out[outOffset + i * 2 + 1] = s
            }
        }

        private fun floatToPcm16(value: Float): Short {
            val clamped = value.coerceIn(-1f, 1f)
            return (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }

        /** Delete every `*.pcm` / `*.part` in [cacheDir] except [keep]. */
        fun pruneExcept(cacheDir: File, keep: File) {
            val keepPath = try {
                keep.canonicalPath
            } catch (_: IOException) {
                keep.absolutePath
            }
            val entries = cacheDir.listFiles() ?: return
            for (entry in entries) {
                if (!entry.isFile) continue
                val name = entry.name
                if (!(name.endsWith(".pcm") || name.endsWith(".part"))) continue
                val path = try {
                    entry.canonicalPath
                } catch (_: IOException) {
                    entry.absolutePath
                }
                if (path == keepPath) continue
                entry.delete()
            }
        }

        /** Delete `.part` leftovers and malformed/zero-length `.pcm` cache files. */
        fun sweepStale(cacheDir: File) {
            val entries = cacheDir.listFiles() ?: return
            for (entry in entries) {
                if (!entry.isFile) continue
                val name = entry.name
                if (name.endsWith(".part")) {
                    entry.delete()
                } else if (name.endsWith(".pcm")) {
                    val length = entry.length()
                    if (length <= 0L || length % BYTES_PER_FRAME != 0L) entry.delete()
                }
            }
        }

        private fun moveAtomically(source: File, target: File): Boolean {
            return try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                source.renameTo(target)
            } catch (_: IOException) {
                source.renameTo(target)
            } catch (_: UnsupportedOperationException) {
                source.renameTo(target)
            }
        }

        private fun safeClose(closeable: Closeable?) {
            if (closeable == null) return
            try {
                closeable.close()
            } catch (_: IOException) {
            }
        }
    }
}
