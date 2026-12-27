package org.infiniteworship.android.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState as SessionPlaybackState
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.infiniteworship.android.MainActivity
import org.infiniteworship.android.R
import org.infiniteworship.android.data.SongParser
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.PlaybackState
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.policy.clampPlaybackSettings
import org.infiniteworship.android.policy.normalizePlaybackSections
import org.infiniteworship.android.policy.parseLrc
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Started foreground playback service (issue #91): owns PCM decoding, the
 * remix AudioEngine runner (issue #92), media notification, framework
 * MediaSession, audio focus/headset pause handling,
 * and the `iw:playback` partial wake lock held only while PLAYING.
 */
class PlaybackService : Service() {

    interface Listener {
        fun onStateChanged(state: PlaybackState)
        fun onBeat(beat: Beat)
        fun onJump(jump: JumpEvent)
        fun onError(message: String)
    }

    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    private lateinit var ioExecutor: ExecutorService
    private lateinit var pcmDir: File
    private lateinit var decoder: PcmDecoder
    private lateinit var session: MediaSession
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null

    private var state: PlaybackState = PlaybackState()
    private var playback: AudioEngineRunner? = null
    private var currentSource: PcmSource? = null
    @Volatile
    private var currentPcmFile: File? = null
    private var currentSong: Song? = null
    private var currentBeats: List<Beat> = emptyList()
    private var currentLyrics: List<LyricLine>? = null
    private var currentSettings: PlaybackSettings = PlaybackSettings.DEFAULT

    private var activityBound = false
    private var isForeground = false
    private var destroyed = false
    private var loading = false
    private var pendingAutoplay = false
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var noisyReceiverRegistered = false

    private val loadToken = java.util.concurrent.atomic.AtomicLong(0L)
    private var currentLoadCancel: AtomicBoolean? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                hasAudioFocus = false
                pause()
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                Log.i(TAG, "state=PAUSED reason=becoming_noisy")
                pause()
            }
        }
    }

    private val runnerCallbacks = object : AudioEngineRunner.Callbacks {
        override fun onBeat(beat: Beat) {
            onMain {
                if (destroyed) return@onMain
                state = state.copy(currentBeat = beat)
                Log.i(TAG, "beat id=${beat.id} start=${beat.start}")
                listeners.forEach { it.onBeat(beat) }
            }
        }

        override fun onJump(jump: JumpEvent) {
            onMain {
                if (destroyed) return@onMain
                Log.i(TAG, "jump count=${jump.count} from=${jump.from.id} to=${jump.to.id}")
                listeners.forEach { it.onJump(jump) }
            }
        }

        override fun onError(throwable: Throwable) {
            onMain {
                handleError("Audio error: ${throwable.message ?: throwable.javaClass.simpleName}", throwable)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        pcmDir = File(applicationContext.cacheDir, "pcm")
        ioExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "iw-service-io").apply { isDaemon = true }
        }
        decoder = PcmDecoder(pcmDir)
        notificationManager = getSystemService(NotificationManager::class.java)
        audioManager = getSystemService(AudioManager::class.java)
        currentSettings = PlaybackSettingsStore.load(this)
        createNotificationChannel()
        session = MediaSession(this, SESSION_TAG).apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = play()
                    override fun onPause() = pause()
                    override fun onStop() = stop()
                },
                mainHandler,
            )
        }
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
        registerNoisyReceiver()
        ioExecutor.execute {
            try {
                decoder.ensureCacheDir()
                PcmDecoder.sweepStale(pcmDir)
            } catch (e: Exception) {
                Log.w(TAG, "PCM cache sweep failed", e)
            }
        }
        updateSessionState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Must call startForeground immediately for a startForegroundService request,
        // before starting any engine work.
        startForegroundImmediately()
        when (intent.action) {
            ACTION_PLAY -> {
                // Start foreground first (above), then route through play() so
                // audio focus is requested before resuming and missing-song
                // requests surface as a visible error instead of a silent
                // foreground service.
                play()
            }
            ACTION_PAUSE -> pause()
            ACTION_STOP -> stop()
            ACTION_RESTART -> restart()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        activityBound = true
        return binder
    }

    override fun onRebind(intent: Intent?) {
        activityBound = true
        super.onRebind(intent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        activityBound = false
        if (state.status != PlaybackStatus.PLAYING) {
            stopForegroundAndSelfIfUnbound()
        }
        return true
    }

    override fun onDestroy() {
        destroyed = true
        currentLoadCancel?.set(true)
        loadToken.incrementAndGet()
        cancelPendingLoad()
        try {
            playback?.close()
        } catch (_: Throwable) {
        }
        playback = null
        try {
            currentSource?.close()
        } catch (_: Throwable) {
        }
        currentSource = null
        releaseWakeLock()
        abandonAudioFocus()
        unregisterNoisyReceiver()
        try {
            session.isActive = false
            session.release()
        } catch (_: Throwable) {
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        isForeground = false
        ioExecutor.shutdownNow()
        listeners.clear()
        super.onDestroy()
    }

    // ---- Public binder/lifecycle API (main-thread safe) --------------------

    fun addListener(listener: Listener) = onMain { listeners.add(listener) }

    fun removeListener(listener: Listener) = onMain { listeners.remove(listener) }

    fun currentState(): PlaybackState = state

    /**
     * Load a Song's local audio + analysis (and optional lyrics) off the
     * main thread. Keeps the previous source open for rollback on failure;
     * only swaps and prunes the old PCM cache after a successful decode.
     */
    fun loadSong(song: Song, autoplay: Boolean = false) = onMain {
        if (destroyed) return@onMain
        if (state.status == PlaybackStatus.PLAYING) {
            cancelRunnerForLoad()
        }
        currentLoadCancel?.set(true)
        val cancel = AtomicBoolean(false)
        currentLoadCancel = cancel
        val token = loadToken.incrementAndGet()
        loading = true
        pendingAutoplay = autoplay
        updateState(
            PlaybackState(status = PlaybackStatus.LOADING, song = song, currentBeat = null, error = null),
            logState = true,
        )
        updateSessionAndNotification()
        ioExecutor.execute { performLoad(song, token, cancel) }
    }

    fun play() = onMain {
        if (destroyed) return@onMain
        if (loading || state.status == PlaybackStatus.LOADING) {
            pendingAutoplay = true
            return@onMain
        }
        if (state.status == PlaybackStatus.PLAYING) return@onMain
        val runner = playback
        if (runner == null) {
            handleError("No song loaded", null)
            return@onMain
        }
        if (!requestAudioFocus()) {
            handleError("Audio focus denied", null)
            return@onMain
        }
        if (!isForeground) {
            startForegroundService(Intent(this, PlaybackService::class.java).setAction(ACTION_PLAY))
            return@onMain
        }
        beginPlayback()
    }

    fun pause() = onMain {
        if (destroyed) return@onMain
        pendingAutoplay = false
        val runner = playback
        val wasPlaying = state.status == PlaybackStatus.PLAYING
        runner?.pause()
        abandonAudioFocus()
        releaseWakeLock()
        if (wasPlaying || state.status == PlaybackStatus.ERROR || state.status == PlaybackStatus.LOADING) {
            loading = false
            currentLoadCancel?.set(true)
            if (state.status == PlaybackStatus.LOADING) {
                // Loading was cancelled before a runner existed; go IDLE so the
                // next Play reloads the seed/Song instead of stranding PAUSED
                // with no playback.
                updateState(PlaybackState(), logState = true)
            } else {
                updateState(state.copy(status = PlaybackStatus.PAUSED), logState = true)
            }
            updateSessionAndNotification()
            if (!activityBound) stopForegroundAndSelfIfUnbound()
        } else {
            if (!activityBound) stopForegroundAndSelfIfUnbound()
        }
    }

    fun stop() = onMain {
        if (destroyed) return@onMain
        pendingAutoplay = false
        loading = false
        currentLoadCancel?.set(true)
        loadToken.incrementAndGet()
        try {
            playback?.close()
        } catch (_: Throwable) {
        }
        playback = null
        try {
            currentSource?.close()
        } catch (_: Throwable) {
        }
        currentSource = null
        currentPcmFile = null
        currentSong = null
        currentBeats = emptyList()
        currentLyrics = null
        releaseWakeLock()
        abandonAudioFocus()
        updateState(PlaybackState(), logState = true)
        updateSessionState()
        removeForeground()
        stopSelf()
    }

    fun restart() = onMain {
        if (destroyed) return@onMain
        if (playback == null || loading) {
            handleError("No song loaded", null)
            return@onMain
        }
        if (!requestAudioFocus()) {
            handleError("Audio focus denied", null)
            return@onMain
        }
        if (!isForeground) {
            startForegroundService(Intent(this, PlaybackService::class.java).setAction(ACTION_RESTART))
            return@onMain
        }
        beginRestart()
    }

    fun setPlaybackSettings(settings: PlaybackSettings) = onMain {
        val clamped = clampPlaybackSettings(settings)
        currentSettings = clamped
        playback?.setPlaybackSettings(clamped)
        Log.i(
            TAG,
            "settings remix=${clamped.remixLevel} shortest=${clamped.shortestJumpBars} " +
                "crossfade=${clamped.crossfadeBars} jumpBackZone=${clamped.jumpBackZoneBars} " +
                "jumpBackZoneLevel=${clamped.jumpBackZoneLevel} " +
                "escapeHotLoopAfterMinutes=${clamped.escapeHotLoopAfterMinutes}",
        )
    }

    // ---- Load/decode -------------------------------------------------------

    private fun performLoad(song: Song, token: Long, cancel: AtomicBoolean) {
        var newSource: FilePcmSource? = null
        var decodedFile: File? = null
        try {
            if (cancel.get() || loadToken.get() != token) throw PcmDecodeCancelledException()
            val analysisFile = resolveRequiredLocalUrl(song.analysisUrl, "analysis")
            val audioFile = resolveRequiredLocalUrl(song.audioUrl, "audio")
            val analysisText = analysisFile.readText(Charsets.UTF_8)
            val beats = SongParser.parseAnalysis(analysisText)
            val lyrics: List<LyricLine>? = try {
                val lyricsPath = song.lyricsUrl
                if (lyricsPath.isNullOrBlank()) {
                    null
                } else {
                    val file = resolveRequiredLocalUrl(lyricsPath, "lyrics")
                    parseLrc(file.readText(Charsets.UTF_8))
                }
            } catch (_: Exception) {
                null
            }
            if (cancel.get() || loadToken.get() != token) throw PcmDecodeCancelledException()
            val hash = contentHashFor(song)
            val decoded = decoder.decode(audioFile, hash) { cancel.get() || loadToken.get() != token }
            decodedFile = decoded.file
            if (cancel.get() || loadToken.get() != token) throw PcmDecodeCancelledException()
            val source = FilePcmSource(decoded.file, decoded.sampleRate)
            newSource = source
            val timelineOffsetSec = computeTimelineOffset(lyrics, song.sections, source)
            if (cancel.get() || loadToken.get() != token) throw PcmDecodeCancelledException()
            mainHandler.post {
                if (destroyed || token != loadToken.get()) {
                    try {
                        source.close()
                    } catch (_: Throwable) {
                    }
                    if (decoded.file != currentPcmFile) decoded.file.delete()
                    return@post
                }
                onLoadSuccess(song, beats, lyrics, decoded, source, timelineOffsetSec)
            }
        } catch (e: PcmDecodeCancelledException) {
            try {
                newSource?.close()
            } catch (_: Throwable) {
            }
            val cancelledFile = decodedFile
            if (cancelledFile != null && cancelledFile != currentPcmFile) {
                cancelledFile.delete()
            }
            mainHandler.post {
                if (destroyed || token != loadToken.get()) return@post
                onLoadFailure(song, "Decode cancelled", null, cancelled = true)
            }
        } catch (e: Exception) {
            try {
                newSource?.close()
            } catch (_: Throwable) {
            }
            val failedFile = decodedFile
            if (failedFile != null && failedFile != currentPcmFile) {
                failedFile.delete()
            }
            mainHandler.post {
                if (destroyed || token != loadToken.get()) return@post
                onLoadFailure(
                    song,
                    e.message ?: e.javaClass.simpleName,
                    e,
                    cancelled = cancel.get(),
                )
            }
        }
    }

    private fun onLoadSuccess(
        song: Song,
        beats: List<Beat>,
        lyrics: List<LyricLine>?,
        decoded: DecodedPcm,
        newSource: FilePcmSource,
        timelineOffsetSec: Double,
    ) {
        if (destroyed) {
            newSource.close()
            return
        }
        loading = false
        currentLoadCancel = null
        val oldPlayback = playback
        val oldSource = currentSource
        val newRunner = AudioEngineRunner(
            sampleRate = decoded.sampleRate,
            source = newSource,
            beats = beats,
            lyrics = lyrics,
            sections = song.sections,
            timelineOffsetSec = timelineOffsetSec,
            initialSettings = currentSettings,
            callbacks = runnerCallbacks,
            handler = mainHandler,
        )
        playback = newRunner
        currentSource = newSource
        currentPcmFile = decoded.file
        currentSong = song
        currentBeats = beats
        currentLyrics = lyrics
        try {
            oldPlayback?.close()
        } catch (_: Throwable) {
        }
        if (oldSource != null && oldSource !== newSource) {
            try {
                oldSource.close()
            } catch (_: Throwable) {
            }
        }
        PcmDecoder.pruneExcept(pcmDir, decoded.file)
        updateState(
            PlaybackState(status = PlaybackStatus.PAUSED, song = song, currentBeat = null, error = null),
            logState = true,
        )
        updateSessionAndNotification()
        val shouldAutoplay = pendingAutoplay
        pendingAutoplay = false
        if (shouldAutoplay) play()
    }

    private fun onLoadFailure(
        song: Song,
        message: String,
        cause: Throwable?,
        cancelled: Boolean,
    ) {
        loading = false
        currentLoadCancel = null
        if (cancelled) return
        Log.e(TAG, "error=load failed song=${song.songId} $message", cause)
        // Keep the previous source/song/runner open for rollback; expose ERROR visibly.
        updateState(
            PlaybackState(
                status = PlaybackStatus.ERROR,
                song = currentSong,
                currentBeat = state.currentBeat,
                error = message,
            ),
            logState = true,
        )
        updateSessionAndNotification()
        listeners.forEach { it.onError(message) }
    }

    private fun cancelPendingLoad() {
        currentLoadCancel?.set(true)
    }

    private fun cancelRunnerForLoad() {
        try {
            playback?.pause()
        } catch (_: Throwable) {
        }
        abandonAudioFocus()
        releaseWakeLock()
    }

    private fun resolveRequiredLocalUrl(url: String?, label: String): File {
        if (url.isNullOrBlank()) throw PcmDecodeException("Song has no $label file")
        if (url.startsWith("http://") || url.startsWith("https://")) {
            throw PcmDecodeException("Local $label file required (remote URL not supported): $url")
        }
        val path = url.removePrefix("file://")
        val file = File(path)
        if (!file.isFile) throw PcmDecodeException("$label file not found: ${file.absolutePath}")
        return file
    }

    private fun computeTimelineOffset(
        lyrics: List<LyricLine>?,
        sections: List<org.infiniteworship.android.model.SongSection>?,
        source: PcmSource,
    ): Double {
        val hasLyrics = lyrics != null && lyrics.size >= 2
        val hasSections = normalizePlaybackSections(sections).isNotEmpty()
        if (!hasLyrics && !hasSections) return 0.0
        return try {
            estimateLeadingSilenceOffset(source)
        } catch (e: Exception) {
            Log.w(TAG, "Leading-silence offset estimate failed", e)
            0.0
        }
    }

    private fun contentHashFor(song: Song): String {
        val id = song.songId
        return when {
            id.startsWith("imp_") -> id.removePrefix("imp_")
            id.startsWith("up_") -> id.removePrefix("up_")
            else -> id
        }
    }

    // ---- Playback state transitions ---------------------------------------

    private fun beginPlayback() {
        val runner = playback ?: return
        try {
            runner.setPlaybackSettings(currentSettings)
            runner.play()
        } catch (e: Exception) {
            handleError("Playback failed: ${e.message ?: e.javaClass.simpleName}", e)
            return
        }
        acquireWakeLock()
        session.isActive = true
        updateState(
            state.copy(status = PlaybackStatus.PLAYING, song = currentSong, error = null),
            logState = true,
        )
        updateSessionAndNotification()
    }

    private fun beginRestart() {
        val runner = playback ?: return
        try {
            runner.restart()
        } catch (e: Exception) {
            handleError("Restart failed: ${e.message ?: e.javaClass.simpleName}", e)
            return
        }
        acquireWakeLock()
        session.isActive = true
        updateState(
            state.copy(status = PlaybackStatus.PLAYING, song = currentSong, currentBeat = null, error = null),
            logState = true,
        )
        updateSessionAndNotification()
    }

    private fun handleError(message: String, cause: Throwable?) {
        if (destroyed) return
        Log.e(TAG, "error=$message", cause)
        try {
            playback?.pause()
        } catch (_: Throwable) {
        }
        releaseWakeLock()
        abandonAudioFocus()
        updateState(
            PlaybackState(
                status = PlaybackStatus.ERROR,
                song = currentSong,
                currentBeat = state.currentBeat,
                error = message,
            ),
            logState = true,
        )
        updateSessionAndNotification()
        listeners.forEach { it.onError(message) }
        if (!activityBound) {
            removeForeground()
            stopSelf()
        }
    }

    private fun updateState(newState: PlaybackState, logState: Boolean) {
        state = newState
        if (logState) {
            when (newState.status) {
                PlaybackStatus.LOADING -> Log.i(TAG, "state=LOADING song=${newState.song?.songId}")
                PlaybackStatus.PLAYING -> Log.i(TAG, "state=PLAYING")
                PlaybackStatus.PAUSED -> Log.i(TAG, "state=PAUSED")
                PlaybackStatus.ERROR -> Log.i(TAG, "state=ERROR error=${newState.error}")
                PlaybackStatus.IDLE -> Log.i(TAG, "state=IDLE")
            }
        }
        listeners.forEach { it.onStateChanged(newState) }
    }

    // ---- Focus / noisy / wake lock ----------------------------------------

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()
        focusRequest = request
        val result = audioManager.requestAudioFocus(request)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        val request = focusRequest ?: return
        if (hasAudioFocus) {
            try {
                audioManager.abandonAudioFocusRequest(request)
            } catch (_: Throwable) {
            }
        }
        hasAudioFocus = false
        focusRequest = null
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: return
        if (!lock.isHeld) {
            try {
                lock.acquire()
            } catch (e: Exception) {
                Log.w(TAG, "Wake lock acquire failed", e)
            }
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        if (lock.isHeld) {
            try {
                lock.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(becomingNoisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(becomingNoisyReceiver, filter)
            }
            noisyReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Noisy receiver registration failed", e)
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        noisyReceiverRegistered = false
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Exception) {
        }
    }

    // ---- Foreground notification / MediaSession ---------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Playback",
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationManager.createNotificationChannel(channel)
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            REQUEST_CONTENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(): Notification {
        val song = state.song ?: currentSong
        val statusText = when (state.status) {
            PlaybackStatus.LOADING -> "Loading"
            PlaybackStatus.PLAYING -> "Playing"
            PlaybackStatus.PAUSED -> "Paused"
            PlaybackStatus.ERROR -> state.error ?: "Error"
            PlaybackStatus.IDLE -> "Idle"
        }
        val playPauseAction = if (state.status == PlaybackStatus.PLAYING) {
            Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.iw_notification_pause),
                "Pause",
                serviceActionIntent(ACTION_PAUSE, REQUEST_PAUSE),
            ).build()
        } else {
            Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.iw_notification_play),
                "Play",
                serviceActionIntent(ACTION_PLAY, REQUEST_PLAY),
            ).build()
        }
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.iw_notification_stop),
            "Stop",
            serviceActionIntent(ACTION_STOP, REQUEST_STOP),
        ).build()
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.iw_launcher_icon)
            .setContentTitle(song?.title ?: "Infinite Worship")
            .setContentText(statusText)
            .setContentIntent(contentIntent())
            .setOngoing(state.status == PlaybackStatus.PLAYING)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(playPauseAction)
            .addAction(stopAction)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1),
            )
            .build()
    }

    private fun startForegroundImmediately() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForeground = true
    }

    private fun updateNotification() {
        if (!isForeground) return
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "Notification update failed", e)
        }
    }

    private fun removeForeground() {
        if (isForeground) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
        }
        isForeground = false
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }

    private fun stopForegroundAndSelfIfUnbound() {
        if (activityBound) return
        removeForeground()
        stopSelf()
    }

    private fun updateSessionState() {
        val stateCode = when (state.status) {
            PlaybackStatus.IDLE -> SessionPlaybackState.STATE_STOPPED
            PlaybackStatus.LOADING -> SessionPlaybackState.STATE_BUFFERING
            PlaybackStatus.PLAYING -> SessionPlaybackState.STATE_PLAYING
            PlaybackStatus.PAUSED -> SessionPlaybackState.STATE_PAUSED
            PlaybackStatus.ERROR -> SessionPlaybackState.STATE_ERROR
        }
        val actions = SessionPlaybackState.ACTION_PLAY or
            SessionPlaybackState.ACTION_PAUSE or
            SessionPlaybackState.ACTION_STOP or
            SessionPlaybackState.ACTION_PLAY_PAUSE
        val builder = SessionPlaybackState.Builder()
            .setActions(actions)
            .setState(stateCode, SessionPlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
        if (state.error != null) builder.setErrorMessage(state.error)
        session.setPlaybackState(builder.build())
        val song = state.song ?: currentSong
        if (song != null) {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, song.title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, song.title)
                    .putLong(
                        MediaMetadata.METADATA_KEY_DURATION,
                        (song.duration ?: 0.0).times(1000.0).toLong(),
                    )
                    .build(),
            )
        } else {
            session.setMetadata(null)
        }
        session.isActive = playback != null || state.status == PlaybackStatus.PLAYING
    }

    private fun updateSessionAndNotification() {
        updateSessionState()
        updateNotification()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private companion object {
        const val TAG = "IW"
        const val CHANNEL_ID = "iw_playback"
        const val NOTIFICATION_ID = 9101
        const val SESSION_TAG = "iw_playback"
        const val WAKE_LOCK_TAG = "iw:playback"

        const val ACTION_PLAY = "org.infiniteworship.android.action.PLAY"
        const val ACTION_PAUSE = "org.infiniteworship.android.action.PAUSE"
        const val ACTION_STOP = "org.infiniteworship.android.action.STOP"
        const val ACTION_RESTART = "org.infiniteworship.android.action.RESTART"

        const val REQUEST_CONTENT = 9102
        const val REQUEST_PLAY = 9103
        const val REQUEST_PAUSE = 9104
        const val REQUEST_STOP = 9105
    }
}
