package org.infiniteworship.android.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.infiniteworship.android.Design
import org.infiniteworship.android.R
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.visual.FourierCharacter
import org.infiniteworship.android.visual.SpectrumView
import org.infiniteworship.android.visual.VisualSettings
import java.util.Locale
import kotlin.math.roundToInt

/**
 * OpenDesign Control Surface panel (v3 §6): LIVE TWEAKS header + ScrollView
 * body with read-only Chorus Lyrics, Motion, Layers, Playback, Beat Glow,
 * Harmonic Spectrum, and Telemetry. Owned by ActivityShell; panel background,
 * border, and shadow live on the host wrapper.
 */
class ControlSurfaceView(context: Context) : LinearLayout(context) {

    var onClose: (() -> Unit)? = null
    var onPlayPause: (() -> Unit)? = null
    var onRestart: (() -> Unit)? = null
    var onWorshipMode: (() -> Unit)? = null
    var onClearTrace: (() -> Unit)? = null
    var onResetView: (() -> Unit)? = null
    var onEpicyclesChanged: ((Int) -> Unit)? = null
    var onSpeedChanged: ((Double) -> Unit)? = null
    var onLayersChanged: ((Boolean, Boolean, Boolean) -> Unit)? = null
    var onBeatGlowChanged: ((Boolean) -> Unit)? = null

    private val closeButton: Button

    private val chorusMeta: TextView
    private val chorusBox: MaxHeightScrollView
    private val chorusText: TextView

    private val epicyclesOutput: TextView
    private val epicyclesSlider: IwSlider
    private val speedOutput: TextView
    private val speedSlider: IwSlider

    private val circlesSwitch: IwSwitch
    private val armsSwitch: IwSwitch
    private val bridgesSwitch: IwSwitch
    private val beatGlowSwitch: IwSwitch
    private val switchRows = ArrayList<LinearLayout>()

    private val playButton: Button
    private val restartButton: Button
    private val worshipModeButton: Button
    private val clearButton: Button
    private val resetButton: Button
    private val actionGapStart = ArrayList<LinearLayout.LayoutParams>()
    private val actionGapTop = ArrayList<LinearLayout.LayoutParams>()

    private val runStateMeta: TextView
    private val beatStateMeta: TextView
    private val beatFill: View

    private val spectrumView: SpectrumView
    private val dominantReadout: TextView
    private val radiusReadout: TextView

    private val traceReadout: TextView
    private val thetaReadout: TextView
    private val omegaReadout: TextView
    private val modeReadout: TextView

    private var beatGlowEnabled = VisualSettings.DEFAULT_BEAT_GLOW
    private var lastPlaybackStatus = PlaybackStatus.IDLE
    private var lastTracePoints = Int.MIN_VALUE
    private var lastThetaMilli = Int.MIN_VALUE
    private var lastOmegaMilli = Int.MIN_VALUE

