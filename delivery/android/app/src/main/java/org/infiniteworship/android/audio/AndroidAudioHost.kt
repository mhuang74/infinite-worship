package org.infiniteworship.android.audio

import android.os.Handler
import android.os.Looper
import kotlin.math.ceil

/**
 * Production [AudioHost] (v3 §2): schedules source slices on the file-backed
 * [PcmMixer] and drives the streaming [AudioTrackRenderer]. The renderer's
 * `renderSec()` / `audibleSec()` provide the scheduling and audible clocks.
 */
class AndroidAudioHost(
    private val source: PcmSource,
    private val mixer: PcmMixer,
    private val renderer: AudioTrackRenderer,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) : AudioHost {

    private val audibleLock = Any()
    private val pendingAudibleDispatches = ArrayList<Runnable>()

    override val sampleRate: Int get() = mixer.sampleRate

    override fun renderSec(): Double = renderer.renderSec()

    override fun audibleSec(): Double = renderer.audibleSec()

    override fun cancelVoices() {
        mixer.newEpoch()
    }

    override fun flushVoices() {
        mixer.flush()
    }

    override fun scheduleVoice(
        sourceStartFrame: Long,
        frameLength: Long,
        timelineStartFrame: Long,
        envelope: PcmMixer.ExponentialEnvelope?,
    ) {
        mixer.scheduleVoice(
            source = source,
            sourceStartFrame = sourceStartFrame,
            frameLength = frameLength,
            timelineStartFrame = timelineStartFrame,
            envelope = envelope,
        )
    }

    override fun startRenderer() {
        renderer.start(mixer)
    }

    override fun pauseRenderer() {
        renderer.pause()
    }

    override fun stopRenderer() {
        renderer.stop()
    }

    override fun postAudibleDispatch(atSec: Double, action: () -> Unit) {
        val now = renderer.audibleSec()
        val delayMs = ceil(maxOf(0.0, (atSec - now) * 1000.0) - 1e-6)
            .toLong()
            .coerceAtLeast(0L)
        val runnable = object : Runnable {
            override fun run() {
                synchronized(audibleLock) { pendingAudibleDispatches.remove(this) }
                action()
            }
        }
        synchronized(audibleLock) { pendingAudibleDispatches.add(runnable) }
        mainHandler.postDelayed(runnable, delayMs)
    }

    override fun cancelAudibleDispatches() {
        val pending: List<Runnable>
        synchronized(audibleLock) {
            pending = ArrayList(pendingAudibleDispatches)
            pendingAudibleDispatches.clear()
        }
        for (runnable in pending) {
            mainHandler.removeCallbacks(runnable)
        }
    }
}

/** Main-thread [Scheduler] backed by [Handler]. */
class HandlerScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : Scheduler {

    override fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs)
        return ScheduledTask { handler.removeCallbacks(runnable) }
    }
}
