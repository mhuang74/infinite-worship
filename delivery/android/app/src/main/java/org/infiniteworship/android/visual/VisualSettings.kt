package org.infiniteworship.android.visual

import android.content.Context

/**
 * Persisted visual settings (v3 §5, SharedPreferences "iw_visual_settings").
 * Pure clamping lives on [VisualSettings] so JVM tests can exercise restore
 * validation without Android.
 */
data class VisualSettings(
    val activeK: Int = DEFAULT_ACTIVE_K,
    val speed: Double = DEFAULT_SPEED,
    val showCircles: Boolean = DEFAULT_SHOW_CIRCLES,
    val showArms: Boolean = DEFAULT_SHOW_ARMS,
    val showGlyphBridges: Boolean = DEFAULT_SHOW_GLYPH_BRIDGES,
    val beatGlow: Boolean = DEFAULT_BEAT_GLOW,
) {
    fun normalized(): VisualSettings = copy(
        activeK = clampActiveK(activeK),
        speed = clampSpeed(speed),
    )

    companion object {
        const val DEFAULT_ACTIVE_K: Int = FourierCharacter.DEFAULT_K
        const val DEFAULT_SPEED: Double = FourierTimeline.DEFAULT_SPEED
        const val MIN_SPEED: Double = FourierTimeline.MIN_SPEED
        const val MAX_SPEED: Double = FourierTimeline.MAX_SPEED
        const val DEFAULT_SHOW_CIRCLES: Boolean = true
        const val DEFAULT_SHOW_ARMS: Boolean = true
        const val DEFAULT_SHOW_GLYPH_BRIDGES: Boolean = false
        const val DEFAULT_BEAT_GLOW: Boolean = true

        fun clampActiveK(value: Int): Int =
            value.coerceIn(FourierCharacter.K_MIN, FourierCharacter.K_MAX)

        fun clampSpeed(value: Double): Double =
            if (value.isFinite()) value.coerceIn(MIN_SPEED, MAX_SPEED) else DEFAULT_SPEED
    }
}

/** SharedPreferences-backed store for [VisualSettings] (keys exact v3 §5). */
class VisualSettingsStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var current: VisualSettings = read()
        private set

    fun save(settings: VisualSettings): VisualSettings {
        val normalized = settings.normalized()
        current = normalized
        prefs.edit()
            .putInt(KEY_ACTIVE_K, normalized.activeK)
            .putFloat(KEY_SPEED, normalized.speed.toFloat())
            .putBoolean(KEY_SHOW_CIRCLES, normalized.showCircles)
            .putBoolean(KEY_SHOW_ARMS, normalized.showArms)
            .putBoolean(KEY_SHOW_GLYPH_BRIDGES, normalized.showGlyphBridges)
            .putBoolean(KEY_BEAT_GLOW, normalized.beatGlow)
            .apply()
        return normalized
    }

    fun setActiveK(value: Int): VisualSettings =
        save(current.copy(activeK = value))

    fun setSpeed(value: Double): VisualSettings =
        save(current.copy(speed = value))

    fun setShowCircles(value: Boolean): VisualSettings =
        save(current.copy(showCircles = value))

    fun setShowArms(value: Boolean): VisualSettings =
        save(current.copy(showArms = value))

    fun setShowGlyphBridges(value: Boolean): VisualSettings =
        save(current.copy(showGlyphBridges = value))

    fun setBeatGlow(value: Boolean): VisualSettings =
        save(current.copy(beatGlow = value))

    private fun read(): VisualSettings {
        val activeK = readInt(KEY_ACTIVE_K, VisualSettings.DEFAULT_ACTIVE_K)
        val speed = readFloat(KEY_SPEED, VisualSettings.DEFAULT_SPEED.toFloat()).toDouble()
        return VisualSettings(
            activeK = activeK,
            speed = speed,
            showCircles = readBoolean(KEY_SHOW_CIRCLES, VisualSettings.DEFAULT_SHOW_CIRCLES),
            showArms = readBoolean(KEY_SHOW_ARMS, VisualSettings.DEFAULT_SHOW_ARMS),
            showGlyphBridges = readBoolean(
                KEY_SHOW_GLYPH_BRIDGES,
                VisualSettings.DEFAULT_SHOW_GLYPH_BRIDGES,
            ),
            beatGlow = readBoolean(KEY_BEAT_GLOW, VisualSettings.DEFAULT_BEAT_GLOW),
        ).normalized()
    }

    private fun readInt(key: String, default: Int): Int =
        try {
            prefs.getInt(key, default)
        } catch (_: ClassCastException) {
            default
        }

    private fun readFloat(key: String, default: Float): Float =
        try {
            prefs.getFloat(key, default)
        } catch (_: ClassCastException) {
            default
        }

    private fun readBoolean(key: String, default: Boolean): Boolean =
        try {
            prefs.getBoolean(key, default)
        } catch (_: ClassCastException) {
            default
        }

    companion object {
        const val PREFS_NAME: String = "iw_visual_settings"
        const val KEY_ACTIVE_K: String = "activeK"
        const val KEY_SPEED: String = "speed"
        const val KEY_SHOW_CIRCLES: String = "showCircles"
        const val KEY_SHOW_ARMS: String = "showArms"
        const val KEY_SHOW_GLYPH_BRIDGES: String = "showGlyphBridges"
        const val KEY_BEAT_GLOW: String = "beatGlow"
    }
}
