package org.infiniteworship.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.infiniteworship.android.audio.PlaybackService
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.PlaybackState
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.policy.parseLrc
import org.infiniteworship.android.seed.SeedInstaller
import org.infiniteworship.android.seed.SeedSongParser
import org.infiniteworship.android.trace.ChorusTrace
import org.infiniteworship.android.trace.ChorusTraceResolver
import org.infiniteworship.android.visual.CharacterAdvanceListener
import org.infiniteworship.android.visual.CharacterRepository
import org.infiniteworship.android.visual.ChorusStripView
import org.infiniteworship.android.visual.FourierCharacter
import org.infiniteworship.android.visual.FourierVisualizerView
import org.infiniteworship.android.visual.SpectrumView
import org.infiniteworship.android.visual.TelemetryListener
import org.infiniteworship.android.visual.VisualSettings
import org.infiniteworship.android.visual.VisualSettingsStore
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Launch Activity host for issue #90: installs the bundled seed and shows the
 * OpenDesign Fourier stage (FourierVisualizerView + SpectrumView + chorus
 * strip/caption) with persisted visual settings. Temporary minimal Play/Pause,
 * Reset View, and Restart controls exist solely so this ticket can be
 * exercised on-device; issue #93 replaces them with the full stage shell/HUD.
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var service: PlaybackService? = null
    private var serviceBound = false
    private var pendingPlay = false
    private var seedSong: Song? = null
    private var lastState: PlaybackState = PlaybackState()

    private lateinit var stage: FourierVisualizerView
    private lateinit var spectrum: SpectrumView
    private lateinit var chorusStrip: ChorusStripView
    private lateinit var statusText: TextView
    private lateinit var thetaText: TextView
    private lateinit var fpsText: TextView
    private lateinit var traceText: TextView
    private lateinit var dominantText: TextView
    private lateinit var radiusText: TextView
    private lateinit var playButton: Button
    private lateinit var settingsStore: VisualSettingsStore
    private var settingsDialog: AlertDialog? = null
    private var repository: CharacterRepository? = null
    private var currentSong: Song? = null
    private var currentTrace: ChorusTrace? = null
    private var currentChars: List<Int> = emptyList()
    private var currentCharIndex = 0
    private var arrivalCount = 0
    private var generation = 0
    private var charRequestToken = 0
    private var prefetchRunnable: Runnable? = null
    private var started = false
    private var resumed = false
    private var keepScreenOn = false
    private val thetaBuilder = StringBuilder(16)
    private val fpsBuilder = StringBuilder(8)
    private val traceBuilder = StringBuilder(16)
    private var lastStatusText = ""
    private var lastThetaText = ""
    private var lastFpsText = ""
    private var lastTraceText = ""

    private val serviceListener = object : PlaybackService.Listener {
        override fun onStateChanged(state: PlaybackState) {
            lastState = state
            renderPlaybackState(state)
        }

        override fun onBeat(beat: Beat) {
            onAudibleBeat()
        }

        override fun onJump(jump: JumpEvent) {
            onJump(jump.from.id)
        }

        override fun onError(message: String) {
            setStatus("ERROR")
            statusText.text = message
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? PlaybackService.LocalBinder)?.service ?: return
            service = local
            serviceBound = true
            local.addListener(serviceListener)
            val state = local.currentState()
            lastState = state
            renderPlaybackState(state)
            if (pendingPlay) {
                pendingPlay = false
                handlePlayPause()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.removeListener(serviceListener)
            service = null
            serviceBound = false
            pendingPlay = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settingsStore = VisualSettingsStore(applicationContext)
        buildStageContent()
        applyEdgeToEdgeAndDarkSystemBars()
        applySafeAreaInsets(findViewById(R.id.root))
        stage.setStageActive(false, false)
        applySettings(settingsStore.current)
        loadSeedAndTrace()
    }

    override fun onStart() {
        super.onStart()
        started = true
        stage.setStageActive(started, resumed)
        val intent = Intent(this, PlaybackService::class.java)
        serviceBound = bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        stage.setStageActive(started, resumed)
        updateKeepScreenOn()
    }

    override fun onPause() {
        resumed = false
        stage.setStageActive(started, resumed)
        updateKeepScreenOn()
        super.onPause()
    }

    override fun onStop() {
        started = false
        stage.setStageActive(started, resumed)
        updateKeepScreenOn()
        if (serviceBound) {
            service?.removeListener(serviceListener)
            try {
                unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            serviceBound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (serviceBound) {
            service?.removeListener(serviceListener)
            try {
                unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            serviceBound = false
        }
        prefetchRunnable?.let { mainHandler.removeCallbacks(it) }
        prefetchRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        repository?.close()
        repository = null
        executor.shutdownNow()
        settingsDialog?.dismiss()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SPACE) {
            handlePlayPause()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_R) {
            stage.resetView()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------------------------------------------------------------------
    // Programmatic stage host (minimal #90 shell; #93 owns the full HUD/panel)
    // ---------------------------------------------------------------------

    private fun buildStageContent() {
        val root = findViewById<FrameLayout>(R.id.root)
        val density = resources.displayMetrics.density
        val horizontalPad = (20f * density).toInt()
        val verticalPad = (14f * density).toInt()

        stage = FourierVisualizerView(this).apply {
            contentDescription = getString(R.string.iw_canvas_aria)
            setStageActive(false, false)
        }
        root.addView(
            stage,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Caption + chorus strip anchored above the footer.
        val captionHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(horizontalPad, 0, horizontalPad, 0)
        }
        chorusStrip = ChorusStripView(this).apply {
            onCharacterClick = { index -> jumpToCharacter(index) }
        }
        val screenWidthDp = resources.configuration.screenWidthDp
        val stripWidthDp = if (screenWidthDp <= 600) {
            screenWidthDp * 0.86f
        } else {
            minOf(screenWidthDp * 0.72f, 620f)
        }
        captionHost.addView(
            chorusStrip,
            LinearLayout.LayoutParams(
                (stripWidthDp * density).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val captionView = chorusStrip.captionView()
        captionHost.addView(
            captionView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (4f * density).toInt() },
        )
        root.addView(
            captionHost,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = (48f * density).toInt() },
        )

        // Minimal footer telemetry + temporary controls.
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(horizontalPad, 0, horizontalPad, 0)
        }
        statusText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTextColor(Color.parseColor("#718896"))
            letterSpacing = 0.13f
            text = getString(R.string.iw_stage_paused)
        }
        thetaText = monoText(9f, "#718896", "θ 0.000")
        fpsText = monoText(9f, "#718896", "FPS —")
        traceText = monoText(9f, "#718896", getString(R.string.iw_stage_trace_zero))
        footer.addView(statusText)
        footer.addView(spacer(density))
        footer.addView(thetaText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        footer.addView(fpsText)
        footer.addView(spacer(density))
        footer.addView(traceText)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        playButton = ghostButton(getString(R.string.iw_play)) { handlePlayPause() }
        val restart = ghostButton(getString(R.string.iw_restart)) {
            service?.restart()
            restartVisual()
        }
        val resetView = ghostButton(getString(R.string.iw_action_reset_view)) { stage.resetView() }
        val settingsButton = ghostButton(getString(R.string.iw_action_settings)) { showVisualSettings() }
        controls.addView(playButton)
        controls.addView(restart)
        controls.addView(resetView)
        controls.addView(settingsButton)
        footer.addView(controls)

        root.addView(
            footer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                leftMargin = horizontalPad
                rightMargin = horizontalPad
                bottomMargin = verticalPad
            },
        )

        // Minimal harmonic spectrum and readouts (top-right so the stage center stays clear).
        val spectrumPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((8f * density).toInt(), (6f * density).toInt(), (8f * density).toInt(), (6f * density).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B3060A10"))
                setStroke((1f * density).toInt().coerceAtLeast(1), Color.parseColor("#2976B3C9"))
                cornerRadius = 2f * density
            }
        }
        val spectrumLabel = monoText(8f, "#718896", getString(R.string.iw_section_harmonic_spectrum).uppercase(Locale.ROOT) + " · TOP 20")
        spectrum = SpectrumView(this).apply {
            contentDescription = getString(R.string.iw_spectrum_aria)
            layoutParams = LinearLayout.LayoutParams(
                (220f * density).toInt(),
                (104f * density).toInt(),
            )
        }
        val readouts = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dominantText = monoText(8f, "#718896", "DOMINANT —")
        radiusText = monoText(8f, "#718896", "|R| 0.000")
        readouts.addView(dominantText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        readouts.addView(radiusText)
        spectrumPanel.addView(spectrumLabel)
        spectrumPanel.addView(spectrum)
        spectrumPanel.addView(readouts)
        root.addView(
            spectrumPanel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                rightMargin = horizontalPad
                topMargin = verticalPad
            },
        )
    }

    private fun spacer(density: Float): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams((12f * density).toInt(), 1)
    }

    private fun monoText(sizeSp: Float, color: String, value: String): TextView =
        TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(Color.parseColor(color))
            letterSpacing = 0.08f
            text = value
        }

    private fun ghostButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#E4F0F6"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#73090E16"))
                setStroke(
                    (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                    Color.parseColor("#5276B3C9"),
                )
                cornerRadius = 2f * resources.displayMetrics.density
            }
            minHeight = (38f * resources.displayMetrics.density).toInt()
            minimumWidth = 0
            setPadding(
                (10f * resources.displayMetrics.density).toInt(),
                (6f * resources.displayMetrics.density).toInt(),
                (10f * resources.displayMetrics.density).toInt(),
                (6f * resources.displayMetrics.density).toInt(),
            )
            setOnClickListener { onClick() }
        }

    private fun applyEdgeToEdgeAndDarkSystemBars() {
        val window = window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        }
    }

    private fun applySafeAreaInsets(root: View) {
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        root.setOnApplyWindowInsetsListener { view, insets ->
            val left: Int
            val top: Int
            val right: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime(),
                )
                left = bars.left
                top = bars.top
                right = bars.right
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                right = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(
                baseLeft + left,
                baseTop + top,
                baseRight + right,
                baseBottom + bottom,
            )
            insets
        }
        root.requestApplyInsets()
    }

    // ---------------------------------------------------------------------
    // Seed loading and chorus wiring
    // ---------------------------------------------------------------------

    private fun loadSeedAndTrace() {
        stage.setChorus(0, 0)
        chorusStrip.setTrace(null)
        spectrum.setCharacter(null)
        setStatus("SEED INSTALLING…")
        repository = CharacterRepository()
        stage.onTelemetry = TelemetryListener { theta, activeK, fps, tracePoints, omega ->
            // Coalesced into the 30 fps draw frame so HUD text updates do not
            // trigger extra traversals outside the governor.
            updateTelemetry(theta, activeK, fps, tracePoints, omega)
        }
        stage.onCharacterAdvance = CharacterAdvanceListener { index ->
            onTimelineAdvanced(index)
        }

        executor.execute {
            try {
                val seedDir = SeedInstaller.ensureInstalled(applicationContext)
                val song = SeedSongParser.parse(seedDir)
                seedSong = song
                val lyrics = readSeedLyrics(song)
                val trace = ChorusTraceResolver.resolve(song.title, song.sections, lyrics)
                val cjkSample = song.title.filter { org.infiniteworship.android.visual.GlyphRasterizer.isCjk(it) }.ifEmpty { "齊" }
                val resolved = Design.resolveCjkTypeface(cjkSample)
                val cjkFamily = resolved?.family ?: "unresolved"
                Log.i(
                    TAG,
                    "seed ready id=${song.songId} title=${song.title} sections=${song.sections?.size ?: 0} " +
                        "traceSource=${trace.source} traceChars=${trace.chars.size} " +
                        "cjkTypeface=${cjkFamily} dir=${seedDir.absolutePath}",
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    currentSong = song
                    currentTrace = trace
                    currentChars = trace.chars
                    currentCharIndex = 0
                    applyChorusToStage()
                    loadCharacterAt(0)
                    if (pendingPlay) {
                        pendingPlay = false
                        handlePlayPause()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "seed install failed", e)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setStatus("SEED ERROR")
                    val fallback = ChorusTraceResolver.resolve("", null, null)
                    currentTrace = fallback
                    currentChars = fallback.chars
                    currentCharIndex = 0
                    applyChorusToStage()
                    loadCharacterAt(0)
                }
            }
        }
    }

    private fun readSeedLyrics(song: Song): List<org.infiniteworship.android.model.LyricLine>? {
        val path = song.lyricsUrl ?: return null
        return try {
            val file = File(path)
            if (!file.isFile) return null
            parseLrc(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun applyChorusToStage() {
        val trace = currentTrace
        val chars = currentChars
        arrivalCount = 0
        stage.setChorus(chars.size, currentCharIndex)
        chorusStrip.setTrace(trace)
        chorusStrip.setActiveIndex(currentCharIndex)
        setPlaying(false)
        if (chars.isNotEmpty()) {
            val safe = currentCharIndex.coerceIn(0, chars.lastIndex)
            chorusStrip.setTitle(String(Character.toChars(chars[safe])))
        } else {
            chorusStrip.setTitle("")
        }
    }

    private fun loadCharacterAt(index: Int) {
        val repo = repository ?: return
        val chars = currentChars
        if (chars.isEmpty()) {
            stage.setCharacter(null)
            spectrum.setCharacter(null)
            updateSpectrumReadouts()
            chorusStrip.setCollecting(false)
            return
        }
        val safe = ((index % chars.size) + chars.size) % chars.size
        currentCharIndex = safe
        val codePoint = chars[safe]
        charRequestToken += 1
        val token = charRequestToken
        if (!Character.isValidCodePoint(codePoint) || Character.charCount(codePoint) != 1) {
            stage.setCharacter(null)
            spectrum.setCharacter(null)
            updateSpectrumReadouts()
            onCharacterReady(null)
            return
        }
        generation += 1
        val char = codePoint.toChar()
        stage.setCharacter(null)
        spectrum.setCharacter(null)
        updateSpectrumReadouts()
        chorusStrip.setCollecting(true)
        chorusStrip.setTitle(String(Character.toChars(codePoint)))
        repo.request(char, generation) { character ->
            if (token != charRequestToken) return@request
            if (isFinishing || isDestroyed) return@request
            onCharacterReady(character)
        }
    }

    private fun onCharacterReady(character: FourierCharacter?) {
        chorusStrip.setCollecting(false)
        if (character == null) {
            // CharacterRepository caches null; leave the stage awaiting a
            // renderable character rather than crashing on an unsupported glyph.
            stage.setCharacter(null)
            spectrum.setCharacter(null)
            updateSpectrumReadouts()
            chorusStrip.setTitle("AWAITING PATH")
            schedulePrefetch()
            return
        }
        // OpenDesign resets character phase/trace when the glyph becomes ready.
        stage.seekCharacter(currentCharIndex)
        stage.setCharacter(character)
        spectrum.setCharacter(character)
        updateSpectrumReadouts()
        val chars = currentChars
        if (chars.isNotEmpty()) {
            chorusStrip.setTitle(String(Character.toChars(chars[currentCharIndex])))
        }
        schedulePrefetch()
    }

    private fun schedulePrefetch() {
        prefetchRunnable?.let { mainHandler.removeCallbacks(it) }
        val repo = repository ?: return
        val chars = currentChars
        if (chars.size < 2) return
        val nextCodePoint = chars[(currentCharIndex + 1) % chars.size]
        if (Character.charCount(nextCodePoint) != 1) return
        val nextChar = nextCodePoint.toChar()
        val runnable = Runnable { repo.prefetch(nextChar) }
        prefetchRunnable = runnable
        mainHandler.postDelayed(runnable, 160L)
    }

    private fun onTimelineAdvanced(index: Int) {
        currentCharIndex = index
        chorusStrip.setActiveIndex(index)
        val chars = currentChars
        if (chars.isNotEmpty()) {
            chorusStrip.setTitle(String(Character.toChars(chars[index.coerceIn(0, chars.lastIndex)])))
        }
        loadCharacterAt(index)
    }

    private fun jumpToCharacter(index: Int) {
        val chars = currentChars
        if (chars.isEmpty()) return
        val safe = ((index % chars.size) + chars.size) % chars.size
        currentCharIndex = safe
        stage.seekCharacter(safe)
        chorusStrip.setActiveIndex(safe)
        chorusStrip.setTitle(String(Character.toChars(chars[safe])))
        loadCharacterAt(safe)
    }

    // ---------------------------------------------------------------------
    // Integration hooks (#92/#93 call these)
    // ---------------------------------------------------------------------

    /** Playback/service hook: toggle/reflect play state for the visualizer. */
    @Suppress("unused")
    fun setPlaying(playing: Boolean) {
        stage.setPlaying(playing)
        playButton.text = getString(if (playing) R.string.iw_pause else R.string.iw_play)
        setStatus(getString(if (playing) R.string.iw_stage_live else R.string.iw_stage_paused))
        updateKeepScreenOn()
    }

    @Suppress("unused")
    fun onAudibleBeat() {
        arrivalCount += 1
        stage.onAudibleBeat(arrivalCount)
    }

    /** Playback engine hook: caller-supplied audible arrival count. */
    @Suppress("unused")
    fun onAudibleBeat(arrivalCount: Int) {
        this.arrivalCount = arrivalCount
        stage.onAudibleBeat(arrivalCount)
    }

    /** Remix jump hook: domain jumps never mutate Fourier cadence. */
    @Suppress("unused")
    fun onJump(index: Int) {
        stage.onJump()
    }

    @Suppress("unused")
    fun restartVisual() {
        currentCharIndex = 0
        arrivalCount = 0
        stage.restart()
        chorusStrip.setActiveIndex(0)
        loadCharacterAt(0)
    }

    @Suppress("unused")
    fun applySettings(settings: VisualSettings) {
        val normalized = settings.normalized()
        stage.setActiveK(normalized.activeK)
        stage.setSpeed(normalized.speed)
        stage.setLayers(normalized.showCircles, normalized.showArms, normalized.showGlyphBridges)
        stage.setBeatGlow(normalized.beatGlow)
    }

    @Suppress("unused")
    fun updateVisualSettings(settings: VisualSettings) {
        val saved = settingsStore.save(settings)
        applySettings(saved)
    }

    @Suppress("unused")
    fun switchSong(song: Song?, lyricsText: String? = null) {
        currentSong = song
        generation += 1
        val lyrics = lyricsText?.let { parseLrc(it) }
        val trace = ChorusTraceResolver.resolve(song?.title.orEmpty(), song?.sections, lyrics)
        currentTrace = trace
        currentChars = trace.chars
        currentCharIndex = 0
        applyChorusToStage()
        loadCharacterAt(0)
    }

    private fun handlePlayPause() {
        val local = service ?: run {
            pendingPlay = true
            return
        }
        val current = local.currentState()
        when (current.status) {
            PlaybackStatus.LOADING -> Unit
            PlaybackStatus.PLAYING -> local.pause()
            PlaybackStatus.PAUSED -> local.play()
            PlaybackStatus.IDLE, PlaybackStatus.ERROR -> requestNotificationPermissionIfNeeded()
        }
        if (current.status == PlaybackStatus.IDLE || current.status == PlaybackStatus.ERROR) {
            val cached = seedSong
            if (cached != null) {
                local.loadSong(cached, autoplay = true)
            } else {
                pendingPlay = true
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            }
        }
    }

    private fun renderPlaybackState(state: PlaybackState) {
        setPlaying(state.status == PlaybackStatus.PLAYING)
        playButton.text = getString(
            if (state.status == PlaybackStatus.PLAYING) R.string.iw_pause else R.string.iw_play,
        )
        playButton.contentDescription = playButton.text
        when (state.status) {
            PlaybackStatus.IDLE -> setStatus("IDLE")
            PlaybackStatus.LOADING -> setStatus("LOADING")
            PlaybackStatus.PLAYING -> {
                val beat = state.currentBeat
                setStatus(if (beat != null) "PLAYING · beat ${beat.id}" else "PLAYING")
            }
            PlaybackStatus.PAUSED -> setStatus("PAUSED")
            PlaybackStatus.ERROR -> {
                setStatus("ERROR")
                state.error?.let { statusText.text = it }
            }
        }
    }

    private fun setStatus(value: String) {
        if (value != lastStatusText) {
            lastStatusText = value
            statusText.text = value
        }
    }

    private fun updateTelemetry(
        theta: Double,
        activeK: Int,
        fpsValue: Int,
        tracePoints: Int,
        omega: Double,
    ) {
        thetaBuilder.setLength(0)
        thetaBuilder.append("θ ")
        appendFixed3(thetaBuilder, theta)
        val thetaValue = thetaBuilder.toString()
        if (thetaValue != lastThetaText) {
            lastThetaText = thetaValue
            thetaText.text = thetaValue
        }

        fpsBuilder.setLength(0)
        fpsBuilder.append("FPS ")
        if (fpsValue <= 0) fpsBuilder.append('—') else fpsBuilder.append(fpsValue)
        val fpsValueText = fpsBuilder.toString()
        if (fpsValueText != lastFpsText) {
            lastFpsText = fpsValueText
            fpsText.text = fpsValueText
        }

        traceBuilder.setLength(0)
        traceBuilder.append("TRACE ")
        pad4(traceBuilder, tracePoints)
        traceBuilder.append(" PTS")
        val traceValue = traceBuilder.toString()
        if (traceValue != lastTraceText) {
            lastTraceText = traceValue
            traceText.text = traceValue
        }
    }

    private fun updateSpectrumReadouts() {
        dominantText.text = spectrum.dominantReadoutText()
        radiusText.text = spectrum.radiusReadoutText()
    }

    private fun appendFixed3(builder: StringBuilder, value: Double) {
        val scaled = kotlin.math.floor(value * 1000.0 + 0.5).toLong()
        val negative = scaled < 0
        val absolute = kotlin.math.abs(scaled)
        if (negative) builder.append('-')
        builder.append(absolute / 1000)
        builder.append('.')
        val fraction = absolute % 1000
        if (fraction < 100) builder.append('0')
        if (fraction < 10) builder.append('0')
        builder.append(fraction)
    }

    private fun pad4(builder: StringBuilder, value: Int) {
        val clamped = value.coerceAtLeast(0)
        if (clamped < 10) builder.append('0')
        if (clamped < 100) builder.append('0')
        if (clamped < 1000) builder.append('0')
        builder.append(clamped)
    }

    private fun updateKeepScreenOn() {
        val want = started && resumed && stage.isPlaying() && !isPowerSave()
        if (want == keepScreenOn) return
        keepScreenOn = want
        if (want) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun isPowerSave(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    /** Minimal #90 visual-settings editor; #93 replaces it with the Control Surface. */
    private fun showVisualSettings() {
        settingsDialog?.dismiss()
        val density = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20f * density).toInt(), (8f * density).toInt(), (20f * density).toInt(), 0)
        }
        val current = settingsStore.current
        val kLabel = monoText(10f, "#E4F0F6", "Epicycles K = ${current.activeK}")
        val kBar = SeekBar(this).apply {
            max = FourierCharacter.K_MAX - FourierCharacter.K_MIN
            progress = current.activeK - FourierCharacter.K_MIN
        }
        val speedLabel = monoText(10f, "#E4F0F6", "Drawing speed = ${formatSpeed(current.speed)}")
        val speedBar = SeekBar(this).apply {
            max = 29
            progress = ((current.speed * 10.0) - 1.0).toInt().coerceIn(0, 29)
        }
        val circlesBox = CheckBox(this).apply { text = getString(R.string.iw_label_epicycle_circles); isChecked = current.showCircles }
        val armsBox = CheckBox(this).apply { text = getString(R.string.iw_label_linkage_arms); isChecked = current.showArms }
        val bridgesBox = CheckBox(this).apply { text = getString(R.string.iw_label_jump_bridges); isChecked = current.showGlyphBridges }
        val beatBox = CheckBox(this).apply { text = getString(R.string.iw_label_audio_reactive); isChecked = current.beatGlow }
        container.addView(kLabel)
        container.addView(kBar)
        container.addView(speedLabel)
        container.addView(speedBar)
        container.addView(circlesBox)
        container.addView(armsBox)
        container.addView(bridgesBox)
        container.addView(beatBox)

        fun push() {
            val next = VisualSettings(
                activeK = FourierCharacter.K_MIN + kBar.progress,
                speed = (1 + speedBar.progress) / 10.0,
                showCircles = circlesBox.isChecked,
                showArms = armsBox.isChecked,
                showGlyphBridges = bridgesBox.isChecked,
                beatGlow = beatBox.isChecked,
            )
            val saved = settingsStore.save(next)
            applySettings(saved)
            kLabel.text = "Epicycles K = ${saved.activeK}"
            speedLabel.text = "Drawing speed = ${formatSpeed(saved.speed)}"
        }
        kBar.setOnSeekBarChangeListener(simpleSeekListener { push() })
        speedBar.setOnSeekBarChangeListener(simpleSeekListener { push() })
        circlesBox.setOnCheckedChangeListener { _, _ -> push() }
        armsBox.setOnCheckedChangeListener { _, _ -> push() }
        bridgesBox.setOnCheckedChangeListener { _, _ -> push() }
        beatBox.setOnCheckedChangeListener { _, _ -> push() }

        settingsDialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.iw_action_settings))
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun simpleSeekListener(onChange: () -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }

    private fun formatSpeed(speed: Double): String =
        String.format(Locale.ROOT, "%.1f×", speed)

    companion object {
        private const val TAG = "IW"
        private const val REQUEST_NOTIFICATIONS = 9106
    }
}
