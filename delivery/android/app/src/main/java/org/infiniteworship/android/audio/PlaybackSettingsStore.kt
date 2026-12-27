package org.infiniteworship.android.audio

import android.content.Context
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.policy.clampPlaybackSettings

/**
 * Separate persistence for the six global playback settings (v3 §2/§6):
 * `SharedPreferences("playback_settings")`, restored on launch and reloaded
 * into the engine whenever changed live.
 */
object PlaybackSettingsStore {
    const val PREFS_NAME = "playback_settings"

    private const val KEY_REMIX_LEVEL = "remixLevel"
    private const val KEY_SHORTEST_JUMP_BARS = "shortestJumpBars"
    private const val KEY_CROSSFADE_BARS = "crossfadeBars"
    private const val KEY_JUMP_BACK_ZONE_BARS = "jumpBackZoneBars"
    private const val KEY_JUMP_BACK_ZONE_LEVEL = "jumpBackZoneLevel"
    private const val KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES = "escapeHotLoopAfterMinutes"

    fun load(context: Context): PlaybackSettings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaults = PlaybackSettings.DEFAULT
        return clampPlaybackSettings(
            PlaybackSettings(
                remixLevel = readDouble(prefs, KEY_REMIX_LEVEL, defaults.remixLevel),
                shortestJumpBars = readDouble(prefs, KEY_SHORTEST_JUMP_BARS, defaults.shortestJumpBars),
                crossfadeBars = readDouble(prefs, KEY_CROSSFADE_BARS, defaults.crossfadeBars),
                jumpBackZoneBars = readDouble(prefs, KEY_JUMP_BACK_ZONE_BARS, defaults.jumpBackZoneBars),
                jumpBackZoneLevel = readDouble(prefs, KEY_JUMP_BACK_ZONE_LEVEL, defaults.jumpBackZoneLevel),
                escapeHotLoopAfterMinutes = readDouble(
                    prefs,
                    KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES,
                    defaults.escapeHotLoopAfterMinutes,
                ),
            ),
        )
    }

    fun save(context: Context, settings: PlaybackSettings) {
        val clamped = clampPlaybackSettings(settings)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REMIX_LEVEL, clamped.remixLevel.toString())
            .putString(KEY_SHORTEST_JUMP_BARS, clamped.shortestJumpBars.toString())
            .putString(KEY_CROSSFADE_BARS, clamped.crossfadeBars.toString())
            .putString(KEY_JUMP_BACK_ZONE_BARS, clamped.jumpBackZoneBars.toString())
            .putString(KEY_JUMP_BACK_ZONE_LEVEL, clamped.jumpBackZoneLevel.toString())
            .putString(
                KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES,
                clamped.escapeHotLoopAfterMinutes.toString(),
            )
            .apply()
    }

    private fun readDouble(
        prefs: android.content.SharedPreferences,
        key: String,
        fallback: Double,
    ): Double {
        val raw = prefs.getString(key, null) ?: return fallback
        return raw.toDoubleOrNull() ?: fallback
    }
}
