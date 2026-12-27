package org.infiniteworship.android.audio

import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.SongSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Pure JVM coverage for issue #92's remix [AudioEngine]: injected
 * [AudioHost]/[Scheduler]/[Random], event-driven wake times, 2 s lookahead
 * with the 64-beat wake cap, late-wake skip-forward, crossfade voices and
 * fade-in beat events, pending jump ordering, hot-loop audible-only
 * recording, pause/resume, restart/stop, effective crossfade landing
 * exclusion, stretch cap, landing fatigue, and live settings updates.
 * No AudioTrack/MediaCodec is used.
 */
class AudioEngineTest {

    private class ScriptedRandom(vararg draws: Double) : Random() {
        private val queue = draws.toMutableList()
        var drawCount = 0
            private set

        override fun nextBits(bitCount: Int): Int = 0

        override fun nextDouble(): Double {
            val value = if (queue.isNotEmpty()) {
                queue.removeAt(0)
            } else {
                0.0
            }
            drawCount++
            return value
        }
    }

    private data class Voice(
        val sourceStartFrame: Long,
        val frameLength: Long,
        val timelineStartFrame: Long,
        val envelope: PcmMixer.ExponentialEnvelope?,
        val epoch: Long,
    )

    private class FakeHost(override val sampleRate: Int = RATE) : AudioHost {
        var renderTime = 0.0
        var audibleTime = 0.0
        var epoch = 1L
        var startCount = 0
        var pauseCount = 0
        var stopCount = 0
        var cancelCount = 0
        var failNextStart = false
        val activeVoices = ArrayList<Voice>()
        val allVoices = ArrayList<Voice>()
        val ops = ArrayList<String>()
        val audibleDispatches = ArrayList<Double>()
        private val pendingDispatches = ArrayList<Pair<Double, () -> Unit>>()

        override fun renderSec(): Double = renderTime
        override fun audibleSec(): Double = audibleTime

        override fun cancelVoices() {
            cancelCount++
            epoch++
            activeVoices.clear()
            ops.add("cancel")
        }

        override fun flushVoices() {
            epoch++
            activeVoices.clear()
            ops.add("flush")
        }

        override fun scheduleVoice(
            sourceStartFrame: Long,
            frameLength: Long,
            timelineStartFrame: Long,
            envelope: PcmMixer.ExponentialEnvelope?,
        ) {
            val voice = Voice(sourceStartFrame, frameLength, timelineStartFrame, envelope, epoch)
            activeVoices.add(voice)
            allVoices.add(voice)
            ops.add("schedule:$timelineStartFrame")
        }

        override fun startRenderer() {
            startCount++
            renderTime = 0.0
            audibleTime = 0.0
            if (failNextStart) {
                failNextStart = false
                ops.add("start-fail")
                throw IllegalStateException("renderer start failed")
            }
            ops.add("start")
        }

        override fun pauseRenderer() {
            pauseCount++
            activeVoices.clear()
            renderTime = 0.0
            audibleTime = 0.0
            ops.add("pause")
        }

        override fun stopRenderer() {
            stopCount++
            activeVoices.clear()
            renderTime = 0.0
            audibleTime = 0.0
            ops.add("stop")
        }

        override fun postAudibleDispatch(atSec: Double, action: () -> Unit) {
            audibleDispatches.add(atSec)
            pendingDispatches.add(atSec to action)
        }

        override fun cancelAudibleDispatches() {
            pendingDispatches.clear()
        }

        val pendingAudibleDispatchCount: Int get() = pendingDispatches.size

        /** Fire host dispatches whose exact timestamp the audible clock has reached. */
        fun fireAudibleDispatches() {
            val due = pendingDispatches.filter { it.first <= audibleTime + 1e-9 }
            pendingDispatches.removeAll(due)
            for ((_, action) in due) action()
        }

        /** Simulate the Handler firing the earliest posted dispatch at wall time. */
        fun fireNextAudibleDispatch() {
            val (_, action) = pendingDispatches.removeAt(0)
            action()
        }
    }

    private class FakeScheduler : Scheduler {
        class Task(
            val dueMs: Long,
            val seq: Long,
            val action: () -> Unit,
        ) {
            var cancelled = false
        }

        var nowMs = 0L
        private var nextSeq = 0L
        private val tasks = ArrayList<Task>()
        val postedDelaysMs = ArrayList<Long>()

