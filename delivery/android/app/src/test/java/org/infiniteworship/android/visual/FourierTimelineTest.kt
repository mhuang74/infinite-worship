package org.infiniteworship.android.visual

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM acceptance tests for issue #90 timeline cadence, speed/K clamping,
 * and trace cap math. No Android framework imports.
 */
class FourierTimelineTest {

    private fun tickFor(timeline: FourierTimeline, seconds: Double, step: Double = 0.01) {
        var remaining = seconds
        while (remaining > 0.0) {
            val dt = minOf(step, remaining)
            timeline.tick(dt)
            remaining -= dt
        }
    }

    @Test
    fun defaultsMatchContract() {
        val timeline = FourierTimeline()
        assertEquals(1.0, timeline.speed, 0.0)
        assertFalse(timeline.playing)
        assertEquals(0.0, timeline.theta, 0.0)
        assertEquals(0.0, timeline.holdRemaining, 0.0)
        assertEquals(1.15, FourierTimeline.HOLD_SECONDS, 0.0)
        assertEquals(10.0, FourierTimeline.LOOP_SECONDS, 0.0)
    }

    @Test
    fun completesCharacterAtTenSecondsAtOneX() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(3)
        timeline.setPlaying(true)

        tickFor(timeline, 9.99)
        assertEquals(0, timeline.charIndex)
        assertTrue(timeline.theta > 6.2 && timeline.theta < FourierMath.TAU)

