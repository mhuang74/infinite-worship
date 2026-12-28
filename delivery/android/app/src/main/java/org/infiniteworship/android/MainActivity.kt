package org.infiniteworship.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.infiniteworship.android.audio.PlaybackService
import org.infiniteworship.android.audio.PlaybackSettingsStore
import org.infiniteworship.android.device.KioskMode
import org.infiniteworship.android.device.PinCheck
import org.infiniteworship.android.device.WorshipPinPolicy
import org.infiniteworship.android.device.WorshipPinStore
import org.infiniteworship.android.library.CatalogListener
import org.infiniteworship.android.library.CatalogRepository
import org.infiniteworship.android.library.CatalogRowState
import org.infiniteworship.android.library.CatalogSnapshot
import org.infiniteworship.android.library.LibraryListener
import org.infiniteworship.android.library.LibraryRepository
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.PlaybackState
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.net.BffClient
import org.infiniteworship.android.policy.clampPlaybackSettings
import org.infiniteworship.android.policy.parseLrc
import org.infiniteworship.android.seed.SeedInstaller
import org.infiniteworship.android.seed.SeedSongParser
import org.infiniteworship.android.trace.ChorusTrace
import org.infiniteworship.android.trace.ChorusTraceResolver
import org.infiniteworship.android.trace.ChorusTraceSource
import org.infiniteworship.android.ui.ActivityShell
import org.infiniteworship.android.ui.CatalogSheetView
import org.infiniteworship.android.ui.LibrarySheetView
import org.infiniteworship.android.ui.LoadingPhase
import org.infiniteworship.android.ui.LoadingPolicy
import org.infiniteworship.android.ui.LoadingSignals
import org.infiniteworship.android.ui.SheetKind
import org.infiniteworship.android.ui.ShortcutRootLayout
import org.infiniteworship.android.ui.WorshipPolicy
import org.infiniteworship.android.visual.CharacterAdvanceListener
import org.infiniteworship.android.visual.CharacterRepository
import org.infiniteworship.android.visual.ChorusStripView
import org.infiniteworship.android.visual.FourierCharacter
import org.infiniteworship.android.visual.FourierVisualizerView
import org.infiniteworship.android.visual.TelemetryListener
import org.infiniteworship.android.visual.VisualSettings
import org.infiniteworship.android.visual.VisualSettingsStore
import java.io.File
import java.util.concurrent.Executors

