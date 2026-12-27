package org.infiniteworship.android.audio

import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.policy.DEFAULT_JUMP_POLICY
import org.infiniteworship.android.policy.HotLoopTracker
import org.infiniteworship.android.policy.JumpPolicy
import org.infiniteworship.android.policy.PlaybackPolicy
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Audio backend port used by [AudioEngine] (v3 §2): render/scheduling clock,
 * audible playback-head clock, voice scheduling/epoch cancellation, renderer
 * lifecycle, and main-thread audible event dispatch. Production implements
 * this over [PcmMixer] + [AudioTrackRenderer] + a main [android.os.Handler];
 * unit tests use fake clocks.
 */
interface AudioHost {
    val sampleRate: Int
    fun renderSec(): Double
    fun audibleSec(): Double
    fun cancelVoices()
    fun flushVoices()
    fun scheduleVoice(
        sourceStartFrame: Long,
        frameLength: Long,
        timelineStartFrame: Long,
        envelope: PcmMixer.ExponentialEnvelope?,
    )
    fun startRenderer()
    fun pauseRenderer()
    fun stopRenderer()

    /**
     * Post [action] on the main thread for the audible timestamp [atSec]
     * (relative to the renderer's audible clock). Implementations post with
     * the exact delay and cancel pending dispatches on
     * [cancelAudibleDispatches].
     */
    fun postAudibleDispatch(atSec: Double, action: () -> Unit)

    /** Cancel every pending [postAudibleDispatch] callback. */
    fun cancelAudibleDispatches()
}

/** Handle returned by [Scheduler.postDelayed]. */
fun interface ScheduledTask {
    fun cancel()
}

/** Main-thread timer abstraction (production: [HandlerScheduler]). */
interface Scheduler {
    fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask
}

/**
 * Pure-Kotlin port of the web Player's remix engine (`audio.ts` `AudioEngine`,
 * v3 §2). Uses #86's [PlaybackPolicy] for settings clamping, effective
 * crossfade, Stretch Repeat Cap, Landing Fatigue, jump-back zone and weighted
 * candidate selection, and [HotLoopTracker] over audible playback slices.
 *
 * Scheduling uses the render clock ([AudioHost.renderSec]) as the
 * `AudioContext.currentTime` analogue; audible beat/jump callbacks and
 * hot-loop interval recording use the audible clock ([AudioHost.audibleSec]).
 * The scheduler is event-driven: the next wake is the earliest of the next
 * unscheduled beat entering the 2 s lookahead window, the next audible
 * callback, and the 2 s watchdog, clamped to 5..500 ms.
 */