        tickFor(timeline, 0.02)
        assertEquals(0, timeline.charIndex)
        assertEquals(FourierMath.TAU - 0.0001, timeline.theta, 1e-9)
        assertEquals(1.15, timeline.holdRemaining, 0.0)
    }

    @Test
    fun holdIsWallTimeAndUnaffectedBySpeed() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(2)
        timeline.setSpeed(3.0)
        timeline.setPlaying(true)

        tickFor(timeline, 10.0 / 3.0)
        assertEquals(1.15, timeline.holdRemaining, 0.001)

        tickFor(timeline, 0.5)
        assertEquals(0, timeline.charIndex)
        assertEquals(0.65, timeline.holdRemaining, 0.001)

        tickFor(timeline, 0.65)
        assertEquals(1, timeline.charIndex)
        assertEquals(0.0, timeline.holdRemaining, 0.0)
        assertEquals(0.0, timeline.theta, 0.0)
    }

    @Test
    fun threeXCompletesAtTenThirdsPlusHold() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(2)
        timeline.setSpeed(3.0)
        timeline.setPlaying(true)

        tickFor(timeline, 10.0 / 3.0 - 0.02)
        assertEquals(0.0, timeline.holdRemaining, 0.0)
        // Crossing TAU sets the fixed 1.15 s hold; then the hold elapses and advances.
        tickFor(timeline, 0.03)
        assertEquals(1.15, timeline.holdRemaining, 0.02)
        tickFor(timeline, 1.15)
        assertEquals(1, timeline.charIndex)
    }

    @Test
    fun pauseFreezesThetaAndHoldAndResumeContinues() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(2)
        timeline.setPlaying(true)
        tickFor(timeline, 2.0)
        val pausedTheta = timeline.theta

        timeline.setPlaying(false)
        tickFor(timeline, 5.0)
        assertEquals(pausedTheta, timeline.theta, 0.0)
        assertEquals(0.0, timeline.holdRemaining, 0.0)

        timeline.setPlaying(true)
        tickFor(timeline, 1.0)
        assertEquals(pausedTheta + FourierMath.TAU / 10.0, timeline.theta, 1e-9)

        // Pause during hold also freezes hold remaining.
        tickFor(timeline, 7.02)
        assertTrue(timeline.holdRemaining > 0.0)
        timeline.setPlaying(false)
        val pausedHold = timeline.holdRemaining
        tickFor(timeline, 3.0)
        assertEquals(pausedHold, timeline.holdRemaining, 0.0)
    }

    @Test
    fun singleCharacterResetsInPlace() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(1)
        timeline.setPlaying(true)
        val beforeTrace = timeline.traceVersion
        tickFor(timeline, 10.01)
        assertEquals(0, timeline.charIndex)
        assertTrue(timeline.holdRemaining > 0.0)
        tickFor(timeline, 1.15)
        assertEquals(0, timeline.charIndex)
        assertEquals(0.0, timeline.theta, 0.0)
        assertEquals(0.0, timeline.holdRemaining, 0.0)
        assertTrue(timeline.traceVersion > beforeTrace)
    }

    @Test
    fun stripJumpResetsThetaHoldAndTrace() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(4)
        timeline.setPlaying(true)
        tickFor(timeline, 3.0)
        val version = timeline.traceVersion

        timeline.seekCharacter(3)
        assertEquals(3, timeline.charIndex)
        assertEquals(0.0, timeline.theta, 0.0)
        assertEquals(0.0, timeline.holdRemaining, 0.0)
        assertEquals(version + 1, timeline.traceVersion)

        timeline.seekCharacter(99)
        assertEquals(3, timeline.charIndex)
        timeline.seekCharacter(-1)
        assertEquals(3, timeline.charIndex)
    }

    @Test
    fun restartAndSongResetClearCadenceAndTraceButKeepSpeedAndPlayState() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(3)
        timeline.setSpeed(2.5)
        timeline.setPlaying(true)
        tickFor(timeline, 4.0)
        timeline.seekCharacter(2)
        val version = timeline.traceVersion

        timeline.restart()
        assertEquals(0, timeline.charIndex)
        assertEquals(0.0, timeline.theta, 0.0)
        assertEquals(0.0, timeline.holdRemaining, 0.0)
        assertEquals(version + 1, timeline.traceVersion)
        assertEquals(2.5, timeline.speed, 0.0)
        assertTrue(timeline.playing)

        timeline.setCharacterCount(5)
        assertEquals(5, timeline.charCount)
        assertEquals(0, timeline.charIndex)
        assertEquals(version + 2, timeline.traceVersion)
        assertEquals(2.5, timeline.speed, 0.0)
        assertTrue(timeline.playing)
    }

    @Test
    fun speedChangeDoesNotReset() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(2)
        timeline.setPlaying(true)
        tickFor(timeline, 2.0)
        val theta = timeline.theta
        timeline.setSpeed(2.0)
        assertEquals(theta, timeline.theta, 0.0)
        assertEquals(0, timeline.charIndex)
    }

    @Test
    fun beatAndJumpDoNotMutateTimeline() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(2)
        timeline.setPlaying(true)
        tickFor(timeline, 1.0)
        val before = listOf(timeline.charIndex, timeline.theta, timeline.holdRemaining, timeline.traceVersion)
        timeline.onBeat()
        timeline.onJump()
        assertEquals(before, listOf(timeline.charIndex, timeline.theta, timeline.holdRemaining, timeline.traceVersion))
    }

    @Test
    fun speedAndKClamp() {
        val timeline = FourierTimeline()
        timeline.setSpeed(0.0)
        assertEquals(0.1, timeline.speed, 0.0)
        timeline.setSpeed(-5.0)
        assertEquals(0.1, timeline.speed, 0.0)
        timeline.setSpeed(99.0)
        assertEquals(3.0, timeline.speed, 0.0)
        timeline.setSpeed(Double.NaN)
        assertEquals(1.0, timeline.speed, 0.0)
        timeline.setSpeed(Double.POSITIVE_INFINITY)
        assertEquals(1.0, timeline.speed, 0.0)

        assertEquals(1, VisualSettings.clampActiveK(0))
        assertEquals(1, VisualSettings.clampActiveK(-3))
        assertEquals(512, VisualSettings.clampActiveK(999))
        assertEquals(360, VisualSettings.clampActiveK(360))
        assertEquals(1, VisualSettings(activeK = -1, speed = 1.0).normalized().activeK)
        assertEquals(3.0, VisualSettings(activeK = 360, speed = 42.0).normalized().speed, 0.0)
        assertEquals(0.1, VisualSettings(activeK = 360, speed = 0.01).normalized().speed, 0.0)
    }

    @Test
    fun frameDeltaIsClampedToFiftyMilliseconds() {
        val timeline = FourierTimeline()
        timeline.setCharacterCount(2)
        timeline.setPlaying(true)
        timeline.tick(10.0)
        assertEquals(0.05 * (FourierMath.TAU / 10.0), timeline.theta, 1e-12)
        val after = timeline.theta
        timeline.tick(-1.0)
        timeline.tick(Double.NaN)
        assertEquals(after, timeline.theta, 0.0)
    }

    @Test
    fun traceRingBufferCapsAtTwentyThousandAndPreservesNewestOrder() {
        val buffer = TraceRingBuffer(FourierCharacter.MAX_POINTS)
        assertEquals(20000, buffer.capacity)
        for (i in 0 until 25000) {
            buffer.append(i.toFloat(), (i * 2).toFloat(), 1.0f, i % 7 == 0)
        }
        assertEquals(20000, buffer.size)
        assertEquals(5000f, buffer.xAt(0), 0.0f)
        assertEquals(10000f, buffer.yAt(0), 0.0f)
        // 5000 == 5000 % 7? 5000 = 7*714 + 2, so not a jump; 4999 is 7*714+1, 4998=7*714.
        assertTrue(buffer.jumpAt(0) == (5000 % 7 == 0))
        assertEquals(24999f, buffer.xAt(buffer.size - 1), 0.0f)
        assertEquals(49998f, buffer.yAt(buffer.size - 1), 0.0f)
        assertTrue(buffer.jumpAt(buffer.size - 1) == (24999 % 7 == 0))

        buffer.clear()
        assertEquals(0, buffer.size)
        buffer.append(1f, 2f, 3f, false)
        assertEquals(1, buffer.size)
        assertEquals(1f, buffer.xAt(0), 0.0f)
        assertFalse(buffer.jumpAt(0))
    }
}
