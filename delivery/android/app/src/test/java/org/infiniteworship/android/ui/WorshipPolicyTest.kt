package org.infiniteworship.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorshipPolicyTest {

    @Test
    fun keepScreenOnRequiresPlayingStartedResumedAndNotPowerSave() {
        assertTrue(WorshipPolicy.shouldKeepScreenOn(playing = true, started = true, resumed = true, powerSave = false))
        assertFalse(WorshipPolicy.shouldKeepScreenOn(playing = false, started = true, resumed = true, powerSave = false))
        assertFalse(WorshipPolicy.shouldKeepScreenOn(playing = true, started = false, resumed = true, powerSave = false))
        assertFalse(WorshipPolicy.shouldKeepScreenOn(playing = true, started = true, resumed = false, powerSave = false))
        assertFalse(WorshipPolicy.shouldKeepScreenOn(playing = true, started = true, resumed = true, powerSave = true))
    }

    @Test
    fun hiddenExitAlphaMatchesDesign() {
        assertEquals(0.28f, WorshipPolicy.HIDDEN_EXIT_ALPHA, 0f)
    }

    @Test
    fun worshipCaptionSizesClampToViewportWidth() {
        assertEquals(64f, WorshipPolicy.cjkCaptionSizeSp(300), 0f)
        assertEquals(26f, WorshipPolicy.latinCaptionSizeSp(300), 0f)

        assertEquals(962 * 0.12f, WorshipPolicy.cjkCaptionSizeSp(962), 0.0001f)
        assertEquals(962 * 0.048f, WorshipPolicy.latinCaptionSizeSp(962), 0.0001f)

        assertEquals(168f, WorshipPolicy.cjkCaptionSizeSp(2000), 0f)
        assertEquals(68f, WorshipPolicy.latinCaptionSizeSp(2000), 0f)
    }

    @Test
    fun captionMaxWidthAndBottomMarginFollowDesign() {
        assertEquals(962 * 0.88f, WorshipPolicy.captionMaxWidthDp(962), 0.0001f)
        assertEquals(32f, WorshipPolicy.captionBottomMarginDp(300), 0f)
        assertEquals(600 * 0.07f, WorshipPolicy.captionBottomMarginDp(600), 0.0001f)
    }

    @Test
    fun cjkCaptionDetectionMatchesGlyphRule() {
        assertTrue(WorshipPolicy.isCjkCaption("齊"))
        assertTrue(WorshipPolicy.isCjkCaption("A齊"))
        assertFalse(WorshipPolicy.isCjkCaption("A"))
        assertFalse(WorshipPolicy.isCjkCaption("AWAITING PATH"))
    }
}
