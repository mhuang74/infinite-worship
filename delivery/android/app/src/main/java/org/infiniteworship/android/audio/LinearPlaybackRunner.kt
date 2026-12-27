package org.infiniteworship.android.audio

import android.os.Handler
import android.os.Looper
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.policy.clampPlaybackSettings
import kotlin.math.max
import kotlin.math.min

/**
 * Provisional linear playback runner for issue #91 (replaced by the full
 * remix `AudioEngine` in #92). Schedules beats linearly over the decoded
 * [PcmSource], delivers audible beat callbacks from the AudioTrack head
 * clock, and keeps pause/restart/stop semantics behind the service seam.
 */
class LinearPlaybackRunner(
    sampleRate: Int,
    private val source: PcmSource,
    private val beats: List<Beat>,
    private val callbacks: Callbacks,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {

    interface Callbacks {
        fun onBeat(beat: Beat)
        fun onJump(jump: JumpEvent)
        fun onEnded()
        fun onError(throwable: Throwable)
    }

    val sampleRate: Int = sampleRate
    private val mixer = PcmMixer(sampleRate)
    private val renderer = AudioTrackRenderer(sampleRate) { error ->
        handler.post {
            if (!closed) {
                stopInternal()
                callbacks.onError(error)
            }
        }
    }

    private val scheduled = ArrayList<ScheduledBeat>(beats.size)
    private var startIndex = 0
    private var nextAudibleOrdinal = 0
    private var finalTimelineFrames = 0L
    private var playing = false
    private var ended = false
    private var closed = false
    private var settings: PlaybackSettings = PlaybackSettings.DEFAULT

    private data class ScheduledBeat(
        val ordinal: Int,
        val beat: Beat,
        val timelineStartFrame: Long,
        val sourceStartFrame: Long,
        val frameLength: Long,
    )

    private val tick = Runnable { deliverAudible() }

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
    }

    /** Start or resume linear playback from the remembered beat. */
    fun play() {
        if (closed || playing || beats.isEmpty()) return
        cancelTicks()
        buildSchedule(startIndex)
        if (scheduled.isEmpty()) return
        playing = true
        ended = false
        mixer.newEpoch()
        for (item in scheduled) {
            if (item.frameLength > 0L) {
                mixer.scheduleVoice(
                    source = source,
                    sourceStartFrame = item.sourceStartFrame,
                    frameLength = item.frameLength,
                    timelineStartFrame = item.timelineStartFrame,
                )
            }
        }
        renderer.start(mixer)
        nextAudibleOrdinal = 0
        deliverAudible()
    }

    /** Pause, flush queued audio, and remember the last audible beat to resume from. */
    fun pause() {
        if (closed || !playing) return
        cancelTicks()
        val audibleOrdinal = nextAudibleOrdinal - 1
        playing = false
        renderer.pause()
        mixer.flush()
        val resume = if (beats.isEmpty()) 0 else audibleOrdinal.coerceIn(0, beats.size - 1)
        startIndex = resume
    }

    /** Stop and reset the resume position to beat 0. */
    fun stop() {
        if (closed) return
        cancelTicks()
        playing = false
        ended = false
        renderer.pause()
        mixer.flush()
        startIndex = 0
        nextAudibleOrdinal = 0
    }

    /** Restart from beat 0, emit the zero JumpEvent, and continue playing. */
    fun restart() {
        if (closed) return
        cancelTicks()
        playing = false
        ended = false
        renderer.pause()
        mixer.newEpoch()
        startIndex = 0
        nextAudibleOrdinal = 0
        if (beats.isNotEmpty()) {
            callbacks.onJump(JumpEvent(0, beats[0], beats[0]))
        }
        play()
    }

    /** Clamp/store settings; linear playback has no jump policy yet (#92 hook). */
    fun setPlaybackSettings(settings: PlaybackSettings) {
        this.settings = clampPlaybackSettings(settings)
    }

    /** Stop and release the renderer and close the PCM source. */
    fun close() {
        if (closed) return
        closed = true
        cancelTicks()
        playing = false
        try {
            renderer.stop()
        } catch (_: Throwable) {
        }
        mixer.flush()
        try {
            source.close()
        } catch (_: Throwable) {
        }
    }

    /** Current source timeline position in seconds (audible clock), for diagnostics. */
    fun audibleSec(): Double = renderer.audibleSec()

    private fun stopInternal() {
        cancelTicks()
        playing = false
        try {
            renderer.stop()
        } catch (_: Throwable) {
        }
        mixer.flush()
    }

    private fun cancelTicks() {
        handler.removeCallbacks(tick)
    }

    private fun buildSchedule(fromBeatIndex: Int) {
        scheduled.clear()
        var timelineFrames = 0L
        var index = fromBeatIndex.coerceIn(0, max(0, beats.size - 1))
        while (index < beats.size) {
            val beat = beats[index]
            val sourceStart = framesForSeconds(beat.start, sampleRate)
            val length = framesForSeconds(beat.duration, sampleRate)
            scheduled.add(
                ScheduledBeat(
                    ordinal = scheduled.size,
                    beat = beat,
                    timelineStartFrame = timelineFrames,
                    sourceStartFrame = sourceStart,
                    frameLength = length,
                ),
            )
            timelineFrames += length
            index++
        }
        finalTimelineFrames = timelineFrames
    }

    private fun deliverAudible() {
        if (closed || !playing) return
        val audibleFrames = (renderer.audibleSec() * sampleRate).toLong()
        while (nextAudibleOrdinal < scheduled.size) {
            val item = scheduled[nextAudibleOrdinal]
            if (audibleFrames + AUDIBLE_SLACK_FRAMES < item.timelineStartFrame) break
            nextAudibleOrdinal++
            callbacks.onBeat(item.beat)
            if (!playing || closed) return
        }
        if (nextAudibleOrdinal >= scheduled.size) {
            if (audibleFrames >= finalTimelineFrames) {
                finishPlayback()
                return
            }
            val remainingFrames = finalTimelineFrames - audibleFrames
            val delayMs = max(MIN_DELAY_MS, min(MAX_DELAY_MS, ceilMs(remainingFrames)))
            handler.postDelayed(tick, delayMs)
            return
        }
        val next = scheduled[nextAudibleOrdinal]
        val remainingFrames = next.timelineStartFrame - audibleFrames
        val delayMs = if (remainingFrames <= 0L) {
            MIN_DELAY_MS
        } else {
            max(MIN_DELAY_MS, min(MAX_DELAY_MS, ceilMs(remainingFrames)))
        }
        handler.postDelayed(tick, delayMs)
    }

    private fun finishPlayback() {
        cancelTicks()
        playing = false
        ended = true
        renderer.pause()
        mixer.flush()
        callbacks.onEnded()
    }

    private fun ceilMs(frames: Long): Long {
        if (frames <= 0L) return 0L
        val millis = (frames * 1000.0) / sampleRate.toDouble()
        return kotlin.math.ceil(millis).toLong()
    }

    private companion object {
        const val MIN_DELAY_MS = 5L
        const val MAX_DELAY_MS = 500L
        const val AUDIBLE_SLACK_FRAMES = 24L
    }
}
