package org.infiniteworship.android

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.TextView
import org.infiniteworship.android.audio.PlaybackService
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.JumpEvent
import org.infiniteworship.android.model.PlaybackState
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.seed.SeedInstaller
import org.infiniteworship.android.visual.GlyphRasterizer
import java.util.concurrent.Executors

/**
 * Placeholder launch Activity (issue #85/#91): dark OpenDesign-token shell
 * over `#05070b`, edge-to-edge with safe-area insets, seed installation
 * diagnostics, and provisional transport controls bound to PlaybackService.
 * Issue #93 replaces the placeholder content with the full OpenDesign
 * stage/HUD/Control Surface.
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()

    private var service: PlaybackService? = null
    private var serviceBound = false
    private var pendingPlay = false
    private var seedSong: Song? = null
    private var lastState: PlaybackState = PlaybackState()

    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var playPauseButton: Button

    private val serviceListener = object : PlaybackService.Listener {
        override fun onStateChanged(state: PlaybackState) {
            lastState = state
            renderState(state)
        }

        override fun onBeat(beat: Beat) {
            statusView.text = "PLAYING · beat ${beat.id} · ${beat.start}s"
        }

        override fun onJump(jump: JumpEvent) {
            if (jump.count > 0) {
                statusView.text = "JUMP #${jump.count} · ${jump.from.id} → ${jump.to.id}"
            }
        }

        override fun onError(message: String) {
            statusView.text = "ERROR"
            detailView.text = message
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
            renderState(state)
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
        applyEdgeToEdgeAndDarkSystemBars()
        applySafeAreaInsets(findViewById(R.id.root))
        statusView = findViewById(R.id.seedStatus)
        detailView = findViewById(R.id.seedDetail)
        playPauseButton = findViewById(R.id.playPauseButton)
        findViewById<Button>(R.id.restartButton).setOnClickListener {
            service?.restart()
        }
        findViewById<Button>(R.id.stopButton).setOnClickListener {
            service?.stop()
        }
        playPauseButton.setOnClickListener {
            handlePlayPause()
        }
        loadSeedIntoPlaceholder()
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, PlaybackService::class.java)
        serviceBound = bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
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
        executor.shutdownNow()
        super.onDestroy()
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
                statusView.text = "SEED LOADING…"
                executor.execute {
                    try {
                        val seed = SeedInstaller.loadSeedSong(applicationContext)
                        seedSong = seed
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                service?.loadSong(seed, autoplay = true)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "seed play load failed", e)
                        runOnUiThread {
                            statusView.text = "SEED ERROR"
                            detailView.text = e.message ?: e.javaClass.simpleName
                        }
                    }
                }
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

    private fun renderState(state: PlaybackState) {
        val song = state.song
        playPauseButton.text = if (state.status == PlaybackStatus.PLAYING) {
            getString(R.string.iw_pause)
        } else {
            getString(R.string.iw_play)
        }
        playPauseButton.contentDescription = playPauseButton.text
        when (state.status) {
            PlaybackStatus.IDLE -> {
                statusView.text = "IDLE"
            }
            PlaybackStatus.LOADING -> {
                statusView.text = "LOADING"
            }
            PlaybackStatus.PLAYING -> {
                val beat = state.currentBeat
                statusView.text = if (beat != null) {
                    "PLAYING · beat ${beat.id} · ${beat.start}s"
                } else {
                    "PLAYING"
                }
            }
            PlaybackStatus.PAUSED -> {
                statusView.text = "PAUSED"
            }
            PlaybackStatus.ERROR -> {
                statusView.text = "ERROR"
            }
        }
        if (song != null) {
            detailView.text = buildString {
                append(song.title)
                append(" · ")
                append(song.source)
                state.error?.let {
                    append("\n")
                    append(it)
                }
            }
        } else if (state.error != null) {
            detailView.text = state.error
        }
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
        // Dark system bars (light icons) on the dark #05070b window.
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

    private fun loadSeedIntoPlaceholder() {
        statusView.text = "SEED INSTALLING…"

        // Copying ~5 MB of seed assets and parsing song.json runs off the main thread.
        executor.execute {
            try {
                // Single call: ensureInstalled + parse, reusing the installed seed directory.
                val seedDir = SeedInstaller.ensureInstalled(applicationContext)
                val song: Song = SeedInstaller.loadSeedSong(applicationContext)
                seedSong = song
                val cjkSample = song.title.filter { GlyphRasterizer.isCjk(it) }.ifEmpty { "齊" }
                val resolved = Design.resolveCjkTypeface(cjkSample)
                val cjkFamily = resolved?.family ?: "unresolved"
                val titleGlyphsRendered = if (resolved == null) {
                    false
                } else {
                    val rasterizer = GlyphRasterizer()
                    try {
                        cjkSample.all { ch -> rasterizer.rasterize(ch) != null }
                    } finally {
                        rasterizer.close()
                    }
                }
                Log.i(
                    TAG,
                    "seed ready id=${song.songId} title=${song.title} sections=${song.sections?.size ?: 0} " +
                        "cjkTypeface=$cjkFamily titleGlyphsRendered=$titleGlyphsRendered " +
                        "dir=${seedDir.absolutePath}",
                )
                runOnUiThread {
                    statusView.text = "SEED READY · ${song.songId} · ${song.status.wire}"
                    detailView.text = buildString {
                        append(song.title)
                        append(" · ")
                        append(song.source)
                        song.sections?.let { append(" · ${it.size} sections") }
                        append(" · CJK typeface ")
                        append(cjkFamily)
                        append("\n")
                        append(seedDir.absolutePath)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "seed install failed", e)
                runOnUiThread {
                    statusView.text = "SEED ERROR"
                    detailView.text = e.message ?: e.javaClass.simpleName
                }
            }
        }
    }

    companion object {
        private const val TAG = "IW"
        private const val REQUEST_NOTIFICATIONS = 9106
    }
}
