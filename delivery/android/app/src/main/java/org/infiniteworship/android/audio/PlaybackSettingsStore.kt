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

    internal const val KEY_REMIX_LEVEL = "remixLevel"
    internal const val KEY_SHORTEST_JUMP_BARS = "shortestJumpBars"
    internal const val KEY_CROSSFADE_BARS = "crossfadeBars"
    internal const val KEY_JUMP_BACK_ZONE_BARS = "jumpBackZoneBars"
    internal const val KEY_JUMP_BACK_ZONE_LEVEL = "jumpBackZoneLevel"
    internal const val KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES = "escapeHotLoopAfterMinutes"

    private val KEYS = listOf(
        KEY_REMIX_LEVEL,
        KEY_SHORTEST_JUMP_BARS,
        KEY_CROSSFADE_BARS,
        KEY_JUMP_BACK_ZONE_BARS,
        KEY_JUMP_BACK_ZONE_LEVEL,
        KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES,
    )

    data class LoadResult(val settings: PlaybackSettings, val failed: Boolean)

    fun load(context: Context): PlaybackSettings = loadResult(context).settings

    fun loadResult(context: Context): LoadResult {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val values = LinkedHashMap<String, String?>(KEYS.size)
            for (key in KEYS) {
                values[key] = try {
                    prefs.getString(key, null)
                } catch (_: ClassCastException) {
                    null
                }
            }
            LoadResult(decode(values), failed = false)
        } catch (_: Exception) {
            LoadResult(PlaybackSettings.DEFAULT, failed = true)
        }
    }

    fun save(context: Context, settings: PlaybackSettings): Boolean {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            for ((key, value) in encode(settings)) {
                editor.putString(key, value)
            }
            editor.commit()
        } catch (_: Exception) {
            false
        }
    }

    internal fun encode(settings: PlaybackSettings): Map<String, String> {
        val clamped = clampPlaybackSettings(settings)
        return linkedMapOf(
            KEY_REMIX_LEVEL to clamped.remixLevel.toString(),
            KEY_SHORTEST_JUMP_BARS to clamped.shortestJumpBars.toString(),
            KEY_CROSSFADE_BARS to clamped.crossfadeBars.toString(),
            KEY_JUMP_BACK_ZONE_BARS to clamped.jumpBackZoneBars.toString(),
            KEY_JUMP_BACK_ZONE_LEVEL to clamped.jumpBackZoneLevel.toString(),
            KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES to clamped.escapeHotLoopAfterMinutes.toString(),
        )
    }

    internal fun decode(values: Map<String, String?>): PlaybackSettings {
        val defaults = PlaybackSettings.DEFAULT
        return clampPlaybackSettings(
            PlaybackSettings(
                remixLevel = readDouble(values, KEY_REMIX_LEVEL, defaults.remixLevel),
                shortestJumpBars = readDouble(values, KEY_SHORTEST_JUMP_BARS, defaults.shortestJumpBars),
                crossfadeBars = readDouble(values, KEY_CROSSFADE_BARS, defaults.crossfadeBars),
                jumpBackZoneBars = readDouble(values, KEY_JUMP_BACK_ZONE_BARS, defaults.jumpBackZoneBars),
                jumpBackZoneLevel = readDouble(values, KEY_JUMP_BACK_ZONE_LEVEL, defaults.jumpBackZoneLevel),
                escapeHotLoopAfterMinutes = readDouble(
                    values,
                    KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES,
                    defaults.escapeHotLoopAfterMinutes,
                ),
            ),
        )
    }

    private fun readDouble(
        values: Map<String, String?>,
        key: String,
        fallback: Double,
    ): Double {
        val raw = values[key] ?: return fallback
        return raw.toDoubleOrNull() ?: fallback
    }
}
