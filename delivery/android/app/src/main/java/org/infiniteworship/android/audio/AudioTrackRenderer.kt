package org.infiniteworship.android.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Streaming AudioTrack renderer (v3 §2): 16-bit stereo at the decoded sample
 * rate, buffer 4 × minBufferSize, 512-frame render blocks on a dedicated
 * thread. Exposes `renderSec()` (next frame to synthesize) and `audibleSec()`
 * (frames actually heard, clamped to frames written) with 32-bit head wrap.
 */
class AudioTrackRenderer(
    val sampleRate: Int,
    private val onError: (Throwable) -> Unit,
) : Closeable {

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
    }

    private val lock = Any()
    private var track: AudioTrack? = null
    private var renderThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val headTracker = PlaybackHeadTracker()

    private var framesSynthesized = 0L
    private var framesWritten = 0L
    private var errorReported = false

    /** Start (or resume) rendering [source] from timeline frame 0 on a fresh clock. */
    fun start(source: PcmBlockSource) {
        synchronized(lock) {
            if (running.get()) return
            val t = ensureTrackLocked()
            framesSynthesized = 0L
            framesWritten = 0L
            headTracker.reset()
            errorReported = false
            running.set(true)
            try {
                t.play()
            } catch (e: IllegalStateException) {
                running.set(false)
                throw IOException("AudioTrack play failed", e)
            }
            val thread = Thread({ renderLoop(source) }, "iw-audio-render")
            thread.isDaemon = true
            renderThread = thread
            thread.start()
        }
    }

    /**
     * Pause playback, flush queued audio, and stop the render thread. Keeps
     * the AudioTrack instance for the next [start] (resume).
     */
    fun pause() {
        val thread: Thread?
        val t: AudioTrack?
        synchronized(lock) {
            running.set(false)
            thread = renderThread
            renderThread = null
            t = track
        }
        try {
            t?.pause()
            t?.flush()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioTrack pause/flush failed", e)
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(lock) {
            framesSynthesized = 0L
            framesWritten = 0L
            headTracker.reset()
        }
    }

    /** Stop rendering and release the AudioTrack. Idempotent. */
    fun stop() {
        val thread: Thread?
        val t: AudioTrack?
        synchronized(lock) {
            running.set(false)
            thread = renderThread
            renderThread = null
            t = track
            track = null
        }
        try {
            t?.pause()
            t?.flush()
        } catch (_: IllegalStateException) {
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        try {
            t?.release()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            framesSynthesized = 0L
            framesWritten = 0L
            headTracker.reset()
        }
    }

    override fun close() = stop()

    /** Next timeline frame to synthesize (scheduling clock), in seconds. */
    fun renderSec(): Double = synchronized(lock) {
        framesSynthesized.toDouble() / sampleRate.toDouble()
    }

    /** Frames actually heard (playback-head clock), in seconds. */
    fun audibleSec(): Double {
        synchronized(lock) {
            val t = track ?: return 0.0
            val raw = (t.playbackHeadPosition.toLong() and UINT32_MASK)
            val heard = headTracker.update(raw)
            val clamped = min(heard, framesWritten).coerceAtLeast(0L)
            return clamped.toDouble() / sampleRate.toDouble()
        }
    }

    private fun ensureTrackLocked(): AudioTrack {
        track?.let { return it }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            throw IOException("AudioTrack.getMinBufferSize failed ($minBuffer) for ${sampleRate}Hz")
        }
        val bufferBytes = minBuffer * BUFFER_MULTIPLIER
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setSampleRate(sampleRate)
            .build()
        val created = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            try {
                created.release()
            } catch (_: Exception) {
            }
            throw IOException("AudioTrack not initialized")
        }
        track = created
        return created
    }

    private fun renderLoop(source: PcmBlockSource) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Throwable) {
        }
        val block = ShortArray(PcmMixer.BLOCK_FRAMES * 2)
        val t = synchronized(lock) { track }
        if (t == null) {
            running.set(false)
            return
        }
        try {
            while (running.get()) {
                val blockStart = synchronized(lock) { framesSynthesized }
                source.renderBlock(blockStart, block, PcmMixer.BLOCK_FRAMES)
                synchronized(lock) { framesSynthesized = blockStart + PcmMixer.BLOCK_FRAMES }
                var offsetShorts = 0
                val totalShorts = block.size
                var zeroWrites = 0
                while (offsetShorts < totalShorts && running.get()) {
                    val written = t.write(
                        block,
                        offsetShorts,
                        totalShorts - offsetShorts,
                        AudioTrack.WRITE_BLOCKING,
                    )
                    if (written < 0) {
                        if (!running.get()) return
                        fail(IOException("AudioTrack write failed: $written"))
                        return
                    }
                    if (written == 0) {
                        zeroWrites++
                        if (zeroWrites >= MAX_ZERO_WRITES) {
                            if (!running.get()) return
                            fail(IOException("AudioTrack write made no progress"))
                            return
                        }
                        continue
                    }
                    zeroWrites = 0
                    offsetShorts += written
                    synchronized(lock) {
                        framesWritten += written / 2
                    }
                }
            }
        } catch (e: Throwable) {
            if (running.get()) {
                fail(e)
            }
        }
    }

    private fun fail(cause: Throwable) {
        val report: Boolean
        synchronized(lock) {
            report = !errorReported
            errorReported = true
            running.set(false)
        }
        if (!report) return
        try {
            onError(cause)
        } catch (e: Throwable) {
            Log.e(TAG, "Renderer error callback failed", e)
        }
    }

    private companion object {
        const val TAG = "IW"
        const val BUFFER_MULTIPLIER = 4
        const val JOIN_TIMEOUT_MS = 2000L
        const val MAX_ZERO_WRITES = 100
        const val UINT32_MASK = 0xFFFF_FFFFL
    }
}
