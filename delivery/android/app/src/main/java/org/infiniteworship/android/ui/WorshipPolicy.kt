package org.infiniteworship.android.ui

import org.infiniteworship.android.visual.GlyphRasterizer

/** Pure rules for Worship Mode and keep-screen-on policy (issue #97). */
object WorshipPolicy {
    const val HIDDEN_EXIT_ALPHA: Float = 0.28f

    fun shouldKeepScreenOn(
        playing: Boolean,
        started: Boolean,
        resumed: Boolean,
        powerSave: Boolean,
    ): Boolean = playing && started && resumed && !powerSave

    fun cjkCaptionSizeSp(widthDp: Int): Float =
        (widthDp * 0.12f).coerceIn(64f, 168f)

    fun latinCaptionSizeSp(widthDp: Int): Float =
        (widthDp * 0.048f).coerceIn(26f, 68f)

    fun captionMaxWidthDp(widthDp: Int): Float = widthDp * 0.88f

    fun captionBottomMarginDp(screenHeightDp: Int): Float =
        maxOf(screenHeightDp * 0.07f, 32f)

    fun isCjkCaption(text: String): Boolean = text.any { GlyphRasterizer.isCjk(it) }
}