class AudioEngine(
    private val beats: List<Beat>,
    private val host: AudioHost,
    private val scheduler: Scheduler,
    private val callbacks: Callbacks,
    lyrics: List<LyricLine>? = null,
    sections: List<SongSection>? = null,
    settings: PlaybackSettings = PlaybackSettings.DEFAULT,
    timelineOffsetSec: Double = 0.0,
    random: Random = Random.Default,
    jumpPolicy: JumpPolicy = DEFAULT_JUMP_POLICY,
) {

    interface Callbacks {
        fun onBeat(beat: Beat)
        fun onJump(jump: JumpEvent)
    }

    private val policy = PlaybackPolicy(
        beats = beats,
        lyrics = lyrics,
        rawSections = sections,
        settings = settings,
        jumpPolicy = jumpPolicy,
        timelineOffsetSec = timelineOffsetSec,
        random = random,
    )
    private val hotLoopTracker = HotLoopTracker(
        beats.size,
        policy.playbackSettings.escapeHotLoopAfterMinutes * 60.0,
    )

    private val sampleRate: Int = host.sampleRate

    private var beatCursor = 0
    private var nextBeatTime = 0.0
    private var isPlayingFlag = false
    private var beatsSinceLastJump = 0
    private var totalJumps = 0
    private var pendingJump: JumpEvent? = null
    private val pendingBeatIntervals = ArrayList<ScheduledBeatInterval>()
    private var lastTrackedAudibleFrame: Long? = null
    private var unrefreshedAudibleSeconds = 0.0
    private val beatTimeline = ArrayList<TimelineBeat>()
    private val audibleEvents = ArrayList<AudibleEvent>()
    private var nextEventSeq = 0L
    private var tickTask: ScheduledTask? = null
    private var endOfArrayRestartDeadline: Double? = null
    private var controlGeneration = 0L

    /** True while the engine is actively scheduling/rendering playback. */
    val isPlaying: Boolean get() = isPlayingFlag

    /** Current effective crossfade suffix length in beats. */
    val effectiveCrossfadeBeats: Int get() = policy.effectiveCrossfadeBeats

    /** Clamped active playback settings. */
    val playbackSettings: PlaybackSettings get() = policy.playbackSettings

    /** True when the audible rolling window currently detects a Hot Loop. */
    val isHotLoop: Boolean get() = hotLoopTracker.isHot

    /** Next source beat index the scheduler would play (diagnostic). */
    val currentBeatIndex: Int get() = beatCursor

    fun landingFatigueCount(beatId: Int): Int = policy.landingFatigueCount(beatId)

    /** Replace the automatic-jump policy (web `setJumpPolicy`). */
    fun setJumpPolicy(jumpPolicy: JumpPolicy) {
        policy.setJumpPolicy(jumpPolicy)
    }

    /**
     * Clamp and apply playback settings live (min jump, jump-back zone,
     * hot-loop window, effective crossfade).
     */
    fun setPlaybackSettings(settings: PlaybackSettings) {
        policy.setPlaybackSettings(settings)
        hotLoopTracker.setWindowSeconds(policy.playbackSettings.escapeHotLoopAfterMinutes * 60.0)
        // Apply effective-crossfade changes promptly instead of waiting for the
        // next event-driven tick (at most 500 ms away).
        if (isPlayingFlag) scheduleNextBeat()
    }

    /**
     * Start (or resume) playback. Beat 0 / the resumed beat is scheduled
     * immediately at the start of the render timeline before the renderer
     * starts, so it is never skipped.
     */
    fun play() {
        if (isPlayingFlag) return
        if (beats.isEmpty()) return
        cancelTimers()
        host.cancelVoices()
        isPlayingFlag = true
        pendingBeatIntervals.clear()
        lastTrackedAudibleFrame = null
        beatTimeline.clear()
        val startCursor = beatCursor
        nextBeatTime = host.renderSec()
        policy.resetStretchRepeats(startCursor)
        scheduleNextBeat()
        try {
            host.startRenderer()
        } catch (e: Throwable) {
            isPlayingFlag = false
            cancelTimers()
            host.cancelVoices()
            host.flushVoices()
            beatCursor = startCursor
            nextBeatTime = 0.0
            beatTimeline.clear()
            pendingBeatIntervals.clear()
            lastTrackedAudibleFrame = null
            policy.resetStretchRepeats(startCursor)
            throw e
        }
    }

    /**
     * Pause playback: record audible time, cut/flush all queued audio, rewind
     * to the start of the beat that was audible, preserve landing fatigue and
     * the hot-loop window, and reset Stretch Repeat tracking for the resumed
     * beat. Resume via [play] emits that beat again.
     */
    fun pause() {
        if (!isPlayingFlag) return
        recordAudibleTime()
        val audibleFrame = framesForSeconds(host.audibleSec(), sampleRate)
        val resumeIndex = audibleBeatIndexAt(audibleFrame)
        cancelTimers()
        host.cancelVoices()
        host.flushVoices()
        pendingBeatIntervals.clear()
        lastTrackedAudibleFrame = null
        host.pauseRenderer()
        beatCursor = resumeIndex
        nextBeatTime = 0.0
        policy.resetStretchRepeats(resumeIndex)
        isPlayingFlag = false
    }

    /**
     * Stop playback, clear all session state (hot loop, landing fatigue,
     * jumps, stretch repeats, pending callbacks) and release audio resources.
     */
    fun stop() {
        cancelTimers()
        host.cancelVoices()
        host.flushVoices()
        resetHotLoopTracking()
        host.stopRenderer()
        isPlayingFlag = false
        beatCursor = 0
        nextBeatTime = 0.0
        policy.resetStretchRepeats(0)
        policy.clearLandingFatigue()
        beatsSinceLastJump = 0
        totalJumps = 0
        beatTimeline.clear()
        pendingBeatIntervals.clear()
        lastTrackedAudibleFrame = null
    }

    /**
     * Stop, clear hot loop/fatigue, reset to beat 0, emit the zero
     * `JumpEvent` counter reset, then play from beat 0.
     */
    fun restart() {
        stop()
        totalJumps = 0
        if (beats.isNotEmpty()) {
            callbacks.onJump(JumpEvent(0, beats[0], beats[0]))
        }
        play()
    }

    // ---- Scheduling ---------------------------------------------------------

    /**
     * Port of web `scheduleNextBeat`: skip-forward late wakes, schedule the
     * lookahead window (capped per wake), decide automatic jumps, handle the
     * crossfade boundary, then arm the next event-driven wake.
     */
    private fun scheduleNextBeat() {
        if (!isPlayingFlag) return
        recordAudibleTime()

        val now = host.renderSec()
        var skippedBeats = false
        while (nextBeatTime < now) {
            if (beatCursor >= beats.size - policy.effectiveCrossfadeBeats) {
                scheduleCrossfade()
                return
            }
            if (beatCursor >= beats.size) {
                armEndOfArrayWatchdog()
                return
            }
            val skipped = beats[beatCursor]
            nextBeatTime += skipped.duration
            beatCursor++
            skippedBeats = true
            if (beatCursor >= beats.size) {
                armEndOfArrayWatchdog()
                return
            }
        }
        if (skippedBeats) {
            policy.resetStretchRepeats(beatCursor)
        }

        var scheduled = 0
        while (nextBeatTime < now + LOOKAHEAD_SECONDS) {
            if (scheduled >= MAX_BEATS_PER_WAKE) break
            if (beatCursor >= beats.size - policy.effectiveCrossfadeBeats) {
                scheduleCrossfade()
                return
            }
            if (beatCursor >= beats.size) {
                armEndOfArrayWatchdog()
                return
            }

            val currentBeat = beats[beatCursor]
            queueBeatEvent(nextBeatTime, beatCursor)
            playBeat(beatCursor, nextBeatTime, envelope = null)
            val startFrame = framesForSeconds(nextBeatTime, sampleRate)
            val lengthFrames = framesForSeconds(currentBeat.duration, sampleRate)
            pendingBeatIntervals.add(
                ScheduledBeatInterval(beatCursor, startFrame, startFrame + lengthFrames),
            )
            beatsSinceLastJump++
            scheduled++

            val inJumpBackZone = policy.isJumpBackZone(beatCursor)
            val shouldJump = policy.shouldAttemptAutomaticJump(
                beatIndex = beatCursor,
                beatsSinceLastJump = beatsSinceLastJump,
                hot = hotLoopTracker.isHot,
            )
            var nextBeatIndex: Int
            if (shouldJump) {
                val stretchPlays = policy.completedStretchPlaysAt(beatCursor)
                val selection = policy.selectJumpCandidate(beatCursor, inJumpBackZone, stretchPlays)
                if (selection != null) {
                    val jumpCandidate = selection.beat
                    val jumpCandidateIndex = selection.candidateIndex
                    policy.recordStretchCompletion(beatCursor, jumpCandidateIndex)
                    policy.recordLanding(jumpCandidate.id)
                    nextBeatIndex = jumpCandidateIndex
                    beatsSinceLastJump = 0
                    totalJumps++
                    // Fires when the landing beat sounds; queued with the
                    // landing beat's audible event ordering.
                    pendingJump = JumpEvent(totalJumps, currentBeat, jumpCandidate)
                } else {
                    nextBeatIndex = beatCursor + 1
                }
            } else {
                nextBeatIndex = beatCursor + 1
            }

            if (nextBeatIndex in beats.indices) {
                nextBeatTime += currentBeat.duration
                beatCursor = nextBeatIndex
                val jump = pendingJump
                if (jump != null) {
                    pendingJump = null
                    queueJumpEvent(nextBeatTime, jump)
                }
            } else {
                // Not normally reachable because of the crossfade boundary.
                armEndOfArrayWatchdog()
                return
            }
        }
        scheduleWake()
    }

    /**
     * Port of web `scheduleCrossfade`: fade out the final effective-crossfade
     * beats while simultaneously fading in the first beats, queue fade-in
     * beat events at their exact sound times, deliver a carried pending jump
     * at the fade start, and resume normal scheduling from the first post-fade
     * beat.
     */
    private fun scheduleCrossfade() {
        resetHotLoopTracking()
        val now = host.renderSec()
        val fadeStartTime = max(nextBeatTime, now)
        val crossfadeBeats = policy.effectiveCrossfadeBeats
        if (crossfadeBeats <= 0 || crossfadeBeats > beats.size) {
            armEndOfArrayWatchdog()
            return
        }

        val fadeStartFrame = framesForSeconds(fadeStartTime, sampleRate)

        // Shared fade-out envelope over the exact final beat span.
        var fadeOutDuration = 0.0
        for (i in 0 until crossfadeBeats) {
            fadeOutDuration += beats[beats.size - crossfadeBeats + i].duration
        }
        val fadeOutEndFrame = framesForSeconds(fadeStartTime + fadeOutDuration, sampleRate)
        val fadeOutEnvelope = if (fadeOutEndFrame > fadeStartFrame) {
            PcmMixer.ExponentialEnvelope(1.0, 0.0001, fadeStartFrame, fadeOutEndFrame)
        } else {
            null
        }
        var fadeTime = fadeStartTime
        for (i in 0 until crossfadeBeats) {
            val beatIndex = beats.size - crossfadeBeats + i
            val beat = beats[beatIndex]
            playBeat(beatIndex, fadeTime, fadeOutEnvelope)
            fadeTime += beat.duration
        }

        // Shared fade-in envelope over half the crossfade window (at least one beat).
        val fadeInRampBeats = max(1, crossfadeBeats / 2)
        var fadeInDuration = 0.0
        for (i in 0 until fadeInRampBeats) {
            fadeInDuration += beats[i].duration
        }
        val fadeInEndFrame = framesForSeconds(fadeStartTime + fadeInDuration, sampleRate)
        val fadeInEnvelope = if (fadeInEndFrame > fadeStartFrame) {
            PcmMixer.ExponentialEnvelope(0.0001, 1.0, fadeStartFrame, fadeInEndFrame)
        } else {
            null
        }
        var fadeInPlayTime = fadeStartTime
        for (i in 0 until crossfadeBeats) {
            val beat = beats[i]
            queueBeatEvent(fadeInPlayTime, i)
            playBeat(i, fadeInPlayTime, fadeInEnvelope)
            fadeInPlayTime += beat.duration
        }

        beatCursor = crossfadeBeats
        policy.resetStretchRepeats(crossfadeBeats)
        nextBeatTime = fadeInPlayTime

        val jump = pendingJump
        if (jump != null) {
            pendingJump = null
            queueJumpEvent(fadeStartTime, jump)
        }

        scheduleWake()
    }

    /** Fell off the beat array without a crossfade: stop and arm restart watchdog. */
    private fun armEndOfArrayWatchdog() {
        isPlayingFlag = false
        tickTask?.cancel()
        tickTask = null
        endOfArrayRestartDeadline = host.renderSec() + END_OF_ARRAY_RESTART_SECONDS
        scheduleWake()
    }

    /**
     * Compute the event-driven next wake: earliest of the next unscheduled
     * beat entering the 2 s lookahead, the next audible beat/jump callback,
     * the end-of-array watchdog deadline, and the 2 s watchdog; posted with
     * delay clamped to 5..500 ms.
     */
    private fun scheduleWake() {
        tickTask?.cancel()
        tickTask = null
        if (!isPlayingFlag && endOfArrayRestartDeadline == null) return

        val now = host.renderSec()
        val audibleNow = host.audibleSec()
        var delaySec = WATCHDOG_SECONDS

        if (isPlayingFlag) {
            val beatEntryDelay = nextBeatTime - LOOKAHEAD_SECONDS - now
            if (beatEntryDelay < delaySec) delaySec = beatEntryDelay
            val nextEvent = audibleEvents.firstOrNull()
            if (nextEvent != null) {
                val audibleDelay = nextEvent.timeFrame.toDouble() / sampleRate - audibleNow
                if (audibleDelay < delaySec) delaySec = audibleDelay
            }
        }
        val watchdogDeadline = endOfArrayRestartDeadline
        if (watchdogDeadline != null) {
            val watchdogDelay = watchdogDeadline - now
            if (watchdogDelay < delaySec) delaySec = watchdogDelay
        }

        val delayMs = ceil(max(0.0, delaySec) * 1000.0 - 1e-6)
            .toLong()
            .coerceIn(MIN_WAKE_DELAY_MS, MAX_WAKE_DELAY_MS)
        tickTask = scheduler.postDelayed(delayMs) { tick() }
    }

    /** Main-thread scheduler tick: record audible time, dispatch callbacks, schedule. */
    private fun tick() {
        tickTask = null
        if (!isPlayingFlag && endOfArrayRestartDeadline == null) return

        val generation = controlGeneration
        val deadline = endOfArrayRestartDeadline
        if (deadline != null && host.renderSec() >= deadline) {
            endOfArrayRestartDeadline = null
            restart()
            return
        }
        if (isPlayingFlag) {
            recordAudibleTime()
            dispatchAudibleEvents()
            if (generation != controlGeneration) return
            if (!isPlayingFlag) {
                scheduleWake()
                return
            }
            scheduleNextBeat()
        } else {
            scheduleWake()
        }
    }

    // ---- Audible intervals / events ----------------------------------------

    /** Clear Hot Loop history and pending audible intervals (web parity). */
    private fun resetHotLoopTracking() {
        hotLoopTracker.reset()
        pendingBeatIntervals.clear()
        lastTrackedAudibleFrame = null
        unrefreshedAudibleSeconds = 0.0
    }

    /**
     * Account for audio that has actually become audible since the previous
     * tick: intersect scheduled beat intervals with the elapsed audible frame
     * range. Lookahead beats are never recorded early; nothing is recorded
     * while paused.
     */
    private fun recordAudibleTime() {
        val nowFrame = framesForSeconds(host.audibleSec(), sampleRate)
        val last = lastTrackedAudibleFrame
        if (last == null) {
            lastTrackedAudibleFrame = nowFrame
            return
        }
        if (nowFrame <= last) return

        var recordedSeconds = 0.0
        val remaining = ArrayList<ScheduledBeatInterval>(pendingBeatIntervals.size)
        for (interval in pendingBeatIntervals) {
            val overlapFrames = min(interval.endFrame, nowFrame) - max(interval.startFrame, last)
            if (overlapFrames > 0L) {
                val seconds = overlapFrames.toDouble() / sampleRate
                hotLoopTracker.record(interval.beatIndex, seconds)
                recordedSeconds += seconds
            }
            if (interval.endFrame > nowFrame) {
                remaining.add(interval)
            }
        }
        pendingBeatIntervals.clear()
        pendingBeatIntervals.addAll(remaining)
        lastTrackedAudibleFrame = nowFrame
        unrefreshedAudibleSeconds += recordedSeconds
        if (unrefreshedAudibleSeconds >= 1.0) {
            hotLoopTracker.refresh()
            unrefreshedAudibleSeconds = 0.0
        }
    }

    private fun queueBeatEvent(timeSec: Double, beatIndex: Int) {
        val frame = framesForSeconds(timeSec, sampleRate)
        audibleEvents.add(AudibleEvent.BeatEvent(frame, beatIndex, nextEventSeq++))
        audibleEvents.sortWith(eventOrder)
        beatTimeline.add(TimelineBeat(frame, beatIndex))
        postAudibleDispatchAt(frame)
    }

    private fun queueJumpEvent(timeSec: Double, jump: JumpEvent) {
        val frame = framesForSeconds(timeSec, sampleRate)
        audibleEvents.add(AudibleEvent.JumpEventAt(frame, jump, nextEventSeq++))
        audibleEvents.sortWith(eventOrder)
        postAudibleDispatchAt(frame)
    }

    /** Post a main-thread dispatch at the exact audible timeline time of [frame]. */
    private fun postAudibleDispatchAt(frame: Long) {
        val atSec = frame.toDouble() / sampleRate
        host.postAudibleDispatch(atSec) { onAudibleDispatch(frame) }
    }

    /**
     * Host-posted main-thread callback for an exact audible timestamp: record
     * audible intervals, dispatch every event whose audible frame has been
     * reached (beat before jump at equal frames), and if the audible clock is
     * still short of the next pending event (device output lag), re-post at
     * the corrected timestamp. Stale after pause/epoch/stop cancellation.
     */
    private fun onAudibleDispatch(dispatchFrame: Long) {
        if (!isPlayingFlag) return
        val generation = controlGeneration
        recordAudibleTime()
        dispatchAudibleEvents()
        if (generation != controlGeneration || !isPlayingFlag) return
        // Only re-post if this dispatch's own event was not yet audible (device
        // output lag). A host clock still behind the next event's frame must
        // not re-post that future event on every earlier callback.
        val audibleFrame = framesForSeconds(host.audibleSec(), sampleRate)
        if (dispatchFrame > audibleFrame) {
            postAudibleDispatchAt(dispatchFrame)
        }
    }

    /**
     * Dispatch audible beat/jump callbacks only once the audible clock reaches
     * each event's frame. At equal frames beat callbacks precede the pending
     * jump delivered on that landing beat.
     */
    private fun dispatchAudibleEvents() {
        val generation = controlGeneration
        val audibleFrame = framesForSeconds(host.audibleSec(), sampleRate)
        pruneBeatTimeline(audibleFrame)
        while (audibleEvents.isNotEmpty() && audibleEvents[0].timeFrame <= audibleFrame) {
            val event = audibleEvents.removeAt(0)
            when (event) {
                is AudibleEvent.BeatEvent -> callbacks.onBeat(beats[event.beatIndex])
                is AudibleEvent.JumpEventAt -> callbacks.onJump(event.jump)
            }
            if (generation != controlGeneration) return
        }
    }

    /** Keep the last audible beat event plus all future ones for pause rewind. */
    private fun pruneBeatTimeline(audibleFrame: Long) {
        while (beatTimeline.size > 1 && beatTimeline[1].timeFrame <= audibleFrame) {
            beatTimeline.removeAt(0)
        }
    }

    private fun audibleBeatIndexAt(audibleFrame: Long): Int {
        for (i in beatTimeline.indices.reversed()) {
            val entry = beatTimeline[i]
            if (entry.timeFrame <= audibleFrame) {
                return entry.beatIndex.coerceIn(0, max(0, beats.size - 1))
            }
        }
        return 0
    }

    /** Clear every pending tick, watchdog, audible callback, and carried jump. */
    private fun cancelTimers() {
        controlGeneration++
        tickTask?.cancel()
        tickTask = null
        endOfArrayRestartDeadline = null
        host.cancelAudibleDispatches()
        audibleEvents.clear()
        pendingJump = null
    }

    // ---- Voice scheduling ---------------------------------------------------

    private fun playBeat(
        beatIndex: Int,
        timeSec: Double,
        envelope: PcmMixer.ExponentialEnvelope?,
    ) {
        val beat = beats[beatIndex]
        host.scheduleVoice(
            sourceStartFrame = framesForSeconds(beat.start, sampleRate),
            frameLength = framesForSeconds(beat.duration, sampleRate),
            timelineStartFrame = framesForSeconds(timeSec, sampleRate),
            envelope = envelope,
        )
    }

    private sealed class AudibleEvent {
        abstract val timeFrame: Long

        data class BeatEvent(
            override val timeFrame: Long,
            val beatIndex: Int,
            val seq: Long,
        ) : AudibleEvent()

        data class JumpEventAt(
            override val timeFrame: Long,
            val jump: JumpEvent,
            val seq: Long,
        ) : AudibleEvent()
    }

    private data class TimelineBeat(val timeFrame: Long, val beatIndex: Int)

    private data class ScheduledBeatInterval(
        val beatIndex: Int,
        val startFrame: Long,
        val endFrame: Long,
    )

    companion object {
        const val LOOKAHEAD_SECONDS = 2.0
        const val MAX_BEATS_PER_WAKE = 64
        const val MIN_WAKE_DELAY_MS = 5L
        const val MAX_WAKE_DELAY_MS = 500L
        const val WATCHDOG_SECONDS = 2.0
        const val END_OF_ARRAY_RESTART_SECONDS = 2.0

        private val eventOrder = Comparator<AudibleEvent> { a, b ->
            val timeCmp = a.timeFrame.compareTo(b.timeFrame)
            if (timeCmp != 0) return@Comparator timeCmp
            val kindA = if (a is AudibleEvent.BeatEvent) 0 else 1
            val kindB = if (b is AudibleEvent.BeatEvent) 0 else 1
            if (kindA != kindB) return@Comparator kindA.compareTo(kindB)
            val seqA = when (a) {
                is AudibleEvent.BeatEvent -> a.seq
                is AudibleEvent.JumpEventAt -> a.seq
            }
            val seqB = when (b) {
                is AudibleEvent.BeatEvent -> b.seq
                is AudibleEvent.JumpEventAt -> b.seq
            }
            seqA.compareTo(seqB)
        }
    }
}
