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

    /**
     * Resolve the device's CJK typeface in the spec order: serif, then
     * sans-serif, verifying the face actually has a glyph for [sample]
     * (never silently falling back to a Latin-only face). Returns null when no
     * candidate can render the sample.
     */
    fun resolveCjkTypeface(sample: String = "齊"): ResolvedTypeface? {
        val paint = Paint()
        val candidates = listOf("serif", "sans-serif")
        for (family in candidates) {
            val face = Typeface.create(family, Typeface.NORMAL)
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
