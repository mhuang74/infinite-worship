package org.infiniteworship.android

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.provider.Settings
import android.view.View

/**
 * Shared OpenDesign contract helpers (v3 §1): typeface resolution and
 * reduced-motion honoring. Tokens themselves live once in the XML resources
 * under res/values.
 */
object Design {

    /** A resolved CJK typeface plus the family name that produced it (for diagnostics). */
    data class ResolvedTypeface(val typeface: Typeface, val family: String)

    private const val BUNDLED_FONT_ASSET = "fonts/ARPLUKaiTW.ttc"
    private const val BUNDLED_TTC_INDEX = 2
    private const val BUNDLED_FONT_FAMILY = "bundled:AR PL UKai TW"

    @Volatile
    private var bundledCjkFace: Typeface? = null

    @Volatile
    private var bundledCjkFaceLoaded = false
    private val bundledLock = Any()

    private fun bundledCjkFace(context: Context): Typeface? {
        bundledCjkFace?.let { return it }
        synchronized(bundledLock) {
            bundledCjkFace?.let { return it }
            if (bundledCjkFaceLoaded) return null
            bundledCjkFaceLoaded = true
            val appContext = context.applicationContext ?: context
            bundledCjkFace = try {
                Typeface.Builder(appContext.assets, BUNDLED_FONT_ASSET)
                    .setTtcIndex(BUNDLED_TTC_INDEX)
                    .build()
            } catch (e: Exception) {
                null
            }
            return bundledCjkFace
        }
    }

    /**
     * Resolve the CJK typeface in the spec order: bundled AR PL UKai TW (TTC
     * face 2), then system serif, then sans-serif, verifying the face actually
     * has a glyph for [sample] (never silently falling back to a Latin-only
     * face). Returns null when no candidate can render the sample.
     */
    fun resolveCjkTypeface(context: Context?, sample: String = "齊"): ResolvedTypeface? {
        val paint = Paint()
        val candidates = ArrayList<Pair<Typeface, String>>(3)
        if (context != null) {
            bundledCjkFace(context)?.let { candidates.add(it to BUNDLED_FONT_FAMILY) }
        }
        candidates.add(Typeface.create("serif", Typeface.NORMAL) to "serif")
        candidates.add(Typeface.create("sans-serif", Typeface.NORMAL) to "sans-serif")
        for ((face, family) in candidates) {
            paint.typeface = face
            if (sample.codePoints().allMatch { cp -> paint.hasGlyph(String(Character.toChars(cp))) }) {
                return ResolvedTypeface(face, family)
            }
        }
        return null
    }


    /** System animation scale; 0 means transitions should be collapsed. */
    fun animationsEnabled(context: Context): Boolean {
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        return scale > 0f
    }

    /** Collapse an animation duration to 0 when system animations are disabled. */
    fun motionDuration(context: Context, millis: Long): Long =
        if (animationsEnabled(context)) millis else 0L

    /** Color helper rounding alpha to #AARRGGBB (matches frozen resource tokens). */
    fun argb(alpha: Float, rgb: Int): Int =
        Color.argb(
            (alpha * 255f + 0.5f).toInt().coerceIn(0, 255),
            Color.red(rgb),
            Color.green(rgb),
            Color.blue(rgb),
        )

    /** Apply the shared cyan focus-visible foreground outline to a control. */
    fun applyFocusRing(view: View) {
        view.foreground = view.context.getDrawable(R.drawable.iw_focus_foreground)?.mutate()
        view.isFocusable = true
    }
}
