package org.infiniteworship.android.ui

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.view.animation.Interpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.infiniteworship.android.Design
import org.infiniteworship.android.R
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.visual.ChorusStripView
import org.infiniteworship.android.visual.FourierCharacter
import org.infiniteworship.android.visual.FourierVisualizerView
import org.infiniteworship.android.visual.StageDrawTickListener
import org.infiniteworship.android.visual.VisualSettings
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.min

/**
 * Complete OpenDesign Activity shell (issue #93): HUD, stage footer/caption,
 * Worship placeholders, side panel / right drawer, Library/Catalog/Settings
 * sheet shell, scrim, and toast, all wired to MainActivity callbacks.
 */
class ActivityShell(
    private val activity: Activity,
    private val root: FrameLayout,
    private val stage: FourierVisualizerView,
) {
    val chorusStrip: ChorusStripView
    val worshipBrandView: TextView
    val worshipExitButton: Button

    var onChorusCharacterClick: ((Int) -> Unit)? = null
    var onHudLibrary: (() -> Unit)? = null
    var onHudCatalog: (() -> Unit)? = null
    var onHudSettings: (() -> Unit)? = null
    var onHudWorship: (() -> Unit)? = null
    var onControlsToggle: (() -> Unit)? = null
    var onSheetOpened: ((SheetKind) -> Unit)? = null
    var onSheetClosed: ((SheetKind) -> Unit)? = null

    var onPlayPause: (() -> Unit)? = null
    var onRestart: (() -> Unit)? = null
    var onWorshipMode: (() -> Unit)? = null
    var onClearTrace: (() -> Unit)? = null
    var onResetView: (() -> Unit)? = null
    var onEpicyclesChanged: ((Int) -> Unit)? = null
    var onSpeedChanged: ((Double) -> Unit)? = null
    var onLayersChanged: ((Boolean, Boolean, Boolean) -> Unit)? = null
    var onBeatGlowChanged: ((Boolean) -> Unit)? = null
    var onPlaybackSettingsChanged: ((PlaybackSettings) -> Unit)? = null
    var onExitWorship: (() -> Unit)? = null

    private val density = activity.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val enterInterpolator: Interpolator =
        AnimationUtils.loadInterpolator(activity, R.interpolator.iw_enter)

    private var currentConfiguration = Configuration(activity.resources.configuration)
    private var currentLayout: ShellLayout = ShellPolicy.layoutFor(
        activity.resources.configuration.screenWidthDp,
        activity.resources.configuration.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH,
    )
    private var drawerMode = true
    private var panelOpen = false
    private var sheetOpener: View? = null
    private var catalogEnabled = true
    private var activeSheetCallback: SheetKind? = null
    private var contentRightInsetPx = 0
    private var transitionSeq = 0L
    private var activeTransitionSeq = 0L

    private var baseHudRightMargin = 0
    private var baseFooterSideMargin = 0
    private var baseWorshipRightMargin = 0

    // HUD
    private val hudRoot = LinearLayout(activity)
    private val hudTopRow = LinearLayout(activity)
    private val brandView = LinearLayout(activity)
    private val brandEyebrow: TextView
    private val brandTitleRow = LinearLayout(activity)
    private val brandTitle: TextView
    private val brandEm: TextView
    private val telemetryGroup = LinearLayout(activity)
    private val thetaReadout: HudReadout
    private val kReadout: HudReadout
    private val fpsReadout: HudReadout
    private val actionsFlow: FlowLayout
    private val libraryButton: Button
    private val catalogButton: Button
    private val settingsButton: Button
    private val worshipButton: Button
    private val controlsButton: Button

    // Footer
    private val footer = LinearLayout(activity)
    private val liveDot = LiveDotView(activity)
    private val statusText: TextView
    private val footerDivider = View(activity)
    private val traceText: TextView
    private val hintText: TextView

    // Caption
    private val captionHost = LinearLayout(activity)

    // Worship chrome (issue #97)
    private val worshipCaptionHost = LinearLayout(activity)
    private val worshipCaptionLabel: TextView
    private val worshipCaptionChar: TextView
    private val cjkTypeface: Typeface = resolveCjkTypeface(activity)
    private var worshipActive = false
    private val hideWorshipChromeRunnable = Runnable { setWorshipChromeHidden(true) }

    // Scrim
    private val scrim = View(activity)

    // Panel / drawer
    private val panelHost = FrameLayout(activity)
    private val panelShadow = View(activity)
    private val panelContent = FrameLayout(activity)
    private val panelBorder = View(activity)
    private val controlSurface = ControlSurfaceView(activity)

    // Sheets
    private val sheetHostFrame = FrameLayout(activity)
    private val sheetShadow = View(activity)
    private val sheetContent = FrameLayout(activity)
    private val sheetBorder = View(activity)
    private val sheetHost = SheetHostView(activity)

    // Toast
    private val toastView: TextView
    private val toastHideRunnable = Runnable { hideToast() }

    private var lastPlaybackStatus = PlaybackStatus.IDLE
    private var lastThetaMilli = Int.MIN_VALUE
    private var lastActiveK = Int.MIN_VALUE
    private var lastFps = Int.MIN_VALUE
    private var lastTracePoints = Int.MIN_VALUE
    private var lastThetaText = ""
    private var lastKText = ""
    private var lastFpsText = ""
    private var lastTraceText = ""

    private class HudReadout(
        val root: LinearLayout,
        val label: TextView,
        val value: TextView,
    )

    init {
        // ---- HUD views ----
        brandView.orientation = LinearLayout.VERTICAL
        brandEyebrow = monoText(
            activity,
            activity.getString(R.string.iw_brand_eyebrow),
            9f,
            R.color.iw_amber,
            tracking = 0.22f,
        ).apply { maxLines = 1 }
        brandView.addView(brandEyebrow)
        brandTitleRow.orientation = LinearLayout.HORIZONTAL
        brandTitleRow.gravity = Gravity.CENTER_VERTICAL
        brandTitle = monoText(
            activity,
            activity.getString(R.string.iw_brand_title),
            13f,
            R.color.iw_ink,
            bold = true,
            tracking = 0.13f,
        ).apply { maxLines = 1 }
        brandEm = monoText(
            activity,
            activity.getString(R.string.iw_brand_em),
            13f,
            R.color.iw_muted,
            tracking = 0.13f,
        ).apply { maxLines = 1 }
        brandTitleRow.addView(brandTitle)
        brandTitleRow.addView(
            brandEm,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = px(4f) },
        )
        brandView.addView(
            brandTitleRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = px(3f) },
        )

        telemetryGroup.orientation = LinearLayout.HORIZONTAL
        telemetryGroup.gravity = Gravity.CENTER_VERTICAL
        telemetryGroup.contentDescription = "Live telemetry"
        telemetryGroup.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        thetaReadout = buildReadout(
            activity.getString(R.string.iw_readout_theta_label),
            activity.getString(R.string.iw_readout_theta_default),
        )
        kReadout = buildReadout(
            activity.getString(R.string.iw_readout_k_label),
            activity.getString(R.string.iw_readout_k_default),
        )
        fpsReadout = buildReadout(
            activity.getString(R.string.iw_readout_fps_label),
            activity.getString(R.string.iw_readout_fps_empty),
        )
        telemetryGroup.addView(thetaReadout.root)
        telemetryGroup.addView(kReadout.root)
        telemetryGroup.addView(fpsReadout.root)

        actionsFlow = FlowLayout(activity).apply {
            alignEnd = true
        }
        libraryButton = ghostButton(activity, activity.getString(R.string.iw_action_library)) {
            onHudLibrary?.invoke()
        }.apply { contentDescription = activity.getString(R.string.iw_action_library) }
        catalogButton = ghostButton(activity, activity.getString(R.string.iw_action_catalog)) {
            onHudCatalog?.invoke()
        }.apply { contentDescription = activity.getString(R.string.iw_action_catalog) }
        settingsButton = ghostButton(activity, activity.getString(R.string.iw_action_settings)) {
            onHudSettings?.invoke()
        }.apply { contentDescription = activity.getString(R.string.iw_action_settings) }
        worshipButton = primaryButton(activity, activity.getString(R.string.iw_action_worship)) {
            onHudWorship?.invoke()
        }.apply { contentDescription = activity.getString(R.string.iw_action_worship) }
        controlsButton = ghostButton(activity, activity.getString(R.string.iw_action_controls)) {
            togglePanel()
            onControlsToggle?.invoke()
        }.apply { contentDescription = activity.getString(R.string.iw_action_controls) }
        for (button in listOf(libraryButton, catalogButton, settingsButton, worshipButton, controlsButton)) {
            actionsFlow.addView(
                button,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        hudRoot.background = activity.getDrawable(R.drawable.iw_hud_surface)
        hudRoot.orientation = LinearLayout.HORIZONTAL
        hudRoot.gravity = Gravity.CENTER_VERTICAL

        // ---- Footer views ----
        footer.orientation = LinearLayout.HORIZONTAL
        footer.gravity = Gravity.CENTER_VERTICAL
        footer.isClickable = false
        footer.isFocusable = false
        statusText = monoText(
            activity,
            activity.getString(R.string.iw_stage_paused),
            9f,
            R.color.iw_muted_2,
            tracking = 0.13f,
        ).apply { maxLines = 1 }
        footerDivider.setBackgroundColor(activity.getColor(R.color.iw_line_strong))
        traceText = monoText(
            activity,
            activity.getString(R.string.iw_stage_trace_zero),
            9f,
            R.color.iw_muted_2,
            tracking = 0.13f,
        ).apply { maxLines = 1 }
        hintText = monoText(
            activity,
            activity.getString(R.string.iw_stage_hint_mouse),
            9f,
            R.color.iw_muted_2,
            tracking = 0.13f,
        ).apply {
            maxLines = 1
            gravity = Gravity.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_END
        }
        val footerLeft = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(liveDot, LinearLayout.LayoutParams(px(5f), px(5f)))
            addView(
                statusText,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = px(8f) },
            )
            addView(
                footerDivider,
                LinearLayout.LayoutParams(px(1f), px(10f)).apply {
                    marginStart = px(8f)
                    marginEnd = px(8f)
                },
            )
            addView(
                traceText,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        footer.addView(
            footerLeft,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        footer.addView(
            hintText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // ---- Caption / Chorus strip ----
        chorusStrip = ChorusStripView(activity).apply {
            onCharacterClick = { index -> onChorusCharacterClick?.invoke(index) }
            onCaptionChanged = { syncWorshipCaption() }
        }
        captionHost.orientation = LinearLayout.VERTICAL
        captionHost.gravity = Gravity.CENTER_HORIZONTAL
        captionHost.clipChildren = false
        captionHost.clipToPadding = false
        captionHost.addView(
            chorusStrip,
            LinearLayout.LayoutParams(px(currentLayout.stripMaxWidthDp.toFloat()), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        captionHost.addView(
            chorusStrip.captionView(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = px(4f) },
        )

        // ---- Worship chrome (issue #97) ----
        worshipCaptionLabel = monoText(
            activity,
            "NOW TRACING",
            9f,
            R.color.iw_worship_brand,
            tracking = 0.32f,
        ).apply {
            maxLines = 1
            gravity = Gravity.CENTER
        }
        worshipCaptionChar = monoText(
            activity,
            "—",
            26f,
            R.color.iw_worship_ink,
            tracking = 0.2f,
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setShadowLayer(24f * density, 0f, 0f, Color.parseColor("#3D45E6FF"))
        }
        worshipCaptionHost.orientation = LinearLayout.VERTICAL
        worshipCaptionHost.gravity = Gravity.CENTER_HORIZONTAL
        worshipCaptionHost.isClickable = false
        worshipCaptionHost.isFocusable = false
        worshipCaptionHost.visibility = View.GONE
        worshipCaptionHost.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        worshipCaptionHost.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        worshipCaptionHost.addView(
            worshipCaptionLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        worshipCaptionHost.addView(
            worshipCaptionChar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = px(10f) },
        )
        worshipBrandView = monoText(
            activity,
            activity.getString(R.string.iw_worship_brand),
            9f,
            R.color.iw_worship_brand,
            tracking = 0.24f,
        ).apply {
            maxLines = 1
            visibility = View.GONE
            isClickable = false
        }
        worshipExitButton = ghostButton(
            activity,
            activity.getString(R.string.iw_exit_worship),
        ) {
            onExitWorship?.invoke()
        }.apply {
            contentDescription = activity.getString(R.string.iw_exit_worship)
            visibility = View.GONE
        }

        // ---- Scrim ----
        scrim.setBackgroundColor(activity.getColor(R.color.iw_scrim))
        scrim.visibility = View.GONE
        scrim.isClickable = true
        scrim.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scrim.setOnClickListener {
            if (sheetHost.isOpen()) closeSheet() else if (drawerMode && panelOpen) closePanel()
        }

        // ---- Panel / drawer host ----
        panelHost.clipChildren = false
        panelHost.clipToPadding = false
        panelShadow.background = shadowGradient(
            activity.getColor(R.color.iw_shadow_panel),
        )
        panelContent.setBackgroundColor(activity.getColor(R.color.iw_panel))
        panelBorder.setBackgroundColor(activity.getColor(R.color.iw_line))
        panelContent.addView(
            controlSurface,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        panelContent.addView(
            panelBorder,
            FrameLayout.LayoutParams(px(1f), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.TOP),
        )
        panelHost.addView(
            panelShadow,
            FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.TOP),
        )
        panelHost.addView(
            panelContent,
            FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.TOP),
        )
        panelHost.visibility = View.GONE
        controlSurface.onClose = { closePanel() }
        controlSurface.onPlayPause = { onPlayPause?.invoke() }
        controlSurface.onRestart = { onRestart?.invoke() }
        controlSurface.onWorshipMode = { onWorshipMode?.invoke() }
        controlSurface.onClearTrace = { onClearTrace?.invoke() }
        controlSurface.onResetView = { onResetView?.invoke() }
        controlSurface.onEpicyclesChanged = { onEpicyclesChanged?.invoke(it) }
        controlSurface.onSpeedChanged = { onSpeedChanged?.invoke(it) }
        controlSurface.onLayersChanged = { c, a, b -> onLayersChanged?.invoke(c, a, b) }
        controlSurface.onBeatGlowChanged = { onBeatGlowChanged?.invoke(it) }

        // ---- Sheet host ----
        sheetHostFrame.clipChildren = false
        sheetHostFrame.clipToPadding = false
        sheetShadow.background = shadowGradient(activity.getColor(R.color.iw_shadow_drawer))
        sheetContent.setBackgroundColor(activity.getColor(R.color.iw_panel))
        sheetBorder.setBackgroundColor(activity.getColor(R.color.iw_line_strong))
        sheetContent.addView(
            sheetHost,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        sheetContent.addView(
            sheetBorder,
            FrameLayout.LayoutParams(px(1f), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.TOP),
        )
        sheetHostFrame.addView(
            sheetShadow,
            FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.TOP),
        )
        sheetHostFrame.addView(
            sheetContent,
            FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.TOP),
        )
        sheetHostFrame.visibility = View.GONE
        sheetHost.onCloseRequested = { closeSheet() }
        sheetHost.onSettingsChanged = { onPlaybackSettingsChanged?.invoke(it) }

        // ---- Toast ----
        toastView = monoText(
            activity,
            "",
            10f,
            R.color.iw_ink_dim,
            tracking = 0.04f,
        ).apply {
            background = activity.getDrawable(R.drawable.iw_toast_bg)
            setPadding(px(13f), px(10f), px(13f), px(10f))
            setLineSpacing(0f, 1.5f)
            alpha = 0f
            translationY = px(8f).toFloat()
            visibility = View.INVISIBLE
            isClickable = false
            isFocusable = false
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        // ---- Root child order (stage is already index 0) ----
        root.addView(
            captionHost,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )
        root.addView(
            footer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        root.addView(
            hudRoot,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )
        root.addView(
            worshipBrandView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        root.addView(
            worshipExitButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ),
        )
        root.addView(
            worshipCaptionHost,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )
        root.addView(
            scrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            panelHost,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.END,
            ),
        )
        root.addView(
            sheetHostFrame,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.END,
            ),
        )
        root.addView(
            toastView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply { setMargins(0, 0, px(20f), px(20f)) },
        )

        stage.onDrawTick = StageDrawTickListener { frameTimeNanos -> liveDot.onDrawTick(frameTimeNanos) }
        applyLayout(currentLayout)
    }

    fun applyConfiguration(config: Configuration) {
        currentConfiguration = Configuration(config)
        val touchDevice = config.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
        val layout = ShellPolicy.layoutFor(config.screenWidthDp, touchDevice)
        applyLayout(layout)
    }

    fun setPlaybackState(status: PlaybackStatus) {
        lastPlaybackStatus = status
        val playing = status == PlaybackStatus.PLAYING
        val statusRes = when (status) {
            PlaybackStatus.LOADING -> R.string.iw_stage_loading
            PlaybackStatus.PLAYING -> R.string.iw_stage_live
            else -> R.string.iw_stage_paused
        }
        statusText.text = activity.getString(statusRes)
        liveDot.setPlaying(playing, animate = true)
        controlSurface.setPlaybackState(status)
    }

    fun setSettings(settings: VisualSettings) {
        controlSurface.setSettings(settings)
    }

    fun setPlaybackSettings(settings: PlaybackSettings) {
        sheetHost.setPlaybackSettings(settings)
    }

    fun showPlaybackSettingsError(message: String?) {
        sheetHost.showSettingsError(message)
    }

    fun setChorus(sourceLabel: String, text: String) {
        controlSurface.setChorus(sourceLabel, text)
    }

    fun setSpectrum(character: FourierCharacter?) {
        controlSurface.setSpectrum(character)
    }

    fun setTelemetry(
        theta: Double,
        activeK: Int,
        fps: Int,
        tracePoints: Int,
        omega: Double,
        beatMeter: Float,
    ) {
        val thetaMilli = (theta * 1000.0).roundToInt()
        if (thetaMilli != lastThetaMilli) {
            lastThetaMilli = thetaMilli
            val formatted = String.format(Locale.ROOT, "%.3f", theta)
            if (formatted != lastThetaText) {
                lastThetaText = formatted
                thetaReadout.value.text = formatted
            }
        }
        if (activeK != lastActiveK) {
            lastActiveK = activeK
            val formatted = "$activeK / 1024"
            if (formatted != lastKText) {
                lastKText = formatted
                kReadout.value.text = formatted
            }
        }
        if (fps != lastFps) {
            lastFps = fps
            val formatted = if (fps > 0) fps.toString() else activity.getString(R.string.iw_readout_fps_empty)
            if (formatted != lastFpsText) {
                lastFpsText = formatted
                fpsReadout.value.text = formatted
            }
        }
        if (tracePoints != lastTracePoints) {
            lastTracePoints = tracePoints
            val formatted = "TRACE ${String.format(Locale.ROOT, "%04d", tracePoints)} PTS"
            if (formatted != lastTraceText) {
                lastTraceText = formatted
                traceText.text = formatted
            }
        }
        controlSurface.setTelemetry(tracePoints, theta, omega, beatMeter)
    }

    private fun beginTransition(): Long {
        val token = ++transitionSeq
        activeTransitionSeq = token
        stage.setTransitionActive(true)
        return token
    }

    private fun endTransition(token: Long) {
        if (token != activeTransitionSeq) return
        activeTransitionSeq = 0L
        stage.setTransitionActive(false)
    }

    private fun clearTransitions() {
        transitionSeq += 1
        activeTransitionSeq = 0L
        stage.setTransitionActive(false)
    }

    fun openSheet(kind: SheetKind) {
        if (worshipActive) return
        if (kind == SheetKind.CATALOG && !catalogEnabled) return
        if (activeSheetCallback != null && activeSheetCallback != kind) notifySheetClosed()
        sheetOpener = when (kind) {
            SheetKind.LIBRARY -> libraryButton
            SheetKind.CATALOG -> catalogButton
            SheetKind.SETTINGS -> settingsButton
        }
        clearTransitions()
        panelHost.animate().cancel()
        panelHost.visibility = View.GONE
        panelOpen = false
        if (!drawerMode) {
            applyContentRightInset(0)
        }
        scrim.animate().cancel()
        scrim.visibility = View.VISIBLE
        scrim.alpha = 1f
        val wasVisible = sheetHostFrame.visibility == View.VISIBLE
        sheetHost.open(kind)
        clearTransitions()
        sheetHostFrame.animate().cancel()
        if (!wasVisible) {
            sheetHostFrame.visibility = View.VISIBLE
            sheetHostFrame.translationX = sheetHostWidthPx().toFloat()
            val duration = Design.motionDuration(activity, 280L)
            if (duration <= 0L) {
                sheetHostFrame.translationX = 0f
            } else {
                val token = beginTransition()
                sheetHostFrame.animate()
                    .translationX(0f)
                    .setDuration(duration)
                    .setInterpolator(enterInterpolator)
                    .withEndAction { endTransition(token) }
                    .start()
            }
        } else {
            sheetHostFrame.translationX = 0f
        }
        updateControlsState()
        sheetHost.focusClose()
        activeSheetCallback = kind
        onSheetOpened?.invoke(kind)
    }

    fun closeSheet() {
        closeSheet(returnFocus = true)
    }

    private fun closeSheet(returnFocus: Boolean) {
        if (!sheetHost.isOpen()) return
        notifySheetClosed()
        val sideMode = !drawerMode
        clearTransitions()
        sheetHostFrame.animate().cancel()
        val target = sheetHostWidthPx().toFloat()
        val duration = Design.motionDuration(activity, 280L)
        val finish = {
            sheetHost.close()
            sheetHostFrame.visibility = View.GONE
            sheetHostFrame.translationX = 0f
            if (sideMode) {
                panelOpen = true
                panelHost.visibility = View.VISIBLE
                panelHost.translationX = 0f
                applyContentRightInset(panelWidthPx())
            } else {
                panelOpen = false
                panelHost.visibility = View.GONE
                applyContentRightInset(0)
            }
            scrim.visibility = View.GONE
            updateControlsState()
            if (returnFocus) {
                val opener = sheetOpener
                if (opener != null && opener.visibility == View.VISIBLE && opener.isAttachedToWindow) {
                    opener.requestFocus()
                }
            }
            sheetOpener = null
        }
        if (duration <= 0L) {
            finish()
        } else {
            val token = beginTransition()
            sheetHostFrame.animate()
                .translationX(target)
                .setDuration(duration)
                .setInterpolator(enterInterpolator)
                .withEndAction {
                    endTransition(token)
                    finish()
                }
                .start()
        }
    }

    private fun hideSheetImmediate(restorePanel: Boolean) {
        notifySheetClosed()
        clearTransitions()
        sheetHostFrame.animate().cancel()
        sheetHost.close()
        sheetHostFrame.visibility = View.GONE
        sheetHostFrame.translationX = 0f
        sheetOpener = null
        if (restorePanel) {
            panelOpen = true
            panelHost.visibility = View.VISIBLE
            panelHost.translationX = 0f
            scrim.visibility = View.GONE
            applyContentRightInset(panelWidthPx())
        } else {
            applyContentRightInset(0)
        }
    }

    fun sheetBody(kind: SheetKind): LinearLayout = sheetHost.bodyFor(kind)

    fun isWorshipMode(): Boolean = worshipActive

    fun enterWorship() {
        if (worshipActive) {
            showWorshipChrome()
            return
        }
        clearTransitions()
        sheetHostFrame.animate().cancel()
        sheetHost.close()
        sheetHostFrame.visibility = View.GONE
        sheetHostFrame.translationX = 0f
        sheetOpener = null
        panelHost.animate().cancel()
        panelHost.visibility = View.GONE
        panelHost.translationX = 0f
        panelOpen = !drawerMode
        scrim.animate().cancel()
        scrim.visibility = View.GONE
        worshipActive = true
        hudRoot.visibility = View.GONE
        footer.visibility = View.GONE
        captionHost.visibility = View.GONE
        applyContentRightInset(0)
        worshipBrandView.visibility = View.VISIBLE
        worshipExitButton.visibility = View.VISIBLE
        worshipCaptionHost.visibility = View.VISIBLE
        worshipBrandView.alpha = 1f
        worshipExitButton.alpha = 1f
        worshipCaptionHost.alpha = 1f
        controlSurface.setMode(true)
        syncWorshipCaption()
        showWorshipChrome()
        if (worshipExitButton.isAttachedToWindow) worshipExitButton.requestFocus()
    }

    fun exitWorship(returnFocus: Boolean = true) {
        if (!worshipActive) return
        handler.removeCallbacks(hideWorshipChromeRunnable)
        worshipBrandView.animate().cancel()
        worshipExitButton.animate().cancel()
        worshipCaptionHost.animate().cancel()
        worshipActive = false
        worshipBrandView.alpha = 1f
        worshipExitButton.alpha = 1f
        worshipCaptionHost.alpha = 1f
        worshipBrandView.visibility = View.GONE
        worshipExitButton.visibility = View.GONE
        worshipCaptionHost.visibility = View.GONE
        hudRoot.visibility = View.VISIBLE
        footer.visibility = View.VISIBLE
        captionHost.visibility = View.VISIBLE
        controlSurface.setMode(false)
        clearTransitions()
        panelHost.animate().cancel()
        sheetHostFrame.animate().cancel()
        scrim.animate().cancel()
        scrim.visibility = View.GONE
        if (!drawerMode) {
            panelOpen = true
            panelHost.translationX = 0f
            panelHost.alpha = 1f
            panelHost.visibility = if (sheetHost.isOpen()) View.GONE else View.VISIBLE
            applyContentRightInset(if (sheetHost.isOpen()) 0 else panelWidthPx())
        } else {
            panelOpen = false
            panelHost.translationX = 0f
            panelHost.visibility = View.GONE
            applyContentRightInset(0)
        }
        updateControlsState()
        if (returnFocus && worshipButton.visibility == View.VISIBLE && worshipButton.isAttachedToWindow) {
            worshipButton.requestFocus()
        }
    }

    fun onWorshipTouch() {
        if (worshipActive) showWorshipChrome()
    }

    private fun showWorshipChrome() {
        if (!worshipActive) return
        animateWorshipChrome(brand = 1f, caption = 1f, exit = 1f)
        handler.removeCallbacks(hideWorshipChromeRunnable)
        handler.postDelayed(
            hideWorshipChromeRunnable,
            activity.resources.getInteger(R.integer.iw_worship_auto_hide_ms).toLong(),
        )
    }

    private fun setWorshipChromeHidden(hidden: Boolean) {
        if (!worshipActive) return
        if (hidden) {
            animateWorshipChrome(
                brand = 0f,
                caption = 0f,
                exit = WorshipPolicy.HIDDEN_EXIT_ALPHA,
            )
        } else {
            animateWorshipChrome(brand = 1f, caption = 1f, exit = 1f)
        }
    }

    private fun animateWorshipChrome(brand: Float, caption: Float, exit: Float) {
        worshipBrandView.animate().cancel()
        worshipExitButton.animate().cancel()
        worshipCaptionHost.animate().cancel()
        val brandDuration = Design.motionDuration(activity, 450L)
        if (brandDuration <= 0L) {
            worshipBrandView.alpha = brand
            worshipExitButton.alpha = exit
        } else {
            worshipBrandView.animate().alpha(brand).setDuration(brandDuration).start()
            worshipExitButton.animate().alpha(exit).setDuration(brandDuration).start()
        }
        val captionDuration = Design.motionDuration(activity, 600L)
        if (captionDuration <= 0L) {
            worshipCaptionHost.alpha = caption
        } else {
            worshipCaptionHost.animate().alpha(caption).setDuration(captionDuration).start()
        }
    }

    private fun syncWorshipCaption() {
        val label = chorusStrip.captionLabelText()
        val text = chorusStrip.captionCharText()
        worshipCaptionLabel.text = label
        worshipCaptionChar.text = text
        val cjk = WorshipPolicy.isCjkCaption(text)
        worshipCaptionChar.typeface = if (cjk) cjkTypeface else Typeface.MONOSPACE
        worshipCaptionChar.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (cjk) {
                WorshipPolicy.cjkCaptionSizeSp(currentLayout.widthDp)
            } else {
                WorshipPolicy.latinCaptionSizeSp(currentLayout.widthDp)
            },
        )
        worshipCaptionChar.letterSpacing = if (cjk) 0.04f else 0.2f
        val maxWidth = px(WorshipPolicy.captionMaxWidthDp(currentLayout.widthDp))
        worshipCaptionLabel.maxWidth = maxWidth
        worshipCaptionChar.maxWidth = maxWidth
    }

    fun setCatalogEnabled(enabled: Boolean) {
        if (catalogEnabled == enabled) return
        catalogEnabled = enabled
        catalogButton.isEnabled = enabled
        catalogButton.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled && sheetHost.currentKind() == SheetKind.CATALOG) closeSheet()
    }

    fun handleBack(): Boolean {
        if (worshipActive) {
            onExitWorship?.invoke()
            return true
        }
        if (sheetHost.isOpen()) {
            closeSheet()
            return true
        }
        if (drawerMode && panelOpen) {
            closePanel()
            return true
        }
        return false
    }

    fun showToast(message: String, error: Boolean = false) {
        handler.removeCallbacks(toastHideRunnable)
        toastView.animate().cancel()
        val rootWidth = if (root.width > 0) root.width else activity.resources.displayMetrics.widthPixels
        toastView.maxWidth = min(px(360f), (rootWidth - px(40f)).coerceAtLeast(px(80f)))
        toastView.text = message
        if (toastView.visibility != View.VISIBLE) {
            toastView.alpha = 0f
            toastView.translationY = px(8f).toFloat()
            toastView.visibility = View.VISIBLE
        }
        val duration = Design.motionDuration(activity, 180L)
        if (duration <= 0L) {
            toastView.alpha = 1f
            toastView.translationY = 0f
        } else {
            toastView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(duration)
                .setInterpolator(enterInterpolator)
                .start()
        }
        handler.postDelayed(toastHideRunnable, if (error) 4000L else 2800L)
    }

    private fun hideToast() {
        val duration = Design.motionDuration(activity, 180L)
        toastView.animate().cancel()
        if (duration <= 0L) {
            toastView.alpha = 0f
            toastView.translationY = px(8f).toFloat()
            toastView.visibility = View.INVISIBLE
        } else {
            toastView.animate()
                .alpha(0f)
                .translationY(px(8f).toFloat())
                .setDuration(duration)
                .withEndAction {
                    if (toastView.alpha <= 0f) toastView.visibility = View.INVISIBLE
                }
                .start()
        }
    }

    fun destroy() {
        activeSheetCallback = null
        onSheetOpened = null
        onSheetClosed = null
        handler.removeCallbacksAndMessages(null)
        stage.onDrawTick = null
        clearTransitions()
        liveDot.setPlaying(false, animate = false)
        toastView.animate().cancel()
        panelHost.animate().cancel()
        sheetHostFrame.animate().cancel()
        scrim.animate().cancel()
        worshipBrandView.animate().cancel()
        worshipExitButton.animate().cancel()
        worshipCaptionHost.animate().cancel()
    }

    private fun notifySheetClosed() {
        val kind = activeSheetCallback ?: return
        activeSheetCallback = null
        onSheetClosed?.invoke(kind)
    }

    private fun togglePanel() {
        if (worshipActive) return
        if (sheetHost.isOpen()) {
            hideSheetImmediate(restorePanel = !drawerMode)
            if (!drawerMode) {
                updateControlsState()
                return
            }
        } else if (!drawerMode) {
            return
        }
        if (panelOpen) closePanel() else openPanel()
    }

    private fun openPanel() {
        if (worshipActive || !drawerMode) return
        clearTransitions()
        panelHost.animate().cancel()
        scrim.animate().cancel()
        panelOpen = true
        panelHost.visibility = View.VISIBLE
        panelHost.translationX = panelHostWidthPx().toFloat()
        panelHost.alpha = 1f
        scrim.visibility = View.VISIBLE
        scrim.alpha = 1f
        applyContentRightInset(0)
        val duration = Design.motionDuration(activity, 280L)
        if (duration <= 0L) {
            panelHost.translationX = 0f
        } else {
            val token = beginTransition()
            panelHost.animate()
                .translationX(0f)
                .setDuration(duration)
                .setInterpolator(enterInterpolator)
                .withEndAction { endTransition(token) }
                .start()
        }
        updateControlsState()
    }

    private fun closePanel() {
        if (!drawerMode || !panelOpen) return
        clearTransitions()
        panelHost.animate().cancel()
        panelOpen = false
        val target = panelHostWidthPx().toFloat()
        val duration = Design.motionDuration(activity, 280L)
        if (duration <= 0L) {
            panelHost.translationX = target
            panelHost.visibility = View.GONE
        } else {
            val token = beginTransition()
            panelHost.animate()
                .translationX(target)
                .setDuration(duration)
                .setInterpolator(enterInterpolator)
                .withEndAction {
                    endTransition(token)
                    if (!panelOpen) panelHost.visibility = View.GONE
                }
                .start()
        }
        if (!sheetHost.isOpen()) scrim.visibility = View.GONE
        updateControlsState()
        if (controlsButton.visibility == View.VISIBLE) controlsButton.requestFocus()
    }

    private fun updateControlsState() {
        val expanded = if (drawerMode) panelOpen else true
        controlsButton.isSelected = expanded
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            controlsButton.stateDescription = activity.getString(
                if (expanded) R.string.iw_state_expanded else R.string.iw_state_collapsed,
            )
        }
    }

    private fun applyLayout(layout: ShellLayout) {
        currentLayout = layout
        drawerMode = layout.drawerMode
        val touch = layout.touchTargets
        val compact = layout.compactHud

        // HUD structure and typography
        detach(brandView)
        detach(telemetryGroup)
        detach(actionsFlow)
        detach(hudTopRow)
        hudRoot.removeAllViews()
        brandEyebrow.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compact) 8f else 9f)
        brandEyebrow.letterSpacing = if (compact) 0.18f else 0.22f
        brandTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compact) 10f else 13f)
        brandTitle.letterSpacing = if (compact) 0.10f else 0.13f
        brandEm.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compact) 10f else 13f)
        brandTitleRow.visibility = if (layout.tiny) View.GONE else View.VISIBLE
        brandEm.visibility = if (compact) View.GONE else View.VISIBLE

        val readoutLabelSp = if (compact) 7f else 8f
        val readoutValueSp = if (compact) 10f else 12f
        val readoutMinWidth = px(if (compact) 62f else 72f)
        val readoutGap = px(if (compact) 14f else 20f)
        for ((index, readout) in listOf(thetaReadout, kReadout, fpsReadout).withIndex()) {
            readout.label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, readoutLabelSp)
            readout.value.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, readoutValueSp)
            readout.label.letterSpacing = 0.14f
            readout.value.letterSpacing = 0.04f
            readout.root.minimumWidth = readoutMinWidth
            val lp = readout.root.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            lp.marginStart = if (index == 0) 0 else readoutGap
            readout.root.layoutParams = lp
        }
        fpsReadout.root.visibility = if (compact) View.GONE else View.VISIBLE

        actionsFlow.hGapPx = px(if (compact) 5f else 8f)
        actionsFlow.vGapPx = px(if (compact) 5f else 8f)
        actionsFlow.alignEnd = true
        val actionTextSp = when {
            layout.tiny -> 7.5f
            compact -> 8f
            else -> 10f
        }
        val actionHPad = when {
            layout.tiny -> 6f
            compact -> 8f
            else -> 12f
        }
        val actionVPad = if (compact) 6f else 8f
        val actionTracking = if (compact) 0.08f else 0.11f
        val actionMinHeight = when {
            touch -> 44f
            compact -> 32f
            else -> 38f
        }
        for (button in listOf(libraryButton, catalogButton, settingsButton, worshipButton, controlsButton)) {
            applyButtonMetrics(button, actionMinHeight, actionHPad, actionVPad, actionTextSp, actionTracking)
        }
        controlsButton.visibility = if (drawerMode) View.VISIBLE else View.GONE

        if (!compact) {
            hudRoot.orientation = LinearLayout.HORIZONTAL
            hudRoot.gravity = Gravity.CENTER_VERTICAL
            hudRoot.setPadding(px(20f), px(12f), px(20f), px(12f))
            hudRoot.minimumHeight = px(64f)
            baseHudRightMargin = 0
            hudRoot.addView(
                brandView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            hudRoot.addView(
                telemetryGroup,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = px(24f) },
            )
            hudRoot.addView(
                actionsFlow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = px(20f) },
            )
        } else {
            hudRoot.orientation = LinearLayout.VERTICAL
            hudRoot.gravity = Gravity.NO_GRAVITY
            hudRoot.setPadding(px(13f), px(9f), px(13f), px(9f))
            hudRoot.minimumHeight = px(64f)
            baseHudRightMargin = 0
            hudTopRow.orientation = LinearLayout.HORIZONTAL
            hudTopRow.gravity = Gravity.CENTER_VERTICAL
            hudTopRow.removeAllViews()
            hudTopRow.addView(
                brandView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            hudTopRow.addView(
                actionsFlow,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = px(12f)
                },
            )
            hudRoot.addView(
                hudTopRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            hudRoot.addView(
                telemetryGroup,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = px(7f) },
            )
        }

        // Footer
        val footerLp = footer.layoutParams as FrameLayout.LayoutParams
        baseFooterSideMargin = px(if (compact) 13f else 20f)
        footerLp.setMargins(baseFooterSideMargin, 0, baseFooterSideMargin, px(14f))
        footer.layoutParams = footerLp
        statusText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (layout.small) 8f else 9f)
        footerDivider.visibility = if (layout.small) View.GONE else View.VISIBLE
        traceText.visibility = if (layout.small) View.GONE else View.VISIBLE
        hintText.visibility = if (compact) View.GONE else View.VISIBLE
        hintText.text = activity.getString(
            if (currentConfiguration.touchscreen == Configuration.TOUCHSCREEN_FINGER) {
                R.string.iw_stage_hint_touch
            } else {
                R.string.iw_stage_hint_mouse
            },
        )

        // Caption / chorus strip
        val captionLp = captionHost.layoutParams as FrameLayout.LayoutParams
        captionLp.bottomMargin = px(if (compact) 42f else 48f)
        captionLp.leftMargin = 0
        captionHost.setPadding(px(if (compact) 13f else 20f), 0, px(if (compact) 13f else 20f), 0)
        captionHost.layoutParams = captionLp
        val stripLp = chorusStrip.layoutParams as LinearLayout.LayoutParams
        stripLp.width = px(layout.stripMaxWidthDp.toFloat())
        stripLp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        chorusStrip.layoutParams = stripLp
        chorusStrip.applyTouchMode(touch)
        chorusStrip.setCaptionMaxWidth(px(layout.captionMaxWidthDp.toFloat()))

        // Worship chrome
        applyButtonMetrics(worshipExitButton, if (touch) 44f else 36f, 11f, 8f, 9f, 0.10f)
        val worshipBrandLp = worshipBrandView.layoutParams as FrameLayout.LayoutParams
        worshipBrandLp.setMargins(px(24f), px(20f), 0, 0)
        worshipBrandView.layoutParams = worshipBrandLp
        val worshipExitLp = worshipExitButton.layoutParams as FrameLayout.LayoutParams
        baseWorshipRightMargin = px(18f)
        worshipExitLp.setMargins(0, px(14f), baseWorshipRightMargin, 0)
        worshipExitButton.layoutParams = worshipExitLp
        val worshipCaptionLp = worshipCaptionHost.layoutParams as FrameLayout.LayoutParams
        worshipCaptionLp.setMargins(
            0,
            0,
            0,
            px(WorshipPolicy.captionBottomMarginDp(currentConfiguration.screenHeightDp)),
        )
        worshipCaptionHost.layoutParams = worshipCaptionLp
        if (worshipActive) syncWorshipCaption()

        // Panel / drawer host geometry
        val panelWidthPx = px(layout.panelWidthDp.toFloat())
        val shadowWidthPx = px(layout.shadowWidthDp.toFloat())
        val hostWidthPx = panelWidthPx + shadowWidthPx
        val panelHostLp = panelHost.layoutParams as FrameLayout.LayoutParams
        panelHostLp.width = hostWidthPx
        panelHostLp.height = ViewGroup.LayoutParams.MATCH_PARENT
        panelHost.layoutParams = panelHostLp
        val panelShadowLp = panelShadow.layoutParams as FrameLayout.LayoutParams
        panelShadowLp.width = shadowWidthPx
        panelShadowLp.height = ViewGroup.LayoutParams.MATCH_PARENT
        panelShadow.layoutParams = panelShadowLp
        panelShadow.visibility = if (shadowWidthPx > 0) View.VISIBLE else View.GONE
        val panelContentLp = panelContent.layoutParams as FrameLayout.LayoutParams
        panelContentLp.width = panelWidthPx
        panelContentLp.height = ViewGroup.LayoutParams.MATCH_PARENT
        panelContent.layoutParams = panelContentLp
        panelBorder.setBackgroundColor(
            activity.getColor(if (drawerMode) R.color.iw_line_strong else R.color.iw_line),
        )
        panelShadow.background = shadowGradient(
            activity.getColor(if (drawerMode) R.color.iw_shadow_drawer else R.color.iw_shadow_panel),
        )
        controlSurface.applyLayout(layout)

        // Sheet host geometry (drawer width rule at all widths)
        val sheetWidthDp = if (layout.small) {
            layout.widthDp
        } else {
            minOf(390, floor(layout.widthDp * 0.92f).toInt())
        }
        val sheetShadowWidthPx = if (layout.small) 0 else px(24f)
        val sheetContentWidthPx = px(sheetWidthDp.toFloat())
        val sheetHostWidthPx = sheetContentWidthPx + sheetShadowWidthPx
        val sheetHostLp = sheetHostFrame.layoutParams as FrameLayout.LayoutParams
        sheetHostLp.width = sheetHostWidthPx
        sheetHostLp.height = ViewGroup.LayoutParams.MATCH_PARENT
        sheetHostFrame.layoutParams = sheetHostLp
        val sheetShadowLp = sheetShadow.layoutParams as FrameLayout.LayoutParams
        sheetShadowLp.width = sheetShadowWidthPx
        sheetShadowLp.height = ViewGroup.LayoutParams.MATCH_PARENT
        sheetShadow.layoutParams = sheetShadowLp
        sheetShadow.visibility = if (sheetShadowWidthPx > 0) View.VISIBLE else View.GONE
        val sheetContentLp = sheetContent.layoutParams as FrameLayout.LayoutParams
        sheetContentLp.width = sheetContentWidthPx
        sheetContentLp.height = ViewGroup.LayoutParams.MATCH_PARENT
        sheetContent.layoutParams = sheetContentLp
        sheetHost.applyLayout(layout)

        // Side vs drawer settle (Worship hides all Studio panel chrome)
        if (worshipActive) {
            clearTransitions()
            panelHost.animate().cancel()
            sheetHostFrame.animate().cancel()
            panelHost.visibility = View.GONE
            sheetHostFrame.visibility = View.GONE
            scrim.visibility = View.GONE
            applyContentRightInset(0)
            syncWorshipCaption()
        } else if (!drawerMode) {
            clearTransitions()
            panelHost.animate().cancel()
            panelOpen = true
            panelHost.translationX = 0f
            panelHost.alpha = 1f
            panelHost.visibility = if (sheetHost.isOpen()) View.GONE else View.VISIBLE
            if (!sheetHost.isOpen()) {
                scrim.visibility = View.GONE
                applyContentRightInset(panelWidthPx)
            } else {
                applyContentRightInset(0)
            }
        } else {
            clearTransitions()
            panelHost.animate().cancel()
            panelHost.translationX = 0f
            panelOpen = false
            panelHost.visibility = View.GONE
            if (!sheetHost.isOpen()) {
                scrim.visibility = View.GONE
            }
            applyContentRightInset(0)
        }
        updateControlsState()
    }

    private fun applyContentRightInset(insetPx: Int) {
        contentRightInsetPx = insetPx
        val stageLp = stage.layoutParams as? FrameLayout.LayoutParams
        if (stageLp != null) {
            stageLp.rightMargin = insetPx
            stage.layoutParams = stageLp
        }
        val hudLp = hudRoot.layoutParams as FrameLayout.LayoutParams
        hudLp.rightMargin = baseHudRightMargin + insetPx
        hudRoot.layoutParams = hudLp
        val footerLp = footer.layoutParams as FrameLayout.LayoutParams
        footerLp.rightMargin = baseFooterSideMargin + insetPx
        footer.layoutParams = footerLp
        val captionLp = captionHost.layoutParams as FrameLayout.LayoutParams
        captionLp.rightMargin = insetPx
        captionHost.layoutParams = captionLp
        val worshipLp = worshipExitButton.layoutParams as FrameLayout.LayoutParams
        worshipLp.rightMargin = baseWorshipRightMargin + insetPx
        worshipExitButton.layoutParams = worshipLp
    }

    private fun panelWidthPx(): Int = px(currentLayout.panelWidthDp.toFloat())

    private fun panelHostWidthPx(): Int =
        px((currentLayout.panelWidthDp + currentLayout.shadowWidthDp).toFloat())

    private fun sheetHostWidthPx(): Int {
        val lp = sheetHostFrame.layoutParams
        return if (lp != null && lp.width > 0) lp.width else px(414f)
    }

    private fun buildReadout(label: String, value: String): HudReadout {
        val labelView = monoText(activity, label, 8f, R.color.iw_muted_2, tracking = 0.14f).apply {
            maxLines = 1
        }
        val valueView = monoText(activity, value, 12f, R.color.iw_cyan, tracking = 0.04f).apply {
            maxLines = 1
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(labelView)
            addView(
                valueView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = px(2f) },
            )
        }
        return HudReadout(root, labelView, valueView)
    }

    private fun shadowGradient(shadowColor: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.TRANSPARENT, shadowColor),
        )

    private fun detach(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun px(value: Float): Int = dp(activity, value)
}
