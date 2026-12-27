package org.infiniteworship.android.audio

import android.os.Handler
import android.os.Looper
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.SongSection

/**
 * Android runner seam around the pure-Kotlin remix [AudioEngine] (#92): owns
 * the file-backed [PcmMixer], [AudioTrackRenderer], [AndroidAudioHost], and a
 * main-thread [HandlerScheduler], and maps renderer failures to
 * [Callbacks.onError].
 */
class AudioEngineRunner(
    sampleRate: Int,
    private val source: PcmSource,
    beats: List<Beat>,
    lyrics: List<LyricLine>?,
    sections: List<SongSection>?,
    timelineOffsetSec: Double,
    initialSettings: PlaybackSettings,
    private val callbacks: Callbacks,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {

    interface Callbacks {
        fun onBeat(beat: Beat)
        fun onJump(jump: JumpEvent)
        fun onError(throwable: Throwable)
    }

    private val mixer = PcmMixer(sampleRate)
    private val renderer: AudioTrackRenderer = AudioTrackRenderer(sampleRate) { error ->
        handler.post {
            if (!closed) {
                try {
                    engine.stop()
                } catch (_: Throwable) {
                }
                callbacks.onError(error)
            }
        }
    }
    private val host: AudioHost = AndroidAudioHost(source, mixer, renderer, handler)
    private val scheduler: Scheduler = HandlerScheduler(handler)
    private val engineCallbacks = object : AudioEngine.Callbacks {
        override fun onBeat(beat: Beat) = callbacks.onBeat(beat)
        override fun onJump(jump: JumpEvent) = callbacks.onJump(jump)
    }
    private val engine: AudioEngine = AudioEngine(
        beats = beats,
        host = host,
        scheduler = scheduler,
        callbacks = engineCallbacks,
        lyrics = lyrics,
        sections = sections,
        settings = initialSettings,
        timelineOffsetSec = timelineOffsetSec,
    )
    private var closed = false

    fun play() {
        if (!closed) engine.play()
    }

    fun pause() {
        if (!closed) engine.pause()
    }

    fun stop() {
        if (!closed) engine.stop()
    }

    fun restart() {
        if (!closed) engine.restart()
    }

    fun setPlaybackSettings(settings: PlaybackSettings) {
        if (!closed) engine.setPlaybackSettings(settings)
    }

    /** Stop the engine/renderer and close the PCM source. Idempotent. */
    fun close() {
        if (closed) return
        closed = true
        try {
            engine.stop()
        } catch (_: Throwable) {
        }
        try {
            renderer.stop()
        } catch (_: Throwable) {
        }
        try {
            mixer.flush()
        } catch (_: Throwable) {
        }
        try {
            source.close()
        } catch (_: Throwable) {
        }
    }
}
