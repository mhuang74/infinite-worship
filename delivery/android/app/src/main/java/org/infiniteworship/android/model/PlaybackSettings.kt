package org.infiniteworship.android.model

/**
 * The six global playback controls (web `PlaybackSettings` in audio.ts).
 * Values are clamped by `clampPlaybackSettings`; bar/minute controls are
 * stored as whole-number Doubles like the web interface.
 */
data class PlaybackSettings(
    val remixLevel: Double,
    val shortestJumpBars: Double,
    val crossfadeBars: Double,
    val jumpBackZoneBars: Double,
    val jumpBackZoneLevel: Double,
    val escapeHotLoopAfterMinutes: Double,
) {
    companion object {
        const val BEATS_PER_BAR = 4
        const val MIN_REMIX_LEVEL = 0.15
        const val MAX_REMIX_LEVEL = 0.85
        const val MIN_SHORTEST_JUMP_BARS = 1.0
        const val MAX_SHORTEST_JUMP_BARS = 4.0
        const val MIN_CROSSFADE_BARS = 1.0
        const val MAX_CROSSFADE_BARS = 8.0
        const val MIN_JUMP_BACK_ZONE_BARS = 1.0
        const val MAX_JUMP_BACK_ZONE_BARS = 16.0
        const val MIN_JUMP_BACK_ZONE_LEVEL = 0.0
        const val MAX_JUMP_BACK_ZONE_LEVEL = 1.0
        const val MIN_ESCAPE_HOT_LOOP_MINUTES = 1.0
        const val MAX_ESCAPE_HOT_LOOP_MINUTES = 10.0

        val DEFAULT = PlaybackSettings(
            remixLevel = 0.45,
            shortestJumpBars = 2.0,
            crossfadeBars = 5.0,
            jumpBackZoneBars = 8.0,
            jumpBackZoneLevel = 0.9,
            escapeHotLoopAfterMinutes = 3.0,
        )
    }
}

/** Web-name alias for [PlaybackSettings.DEFAULT]. */
val DEFAULT_PLAYBACK_SETTINGS: PlaybackSettings = PlaybackSettings.DEFAULT
