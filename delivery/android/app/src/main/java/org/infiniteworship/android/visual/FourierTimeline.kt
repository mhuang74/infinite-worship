package org.infiniteworship.android.visual

/**
 * Pure cadence for the Fourier visualizer (v3 §5 / OpenDesign tick +
 * advanceChorus). No Android imports so JVM tests exercise every timing rule.
 */
class FourierTimeline {

    var charCount: Int = 0
        private set
    var charIndex: Int = 0
        private set
    var theta: Double = 0.0
        private set
    var holdRemaining: Double = 0.0
        private set
    var playing: Boolean = false
        private set
    var speed: Double = DEFAULT_SPEED
        private set
    var traceVersion: Int = 0
        private set

    /** Replace the trace (song change/initial load) and reset cadence/trace state. */
    fun setCharacterCount(count: Int) {
        charCount = count.coerceAtLeast(0)
        charIndex = 0
        theta = 0.0
        holdRemaining = 0.0
        traceVersion += 1
    }

    fun setPlaying(value: Boolean) {
        playing = value
    }

    /** Speed changes never reset theta, hold, or the trace. */
    fun setSpeed(value: Double) {
        speed = if (value.isFinite()) {
            value.coerceIn(MIN_SPEED, MAX_SPEED)
        } else {
            DEFAULT_SPEED
        }
    }

    /** Strip click: jump to the chosen character and clear its trace. */
    fun seekCharacter(index: Int) {
        if (charCount <= 0) {
            charIndex = 0
        } else {
            charIndex = ((index % charCount) + charCount) % charCount
        }
        theta = 0.0
        holdRemaining = 0.0
        traceVersion += 1
    }

    /** Restart/song-reset cadence; playback state and speed are preserved. */
    fun restart() {
        charIndex = 0
        theta = 0.0
        holdRemaining = 0.0
        traceVersion += 1
    }

    /** Clear trace points without touching character or theta. */
    fun clearTrace() {
        traceVersion += 1
    }

    /**
     * Hold completion: advance to the next character, or reset in place for a
     * single/empty character list. Always clears the trace.
     */
    fun advanceCharacter() {
        if (charCount > 1) {
            charIndex = (charIndex + 1) % charCount
        } else {
            charIndex = 0
        }
        theta = 0.0
        holdRemaining = 0.0
        traceVersion += 1
    }

    /**
     * Advance cadence by [dtSeconds]. Pause freezes theta and hold; frame dt
     * is clamped to [0, 0.05] s and non-finite values advance nothing.
     */
    fun tick(dtSeconds: Double) {
        if (!playing) return
        val dt = when {
            !dtSeconds.isFinite() || dtSeconds <= 0.0 -> return
            dtSeconds > MAX_FRAME_DT -> MAX_FRAME_DT
            else -> dtSeconds
        }
        if (holdRemaining > 0.0) {
            holdRemaining -= dt
            if (holdRemaining <= 0.0) {
                holdRemaining = 0.0
                advanceCharacter()
            }
            return
        }
        theta += dt * (FourierMath.TAU / LOOP_SECONDS) * speed
        if (theta >= FourierMath.TAU) {
            theta = FourierMath.TAU - 0.0001
            holdRemaining = HOLD_SECONDS
        }
    }

    /** Audible beat callbacks intentionally never mutate the timeline. */
    fun onBeat() = Unit

    /** Remix jump callbacks intentionally never mutate the timeline. */
    fun onJump() = Unit

    companion object {
        const val MIN_SPEED: Double = 0.1
        const val MAX_SPEED: Double = 3.0
        const val DEFAULT_SPEED: Double = 1.0
        const val MAX_FRAME_DT: Double = 0.05
        const val LOOP_SECONDS: Double = FourierCharacter.LOOP_SECONDS
        const val HOLD_SECONDS: Double = FourierCharacter.HOLD_SECONDS
    }
}
