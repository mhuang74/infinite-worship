package org.infiniteworship.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.infiniteworship.android.BuildConfig
import org.infiniteworship.android.Design
import org.infiniteworship.android.R
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.policy.clampPlaybackSettings
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Settings sheet body (issue #96): the six global web Player playback
 * controls, persisted by MainActivity and applied live to PlaybackService.
 */
class SettingsSheetView(context: Context) : LinearLayout(context) {

    var onSettingsChanged: ((PlaybackSettings) -> Unit)? = null
    var onWorshipPinChange: (() -> Unit)? = null

    private val errorView: TextView
    private val pinSection: LinearLayout
    private lateinit var changePinButton: Button

    private val remixSlider: IwSlider
    private val remixOutput: TextView
    private val shortestJumpSlider: IwSlider
    private val shortestJumpOutput: TextView
    private val crossfadeSlider: IwSlider
    private val crossfadeOutput: TextView
    private val jumpBackZoneSlider: IwSlider
    private val jumpBackZoneOutput: TextView
    private val jumpBackZoneLevelSlider: IwSlider
    private val jumpBackZoneLevelOutput: TextView
    private val escapeHotLoopSlider: IwSlider
    private val escapeHotLoopOutput: TextView

    private val sliders: List<IwSlider>

    private var current: PlaybackSettings = PlaybackSettings.DEFAULT

    init {
        orientation = VERTICAL
        setPadding(0, dp(context, 18f), 0, dp(context, 6f))

        errorView = sansText(context, "", 10f, R.color.iw_danger, lineSpacing = 1.4f).apply {
            visibility = View.GONE
        }
        addView(
            errorView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 10f) },
        )

        addView(
            monoText(
                context,
                context.getString(R.string.iw_section_playback).uppercase(Locale.ROOT),
                9f,
                R.color.iw_muted,
                bold = true,
                tracking = 0.18f,
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 11f) },
        )

        val remixLabel = context.getString(R.string.iw_settings_label_remix_level)
        val remixOut = monoText(context, "", 12f, R.color.iw_cyan, bold = true)
        remixOutput = remixOut
        val remix = IwSlider(context).apply {
            setLabel(remixLabel)
            valueLabel = { progress ->
                context.getString(R.string.iw_settings_value_percent, remixPercent(progress))
            }
            setRange(REMIX_MAX_PROGRESS, remixProgress(PlaybackSettings.DEFAULT.remixLevel))
            onValueChanged = { progress ->
                commit { it.copy(remixLevel = remixValue(progress)) }
            }
        }
        remixSlider = remix
        addView(sliderControl(context, remixLabel, remixOut, remix, topMarginDp = 0f))

        val shortestLabel = context.getString(R.string.iw_settings_label_shortest_jump)
        val shortestOut = monoText(context, "", 12f, R.color.iw_cyan, bold = true)
        shortestJumpOutput = shortestOut
        val shortest = IwSlider(context).apply {
            setLabel(shortestLabel)
            valueLabel = { progress ->
                context.getString(
                    R.string.iw_settings_value_bars,
                    shortestJumpValue(progress).roundToInt(),
                )
            }
            setRange(
                SHORTEST_JUMP_MAX_PROGRESS,
                stepProgress(
                    PlaybackSettings.DEFAULT.shortestJumpBars,
                    PlaybackSettings.MIN_SHORTEST_JUMP_BARS,
                    SHORTEST_JUMP_MAX_PROGRESS,
                ),
            )
            onValueChanged = { progress ->
                commit { it.copy(shortestJumpBars = shortestJumpValue(progress)) }
            }
        }
        shortestJumpSlider = shortest
        addView(sliderControl(context, shortestLabel, shortestOut, shortest, topMarginDp = 15f))

        val crossfadeLabel = context.getString(R.string.iw_settings_label_crossfade_bars)
        val crossfadeOut = monoText(context, "", 12f, R.color.iw_cyan, bold = true)
        crossfadeOutput = crossfadeOut
        val crossfade = IwSlider(context).apply {
            setLabel(crossfadeLabel)
            valueLabel = { progress ->
                context.getString(R.string.iw_settings_value_bars, crossfadeValue(progress).roundToInt())
            }
            setRange(
                CROSSFADE_MAX_PROGRESS,
                stepProgress(
                    PlaybackSettings.DEFAULT.crossfadeBars,
                    PlaybackSettings.MIN_CROSSFADE_BARS,
                    CROSSFADE_MAX_PROGRESS,
                ),
            )
            onValueChanged = { progress ->
                commit { it.copy(crossfadeBars = crossfadeValue(progress)) }
            }
        }
        crossfadeSlider = crossfade
        addView(sliderControl(context, crossfadeLabel, crossfadeOut, crossfade, topMarginDp = 15f))

        val zoneLabel = context.getString(R.string.iw_settings_label_jump_back_zone)
        val zoneOut = monoText(context, "", 12f, R.color.iw_cyan, bold = true)
        jumpBackZoneOutput = zoneOut
        val zone = IwSlider(context).apply {
            setLabel(zoneLabel)
            valueLabel = { progress ->
                context.getString(R.string.iw_settings_value_bars, jumpBackZoneValue(progress).roundToInt())
            }
            setRange(
                JUMP_BACK_ZONE_MAX_PROGRESS,
                stepProgress(
                    PlaybackSettings.DEFAULT.jumpBackZoneBars,
                    PlaybackSettings.MIN_JUMP_BACK_ZONE_BARS,
                    JUMP_BACK_ZONE_MAX_PROGRESS,
                ),
            )
            onValueChanged = { progress ->
                commit { it.copy(jumpBackZoneBars = jumpBackZoneValue(progress)) }
            }
        }
        jumpBackZoneSlider = zone
        addView(sliderControl(context, zoneLabel, zoneOut, zone, topMarginDp = 15f))

        val zoneLevelLabel = context.getString(R.string.iw_settings_label_jump_back_zone_level)
        val zoneLevelOut = monoText(context, "", 12f, R.color.iw_cyan, bold = true)
        jumpBackZoneLevelOutput = zoneLevelOut
        val zoneLevel = IwSlider(context).apply {
            setLabel(zoneLevelLabel)
            valueLabel = { progress ->
                context.getString(R.string.iw_settings_value_percent, zoneLevelPercent(progress))
            }
            setRange(
                ZONE_LEVEL_MAX_PROGRESS,
                zoneLevelProgress(PlaybackSettings.DEFAULT.jumpBackZoneLevel),
            )
            onValueChanged = { progress ->
                commit { it.copy(jumpBackZoneLevel = zoneLevelValue(progress)) }
            }
        }
        jumpBackZoneLevelSlider = zoneLevel
        addView(sliderControl(context, zoneLevelLabel, zoneLevelOut, zoneLevel, topMarginDp = 15f))

        val escapeLabel = context.getString(R.string.iw_settings_label_escape_hot_loop_after)
        val escapeOut = monoText(context, "", 12f, R.color.iw_cyan, bold = true)
        escapeHotLoopOutput = escapeOut
        val escape = IwSlider(context).apply {
            setLabel(escapeLabel)
            valueLabel = { progress ->
                context.getString(R.string.iw_settings_value_minutes, escapeValue(progress).roundToInt())
            }
            setRange(
                ESCAPE_HOT_LOOP_MAX_PROGRESS,
                stepProgress(
                    PlaybackSettings.DEFAULT.escapeHotLoopAfterMinutes,
                    PlaybackSettings.MIN_ESCAPE_HOT_LOOP_MINUTES,
                    ESCAPE_HOT_LOOP_MAX_PROGRESS,
                ),
            )
            onValueChanged = { progress ->
                commit { it.copy(escapeHotLoopAfterMinutes = escapeValue(progress)) }
            }
        }
        escapeHotLoopSlider = escape
        addView(sliderControl(context, escapeLabel, escapeOut, escape, topMarginDp = 15f))

        sliders = listOf(remix, shortest, crossfade, zone, zoneLevel, escape)
        setSettings(PlaybackSettings.DEFAULT)
        pinSection = buildPinSection(context)
        addView(pinSection)
        addAboutSection(context)
    }

    private fun buildPinSection(context: Context): LinearLayout {
        val section = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
        }
        section.addView(
            monoText(
                context,
                context.getString(R.string.iw_settings_section_worship_pin).uppercase(Locale.ROOT),
                9f,
                R.color.iw_muted,
                bold = true,
                tracking = 0.18f,
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 24f)
                bottomMargin = dp(context, 11f)
            },
        )
        val changeButton = ghostButton(
            context,
            context.getString(R.string.iw_settings_change_pin),
        ) {
            onWorshipPinChange?.invoke()
        }
        changePinButton = changeButton
        applyButtonMetrics(changeButton, 38f, 12f, 8f, 10f, 0.11f)
        section.addView(
            changeButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return section
    }

    fun setHasWorshipPin(hasPin: Boolean) {
        pinSection.visibility = if (hasPin) View.VISIBLE else View.GONE
    }

    private fun addAboutSection(context: Context) {
        addView(
            monoText(
                context,
                context.getString(R.string.iw_section_about).uppercase(Locale.ROOT),
                9f,
                R.color.iw_muted,
                bold = true,
                tracking = 0.18f,
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 24f)
                bottomMargin = dp(context, 11f)
            },
        )
        addView(
            sansText(
                context,
                context.getString(R.string.iw_about_description),
                13f,
                R.color.iw_ink_dim,
                lineSpacing = 1.45f,
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val webappUrl = context.getString(R.string.iw_about_webapp_url)
        val authorUrl = context.getString(R.string.iw_about_author_url)
        fun openUrl(url: String) = View.OnClickListener {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: ActivityNotFoundException) {
            }
        }
        addView(
            monoText(
                context,
                context.getString(R.string.iw_about_credit),
                11f,
                R.color.iw_amber,
                tracking = 0.08f,
            ).apply {
                isClickable = true
                isFocusable = true
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(context, 48f)
                setPadding(0, dp(context, 14f), 0, dp(context, 14f))
                Design.applyFocusRing(this)
                setOnClickListener(openUrl(authorUrl))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 4f) },
        )
        addView(
            monoText(
                context,
                webappUrl,
                10f,
                R.color.iw_cyan,
                tracking = 0.04f,
            ).apply {
                isClickable = true
                isFocusable = true
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(context, 48f)
                setPadding(0, dp(context, 14f), 0, dp(context, 14f))
                Design.applyFocusRing(this)
                setOnClickListener(openUrl(webappUrl))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            monoText(
                context,
                context.getString(R.string.iw_about_build_info).uppercase(Locale.ROOT),
                9f,
                R.color.iw_muted,
                bold = true,
                tracking = 0.18f,
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 20f)
                bottomMargin = dp(context, 8f)
            },
        )
        val buildLines = listOf(
            context.getString(R.string.iw_about_build_version, BuildConfig.VERSION_NAME),
            context.getString(R.string.iw_about_build_datetime, BuildConfig.BUILD_TIME),
            context.getString(R.string.iw_about_build_commit, BuildConfig.GIT_COMMIT),
        ).joinToString("\n")
        addView(
            monoText(
                context,
                buildLines,
                10f,
                R.color.iw_ink_dim,
                tracking = 0.04f,
            ).apply { setLineSpacing(0f, 1.35f) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    fun setSettings(settings: PlaybackSettings) {
        val clamped = clampPlaybackSettings(settings)
        current = clamped

        val remixP = remixProgress(clamped.remixLevel)
        remixSlider.setProgressValue(remixP, notify = false)
        remixOutput.text = context.getString(R.string.iw_settings_value_percent, remixPercent(remixP))

        val shortestP = stepProgress(
            clamped.shortestJumpBars,
            PlaybackSettings.MIN_SHORTEST_JUMP_BARS,
            SHORTEST_JUMP_MAX_PROGRESS,
        )
        shortestJumpSlider.setProgressValue(shortestP, notify = false)
        shortestJumpOutput.text = context.getString(
            R.string.iw_settings_value_bars,
            shortestJumpValue(shortestP).roundToInt(),
        )

        val crossfadeP = stepProgress(
            clamped.crossfadeBars,
            PlaybackSettings.MIN_CROSSFADE_BARS,
            CROSSFADE_MAX_PROGRESS,
        )
        crossfadeSlider.setProgressValue(crossfadeP, notify = false)
        crossfadeOutput.text = context.getString(
            R.string.iw_settings_value_bars,
            crossfadeValue(crossfadeP).roundToInt(),
        )

        val zoneP = stepProgress(
            clamped.jumpBackZoneBars,
            PlaybackSettings.MIN_JUMP_BACK_ZONE_BARS,
            JUMP_BACK_ZONE_MAX_PROGRESS,
        )
        jumpBackZoneSlider.setProgressValue(zoneP, notify = false)
        jumpBackZoneOutput.text = context.getString(
            R.string.iw_settings_value_bars,
            jumpBackZoneValue(zoneP).roundToInt(),
        )

        val zoneLevelP = zoneLevelProgress(clamped.jumpBackZoneLevel)
        jumpBackZoneLevelSlider.setProgressValue(zoneLevelP, notify = false)
        jumpBackZoneLevelOutput.text = context.getString(
            R.string.iw_settings_value_percent,
            zoneLevelPercent(zoneLevelP),
        )

        val escapeP = stepProgress(
            clamped.escapeHotLoopAfterMinutes,
            PlaybackSettings.MIN_ESCAPE_HOT_LOOP_MINUTES,
            ESCAPE_HOT_LOOP_MAX_PROGRESS,
        )
        escapeHotLoopSlider.setProgressValue(escapeP, notify = false)
        escapeHotLoopOutput.text = context.getString(
            R.string.iw_settings_value_minutes,
            escapeValue(escapeP).roundToInt(),
        )
    }

    fun showError(message: String?) {
        if (message.isNullOrBlank()) {
            errorView.text = ""
            errorView.visibility = View.GONE
        } else {
            errorView.text = message
            errorView.visibility = View.VISIBLE
        }
    }

    fun applyLayout(layout: ShellLayout) {
        val touch = layout.touchTargets
        for (slider in sliders) {
            slider.setTouchTarget(touch)
        }
        applyButtonMetrics(
            changePinButton,
            if (touch) 44f else 38f,
            12f,
            8f,
            10f,
            0.11f,
        )
    }

    private fun commit(transform: (PlaybackSettings) -> PlaybackSettings) {
        val clamped = clampPlaybackSettings(transform(current))
        setSettings(clamped)
        onSettingsChanged?.invoke(clamped)
    }

    private fun sliderControl(
        context: Context,
        label: String,
        output: TextView,
        slider: IwSlider,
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
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        control.setPadding(0, dp(context, topMarginDp), 0, 0)
        return control
    }

    private fun remixProgress(level: Double): Int {
        val safe = if (level.isFinite()) level else PlaybackSettings.DEFAULT.remixLevel
        val clamped = safe.coerceIn(PlaybackSettings.MIN_REMIX_LEVEL, PlaybackSettings.MAX_REMIX_LEVEL)
        var best = 0
        var bestDiff = abs(clamped - remixValue(0))
        for (progress in 1..REMIX_MAX_PROGRESS) {
            val diff = abs(clamped - remixValue(progress))
            if (diff < bestDiff) {
                bestDiff = diff
                best = progress
            }
        }
        return best
    }

    private fun zoneLevelProgress(level: Double): Int {
        val safe = if (level.isFinite()) level else PlaybackSettings.DEFAULT.jumpBackZoneLevel
        return (safe * 10.0).roundToInt().coerceIn(0, ZONE_LEVEL_MAX_PROGRESS)
    }

    private fun stepProgress(value: Double, minValue: Double, maxProgress: Int): Int =
        (value.roundToInt() - minValue.roundToInt()).coerceIn(0, maxProgress)

    private fun remixPercent(progress: Int): Int =
        REMIX_PERCENT_MIN + progress * REMIX_PERCENT_STEP

    private fun remixValue(progress: Int): Double = remixPercent(progress) / 100.0

    private fun shortestJumpValue(progress: Int): Double =
        PlaybackSettings.MIN_SHORTEST_JUMP_BARS + progress

    private fun crossfadeValue(progress: Int): Double =
        PlaybackSettings.MIN_CROSSFADE_BARS + progress

    private fun jumpBackZoneValue(progress: Int): Double =
        PlaybackSettings.MIN_JUMP_BACK_ZONE_BARS + progress

    private fun zoneLevelValue(progress: Int): Double = progress / 10.0

    private fun zoneLevelPercent(progress: Int): Int = progress * 10

    private fun escapeValue(progress: Int): Double =
        PlaybackSettings.MIN_ESCAPE_HOT_LOOP_MINUTES + progress

    companion object {
        private const val REMIX_STEP = 0.10
        private const val ZONE_LEVEL_STEP = 0.10
        private val REMIX_PERCENT_MIN = (PlaybackSettings.MIN_REMIX_LEVEL * 100.0).roundToInt()
        private val REMIX_PERCENT_STEP = (REMIX_STEP * 100.0).roundToInt()
        private val REMIX_MAX_PROGRESS =
            ((PlaybackSettings.MAX_REMIX_LEVEL - PlaybackSettings.MIN_REMIX_LEVEL) / REMIX_STEP).roundToInt()
        private val SHORTEST_JUMP_MAX_PROGRESS =
            (PlaybackSettings.MAX_SHORTEST_JUMP_BARS - PlaybackSettings.MIN_SHORTEST_JUMP_BARS).roundToInt()
        private val CROSSFADE_MAX_PROGRESS =
            (PlaybackSettings.MAX_CROSSFADE_BARS - PlaybackSettings.MIN_CROSSFADE_BARS).roundToInt()
        private val JUMP_BACK_ZONE_MAX_PROGRESS =
            (PlaybackSettings.MAX_JUMP_BACK_ZONE_BARS - PlaybackSettings.MIN_JUMP_BACK_ZONE_BARS).roundToInt()
        private val ZONE_LEVEL_MAX_PROGRESS =
            ((PlaybackSettings.MAX_JUMP_BACK_ZONE_LEVEL - PlaybackSettings.MIN_JUMP_BACK_ZONE_LEVEL) /
                ZONE_LEVEL_STEP).roundToInt()
        private val ESCAPE_HOT_LOOP_MAX_PROGRESS =
            (PlaybackSettings.MAX_ESCAPE_HOT_LOOP_MINUTES -
                PlaybackSettings.MIN_ESCAPE_HOT_LOOP_MINUTES).roundToInt()
    }
}