        override fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask {
            val task = Task(nowMs + delayMs, nextSeq++, action)
            tasks.add(task)
            postedDelaysMs.add(delayMs)
            return ScheduledTask { task.cancelled = true }
        }

        fun runUntil(targetMs: Long, onClock: (Long) -> Unit) {
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.dueMs <= targetMs }
                    .minWithOrNull(compareBy<Task>({ it.dueMs }, { it.seq }))
                    ?: break
                tasks.remove(next)
                nowMs = next.dueMs
                onClock(nowMs)
                next.action()
            }
            if (targetMs > nowMs) nowMs = targetMs
            onClock(nowMs)
        }

        fun takeNext(): Task? =
            tasks.filter { !it.cancelled }
                .minWithOrNull(compareBy<Task>({ it.dueMs }, { it.seq }))
                ?.also { tasks.remove(it) }
    }

    private sealed class RecordedEvent {
        abstract val audibleSec: Double

        data class BeatEvent(val beatId: Int, override val audibleSec: Double) : RecordedEvent()

        data class JumpEventAt(val jump: JumpEvent, override val audibleSec: Double) : RecordedEvent()
    }

    private class Harness(
        val beats: List<Beat>,
        settings: PlaybackSettings = PlaybackSettings.DEFAULT,
        lyrics: List<LyricLine>? = null,
        sections: List<SongSection>? = null,
        random: Random = Random.Default,
        private val renderLeadSec: Double = 0.0,
    ) {
        val host = FakeHost()
        val scheduler = FakeScheduler()
        val events = ArrayList<RecordedEvent>()
        private var playbackBaseMs = 0L

        val engine = AudioEngine(
            beats = beats,
            host = host,
            scheduler = scheduler,
            callbacks = object : AudioEngine.Callbacks {
                override fun onBeat(beat: Beat) {
                    events.add(RecordedEvent.BeatEvent(beat.id, host.audibleTime))
                }

                override fun onJump(jump: JumpEvent) {
                    events.add(RecordedEvent.JumpEventAt(jump, host.audibleTime))
                }
            },
            lyrics = lyrics,
            sections = sections,
            settings = settings,
            random = random,
        )

        fun play() {
            playbackBaseMs = scheduler.nowMs
            host.renderTime = 0.0
            host.audibleTime = 0.0
            engine.play()
        }

        fun restart() {
            playbackBaseMs = scheduler.nowMs
            engine.restart()
        }

        fun advanceTo(targetMs: Long) {
            scheduler.runUntil(targetMs) { ms ->
                val elapsedSec = (ms - playbackBaseMs).coerceAtLeast(0L) / 1000.0
                host.audibleTime = elapsedSec
                host.renderTime = elapsedSec + if (renderLeadSec > 0.0 && ms > playbackBaseMs) renderLeadSec else 0.0
                host.fireAudibleDispatches()
            }
        }

        fun advanceBy(deltaMs: Long) {
            advanceTo(scheduler.nowMs + deltaMs)
        }

        fun runNextTaskAt(renderTimeSec: Double, audibleTimeSec: Double) {
            val task = scheduler.takeNext() ?: error("no scheduled task")
            scheduler.nowMs = task.dueMs
            host.renderTime = renderTimeSec
            host.audibleTime = audibleTimeSec
            task.action()
        }

        fun beatEvents(): List<RecordedEvent.BeatEvent> =
            events.filterIsInstance<RecordedEvent.BeatEvent>()

        fun jumpEvents(): List<RecordedEvent.JumpEventAt> =
            events.filterIsInstance<RecordedEvent.JumpEventAt>()
    }

    private fun beat(
        id: Int,
        start: Double,
        duration: Double = 0.5,
        candidates: List<Int> = emptyList(),
    ): Beat = Beat(
        id = id,
        start = start,
        duration = duration,
        cluster = 0,
        segment = 0,
        jumpCandidates = candidates,
        quartile = 0,
    )

    private fun standardBeats(count: Int, duration: Double = 0.5): List<Beat> =
        List(count) { beat(it, it * duration, duration) }

    private fun withCandidates(
        beats: List<Beat>,
        index: Int,
        candidates: List<Int>,
    ): List<Beat> = beats.toMutableList().also {
        val b = it[index]
        it[index] = beat(b.id, b.start, b.duration, candidates)
    }

    private fun frames(seconds: Double): Long = framesForSeconds(seconds, RATE)

    // ---- Play / lookahead ---------------------------------------------------

    @Test
    fun playSchedulesBeatZeroImmediatelyBeforeStartingRenderer() {
        val beats = standardBeats(8)
        val h = Harness(beats)
        h.play()

        assertEquals(1, h.host.startCount)
        assertEquals("cancel", h.host.ops.first())
        assertEquals("start", h.host.ops.last())
        val startIndex = h.host.ops.indexOf("start")
        assertTrue(h.host.ops.subList(0, startIndex).any { it == "schedule:0" })
        assertTrue(h.events.isEmpty())

        val first = h.host.activeVoices.first()
        assertEquals(frames(0.0), first.timelineStartFrame)
        assertEquals(frames(beats[0].start), first.sourceStartFrame)
        assertEquals(frames(beats[0].duration), first.frameLength)

        h.advanceBy(5)
        assertEquals(listOf(0), h.beatEvents().map { it.beatId })
    }

    @Test
    fun lookaheadSchedulesOnlyBeatsInsideTwoSecondWindow() {
        val beats = standardBeats(20)
        val h = Harness(beats)
        h.play()
        val times = h.host.activeVoices.map { it.timelineStartFrame }
        // Web parity: strict `< now + 2.0` lookahead schedules 0.0..1.5 now;
        // the 2.0 beat is scheduled on the next wake.
        assertEquals(listOf(0.0, 0.5, 1.0, 1.5).map { frames(it) }, times)
    }

    @Test
    fun wakeCapSchedulesAtMost64BeatsPerWakeWithoutDuplicates() {
        val beats = standardBeats(300, duration = 0.01)
        val h = Harness(beats)
        h.play()
        assertEquals(64, h.host.allVoices.size)
        assertEquals((0 until 64).map { frames(it * 0.01) }, h.host.allVoices.map { it.timelineStartFrame })

        // First wake is clamped to 5 ms; drains the next 64-beat batch.
        h.advanceBy(5)
        assertEquals(128, h.host.allVoices.size)
        val framesList = h.host.allVoices.map { it.timelineStartFrame }
        assertEquals(128, framesList.distinct().size)
        assertEquals((0 until 128).map { frames(it * 0.01) }, framesList)

        h.advanceBy(5)
        assertEquals(192, h.host.allVoices.size)
        val allFrames = h.host.allVoices.map { it.timelineStartFrame }
        assertEquals(192, allFrames.distinct().size)
        assertEquals((0 until 192).map { frames(it * 0.01) }, allFrames)
    }

    @Test
    fun lateWakeSkipsForwardWithoutDuplicatesOrBackfill() {
        val beats = standardBeats(30)
        val h = Harness(beats)
        h.play()
        val initialCount = h.host.allVoices.size
        assertEquals(4, initialCount)

        // Main-thread stall: next tick runs at 3.1 s (render & audible clocks).
        h.runNextTaskAt(renderTimeSec = 3.1, audibleTimeSec = 3.1)

        val newVoices = h.host.allVoices.drop(initialCount)
        assertEquals(
            listOf(3.5, 4.0, 4.5, 5.0).map { frames(it) },
            newVoices.map { it.timelineStartFrame },
        )
        assertEquals(
            listOf(7, 8, 9, 10).map { frames(beats[it].start) },
            newVoices.map { it.sourceStartFrame },
        )
        // Skipped beats 4, 5, and 6 were never scheduled or emitted.
        val allSourceStarts = h.host.allVoices.map { it.sourceStartFrame }
        assertFalse(allSourceStarts.contains(frames(beats[4].start)))
        assertFalse(allSourceStarts.contains(frames(beats[5].start)))
        assertFalse(allSourceStarts.contains(frames(beats[6].start)))
        assertTrue(h.beatEvents().none { it.beatId == 4 || it.beatId == 5 || it.beatId == 6 })
        assertEquals(11, h.engine.currentBeatIndex)
        // No duplicate timeline frames exist.
        assertEquals(
            h.host.allVoices.size,
            h.host.allVoices.map { it.timelineStartFrame }.distinct().size,
        )
    }

    @Test
    fun schedulerWakesOnExactEventTimesNotPollingPeriod() {
        val beats = standardBeats(40)
        val h = Harness(beats)
        h.play()
        assertEquals(listOf(5L), h.scheduler.postedDelaysMs)

        h.advanceTo(5)
        h.advanceTo(500)
        h.advanceTo(1000)
        h.advanceTo(1500)

        // Event-driven wakes fire at exact beat/entry boundaries clamped to
        // 5..500 ms; the 5 ms wakes schedule beats sitting exactly on the
        // strict lookahead boundary.
        assertEquals(
            listOf(5L, 495L, 5L, 495L, 5L, 495L, 5L),
            h.scheduler.postedDelaysMs,
        )
        assertTrue(h.scheduler.postedDelaysMs.all { it in 5L..500L })

        val beatsAt = h.beatEvents().map { it.beatId to it.audibleSec }
        assertEquals(0, beatsAt[0].first)
        assertTrue(beatsAt[0].second <= 0.005 + 1e-9)
        assertEquals(listOf(1 to 0.5, 2 to 1.0, 3 to 1.5), beatsAt.drop(1))
    }

    @Test
    fun audibleCallbacksArePostedAtExactTimestampsAndCancelledOnPauseAndStop() {
        val beats = standardBeats(20)
        val h = Harness(beats)
        h.play()
        // Exact audible dispatch timestamps posted for the immediate 2 s
        // lookahead window (beats 0..1.5 s at 0.5 s spacing).
        assertEquals(
            listOf(0.0, 0.5, 1.0, 1.5),
            h.host.audibleDispatches.take(4),
        )
        assertTrue(h.host.pendingAudibleDispatchCount > 0)

        // Beat 0's audible callback fires on the first tick once audible advances;
        // that tick also schedules beat 4 at 2.0 s with its exact dispatch time.
        h.advanceTo(5)
        assertEquals(listOf(0), h.beatEvents().map { it.beatId })
        val initialPosts = h.host.audibleDispatches.size
        assertEquals(5, initialPosts)

        // At 250 ms audible, beat 1 (posted at 0.5 s) is not delivered yet.
        h.runNextTaskAt(renderTimeSec = 0.25, audibleTimeSec = 0.25)
        h.host.fireAudibleDispatches()
        assertEquals(listOf(0), h.beatEvents().map { it.beatId })
        // Neither an early tick nor beat 0's dispatch may re-post future events.
        assertEquals(initialPosts, h.host.audibleDispatches.size)

        // Device lag: wall clock reaches 500 ms but audible is only 400 ms, so
        // the callback stays pending and is re-posted at the corrected timestamp.
        val postsBeforeLag = h.host.audibleDispatches.size
        h.runNextTaskAt(renderTimeSec = 0.5, audibleTimeSec = 0.4)
        h.host.fireNextAudibleDispatch()
        assertEquals(listOf(0), h.beatEvents().map { it.beatId })
        assertEquals(0.5, h.host.audibleDispatches.last(), 1e-9)
        assertEquals(postsBeforeLag + 1, h.host.audibleDispatches.size)

        // Once the audible clock reaches 0.5 s, beat 1 fires (not before).
        h.host.audibleTime = 0.5
        h.host.fireAudibleDispatches()
        assertEquals(listOf(0, 1), h.beatEvents().map { it.beatId })
        assertEquals(0.5, h.beatEvents()[1].audibleSec, 0.0)

        // Pause cancels all pending exact audible dispatches.
        h.engine.pause()
        assertEquals(0, h.host.pendingAudibleDispatchCount)
        assertFalse(h.engine.isPlaying)

        // Resume re-posts for the resumed beat; stop cancels them too.
        h.play()
        assertTrue(h.host.pendingAudibleDispatchCount > 0)
        h.engine.stop()
        assertEquals(0, h.host.pendingAudibleDispatchCount)
    }

    // ---- Crossfade ----------------------------------------------------------

    @Test
    fun crossfadeSchedulesFadeOutAndFadeInVoicesAndFadeInBeatEventsAtExactTimes() {
        val beats = standardBeats(16)
        val h = Harness(beats)
        h.play()
        h.advanceTo(8600)

        // No lyrics -> effective crossfade is the 1-bar minimum (4 beats).
        assertEquals(4, h.engine.effectiveCrossfadeBeats)
        val fadeStart = 6.0 // beats 0..11 scheduled normally at 0..5.5; boundary at 6.0

        val fadeOutVoices = h.host.allVoices.filter { it.envelope?.startGain == 1.0 }
        assertEquals(4, fadeOutVoices.size)
        assertEquals(
            (12..15).map { frames(beats[it].start) },
            fadeOutVoices.map { it.sourceStartFrame },
        )
        assertEquals(
            listOf(6.0, 6.5, 7.0, 7.5).map { frames(it) },
            fadeOutVoices.map { it.timelineStartFrame },
        )
        val fadeOutEnv = fadeOutVoices.first().envelope!!
        assertEquals(PcmMixer.ExponentialEnvelope(1.0, 0.0001, frames(6.0), frames(8.0)), fadeOutEnv)
        assertTrue(fadeOutVoices.all { it.envelope == fadeOutEnv })

        val fadeInVoices = h.host.allVoices.filter { it.envelope?.startGain == 0.0001 }
        assertEquals(4, fadeInVoices.size)
        assertEquals(
            (0..3).map { frames(beats[it].start) },
            fadeInVoices.map { it.sourceStartFrame },
        )
        assertEquals(
            listOf(6.0, 6.5, 7.0, 7.5).map { frames(it) },
            fadeInVoices.map { it.timelineStartFrame },
        )
        val fadeInEnv = fadeInVoices.first().envelope!!
        // Half the 4-beat fade window = 2 beats = 1.0 s after fade start.
        assertEquals(PcmMixer.ExponentialEnvelope(0.0001, 1.0, frames(6.0), frames(7.0)), fadeInEnv)
        assertTrue(fadeInVoices.all { it.envelope == fadeInEnv })

        // Fade-in beat callbacks fire at their exact audible sound times.
        val fadeInBeats = h.beatEvents().filter { it.audibleSec >= fadeStart - 1e-9 }
        assertEquals(
            listOf(
                RecordedEvent.BeatEvent(0, 6.0),
                RecordedEvent.BeatEvent(1, 6.5),
                RecordedEvent.BeatEvent(2, 7.0),
                RecordedEvent.BeatEvent(3, 7.5),
            ),
            fadeInBeats.take(4),
        )
        assertEquals(fadeStart, fadeInBeats.first().audibleSec, 0.0)

        // Post-fade scheduling resumes at beat 4 starting at fadeInPlayTime 8.0 s.
        val postFade = h.host.allVoices.filter { it.timelineStartFrame >= frames(8.0) }
        assertTrue(postFade.isNotEmpty())
        val firstPost = postFade.first()
        assertEquals(frames(beats[4].start), firstPost.sourceStartFrame)
        assertEquals(frames(8.0), firstPost.timelineStartFrame)
        assertEquals(0, h.jumpEvents().size)
    }

    // ---- Jumps / effective crossfade / stretch cap / fatigue ----------------

    @Test
    fun pendingJumpFiresOnLandingBeatAfterLandingBeatCallbackAndExcludesCrossfadeSuffix() {
        // 30 beats, crossfade 1 bar -> suffix indices 26..29 excluded as landings.
        val beats = withCandidates(standardBeats(30), 10, listOf(28, 2))
        val settings = PlaybackSettings.DEFAULT.copy(
            jumpBackZoneBars = 1.0,
            crossfadeBars = 1.0,
            shortestJumpBars = 2.0,
        )
        val h = Harness(beats, settings = settings, random = ScriptedRandom(0.0, 0.0))
        h.play()

        h.advanceTo(5480)
        assertTrue(h.beatEvents().none { it.beatId == 2 && it.audibleSec > 1.0 })
        assertTrue(h.jumpEvents().isEmpty())

        h.advanceTo(5500)
        // Landing beat 2 is audible at 5.5 s: its beat event precedes the jump.
        val aroundLanding = h.events.filter { it.audibleSec == 5.5 }
        assertEquals(
            listOf(
                RecordedEvent.BeatEvent(2, 5.5),
                RecordedEvent.JumpEventAt(JumpEvent(1, beats[10], beats[2]), 5.5),
            ),
            aroundLanding,
        )
        assertEquals(listOf(2), h.jumpEvents().map { it.jump.to.id })
        assertEquals(1, h.engine.landingFatigueCount(2))
        // The suffix candidate 28 was never scheduled as a landing voice.
        assertTrue(
            h.host.allVoices.none { it.sourceStartFrame == frames(beats[28].start) },
        )
    }

    @Test
    fun stretchRepeatCapStopsEighthJumpToStretchStartAndAccumulatesFatigue() {
        val beats = withCandidates(standardBeats(30), 10, listOf(0))
        val random = ScriptedRandom(*DoubleArray(15) { 0.0 })
        val h = Harness(beats, random = random)
        h.play()
        // Each 11-beat loop is 5.5 s; run past the eighth loop's departure attempt.
        h.advanceTo(46_000)

        // Seven consecutive completed plays of stretch 0..10 jump back to 0;
        // the eighth play hits the Stretch Repeat Cap (policy parity).
        val jumps = h.jumpEvents()
        assertEquals(7, jumps.size)
        assertEquals((1..7).toList(), jumps.map { it.jump.count })
        assertTrue(jumps.all { it.jump.from.id == 10 && it.jump.to.id == 0 })
        // Departure beat 10 scheduled 8 times: 7×(attempt + roulette) + 1 attempt only.
        assertEquals(15, random.drawCount)
        assertTrue(h.beatEvents().any { it.beatId == 11 })
        assertEquals(7, h.engine.landingFatigueCount(0))
    }

    // ---- Hot Loop -----------------------------------------------------------

    @Test
    fun hotLoopRecordsOnlyAudibleIntervalsAndEscapesOnLiveWindowUpdate() {
        // 400 beats * 0.5 s; beats 20..39 jump back to 0, keeping a narrow span.
        val base = standardBeats(400)
        val beats = base.mapIndexed { idx, b ->
            if (idx in 20 until 40) beat(idx, b.start, b.duration, listOf(0)) else b
        }
        val random = ScriptedRandom(*DoubleArray(400) { 0.0 })
        val h = Harness(beats, random = random, renderLeadSec = 1.0)
        h.play()

        // Render clock is 1 s ahead of audible; 58.5 s audible must not be hot.
        h.advanceTo(58_500)
        assertFalse(h.engine.isHotLoop)

        // Live settings update: 3 min -> 1 min window. Audible total is 58.5 s
        // (render clock is already 59.5 s), so still not hot.
        h.engine.setPlaybackSettings(
            PlaybackSettings.DEFAULT.copy(escapeHotLoopAfterMinutes = 1.0),
        )
        assertFalse(h.engine.isHotLoop)
        assertEquals(1.0, h.engine.playbackSettings.escapeHotLoopAfterMinutes, 0.0)

        // Once the audible clock passes 60 s, the rolling window turns hot.
        h.advanceTo(61_200)
        assertTrue(h.engine.isHotLoop)
        // The departure at 62.5 s was already decided in lookahead before hot.
        h.advanceTo(63_500)
        assertEquals(6, h.jumpEvents().size)
        assertEquals(6, h.engine.landingFatigueCount(0))

        // Next departures (beat 20 at 73.0 s, then 21..39) are decided while
        // hot and suppressed, so playback escapes forward without jumping.
        h.advanceTo(90_000)
        assertEquals(6, h.jumpEvents().size)
        assertTrue(h.engine.isHotLoop)
        assertTrue(h.beatEvents().any { it.beatId == 21 && it.audibleSec > 61.2 })
        assertTrue(h.beatEvents().any { it.beatId == 39 && it.audibleSec > 61.2 })
        assertFalse(h.beatEvents().any { it.beatId == 40 && it.audibleSec <= 90.0 && it.audibleSec < 83.0 })
    }

    // ---- Pause / resume / restart / stop ------------------------------------

    @Test
    fun pauseCutsVoicesFlushesAndResumeRewindsToAudibleBeatStart() {
        val beats = standardBeats(20)
        val h = Harness(beats)
        h.play()
        h.advanceTo(1200)
        // Lookahead has scheduled beats ahead of the audible clock.
        assertTrue(h.host.activeVoices.isNotEmpty())
        val eventsBeforePause = h.events.toList()
        assertEquals(listOf(0, 1, 2), h.beatEvents().map { it.beatId })

        h.engine.pause()
        assertFalse(h.engine.isPlaying)
        assertEquals(1, h.host.pauseCount)
        assertEquals(0, h.host.stopCount)
        assertTrue(h.host.activeVoices.isEmpty())
        assertEquals(2, h.engine.currentBeatIndex)

        // No slices or callbacks accrue while paused.
        h.advanceTo(5000)
        assertEquals(eventsBeforePause, h.events)

        // Resume emits the audible beat (beat 2) again from its source start.
        val voicesBeforeResume = h.host.allVoices.size
        h.play()
        assertEquals(2, h.host.startCount)
        val resumed = h.host.allVoices.drop(voicesBeforeResume)
        assertTrue(resumed.isNotEmpty())
        assertEquals(frames(0.0), resumed.first().timelineStartFrame)
        assertEquals(frames(beats[2].start), resumed.first().sourceStartFrame)
        h.advanceBy(5)
        val resumedBeats = h.events.drop(eventsBeforePause.size)
        assertEquals(1, resumedBeats.size)
        assertEquals(RecordedEvent.BeatEvent(2, 0.005), resumedBeats.first())
    }

    @Test
    fun failedRendererStartRollsBackCursorAndRetryResumesFromSameBeat() {
        val beats = standardBeats(20)
        val h = Harness(beats)
        h.play()
        h.advanceTo(1200)
        assertEquals(listOf(0, 1, 2), h.beatEvents().map { it.beatId })
        h.engine.pause()
        assertEquals(2, h.engine.currentBeatIndex)

        h.host.failNextStart = true
        val eventsBeforeFailure = h.events.size
        val failure = try {
            h.play()
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertNotNull(failure)
        assertFalse(h.engine.isPlaying)
        assertEquals(2, h.engine.currentBeatIndex)
        assertTrue(h.host.activeVoices.isEmpty())
        assertEquals(0, h.host.pendingAudibleDispatchCount)
        assertEquals(eventsBeforeFailure, h.events.size)

        // Retry starts from the restored audible beat at a fresh timeline origin.
        val voicesAfterFailure = h.host.allVoices.size
        h.play()
        assertTrue(h.engine.isPlaying)
        val retried = h.host.allVoices.drop(voicesAfterFailure)
        assertTrue(retried.isNotEmpty())
        assertEquals(frames(0.0), retried.first().timelineStartFrame)
        assertEquals(frames(beats[2].start), retried.first().sourceStartFrame)
        h.advanceBy(5)
        val afterRetry = h.events.drop(eventsBeforeFailure)
        assertEquals(1, afterRetry.size)
        assertEquals(RecordedEvent.BeatEvent(2, 0.005), afterRetry.first())
    }

    @Test
    fun restartEmitsZeroJumpResetsStateAndStopReleasesAudio() {
        val beats = withCandidates(standardBeats(30), 10, listOf(2))
        val h = Harness(beats, random = ScriptedRandom(0.0, 0.0))
        h.play()
        h.advanceTo(6000)
        assertEquals(1, h.jumpEvents().size)
        assertEquals(1, h.engine.landingFatigueCount(2))

        h.restart()
        assertEquals(1, h.host.stopCount)
        assertEquals(2, h.host.startCount)
        assertEquals(0, h.engine.landingFatigueCount(2))
        assertTrue(h.engine.isPlaying)

        // Zeroed JumpEvent is emitted synchronously for the counter reset.
        val zeroJump = h.events.last()
        assertTrue(zeroJump is RecordedEvent.JumpEventAt)
        zeroJump as RecordedEvent.JumpEventAt
        assertEquals(JumpEvent(0, beats[0], beats[0]), zeroJump.jump)

        // Restart plays from beat 0 at timeline frame 0.
        val resumedVoices = h.host.activeVoices
        assertEquals(frames(0.0), resumedVoices.first().timelineStartFrame)
        assertEquals(frames(beats[0].start), resumedVoices.first().sourceStartFrame)

        h.advanceBy(5)
        val afterRestart = h.events.last()
        assertTrue(afterRestart is RecordedEvent.BeatEvent)
        afterRestart as RecordedEvent.BeatEvent
        assertEquals(0, afterRestart.beatId)
        // Zeroed JumpEvent was emitted before the beat-0 audible callback.
        assertTrue(h.events[h.events.size - 2] === zeroJump)

        h.engine.stop()
        assertFalse(h.engine.isPlaying)
        assertEquals(2, h.host.stopCount)
        assertTrue(h.host.activeVoices.isEmpty())
        assertEquals(0, h.engine.currentBeatIndex)
        assertEquals(0, h.engine.landingFatigueCount(2))
        val eventsAfterStop = h.events.size
        h.advanceTo(h.scheduler.nowMs + 1000)
        assertEquals(eventsAfterStop, h.events.size)
    }

    // ---- Live settings ------------------------------------------------------

    @Test
    fun setPlaybackSettingsClampsAndRecomputesEffectiveCrossfadeAndJumpDistanceLive() {
        // Lyrics align a line at 10.0 s (beat 20 of 40 half-second beats).
        val beats = standardBeats(40)
        val lyrics = listOf(LyricLine(10.0, "a"), LyricLine(100.0, "b"))
        val h = Harness(beats, lyrics = lyrics)
        assertEquals(20, h.engine.effectiveCrossfadeBeats)

        h.engine.setPlaybackSettings(PlaybackSettings.DEFAULT.copy(crossfadeBars = 1.0))
        assertEquals(4, h.engine.effectiveCrossfadeBeats)
        assertEquals(1.0, h.engine.playbackSettings.crossfadeBars, 0.0)

        h.engine.setPlaybackSettings(
            PlaybackSettings.DEFAULT.copy(
                crossfadeBars = 5.0,
                remixLevel = 9.0,
                shortestJumpBars = 99.0,
                jumpBackZoneBars = 99.0,
                jumpBackZoneLevel = -1.0,
                escapeHotLoopAfterMinutes = 99.0,
            ),
        )
        val clamped = h.engine.playbackSettings
        assertEquals(0.85, clamped.remixLevel, 0.0)
        assertEquals(4.0, clamped.shortestJumpBars, 0.0)
        assertEquals(5.0, clamped.crossfadeBars, 0.0)
        assertEquals(16.0, clamped.jumpBackZoneBars, 0.0)
        assertEquals(0.0, clamped.jumpBackZoneLevel, 0.0)
        assertEquals(10.0, clamped.escapeHotLoopAfterMinutes, 0.0)
        assertEquals(20, h.engine.effectiveCrossfadeBeats)

        // Live shortest-jump update: beat 10 -> beat 2 distance 8 is valid by
        // default (2 bars), but 3 bars = 12 beats suppresses the jump.
        val jumpBeats = withCandidates(standardBeats(30), 10, listOf(2))
        val jumpH = Harness(
            jumpBeats,
            settings = PlaybackSettings.DEFAULT.copy(jumpBackZoneBars = 1.0, crossfadeBars = 1.0),
            random = ScriptedRandom(0.0),
        )
        jumpH.engine.setPlaybackSettings(
            PlaybackSettings.DEFAULT.copy(
                shortestJumpBars = 3.0,
                jumpBackZoneBars = 1.0,
                crossfadeBars = 1.0,
            ),
        )
        jumpH.play()
        jumpH.advanceTo(6000)
        assertTrue(jumpH.jumpEvents().isEmpty())
        assertTrue(jumpH.beatEvents().any { it.beatId == 3 })
    }

    @Test
    fun setPlaybackSettingsLiveUpdatesJumpBackZoneLevel() {
        // Only beat 25 has a jump candidate; with crossfade 1 bar (suffix 26..29)
        // beat 25 is just outside a 1-bar zone and inside an 8-bar zone.
        val beats = withCandidates(standardBeats(30), 25, listOf(2))
        val outside = Harness(
            beats,
            settings = PlaybackSettings.DEFAULT.copy(
                remixLevel = 0.15,
                jumpBackZoneBars = 1.0,
                jumpBackZoneLevel = 0.9,
                crossfadeBars = 1.0,
                shortestJumpBars = 2.0,
            ),
            random = ScriptedRandom(0.5, 0.0),
        )
        outside.play()
        outside.advanceTo(13_500)
        assertTrue(outside.beatEvents().any { it.beatId == 25 })
        // Outside the zone the attempt draws against remixLevel 0.15: 0.5 fails.
        assertTrue(outside.jumpEvents().isEmpty())

        val inside = Harness(
            beats,
            settings = PlaybackSettings.DEFAULT.copy(
                remixLevel = 0.15,
                jumpBackZoneBars = 1.0,
                jumpBackZoneLevel = 0.9,
                crossfadeBars = 1.0,
                shortestJumpBars = 2.0,
            ),
            random = ScriptedRandom(0.5, 0.0),
        )
        inside.play()
        // Live update before beat 25 enters the 2 s lookahead (starts at 12.5 s).
        inside.advanceTo(10_000)
        inside.engine.setPlaybackSettings(
            PlaybackSettings.DEFAULT.copy(
                remixLevel = 0.15,
                jumpBackZoneBars = 8.0,
                jumpBackZoneLevel = 0.9,
                crossfadeBars = 1.0,
                shortestJumpBars = 2.0,
            ),
        )
        inside.advanceTo(13_500)
        assertTrue(inside.beatEvents().any { it.beatId == 25 })
        // Inside the zone the attempt draws against jumpBackZoneLevel 0.9:
        // 0.5 succeeds and the roulette draw 0.0 lands on beat 2.
        assertEquals(listOf(2), inside.jumpEvents().map { it.jump.to.id })
    }

    private companion object {
        const val RATE = 48_000
    }
}
