package org.infiniteworship.android

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.util.Log
import android.widget.TextView
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.seed.SeedInstaller
import org.infiniteworship.android.seed.SeedSongParser
import org.infiniteworship.android.visual.GlyphRasterizer
import java.util.concurrent.Executors

/**
 * Placeholder launch Activity (issue #85): dark OpenDesign-token shell over
 * `#05070b`, edge-to-edge with safe-area insets, and the first-launch seed
 * installation check showing the parsed seed Song. Issue #93 replaces the
 * placeholder content with the full OpenDesign stage/HUD/Control Surface.
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyEdgeToEdgeAndDarkSystemBars()
        applySafeAreaInsets(findViewById(R.id.root))
        loadSeedIntoPlaceholder()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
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
        val statusView = findViewById<TextView>(R.id.seedStatus)
        val detailView = findViewById<TextView>(R.id.seedDetail)
        statusView.text = "SEED INSTALLING…"

        // Copying ~5 MB of seed assets and parsing song.json runs off the main thread.
        executor.execute {
            try {
                // Single call: ensureInstalled + parse, reusing the installed seed directory.
                val seedDir = SeedInstaller.ensureInstalled(applicationContext)
                val song: Song = SeedSongParser.parse(seedDir)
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
    }
}