/**
 * Launch Activity host for issue #93: installs the bundled seed and wires the
 * complete OpenDesign Activity shell (HUD, footer/caption, Control Surface,
 * Library/Catalog/Settings sheets, toasts) to PlaybackService and the Fourier
 * visualizer.
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var service: PlaybackService? = null
    private var serviceBound = false
    private var pendingPlay = false
    private var seedSong: Song? = null
    private var seedReady = false
    private var lastState: PlaybackState = PlaybackState()
    private var lastErrorMessage: String? = null

    private lateinit var stage: FourierVisualizerView
    private lateinit var shell: ActivityShell
    private lateinit var chorusStrip: ChorusStripView
    private lateinit var settingsStore: VisualSettingsStore
    private var playbackSettings: PlaybackSettings = PlaybackSettings.DEFAULT

    private var repository: CharacterRepository? = null
    private var currentSong: Song? = null
    private var currentLyricsText: String? = null
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var librarySheet: LibrarySheetView
    private lateinit var catalogRepository: CatalogRepository
    private lateinit var catalogSheet: CatalogSheetView
    private var selectionToken = 0
    private var pendingSwitch: PendingSwitch? = null
    private val libraryListener = LibraryListener { snapshot ->
        if (::librarySheet.isInitialized) librarySheet.render(snapshot)
        lastLibraryRefreshing = snapshot.refreshing
        refreshLoading()
    }
    private val catalogListener = CatalogListener { snapshot ->
        if (::catalogSheet.isInitialized) catalogSheet.render(snapshot)
        if (::shell.isInitialized) shell.setCatalogEnabled(snapshot.enabled)
        applyCatalogLoadingSnapshot(snapshot)
        refreshLoading()
    }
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
    private var escapeHandledOnDown = false
    private var needsRebindReset = true
    private var pendingWorshipPlay = false
    private var kioskRequestPending = false
    private var powerSaveReceiverRegistered = false
    private var pinDialog: AlertDialog? = null
    private var loadingSignals = LoadingSignals()
    private var lastLibraryRefreshing = false
    private var lastCatalogLoading = false
    private var lastCatalogPending = false
    private var catalogSheetOpen = false
    private var preparingSongId: String? = null
    private var characterBuilding = false
    private var traceResolving = false
    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateKeepScreenOn()
        }
    }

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
            showErrorOnce(message)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? PlaybackService.LocalBinder)?.service ?: return
            service = local
            serviceBound = true
            local.addListener(serviceListener)
            val state = local.currentState()
            if (needsRebindReset) {
                resetForExternalRebind(state.song)
                needsRebindReset = false
            }
            lastState = state
            renderPlaybackState(state)
            local.setPlaybackSettings(playbackSettings)
            if (pendingPlay) {
                pendingPlay = false
                handlePlayPause()
            }
            if (pendingWorshipPlay) {
                pendingWorshipPlay = false
                ensurePlaybackForWorship()
                if (local.currentState().status == PlaybackStatus.IDLE && !pendingPlay) {
                    loadingSignals = loadingSignals.copy(worshipEntering = false)
                    refreshLoading()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.removeListener(serviceListener)
            service = null
            serviceBound = false
            pendingPlay = false
            pendingWorshipPlay = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settingsStore = VisualSettingsStore(applicationContext)
        buildShell()
        applyEdgeToEdgeAndDarkSystemBars()
        applySafeAreaInsets(findViewById(R.id.root))
        stage.setStageActive(false, false)
        shell.applyConfiguration(resources.configuration)
        applySettings(settingsStore.current)
        val stored = PlaybackSettingsStore.loadResult(applicationContext)
        playbackSettings = stored.settings
        shell.setPlaybackSettings(playbackSettings)
        if (stored.failed) {
            shell.showPlaybackSettingsError(getString(R.string.iw_settings_load_failed))
        }
        setupLibrary()
        loadSeedAndTrace()
        refreshLoading()
        maybeResumeWorship()
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (::catalogRepository.isInitialized) catalogRepository.onForegroundChanged(true)
        stage.setStageActive(started, resumed)
        registerPowerSaveReceiver()
        if (!shell.isWorshipMode()) applyStudioSystemBars()
        if (::shell.isInitialized && shell.isWorshipMode()) ensureWorshipForegroundState()
        if (!serviceBound) {
            val intent = Intent(this, PlaybackService::class.java)
            serviceBound = bindService(intent, serviceConnection, BIND_AUTO_CREATE)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (KioskMode.isInLockTask(this)) kioskRequestPending = false
        stage.setStageActive(started, resumed)
        if (!shell.isWorshipMode()) applyStudioSystemBars()
        if (::shell.isInitialized && shell.isWorshipMode()) ensureWorshipForegroundState()
        updateKeepScreenOn()
    }

    override fun onPause() {
        resumed = false
        kioskRequestPending = false
        stage.setStageActive(started, resumed)
        updateKeepScreenOn()
        super.onPause()
    }

    override fun onStop() {
        started = false
        if (::catalogRepository.isInitialized) catalogRepository.onForegroundChanged(false)
        stage.setStageActive(started, resumed)
        updateKeepScreenOn()
        unregisterPowerSaveReceiver()
        needsRebindReset = true
        pendingPlay = false
        pendingWorshipPlay = false
        if (serviceBound) {
            service?.removeListener(serviceListener)
            try {
                unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            serviceBound = false
        }
        service = null
        super.onStop()
    }

    override fun onDestroy() {
        unregisterPowerSaveReceiver()
        if (serviceBound) {
            service?.removeListener(serviceListener)
            try {
                unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            serviceBound = false
        }
        service = null
        prefetchRunnable?.let { mainHandler.removeCallbacks(it) }
        prefetchRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        if (::catalogRepository.isInitialized) {
            catalogRepository.removeListener(catalogListener)
            catalogRepository.close()
        }
        if (::catalogSheet.isInitialized) catalogSheet.destroy()
        if (::libraryRepository.isInitialized) {
            libraryRepository.removeListener(libraryListener)
            libraryRepository.close()
        }
        if (::librarySheet.isInitialized) librarySheet.destroy()
        if (::shell.isInitialized) shell.destroy()
        repository?.close()
        repository = null
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::shell.isInitialized) shell.applyConfiguration(newConfig)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        needsRebindReset = true
        if (!::shell.isInitialized) return
        if (shell.isWorshipMode()) {
            ensureWorshipForegroundState()
            updateKeepScreenOn()
            return
        }
        val local = service
        if (started && local != null) {
            val state = local.currentState()
            resetForExternalRebind(state.song)
            lastState = state
            renderPlaybackState(state)
            needsRebindReset = false
        } else {
            applyStudioSystemBars()
        }
        updateKeepScreenOn()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::shell.isInitialized && shell.isWorshipMode()) {
            enterImmersiveMode()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::shell.isInitialized && shell.isWorshipMode()) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_POINTER_DOWN,
                -> shell.onWorshipTouch()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount == 0) {
            when (keyCode) {
                KeyEvent.KEYCODE_SPACE -> {
                    handlePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_R -> {
                    handleResetView()
                    return true
                }
                KeyEvent.KEYCODE_F -> {
                    handleWorshipToggle()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            // DecorView can consume Escape's ACTION_DOWN before content sees it,
            // while ACTION_UP still arrives; handle whichever arrives first.
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        escapeHandledOnDown = true
                        if (::shell.isInitialized) shell.handleBack()
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (!escapeHandledOnDown && ::shell.isInitialized) shell.handleBack()
                    escapeHandledOnDown = false
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::shell.isInitialized && shell.handleBack()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------------
    // Shell host
    // ---------------------------------------------------------------------

    private fun buildShell() {
        val root = findViewById<FrameLayout>(R.id.root)
        stage = FourierVisualizerView(this).apply {
            contentDescription = getString(R.string.iw_canvas_aria)
            setStageActive(false, false)
        }
        root.addView(
            stage,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        shell = ActivityShell(this, root, stage)
        chorusStrip = shell.chorusStrip
        wireShellCallbacks()
        shell.setHasWorshipPin(WorshipPinStore.hasPin(this))
        (root as? ShortcutRootLayout)?.onShortcutKey = { keyCode ->
            when (keyCode) {
                KeyEvent.KEYCODE_SPACE -> handlePlayPause()
                KeyEvent.KEYCODE_R -> handleResetView()
                KeyEvent.KEYCODE_F -> handleWorshipToggle()
            }
        }
    }

    private fun wireShellCallbacks() {
        shell.onChorusCharacterClick = { index -> jumpToCharacter(index) }
        shell.onHudLibrary = { shell.openSheet(SheetKind.LIBRARY) }
        shell.onHudCatalog = { shell.openSheet(SheetKind.CATALOG) }
        shell.onHudSettings = { shell.openSheet(SheetKind.SETTINGS) }
        shell.onHudWorship = { handleWorship() }
        shell.onSheetOpened = { kind ->
            if (::catalogSheet.isInitialized) catalogSheet.setSheetActive(kind == SheetKind.CATALOG)
            if (kind == SheetKind.CATALOG && ::catalogRepository.isInitialized) {
                catalogSheetOpen = true
                catalogRepository.onSheetOpened()
                applyCatalogLoadingSnapshot(catalogRepository.currentSnapshot())
                refreshLoading()
            }
        }
        shell.onSheetClosed = { kind ->
            if (kind == SheetKind.CATALOG) {
                if (::catalogSheet.isInitialized) catalogSheet.setSheetActive(false)
                if (::catalogRepository.isInitialized) {
                    catalogSheetOpen = false
                    catalogRepository.onSheetClosed()
                    applyCatalogLoadingSnapshot(catalogRepository.currentSnapshot())
                    refreshLoading()
                }
            }
        }
        shell.onPlayPause = { handlePlayPause() }
        shell.onRestart = { handleRestart() }
        shell.onWorshipMode = { handleWorship() }
        shell.onExitWorship = { handleExitWorship() }
        shell.onChangeWorshipPin = { handleChangeWorshipPin() }
        shell.onClearTrace = { handleClearTrace() }
        shell.onResetView = { handleResetView() }
        shell.onEpicyclesChanged = { value ->
            updateVisualSettings(settingsStore.current.copy(activeK = value))
        }
        shell.onSpeedChanged = { value ->
            updateVisualSettings(settingsStore.current.copy(speed = value))
        }
        shell.onLayersChanged = { circles, arms, bridges ->
            updateVisualSettings(
                settingsStore.current.copy(
                    showCircles = circles,
                    showArms = arms,
                    showGlyphBridges = bridges,
                ),
            )
        }
        shell.onBeatGlowChanged = { enabled ->
            updateVisualSettings(settingsStore.current.copy(beatGlow = enabled))
        }
        shell.onPlaybackSettingsChanged = { settings -> updatePlaybackSettings(settings) }
    }

    private fun applyEdgeToEdgeAndDarkSystemBars() {
        applyStudioSystemBars()
    }

    private fun applyStudioSystemBars() {
        val window = window
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.show(WindowInsets.Type.systemBars())
                controller.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                )
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        }
    }

    private fun enterImmersiveMode() {
        val window = window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                )
                controller.hide(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    private fun exitImmersiveMode() {
        applyStudioSystemBars()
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
        shell.setSpectrum(null)
        traceResolving = true
        refreshLoading()
        repository = CharacterRepository(applicationContext)
        stage.onTelemetry = TelemetryListener { theta, activeK, fps, tracePoints, omega ->
            shell.setTelemetry(theta, activeK, fps, tracePoints, omega, stage.beatMeterLevel())
        }
        stage.onCharacterAdvance = CharacterAdvanceListener { index ->
            onTimelineAdvanced(index)
        }

        executor.execute {
            try {
                val seedDir = SeedInstaller.ensureInstalled(applicationContext)
                val song = SeedSongParser.parse(seedDir)
                val lyricsText = readLocalLyricsText(song)
                val lyrics = parseLyricsOrNull(lyricsText)
                val trace = ChorusTraceResolver.resolve(song.title, song.sections, lyrics)
                val cjkSample = song.title.filter { org.infiniteworship.android.visual.GlyphRasterizer.isCjk(it) }.ifEmpty { "齊" }
                val resolved = Design.resolveCjkTypeface(applicationContext, cjkSample)
                val cjkFamily = resolved?.family ?: "unresolved"
                Log.i(
                    TAG,
                    "seed ready id=${song.songId} title=${song.title} sections=${song.sections?.size ?: 0} " +
                        "traceSource=${trace.source} traceChars=${trace.chars.size} " +
                        "cjkTypeface=${cjkFamily} dir=${seedDir.absolutePath}",
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    seedSong = song
                    seedReady = true
                    traceResolving = false
                    refreshLoading()
                    if (currentSong == null) {
                        currentSong = song
                        currentLyricsText = lyricsText
                        currentTrace = trace
                        currentChars = trace.chars
                        currentCharIndex = 0
                        applyChorusToStage()
                        loadCharacterAt(0)
                    }
                    if (pendingPlay) {
                        pendingPlay = false
                        handlePlayPause()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "seed install failed", e)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    seedReady = true
                    traceResolving = false
                    refreshLoading()
                    if (currentSong == null) {
                        val fallback = ChorusTraceResolver.resolve("", null, null)
                        currentLyricsText = null
                        currentTrace = fallback
                        currentChars = fallback.chars
                        currentCharIndex = 0
                        applyChorusToStage()
                        loadCharacterAt(0)
                    }
                    shell.showToast(e.message ?: "Seed install failed", error = true)
                    if (pendingPlay) {
                        pendingPlay = false
                        shell.showToast(getString(R.string.iw_error_no_song), error = true)
                    }
                }
            }
        }
    }

    private fun readLocalLyricsText(song: Song?): String? {
        val path = song?.lyricsUrl?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val file = File(path)
            if (!file.isFile) null else file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseLyricsOrNull(text: String?): List<LyricLine>? =
        if (text.isNullOrBlank()) {
            null
        } else {
            try {
                parseLrc(text)
            } catch (_: Exception) {
                null
            }
        }

    private fun traceSourceLabel(trace: ChorusTrace): String = when (trace.source) {
        ChorusTraceSource.CHORUS_SECTIONS -> getString(R.string.iw_trace_source_chorus, trace.chars.size)
        ChorusTraceSource.TITLE -> getString(R.string.iw_trace_source_title, trace.chars.size)
        ChorusTraceSource.LYRIC_LINE -> getString(R.string.iw_trace_source_lyric, trace.chars.size)
        ChorusTraceSource.FALLBACK_WORSHIP -> getString(R.string.iw_trace_source_worship, trace.chars.size)
    }

    private fun applyChorusToStage() {
        val trace = currentTrace
        val chars = currentChars
        arrivalCount = 0
        stage.setChorus(chars.size, currentCharIndex)
        chorusStrip.setTrace(trace)
        chorusStrip.setActiveIndex(currentCharIndex)
        if (trace != null) {
            shell.setChorus(traceSourceLabel(trace), trace.text)
        }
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
            characterBuilding = false
            refreshLoading()
            stage.setCharacter(null)
            shell.setSpectrum(null)
            chorusStrip.setCollecting(false)
            return
        }
        val safe = ((index % chars.size) + chars.size) % chars.size
        currentCharIndex = safe
        val codePoint = chars[safe]
        charRequestToken += 1
        val token = charRequestToken
        if (!Character.isValidCodePoint(codePoint) || Character.charCount(codePoint) != 1) {
            characterBuilding = false
            refreshLoading()
            stage.setCharacter(null)
            shell.setSpectrum(null)
            onCharacterReady(null)
            return
        }
        generation += 1
        val char = codePoint.toChar()
        characterBuilding = true
        refreshLoading()
        stage.setCharacter(null)
        shell.setSpectrum(null)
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
        characterBuilding = false
        refreshLoading()
        if (character == null) {
            // CharacterRepository caches null; leave the stage awaiting a
            // renderable character rather than crashing on an unsupported glyph.
            stage.setCharacter(null)
            shell.setSpectrum(null)
            chorusStrip.setTitle(getString(R.string.iw_stage_awaiting))
            schedulePrefetch()
            return
        }
        // OpenDesign resets character phase/trace when the glyph becomes ready.
        stage.seekCharacter(currentCharIndex)
        stage.setCharacter(character)
        shell.setSpectrum(character)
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
    // Integration hooks (#92/#94 call these)
    // ---------------------------------------------------------------------

    /** Playback/service hook: reflect play state for the visualizer. */
    fun setPlaying(playing: Boolean) {
        stage.setPlaying(playing)
        updateKeepScreenOn()
    }

    fun onAudibleBeat() {
        arrivalCount += 1
        stage.onAudibleBeat(arrivalCount)
    }

    /** Playback engine hook: caller-supplied audible arrival count. */
    fun onAudibleBeat(arrivalCount: Int) {
        this.arrivalCount = arrivalCount
        stage.onAudibleBeat(arrivalCount)
    }

    /** Remix jump hook: domain jumps never mutate Fourier cadence. */
    fun onJump(@Suppress("UNUSED_PARAMETER") index: Int) {
        stage.onJump()
    }

    fun restartVisual() {
        currentCharIndex = 0
        arrivalCount = 0
        stage.restart()
        chorusStrip.setActiveIndex(0)
        loadCharacterAt(0)
    }

    fun applySettings(settings: VisualSettings) {
        val normalized = settings.normalized()
        stage.setActiveK(normalized.activeK)
        stage.setSpeed(normalized.speed)
        stage.setLayers(normalized.showCircles, normalized.showArms, normalized.showGlyphBridges)
        stage.setBeatGlow(normalized.beatGlow)
        if (::shell.isInitialized) shell.setSettings(normalized)
    }

    fun updateVisualSettings(settings: VisualSettings) {
        val saved = settingsStore.save(settings)
        applySettings(saved)
    }

    fun updatePlaybackSettings(settings: PlaybackSettings) {
        val clamped = clampPlaybackSettings(settings)
        playbackSettings = clamped
        shell.setPlaybackSettings(clamped)
        val saved = PlaybackSettingsStore.save(applicationContext, clamped)
        shell.showPlaybackSettingsError(
            if (saved) null else getString(R.string.iw_settings_save_failed),
        )
        service?.setPlaybackSettings(clamped)
    }

    fun switchSong(song: Song?, lyricsText: String? = null) {
        currentSong = song
        currentLyricsText = lyricsText
        generation += 1
        charRequestToken += 1
        traceResolving = true
        refreshLoading()
        val lyrics = parseLyricsOrNull(lyricsText)
        val trace = ChorusTraceResolver.resolve(song?.title.orEmpty(), song?.sections, lyrics)
        traceResolving = false
        refreshLoading()
        currentTrace = trace
        currentChars = trace.chars
        currentCharIndex = 0
        applyChorusToStage()
        loadCharacterAt(0)
    }

    // ---------------------------------------------------------------------
    // Transport and shell actions
    // ---------------------------------------------------------------------

    private fun handlePlayPause() {
        val local = service
        if (local == null) {
            pendingPlay = true
            return
        }
        val current = local.currentState()
        when (current.status) {
            PlaybackStatus.LOADING -> Unit
            PlaybackStatus.PLAYING -> local.pause()
            PlaybackStatus.PAUSED -> local.play()
            PlaybackStatus.IDLE, PlaybackStatus.ERROR -> {
                if (!seedReady) {
                    pendingPlay = true
                    return
                }
                val snapshot = if (::libraryRepository.isInitialized) {
                    libraryRepository.currentSnapshot()
                } else {
                    null
                }
                val seedRemoved = isSeedRemovedPersisted()
                val cached = seedSong
                val seedId = cached?.songId
                val seedAllowed = !seedRemoved &&
                    (snapshot == null || !snapshot.initialized ||
                        (seedId != null && snapshot.songs.any {
                            it.songId == seedId && it.status == SongStatus.READY
                        }))
                if (seedAllowed && cached != null) {
                    requestNotificationPermissionIfNeeded()
                    local.loadSong(cached, autoplay = true)
                    return
                }
                val fallback = snapshot?.songs?.firstOrNull { it.status == SongStatus.READY }
                if (fallback != null) {
                    selectReadySong(fallback)
                    return
                }
                shell.showToast(getString(R.string.iw_error_no_song), error = true)
            }
        }
    }

    private fun handleRestart() {
        val local = service
        if (local == null) {
            shell.showToast(getString(R.string.iw_error_no_song), error = true)
            return
        }
        if (local.currentState().status == PlaybackStatus.LOADING) return
        restartVisual()
        local.restart()
    }

    private fun handleResetView() {
        stage.resetView()
        shell.showToast(getString(R.string.iw_toast_view_reset))
    }

    private fun handleClearTrace() {
        stage.clearTrace()
        shell.showToast(getString(R.string.iw_toast_trace_cleared))
    }

    private fun handleWorship() {
        if (::shell.isInitialized && shell.isWorshipMode()) {
            shell.onWorshipTouch()
            return
        }
        if (!WorshipPinStore.hasPin(this)) {
            showCreatePinDialog {
                promptPinningWarningIfNeeded { startWorship() }
            }
            return
        }
        promptPinningWarningIfNeeded { startWorship() }
    }

    private fun promptPinningWarningIfNeeded(onProceed: () -> Unit) {
        if (isPinningWarned()) {
            onProceed()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.iw_kiosk_warning_title)
            .setMessage(R.string.iw_kiosk_fallback_warning)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.iw_kiosk_continue) { _, _ ->
                setPinningWarned()
                onProceed()
            }
            .show()
    }

    private fun startWorship() {
        if (!::shell.isInitialized) return
        if (shell.isWorshipMode()) {
            shell.onWorshipTouch()
            return
        }
        shell.enterWorship()
        setWorshipPersisted(true)
        enterImmersiveMode()
        loadingSignals = loadingSignals.copy(worshipEntering = true)
        refreshLoading()
        ensurePlaybackForWorship()
        val activeStatus = service?.currentState()?.status
        if (activeStatus == PlaybackStatus.PLAYING ||
            activeStatus == PlaybackStatus.PAUSED ||
            activeStatus == PlaybackStatus.ERROR ||
            (activeStatus == PlaybackStatus.IDLE && !pendingPlay)
        ) {
            loadingSignals = loadingSignals.copy(worshipEntering = false)
            refreshLoading()
        }
        updateKeepScreenOn()
        if (started && resumed) requestKioskStart()
    }

    private fun maybeResumeWorship() {
        if (!isWorshipPersisted()) return
        if (!WorshipPinStore.hasPin(this)) {
            setWorshipPersisted(false)
            return
        }
        if (::shell.isInitialized && !shell.isWorshipMode()) {
            startWorship()
        }
    }

    private fun ensureWorshipForegroundState() {
        if (!::shell.isInitialized || !shell.isWorshipMode()) return
        enterImmersiveMode()
        shell.onWorshipTouch()
        if (KioskMode.isInLockTask(this)) {
            kioskRequestPending = false
            return
        }
        if (started && resumed) requestKioskStart()
    }

    private fun requestKioskStart() {
        if (KioskMode.isInLockTask(this)) {
            kioskRequestPending = false
            return
        }
        if (kioskRequestPending) return
        kioskRequestPending = true
        val locked = KioskMode.startKiosk(this)
        if (!locked) {
            kioskRequestPending = false
            if (started && resumed) {
                shell.showToast(getString(R.string.iw_kiosk_unavailable), error = true)
            }
        }
    }

    private fun worshipPrefs() =
        getSharedPreferences(PREFS_WORSHIP_UI, MODE_PRIVATE)

    private fun isWorshipPersisted(): Boolean =
        worshipPrefs().getBoolean(KEY_WORSHIP_ACTIVE, false)

    private fun setWorshipPersisted(active: Boolean) {
        worshipPrefs().edit().putBoolean(KEY_WORSHIP_ACTIVE, active).commit()
    }

    private fun isPinningWarned(): Boolean =
        worshipPrefs().getBoolean(KEY_PINNING_WARNED, false)

    private fun setPinningWarned() {
        worshipPrefs().edit().putBoolean(KEY_PINNING_WARNED, true).commit()
    }

    private fun handleWorshipToggle() {
        if (::shell.isInitialized && shell.isWorshipMode()) {
            handleExitWorship()
        } else {
            handleWorship()
        }
    }

    private fun handleExitWorship() {
        if (!::shell.isInitialized || !shell.isWorshipMode()) return
        if (pinDialog?.isShowing == true) return
        showExitPinDialog()
    }

    private fun showExitPinDialog() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.iw_worship_pin_enter)
            maxLines = 1
        }
        val error = TextView(this).apply {
            setTextColor(getColor(R.color.iw_danger))
            visibility = View.GONE
        }
        body.addView(input)
        body.addView(error)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.iw_exit_worship)
            .setView(body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.iw_worship_pin_unlock, null)
            .setNeutralButton(R.string.iw_worship_pin_use_admin, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                when (WorshipPinStore.verifyPin(this, input.text.toString())) {
                    PinCheck.OK -> {
                        dialog.dismiss()
                        finishExitWorship()
                    }
                    PinCheck.WRONG, PinCheck.NOT_SET -> {
                        error.setText(R.string.iw_worship_pin_wrong)
                        error.visibility = View.VISIBLE
                        input.setText("")
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                showAdminCodeDialog()
            }
        }
        dialog.setOnDismissListener {
            if (pinDialog === dialog) pinDialog = null
        }
        pinDialog = dialog
        dialog.show()
    }

    private fun showAdminCodeDialog() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.iw_worship_pin_admin_hint)
            maxLines = 1
        }
        val error = TextView(this).apply {
            setTextColor(getColor(R.color.iw_danger))
            visibility = View.GONE
        }
        body.addView(input)
        body.addView(error)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.iw_worship_admin_title)
            .setView(body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.iw_worship_pin_unlock, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (WorshipPinPolicy.validateAdminCode(input.text.toString(), BuildConfig.ADMIN_CODE)) {
                    WorshipPinStore.clearPin(this)
                    if (::shell.isInitialized) shell.setHasWorshipPin(false)
                    dialog.dismiss()
                    finishExitWorship()
                } else {
                    error.setText(R.string.iw_worship_admin_wrong)
                    error.visibility = View.VISIBLE
                    input.setText("")
                }
            }
        }
        pinDialog = dialog
        dialog.setOnDismissListener {
            if (pinDialog === dialog) pinDialog = null
        }
        dialog.show()
    }

    private fun showCreatePinDialog(onCreated: () -> Unit) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val message = TextView(this).apply {
            text = getString(R.string.iw_worship_pin_create)
        }
        val enter = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.iw_worship_pin_enter)
            maxLines = 1
        }
        val confirm = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.iw_worship_pin_confirm)
            maxLines = 1
        }
        val error = TextView(this).apply {
            setTextColor(getColor(R.color.iw_danger))
            visibility = View.GONE
        }
        body.addView(message)
        body.addView(enter)
        body.addView(confirm)
        body.addView(error)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.iw_worship_pin_title)
            .setView(body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.iw_worship_pin_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = enter.text.toString()
                val confirmPin = confirm.text.toString()
                val code = WorshipPinPolicy.validateNewPin(pin, confirmPin)
                if (code != null) {
                    val messageRes = when (code) {
                        "length" -> R.string.iw_worship_pin_length
                        "digits" -> R.string.iw_worship_pin_digits
                        else -> R.string.iw_worship_pin_mismatch
                    }
                    error.setText(messageRes)
                    error.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (!WorshipPinStore.setPin(this, pin)) {
                    error.setText(R.string.iw_worship_pin_save_failed)
                    error.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (::shell.isInitialized) shell.setHasWorshipPin(true)
                dialog.dismiss()
                onCreated()
            }
        }
        pinDialog = dialog
        dialog.setOnDismissListener {
            if (pinDialog === dialog) pinDialog = null
        }
        dialog.show()
    }

    private fun handleChangeWorshipPin() {
        if (!WorshipPinStore.hasPin(this)) return
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val prompt = TextView(this).apply {
            text = getString(R.string.iw_worship_pin_current_prompt)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.iw_worship_pin_enter)
            maxLines = 1
        }
        val error = TextView(this).apply {
            setTextColor(getColor(R.color.iw_danger))
            visibility = View.GONE
        }
        body.addView(prompt)
        body.addView(input)
        body.addView(error)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.iw_worship_pin_current_title)
            .setView(body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.iw_worship_pin_unlock, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (WorshipPinStore.verifyPin(this, input.text.toString()) == PinCheck.OK) {
                    dialog.dismiss()
                    showCreatePinDialog {}
                } else {
                    error.setText(R.string.iw_worship_pin_wrong)
                    error.visibility = View.VISIBLE
                    input.setText("")
                }
            }
        }
        dialog.show()
    }

    private fun finishExitWorship() {
        if (!::shell.isInitialized) return
        kioskRequestPending = false
        KioskMode.stopKiosk(this)
        setWorshipPersisted(false)
        loadingSignals = loadingSignals.copy(worshipEntering = false)
        refreshLoading()
        shell.exitWorship(returnFocus = true)
        exitImmersiveMode()
        // Issue #97: Worship exit removes FLAG_KEEP_SCREEN_ON. The next
        // playback/lifecycle/power-save/Worship-entry evaluation may re-apply it.
        clearKeepScreenOn()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun ensurePlaybackForWorship() {
        val local = service
        if (local == null) {
            pendingWorshipPlay = true
            return
        }
        when (local.currentState().status) {
            PlaybackStatus.PLAYING, PlaybackStatus.LOADING -> Unit
            PlaybackStatus.PAUSED -> local.play()
            PlaybackStatus.IDLE, PlaybackStatus.ERROR -> handlePlayPause()
        }
    }

    private fun resetForExternalRebind(serviceSong: Song?) {
        if (!::shell.isInitialized) return
        selectionToken += 1
        pendingSwitch = null
        preparingSongId = null
        refreshLoading()
        if (::librarySheet.isInitialized) librarySheet.setSelecting(null)
        if (serviceSong != null) {
            seedReady = true
            val lyricsText = readLocalLyricsText(serviceSong)
            switchSong(serviceSong, lyricsText)
            Log.i(
                TAG,
                "rebind song=${serviceSong.songId} char=0 theta=0 traceChars=${currentChars.size}",
            )
        } else {
            val localSong = currentSong
            if (localSong != null) {
                val lyricsText = currentLyricsText ?: readLocalLyricsText(localSong)
                switchSong(localSong, lyricsText)
                Log.i(
                    TAG,
                    "rebind-local song=${localSong.songId} char=0 theta=0 traceChars=${currentChars.size}",
                )
            }
        }
        updateKeepScreenOn()
    }

    private fun registerPowerSaveReceiver() {
        if (powerSaveReceiverRegistered) return
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(powerSaveReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(powerSaveReceiver, filter)
            }
            powerSaveReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Power save receiver registration failed", e)
        }
    }

    private fun unregisterPowerSaveReceiver() {
        if (!powerSaveReceiverRegistered) return
        powerSaveReceiverRegistered = false
        try {
            unregisterReceiver(powerSaveReceiver)
        } catch (_: Exception) {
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
        stage.setPlaying(state.status == PlaybackStatus.PLAYING)
        shell.setPlaybackState(state.status)
        loadingSignals = loadingSignals.copy(playbackLoading = state.status == PlaybackStatus.LOADING)
        if (state.status != PlaybackStatus.LOADING) {
            loadingSignals = loadingSignals.copy(worshipEntering = false)
        }
        if (state.status == PlaybackStatus.PLAYING || state.status == PlaybackStatus.ERROR) {
            if (preparingSongId != null) preparingSongId = null
        }
        refreshLoading()
        if (::catalogSheet.isInitialized) {
            catalogSheet.setPlayingSongId(
                if (state.status == PlaybackStatus.PLAYING) state.song?.songId else null,
            )
        }
        if (state.status == PlaybackStatus.ERROR) {
            state.error?.let { showErrorOnce(it) }
        } else {
            lastErrorMessage = null
        }
        val pending = pendingSwitch
        if (pending != null && pending.token == selectionToken) {
            when (state.status) {
                PlaybackStatus.PLAYING, PlaybackStatus.PAUSED -> {
                    if (state.song?.songId == pending.targetSongId) {
                        pendingSwitch = null
                        setSelectingSong(null)
                    }
                }
                PlaybackStatus.ERROR -> {
                    pendingSwitch = null
                    setSelectingSong(null)
                    restorePreviousAfterFailedSwitch(pending)
                }
                PlaybackStatus.IDLE, PlaybackStatus.LOADING -> Unit
            }
        }
        updateKeepScreenOn()
    }

    private fun showErrorOnce(message: String) {
        if (message == lastErrorMessage) return
        lastErrorMessage = message
        shell.showToast(message, error = true)
    }

    private fun updateKeepScreenOn() {
        val want = WorshipPolicy.shouldKeepScreenOn(
            playing = stage.isPlaying(),
            started = started,
            resumed = resumed,
            powerSave = isPowerSave(),
        )
        setKeepScreenOn(want)
    }

    private fun clearKeepScreenOn() {
        setKeepScreenOn(false)
    }

    private fun setKeepScreenOn(want: Boolean) {
        if (want == keepScreenOn) return
        keepScreenOn = want
        if (want) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun isPowerSave(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    private fun setupLibrary() {
        val api = BffClient(applicationContext)
        libraryRepository = LibraryRepository.create(applicationContext, api)
        catalogRepository = CatalogRepository.create(applicationContext, api, libraryRepository)
        librarySheet = LibrarySheetView(this).apply {
            onRefreshRequested = { libraryRepository.refreshLibrary() }
            onRetryRequested = { libraryRepository.refreshLibrary() }
            onSongSelected = { selectReadySong(it) }
            onRemoveConfirmed = { removeLibrarySong(it) }
        }
        catalogSheet = CatalogSheetView(this).apply {
            onRetryRequested = { catalogRepository.loadCatalog() }
            onQueryChanged = { catalogRepository.setQuery(it) }
            onImportRequested = { catalogRepository.importSong(it) }
            onPlayRequested = { selectReadySong(it) }
        }
        shell.sheetBody(SheetKind.LIBRARY).apply {
            removeAllViews()
            addView(
                librarySheet,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        shell.sheetBody(SheetKind.CATALOG).apply {
            removeAllViews()
            addView(
                catalogSheet,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        libraryRepository.addListener(libraryListener)
        catalogRepository.addListener(catalogListener)
        librarySheet.render(libraryRepository.currentSnapshot())
        catalogSheet.render(catalogRepository.currentSnapshot())
        libraryRepository.initialize()
        libraryRepository.refreshLibrary()
        catalogRepository.preload()
    }

    private fun isSeedRemovedPersisted(): Boolean =
        getSharedPreferences(LibraryRepository.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(LibraryRepository.KEY_SEED_REMOVED, false)

    private fun setSelectingSong(songId: String?) {
        if (::librarySheet.isInitialized) librarySheet.setSelecting(songId)
        if (::catalogSheet.isInitialized) catalogSheet.setSelecting(songId)
    }

    private fun applyCatalogLoadingSnapshot(snapshot: CatalogSnapshot) {
        lastCatalogLoading = catalogSheetOpen && snapshot.loading
        lastCatalogPending = catalogSheetOpen &&
            (snapshot.importingHash != null ||
                snapshot.pendingHash != null ||
                snapshot.rows.any {
                    it.state == CatalogRowState.IMPORTING || it.state == CatalogRowState.ANALYZING
                })
    }

    private fun refreshLoading() {
        if (!::shell.isInitialized) return
        val phase = LoadingPolicy.phase(
            loadingSignals.copy(
                songSwitching = preparingSongId != null,
                songPreparing = preparingSongId != null,
                characterBuilding = characterBuilding,
                traceResolving = traceResolving,
                libraryRefreshing = lastLibraryRefreshing,
                catalogLoading = lastCatalogLoading,
                catalogPending = lastCatalogPending,
            ),
        )
        val message = when (phase) {
            LoadingPhase.LOADING_SONG -> getString(R.string.iw_loading_song)
            LoadingPhase.PREPARING_SONG -> getString(R.string.iw_loading_preparing)
            LoadingPhase.ENTERING_WORSHIP -> getString(R.string.iw_loading_worship)
            LoadingPhase.BUILDING_CHARACTER -> getString(R.string.iw_loading_character)
            LoadingPhase.REFRESHING_LIBRARY -> getString(R.string.iw_loading_refresh)
            LoadingPhase.ANALYZING_SONG -> getString(R.string.iw_loading_analyzing)
            null -> null
        }
        shell.setLoadingMessage(message)
    }

    private fun selectReadySong(song: Song) {
        if (song.status != SongStatus.READY) return
        val local = service
        if (local == null) {
            setSelectingSong(null)
            shell.showToast(getString(R.string.iw_error_load_failed), error = true)
            return
        }
        if (local.currentState().status == PlaybackStatus.LOADING) {
            setSelectingSong(null)
            return
        }
        selectionToken += 1
        val token = selectionToken
        val previousSong = currentSong
        val previousLyrics = currentLyricsText
        if (local.currentState().status == PlaybackStatus.PLAYING) {
            local.pause()
        }
        setSelectingSong(song.songId)
        preparingSongId = song.songId
        refreshLoading()
        libraryRepository.prepareSong(song) { result ->
            if (isFinishing || isDestroyed) return@prepareSong
            if (token != selectionToken) {
                if (preparingSongId == song.songId) {
                    preparingSongId = null
                    refreshLoading()
                }
                return@prepareSong
            }
            val prepared = result.getOrNull()
            if (prepared == null) {
                preparingSongId = null
                refreshLoading()
                setSelectingSong(null)
                shell.showToast(
                    result.exceptionOrNull()?.message ?: getString(R.string.iw_error_load_failed),
                    error = true,
                )
                return@prepareSong
            }
            val activeService = service
            if (activeService == null) {
                preparingSongId = null
                refreshLoading()
                setSelectingSong(null)
                shell.showToast(getString(R.string.iw_error_load_failed), error = true)
                return@prepareSong
            }
            val lyricsText = readLocalLyricsText(prepared)
            requestNotificationPermissionIfNeeded()
            pendingSwitch = PendingSwitch(token, previousSong, previousLyrics, prepared.songId)
            switchSong(prepared, lyricsText)
            preparingSongId = null
            refreshLoading()
            activeService.loadSong(prepared, autoplay = true)
        }
    }

    private fun restorePreviousAfterFailedSwitch(pending: PendingSwitch) {
        val previous = pending.previousSong
        if (previous == null) {
            service?.stop()
            switchSong(null)
            return
        }
        val lyrics = pending.previousLyricsText ?: readLocalLyricsText(previous)
        switchSong(previous, lyrics)
        service?.loadSong(previous, autoplay = false)
    }

    private fun removeLibrarySong(song: Song) {
        val local = service
        val loadedSongId = local?.currentState()?.song?.songId ?: currentSong?.songId
        if (loadedSongId == song.songId) {
            selectionToken += 1
            pendingSwitch = null
            preparingSongId = null
            refreshLoading()
            setSelectingSong(null)
            local?.stop()
            val snapshot = if (::libraryRepository.isInitialized) {
                libraryRepository.currentSnapshot()
            } else {
                null
            }
            val cachedSeed = seedSong
            val seedVisible = cachedSeed != null &&
                !isSeedRemovedPersisted() &&
                song.songId != cachedSeed.songId &&
                snapshot?.songs?.any {
                    it.songId == cachedSeed.songId && it.status == SongStatus.READY
                } == true
            val fallback = if (seedVisible) cachedSeed else null
            switchSong(fallback, readLocalLyricsText(fallback))
        }
        librarySheet.setRemoving(song.songId)
        libraryRepository.removeSong(song) { result ->
            if (isFinishing || isDestroyed) return@removeSong
            librarySheet.setRemoving(null)
            if (result.isFailure) {
                val message = result.exceptionOrNull()?.message
                shell.showToast(
                    if (!message.isNullOrBlank()) message else getString(R.string.iw_error_remove_failed),
                    error = true,
                )
            }
        }
    }

    private data class PendingSwitch(
        val token: Int,
        val previousSong: Song?,
        val previousLyricsText: String?,
        val targetSongId: String,
    )

    companion object {
        private const val TAG = "IW"
        private const val REQUEST_NOTIFICATIONS = 9106
        private const val PREFS_WORSHIP_UI = "worship_ui"
        private const val KEY_WORSHIP_ACTIVE = "worship_active"
        private const val KEY_PINNING_WARNED = "pinning_warned"
    }
}
