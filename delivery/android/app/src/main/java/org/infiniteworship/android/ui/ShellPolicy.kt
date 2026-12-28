package org.infiniteworship.android.ui

import org.infiniteworship.android.model.PlaybackStatus
import kotlin.math.floor

/** Playback section meta mapping from the service status. */
enum class PlaybackMeta { RUNNING, PAUSED, LOADING }

/** Beat Glow section meta mapping from the switch and playback state. */
enum class BeatGlowMeta { BEAT_SYNC, IDLE, OFF }

/** Pure responsive shell geometry for the current screen width and input mode. */
data class ShellLayout(
    val widthDp: Int,
    val drawerMode: Boolean,
    val compactHud: Boolean,
    val small: Boolean,
    val tiny: Boolean,
    val touchTargets: Boolean,
    val panelWidthDp: Int,
    val shadowWidthDp: Int,
    val stripMaxWidthDp: Int,
    val captionMaxWidthDp: Int,
)

object ShellPolicy {
    const val BREAKPOINT_PANEL_DP = 1024
    const val BREAKPOINT_COMPACT_HUD_DP = 1280
    const val BREAKPOINT_SMALL_DP = 600
    const val BREAKPOINT_TINY_DP = 380
    const val PANEL_WIDTH_MIN_DP = 340
    const val PANEL_WIDTH_MAX_DP = 400
    const val DRAWER_WIDTH_MAX_DP = 390
    const val STRIP_WIDTH_MAX_DP = 620
    const val SHADOW_PANEL_DP = 20
    const val SHADOW_DRAWER_DP = 24

    fun layoutFor(widthDp: Int, touchDevice: Boolean): ShellLayout {
        val w = widthDp.coerceAtLeast(1)
        val drawerMode = w <= BREAKPOINT_PANEL_DP
        val compactHud = w <= BREAKPOINT_COMPACT_HUD_DP
        val small = w <= BREAKPOINT_SMALL_DP
        val tiny = w <= BREAKPOINT_TINY_DP
        val touchTargets = drawerMode || touchDevice
        val panelWidthDp = when {
            small -> w
            drawerMode -> minOf(DRAWER_WIDTH_MAX_DP, floor(w * 0.92f).toInt())
            else -> floor(w * 0.25f).toInt().coerceIn(PANEL_WIDTH_MIN_DP, PANEL_WIDTH_MAX_DP)
        }
        val shadowWidthDp = when {
            small -> 0
            drawerMode -> SHADOW_DRAWER_DP
            else -> SHADOW_PANEL_DP
        }
        val stripMaxWidthDp = if (small) {
            floor(w * 0.86f).toInt()
        } else {
            minOf(floor(w * 0.72f).toInt(), STRIP_WIDTH_MAX_DP)
        }
        val captionMaxWidthDp = floor(w * (if (small) 0.86f else 0.76f)).toInt()
        return ShellLayout(
            widthDp = w,
            drawerMode = drawerMode,
            compactHud = compactHud,
            small = small,
            tiny = tiny,
            touchTargets = touchTargets,
            panelWidthDp = panelWidthDp,
            shadowWidthDp = shadowWidthDp,
            stripMaxWidthDp = stripMaxWidthDp,
            captionMaxWidthDp = captionMaxWidthDp,
        )
    }

    fun playbackMeta(status: PlaybackStatus): PlaybackMeta = when (status) {
        PlaybackStatus.PLAYING -> PlaybackMeta.RUNNING
        PlaybackStatus.LOADING -> PlaybackMeta.LOADING
        PlaybackStatus.PAUSED,
        PlaybackStatus.IDLE,
        PlaybackStatus.ERROR,
        -> PlaybackMeta.PAUSED
    }

    fun beatGlowMeta(enabled: Boolean, playing: Boolean): BeatGlowMeta = when {
        !enabled -> BeatGlowMeta.OFF
        playing -> BeatGlowMeta.BEAT_SYNC
        else -> BeatGlowMeta.IDLE
    }
}
