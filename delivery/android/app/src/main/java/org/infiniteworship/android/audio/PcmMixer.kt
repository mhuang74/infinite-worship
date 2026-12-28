package org.infiniteworship.android.audio

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** A source of 512-frame stereo render blocks addressed by absolute timeline frame. */
fun interface PcmBlockSource {
    fun renderBlock(startFrame: Long, out: ShortArray, frameCount: Int)
}

/** Convert seconds to sample frames, rounding to nearest frame. */
fun framesForSeconds(seconds: Double, sampleRate: Int): Long {
    if (!seconds.isFinite() || seconds <= 0.0) return 0L
    return round(seconds * sampleRate).toLong()
}

/**
 * Pure-Kotlin timeline mixer over file-backed [PcmSource]s (v3 §2). The
 * timeline is in absolute sample frames; each voice plays a slice of its
 * source at a timeline start frame under an optional exponential gain
 * envelope. `newEpoch()` cancels every previously queued voice immediately.
 */
class PcmMixer(val sampleRate: Int) : PcmBlockSource {

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
    }

    /**
     * Exponential gain ramp over absolute timeline frames; values hold outside
     * the ramp. Matches Web Audio `exponentialRampToValueAtTime`.
     */
    data class ExponentialEnvelope(
        val startGain: Double,
        val endGain: Double,
        val startFrame: Long,
        val endFrame: Long,
    ) {
        init {
            require(startGain > 0.0 && endGain > 0.0) { "Exponential gains must be positive" }
            require(endFrame > startFrame) { "envelope endFrame must be after startFrame" }
        }

        fun gainAt(frame: Long): Double {
            if (frame <= startFrame) return startGain
            if (frame >= endFrame) return endGain
            val ratio = (frame - startFrame).toDouble() / (endFrame - startFrame).toDouble()
            return exp(ln(startGain) + (ln(endGain) - ln(startGain)) * ratio)
        }
    }

    /** One scheduled PCM slice. */
    data class MixVoice(
        val id: Long,
        val source: PcmSource,
        val sourceStartFrame: Long,
        val frameLength: Long,
        val timelineStartFrame: Long,
        val epoch: Long,
        val envelope: ExponentialEnvelope?,
    ) {
        val timelineEndFrame: Long get() = timelineStartFrame + frameLength
    }

    private val voices = ArrayList<MixVoice>()
    private var nextVoiceId = 1L
    private val samplesScratch = ShortArray(BLOCK_FRAMES * 2)
    private val accumulator = DoubleArray(BLOCK_FRAMES * 2)

    var currentEpoch: Long = 1L
        private set

    /** Cancel every queued voice instantaneously and open a new epoch. */
    @Synchronized
    fun newEpoch(): Long {
        currentEpoch++
        voices.clear()
        return currentEpoch
    }

    /** Pause/flush helper: cancels all queued audio immediately. */
    @Synchronized
    fun flush() {
        newEpoch()
    }

    /** Schedule a voice in the current epoch. */
    @Synchronized
    fun scheduleVoice(
        source: PcmSource,
        sourceStartFrame: Long,
        frameLength: Long,
        timelineStartFrame: Long,
        envelope: ExponentialEnvelope? = null,
    ): MixVoice {
        require(source.sampleRate == sampleRate) {
            "Source sample rate ${source.sampleRate} != mixer sample rate $sampleRate"
        }
        require(sourceStartFrame >= 0L) { "sourceStartFrame must be non-negative" }
        require(frameLength >= 0L) { "frameLength must be non-negative" }
        require(timelineStartFrame >= 0L) { "timelineStartFrame must be non-negative" }
        val voice = MixVoice(
            id = nextVoiceId++,
            source = source,
            sourceStartFrame = sourceStartFrame,
            frameLength = frameLength,
            timelineStartFrame = timelineStartFrame,
            epoch = currentEpoch,
            envelope = envelope,
        )
        if (frameLength > 0L) voices.add(voice)
        return voice
    }

    /** Snapshot of currently queued/active voices (insertion order). */
    @Synchronized
    fun scheduledVoices(): List<MixVoice> = voices.toList()

    @Synchronized
    fun voiceCount(): Int = voices.size

    /**
     * Render [frames] stereo frames starting at absolute timeline [startFrame]
     * into [out] at [offsetSamples], clipping the accumulated mix to signed
     * 16-bit range. Work is split into 512-frame blocks and every active voice
     * reads its slice from its [PcmSource] per block. Returns [frames].
     */
    @Synchronized
    fun render(
        startFrame: Long,
        frames: Int,
        out: ShortArray,
        offsetSamples: Int = 0,
    ): Int {
        require(frames >= 0) { "frames must be non-negative" }
        require(offsetSamples >= 0 && offsetSamples + frames * 2 <= out.size) {
            "out too small for $frames frames at $offsetSamples"
        }
        require(startFrame >= 0L) { "startFrame must be non-negative" }
        var processed = 0
        while (processed < frames) {
            val blockFrames = min(BLOCK_FRAMES, frames - processed)
            renderChunk(startFrame + processed, blockFrames, out, offsetSamples + processed * 2)
            processed += blockFrames
        }
        val endFrame = startFrame + frames.toLong()
        voices.removeAll { it.timelineEndFrame <= endFrame }
        return frames
    }

    override fun renderBlock(startFrame: Long, out: ShortArray, frameCount: Int) {
        render(startFrame, frameCount, out, 0)
    }

    private fun renderChunk(blockStart: Long, frames: Int, out: ShortArray, offsetSamples: Int) {
        val sampleCount = frames * 2
        java.util.Arrays.fill(accumulator, 0, sampleCount, 0.0)
        val blockEnd = blockStart + frames.toLong()

        for (index in 0 until voices.size) {
            val voice = voices[index]
            val voiceStart = voice.timelineStartFrame
            val voiceEnd = voice.timelineEndFrame
            val overlapStart = max(blockStart, voiceStart)
            val overlapEnd = min(blockEnd, voiceEnd)
            if (overlapEnd <= overlapStart) continue
            val overlapFrames = (overlapEnd - overlapStart).toInt()
            val sourceFrame = voice.sourceStartFrame + (overlapStart - voiceStart)
            voice.source.readFrames(sourceFrame, samplesScratch, 0, overlapFrames)
            val destFrame = (overlapStart - blockStart).toInt()
            for (i in 0 until overlapFrames) {
                val absoluteFrame = overlapStart + i
                val gain = voice.envelope?.gainAt(absoluteFrame) ?: 1.0
                val acc = (destFrame + i) * 2
                accumulator[acc] += samplesScratch[i * 2] * gain
                accumulator[acc + 1] += samplesScratch[i * 2 + 1] * gain
            }
        }

        for (i in 0 until sampleCount) {
            val value = accumulator[i]
            val clipped = when {
                value >= 32767.0 -> 32767
                value <= -32768.0 -> -32768
                else -> round(value).toInt()
            }
            out[offsetSamples + i] = clipped.toShort()
        }
    }

    companion object {
        const val BLOCK_FRAMES = 512
    }
}