    init {
        orientation = VERTICAL

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(context, 18f), dp(context, 18f), dp(context, 18f), dp(context, 16f))
            background = context.getDrawable(R.drawable.iw_panel_header_surface)
        }
        val titles = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        titles.addView(
            monoText(context, context.getString(R.string.iw_panel_eyebrow), 8f, R.color.iw_amber, tracking = 0.20f),
        )
        titles.addView(
            monoText(context, context.getString(R.string.iw_panel_title), 15f, R.color.iw_ink, tracking = 0.06f),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 5f) },
        )
        header.addView(
            titles,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        val headerActions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val synced = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        synced.addView(
            LiveDotView(context).apply { setStaticCyan() },
            LinearLayout.LayoutParams(dp(context, 5f), dp(context, 5f)),
        )
        synced.addView(
            monoText(context, context.getString(R.string.iw_panel_synced), 8f, R.color.iw_cyan, tracking = 0.12f),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 6f) },
        )
        headerActions.addView(synced)
        val close = ghostButton(context, context.getString(R.string.iw_panel_close)) { onClose?.invoke() }.apply {
            contentDescription = context.getString(R.string.iw_panel_close_aria)
            visibility = View.GONE
        }
        closeButton = close
        applyButtonMetrics(closeButton, 30f, 8f, 6f, 9f, 0.11f)
        headerActions.addView(
            closeButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 8f) },
        )
        header.addView(headerActions)
        addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val bodyScroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
        }
        val bodyContent = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(context, 18f), 0, dp(context, 18f), dp(context, 18f))
            clipToPadding = false
        }
        bodyScroll.addView(
            bodyContent,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(
            bodyScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // 1. Chorus Lyrics (read-only)
        val chorusMetaView = metaText(context, "—")
        chorusMeta = chorusMetaView
        val chorusSection = newSection(context, R.string.iw_section_chorus_lyrics, chorusMetaView)
        chorusSection.addView(
            fieldLabel(context, context.getString(R.string.iw_field_chorus_text)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(context, 6f) }
            },
        )
        val cjkTypeface = resolveCjkTypeface()
        val chorusTextView = TextView(context).apply {
            typeface = cjkTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(context.getColor(R.color.iw_ink))
            letterSpacing = 0.04f
            setLineSpacing(0f, 1.55f)
            includeFontPadding = false
            text = context.getString(R.string.iw_stage_still_collecting)
            setTextIsSelectable(false)
        }
        chorusText = chorusTextView
        val box = MaxHeightScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
            background = context.getDrawable(R.drawable.iw_input_surface)
            setPadding(dp(context, 11f), dp(context, 9f), dp(context, 11f), dp(context, 9f))
            minHeightPx = dp(context, 76f)
            maxHeightPx = (150f * resources.configuration.fontScale * resources.displayMetrics.density).toInt()
            addView(
                chorusTextView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        chorusBox = box
        chorusSection.addView(
            chorusBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        chorusSection.addView(
            helpText(context, context.getString(R.string.iw_help_chorus_lyrics)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 8f) }
            },
        )
        addBodySection(bodyContent, chorusSection, divider = true)

        // 2. Motion
        val motionMeta = metaText(context, context.getString(R.string.iw_meta_dft_n))
        val motionSection = newSection(context, R.string.iw_section_motion, motionMeta)
        val kOutput = monoText(context, VisualSettings.DEFAULT_ACTIVE_K.toString(), 12f, R.color.iw_cyan, bold = true)
        epicyclesOutput = kOutput
        val kSlider = IwSlider(context).apply {
            setLabel(context.getString(R.string.iw_label_epicycles))
            valueLabel = { progress -> (progress + 1).toString() }
            setRange(FourierCharacter.K_MAX - FourierCharacter.K_MIN, VisualSettings.DEFAULT_ACTIVE_K - 1)
            onValueChanged = { progress ->
                val k = progress + 1
                epicyclesOutput.text = k.toString()
                onEpicyclesChanged?.invoke(k)
            }
        }
        epicyclesSlider = kSlider
        motionSection.addView(
            motionControl(
                context,
                context.getString(R.string.iw_label_epicycles),
                epicyclesOutput,
                epicyclesSlider,
                context.getString(R.string.iw_scale_k_min),
                context.getString(R.string.iw_scale_k_mid),
                context.getString(R.string.iw_scale_k_max),
                topMarginDp = 0f,
            ),
        )
        val sOutput = monoText(context, formatSpeed(VisualSettings.DEFAULT_SPEED), 12f, R.color.iw_cyan, bold = true)
        speedOutput = sOutput
        val sSlider = IwSlider(context).apply {
            setLabel(context.getString(R.string.iw_label_drawing_speed))
            valueLabel = { progress -> formatSpeed(speedForProgress(progress)) }
            setRange(SPEED_STEPS, speedProgressFor(VisualSettings.DEFAULT_SPEED))
            onValueChanged = { progress ->
                val speed = speedForProgress(progress)
                speedOutput.text = formatSpeed(speed)
                onSpeedChanged?.invoke(speed)
            }
        }
        speedSlider = sSlider
        motionSection.addView(
            motionControl(
                context,
                context.getString(R.string.iw_label_drawing_speed),
                speedOutput,
                speedSlider,
                context.getString(R.string.iw_scale_speed_min),
                context.getString(R.string.iw_scale_speed_mid),
                context.getString(R.string.iw_scale_speed_max),
                topMarginDp = 15f,
            ),
        )
        addBodySection(bodyContent, motionSection, divider = true)

        // 3. Layers
        val layersMeta = metaText(context, context.getString(R.string.iw_meta_visible_surface))
        val layersSection = newSection(context, R.string.iw_section_layers, layersMeta)
        val circleRow = IwSwitchRow(context, context.getString(R.string.iw_label_epicycle_circles))
        circlesSwitch = circleRow.switch
        circlesSwitch.onCheckedChange = { notifyLayers() }
        layersSection.addView(circleRow.row)
        val armsRow = IwSwitchRow(context, context.getString(R.string.iw_label_linkage_arms))
        armsSwitch = armsRow.switch
        armsSwitch.onCheckedChange = { notifyLayers() }
        layersSection.addView(armsRow.row)
        val bridgesRow = IwSwitchRow(context, context.getString(R.string.iw_label_jump_bridges))
        bridgesSwitch = bridgesRow.switch
        bridgesSwitch.onCheckedChange = { notifyLayers() }
        bridgesRow.row.background = null
        layersSection.addView(bridgesRow.row)
        switchRows.add(circleRow.row)
        switchRows.add(armsRow.row)
        switchRows.add(bridgesRow.row)
        addBodySection(bodyContent, layersSection, divider = true)

        // 4. Playback
        val runMeta = metaText(context, context.getString(R.string.iw_state_paused))
        runStateMeta = runMeta
        val playbackSection = newSection(context, R.string.iw_section_playback, runMeta)
        val play = primaryButton(context, context.getString(R.string.iw_play)) { onPlayPause?.invoke() }.apply {
            contentDescription = context.getString(R.string.iw_play_aria)
        }
        playButton = play
        val restart = ghostButton(context, context.getString(R.string.iw_restart)) { onRestart?.invoke() }.apply {
            contentDescription = context.getString(R.string.iw_restart_aria)
        }
        restartButton = restart
        val worship = ghostButton(context, context.getString(R.string.iw_worship_mode)) {
            onWorshipMode?.invoke()
        }.apply {
            contentDescription = context.getString(R.string.iw_worship_mode)
        }
        worshipModeButton = worship
        val clear = ghostButton(context, context.getString(R.string.iw_clear_trace)) { onClearTrace?.invoke() }.apply {
            contentDescription = context.getString(R.string.iw_clear_trace)
        }
        clearButton = clear
        val reset = ghostButton(context, context.getString(R.string.iw_action_reset_view)) {
            onResetView?.invoke()
        }.apply {
            contentDescription = context.getString(R.string.iw_action_reset_view)
        }
        resetButton = reset

        val gap = dp(context, 7f)
        val restartParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = gap
        }
        actionGapStart.add(restartParams)
        val rowWorshipParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = gap }
        actionGapTop.add(rowWorshipParams)
        val resetParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = gap
        }
        actionGapStart.add(resetParams)
        val rowLastParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = gap }
        actionGapTop.add(rowLastParams)

        val row1 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(play, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(restart, restartParams)
        }
        val rowWorship = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(worship, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val rowLast = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(clear, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(reset, resetParams)
        }
        playbackSection.addView(row1)
        playbackSection.addView(rowWorship, rowWorshipParams)
        playbackSection.addView(rowLast, rowLastParams)
        addBodySection(bodyContent, playbackSection, divider = true)

        // 5. Beat Glow
        val beatMeta = metaText(context, context.getString(R.string.iw_meta_idle))
        beatStateMeta = beatMeta
        val beatSection = newSection(context, R.string.iw_section_beat_glow, beatMeta)
        val beatRow = IwSwitchRow(context, context.getString(R.string.iw_label_audio_reactive))
        beatGlowSwitch = beatRow.switch
        beatGlowSwitch.setChecked(beatGlowEnabled, notify = false)
        beatGlowSwitch.onCheckedChange = { checked ->
            beatGlowEnabled = checked
            updateBeatGlowMeta()
            onBeatGlowChanged?.invoke(checked)
        }
        beatRow.row.background = null
        beatSection.addView(beatRow.row)
        switchRows.add(beatRow.row)
        beatSection.addView(
            helpText(context, context.getString(R.string.iw_help_beat_glow)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 8f) }
            },
        )
        val fill = View(context).apply {
            background = context.getDrawable(R.drawable.iw_beat_meter_fill)
            pivotX = 0f
            scaleX = 0.07f
        }
        beatFill = fill
        val meter = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = GradientDrawable().apply {
                setColor(context.getColor(R.color.iw_beat_meter_track))
                cornerRadius = 0f
            }
            addView(
                fill,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
        }
        beatSection.addView(
            meter,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 3f)).apply {
                topMargin = dp(context, 11f)
            },
        )
        addBodySection(bodyContent, beatSection, divider = true)

        // 6. Harmonic Spectrum
        val spectrumMeta = metaText(context, context.getString(R.string.iw_meta_top20))
        val spectrumSection = newSection(context, R.string.iw_section_harmonic_spectrum, spectrumMeta)
        val spectrum = SpectrumView(context).apply {
            contentDescription = context.getString(R.string.iw_spectrum_aria)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        spectrumView = spectrum
        spectrumSection.addView(
            spectrumView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 104f)).apply {
                topMargin = dp(context, 2f)
            },
        )
        val dominant = monoText(
            context,
            context.getString(R.string.iw_dominant_default),
            8f,
            R.color.iw_muted_2,
            tracking = 0.08f,
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        dominantReadout = dominant
        val radius = monoText(
            context,
            context.getString(R.string.iw_radius_default),
            8f,
            R.color.iw_muted_2,
            tracking = 0.08f,
        ).apply { maxLines = 1 }
        radiusReadout = radius
        val readoutRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(dominant, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                radius,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(context, 12f) },
            )
        }
        spectrumSection.addView(
            readoutRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 7f) },
        )
        addBodySection(bodyContent, spectrumSection, divider = true)

        // 7. Telemetry
        val telemetrySection = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(context, 18f), 0, dp(context, 6f))
        }
        val trace = telemetryCell(context, context.getString(R.string.iw_telemetry_trace_pts), "0")
        val theta = telemetryCell(context, context.getString(R.string.iw_telemetry_theta), "0.000")
        val omega = telemetryCell(context, context.getString(R.string.iw_telemetry_omega), "0.000")
        val mode = telemetryCell(
            context,
            context.getString(R.string.iw_telemetry_mode),
            context.getString(R.string.iw_mode_studio),
        )
        traceReadout = trace.second
        thetaReadout = theta.second
        omegaReadout = omega.second
        modeReadout = mode.second
        val telemetryRow1 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(
                trace.first,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 3.5f)
                },
            )
            addView(
                theta.first,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(context, 3.5f)
                },
            )
        }
        val telemetryRow2 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(
                omega.first,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 3.5f)
                },
            )
            addView(
                mode.first,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(context, 3.5f)
                },
            )
        }
        telemetrySection.addView(telemetryRow1)
        telemetrySection.addView(
            telemetryRow2,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 7f) },
        )
        telemetrySection.addView(
            helpText(context, context.getString(R.string.iw_panel_footnote)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 8f) }
            },
        )
        addBodySection(bodyContent, telemetrySection, divider = false)

        updateBeatGlowMeta()
    }

    fun setDrawerMode(drawer: Boolean) {
        closeButton.visibility = if (drawer) View.VISIBLE else View.GONE
    }

    fun applyLayout(layout: ShellLayout) {
        setDrawerMode(layout.drawerMode)
        val touch = layout.touchTargets
        val touchSize = if (touch) 44f else 38f
        applyButtonMetrics(closeButton, if (touch) 44f else 30f, 8f, 6f, 9f, 0.11f)
        epicyclesSlider.setTouchTarget(touch)
        speedSlider.setTouchTarget(touch)
        circlesSwitch.setTouchTarget(touch)
        armsSwitch.setTouchTarget(touch)
        bridgesSwitch.setTouchTarget(touch)
        beatGlowSwitch.setTouchTarget(touch)
        for (row in switchRows) {
            row.minimumHeight = dp(context, if (touch) 52f else 44f)
        }
        for (button in listOf(playButton, restartButton, worshipModeButton, clearButton, resetButton)) {
            applyButtonMetrics(button, touchSize, 12f, 8f, 10f, 0.11f)
        }
        val gap = dp(context, if (touch) 8f else 7f)
        actionGapStart.forEach { it.marginStart = gap }
        actionGapTop.forEach { it.topMargin = gap }
        val scale = resources.configuration.fontScale
        chorusBox.minHeightPx = dp(context, 76f)
        chorusBox.maxHeightPx = (150f * scale * resources.displayMetrics.density).toInt()
        chorusBox.requestLayout()
    }

    fun setSettings(settings: VisualSettings) {
        val normalized = settings.normalized()
        epicyclesSlider.setProgressValue(
            (normalized.activeK - FourierCharacter.K_MIN).coerceIn(0, FourierCharacter.K_MAX - FourierCharacter.K_MIN),
            notify = false,
        )
        epicyclesOutput.text = normalized.activeK.toString()
        speedSlider.setProgressValue(speedProgressFor(normalized.speed), notify = false)
        speedOutput.text = formatSpeed(normalized.speed)
        circlesSwitch.setChecked(normalized.showCircles, notify = false)
        armsSwitch.setChecked(normalized.showArms, notify = false)
        bridgesSwitch.setChecked(normalized.showGlyphBridges, notify = false)
        beatGlowEnabled = normalized.beatGlow
        beatGlowSwitch.setChecked(normalized.beatGlow, notify = false)
        updateBeatGlowMeta()
    }

    fun setPlaybackState(status: PlaybackStatus) {
        lastPlaybackStatus = status
        runStateMeta.text = context.getString(
            when (ShellPolicy.playbackMeta(status)) {
                PlaybackMeta.RUNNING -> R.string.iw_state_running
                PlaybackMeta.PAUSED -> R.string.iw_state_paused
                PlaybackMeta.LOADING -> R.string.iw_state_loading
            },
        )
        val playing = status == PlaybackStatus.PLAYING
        playButton.text = context.getString(if (playing) R.string.iw_pause else R.string.iw_play)
        playButton.contentDescription = context.getString(
            if (playing) R.string.iw_pause_aria else R.string.iw_play_aria,
        )
        val enabled = status != PlaybackStatus.LOADING
        playButton.isEnabled = enabled
        restartButton.isEnabled = enabled
        val alpha = if (enabled) 1f else 0.55f
        playButton.alpha = alpha
        restartButton.alpha = alpha
        updateBeatGlowMeta()
    }

    fun setChorus(meta: String, text: String) {
        chorusMeta.text = meta.uppercase(Locale.ROOT)
        chorusText.text = text
    }

    fun setMode(worship: Boolean) {
        modeReadout.text = context.getString(
            if (worship) R.string.iw_mode_worship else R.string.iw_mode_studio,
        )
    }

    fun setSpectrum(character: FourierCharacter?) {
        spectrumView.setCharacter(character)
        dominantReadout.text = spectrumView.dominantReadoutText()
        radiusReadout.text = spectrumView.radiusReadoutText()
    }

    fun setTelemetry(
        tracePoints: Int,
        theta: Double,
        omega: Double,
        beatMeterLevel: Float,
    ) {
        if (tracePoints != lastTracePoints) {
            lastTracePoints = tracePoints
            traceReadout.text = tracePoints.toString()
        }
        val thetaMilli = (theta * 1000.0).roundToInt()
        if (thetaMilli != lastThetaMilli) {
            lastThetaMilli = thetaMilli
            thetaReadout.text = String.format(Locale.ROOT, "%.3f", theta)
        }
        val omegaMilli = (omega * 1000.0).roundToInt()
        if (omegaMilli != lastOmegaMilli) {
            lastOmegaMilli = omegaMilli
            omegaReadout.text = String.format(Locale.ROOT, "%.3f", omega)
        }
        beatFill.scaleX = beatMeterLevel.coerceIn(0.07f, 1f)
    }

    private fun updateBeatGlowMeta() {
        beatStateMeta.text = context.getString(
            when (ShellPolicy.beatGlowMeta(beatGlowEnabled, lastPlaybackStatus == PlaybackStatus.PLAYING)) {
                BeatGlowMeta.BEAT_SYNC -> R.string.iw_meta_beat_sync
                BeatGlowMeta.IDLE -> R.string.iw_meta_idle
                BeatGlowMeta.OFF -> R.string.iw_meta_off
            },
        )
    }

    private fun notifyLayers() {
        onLayersChanged?.invoke(
            circlesSwitch.isChecked,
            armsSwitch.isChecked,
            bridgesSwitch.isChecked,
        )
    }

    private fun newSection(
        context: Context,
        titleRes: Int,
        meta: TextView,
    ): LinearLayout {
        val section = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(context, 18f), 0, dp(context, 18f))
        }
        val title = monoText(
            context,
            context.getString(titleRes).uppercase(Locale.ROOT),
            9f,
            R.color.iw_muted,
            bold = true,
            tracking = 0.18f,
        )
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                title,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                meta,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(context, 12f)
                },
            )
        }
        section.addView(
            head,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 11f) },
        )
        return section
    }

    private fun addBodySection(body: LinearLayout, section: LinearLayout, divider: Boolean) {
        body.addView(
            section,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        if (divider) {
            body.addView(
                View(context).apply { setBackgroundColor(context.getColor(R.color.iw_line)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1f)),
            )
        }
    }

    private fun metaText(context: Context, text: String): TextView =
        monoText(context, text, 8f, R.color.iw_muted_2, tracking = 0.10f).apply {
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_END
            maxWidth = dp(context, 158f)
        }

    private fun motionControl(
        context: Context,
        label: String,
        output: TextView,
        slider: IwSlider,
        minScale: String,
        midScale: String,
        maxScale: String,
        topMarginDp: Float,
    ): LinearLayout {
        val control = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                sansText(context, label, 13f, R.color.iw_ink_dim),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                output,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(context, 12f) },
            )
        }
        control.addView(
            head,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 8f) },
        )
        control.addView(
            slider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val scale = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(
                monoText(context, minScale, 8f, R.color.iw_muted_2, tracking = 0.08f).apply {
                    gravity = Gravity.START
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                monoText(context, midScale, 8f, R.color.iw_muted_2, tracking = 0.08f).apply {
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                monoText(context, maxScale, 8f, R.color.iw_muted_2, tracking = 0.08f).apply {
                    gravity = Gravity.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        control.addView(
            scale,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 1f) },
        )
        control.setPadding(0, dp(context, topMarginDp), 0, 0)
        return control
    }

    private fun telemetryCell(context: Context, label: String, initial: String): Pair<LinearLayout, TextView> {
        val value = monoText(context, initial, 12f, R.color.iw_cyan, bold = true)
        val cell = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(context, 8f), dp(context, 8f), dp(context, 8f), dp(context, 8f))
            background = GradientDrawable().apply {
                setColor(context.getColor(R.color.iw_telemetry_bg))
                setStroke(dp(context, 1f).coerceAtLeast(1), context.getColor(R.color.iw_line))
                cornerRadius = 0f
            }
            addView(
                monoText(context, label, 8f, R.color.iw_muted_2, tracking = 0.12f),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                value,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 3f) },
            )
        }
        return cell to value
    }

    private fun switchRowBackground(context: Context): LayerDrawable {
        val body = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
        val divider = GradientDrawable().apply {
            setColor(Color.argb(SWITCH_DIVIDER_ALPHA, 118, 179, 201))
        }
        return LayerDrawable(arrayOf(body, divider)).apply {
            setLayerGravity(1, Gravity.BOTTOM)
            setLayerHeight(1, dp(context, 1f))
        }
    }

    private inner class IwSwitchRow(context: Context, label: String) {
        val switch: IwSwitch = IwSwitch(context).apply {
            contentDescription = label
        }
        val row: LinearLayout = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44f)
            background = switchRowBackground(context)
            addView(
                sansText(context, label, 13f, R.color.iw_ink_dim).apply {
                    isFocusable = false
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 14f)
                },
            )
            addView(
                this@IwSwitchRow.switch,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun formatSpeed(speed: Double): String = String.format(Locale.ROOT, "%.1f×", speed)

    private fun speedForProgress(progress: Int): Double = (progress + 1) / 10.0

    private fun speedProgressFor(speed: Double): Int =
        (VisualSettings.clampSpeed(speed) * 10.0).roundToInt().coerceIn(1, SPEED_STEPS + 1) - 1

    companion object {
        private const val SPEED_STEPS = 29
        private const val SWITCH_DIVIDER_ALPHA = 20
    }
}
