package org.infiniteworship.android.ui

import org.infiniteworship.android.model.PlaybackStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellPolicyTest {

    @Test
    fun matePadWidthUsesDrawerCompactHudAndTouchTargets() {
        val layout = ShellPolicy.layoutFor(962, touchDevice = true)
        assertTrue(layout.drawerMode)
        assertTrue(layout.compactHud)
        assertFalse(layout.small)
        assertFalse(layout.tiny)
        assertTrue(layout.touchTargets)
        assertEquals(390, layout.panelWidthDp)
        assertEquals(ShellPolicy.SHADOW_DRAWER_DP, layout.shadowWidthDp)
        assertEquals(620, layout.stripMaxWidthDp)
        assertEquals((962 * 0.76f).toInt(), layout.captionMaxWidthDp)
    }

    @Test
    fun panelBreakpointSwitchesAt1024And1025() {
        val drawer = ShellPolicy.layoutFor(1024, touchDevice = false)
        assertTrue(drawer.drawerMode)
        assertTrue(drawer.touchTargets)
        assertEquals(390, drawer.panelWidthDp)
        assertEquals(ShellPolicy.SHADOW_DRAWER_DP, drawer.shadowWidthDp)

        val side = ShellPolicy.layoutFor(1025, touchDevice = false)
        assertFalse(side.drawerMode)
        assertFalse(side.touchTargets)
        assertEquals(340, side.panelWidthDp)
        assertEquals(ShellPolicy.SHADOW_PANEL_DP, side.shadowWidthDp)
    }

    @Test
    fun compactHudBreakpointSwitchesAt1280And1281() {
        assertTrue(ShellPolicy.layoutFor(1280, touchDevice = false).compactHud)
        assertFalse(ShellPolicy.layoutFor(1281, touchDevice = false).compactHud)
    }

    @Test
    fun sidePanelWidthClampsBetween340And400() {
        assertEquals(340, ShellPolicy.layoutFor(1025, touchDevice = false).panelWidthDp)
        assertEquals(340, ShellPolicy.layoutFor(1280, touchDevice = false).panelWidthDp)
        assertEquals(350, ShellPolicy.layoutFor(1400, touchDevice = false).panelWidthDp)
        assertEquals(400, ShellPolicy.layoutFor(1600, touchDevice = false).panelWidthDp)
        assertEquals(400, ShellPolicy.layoutFor(2400, touchDevice = false).panelWidthDp)
    }

    @Test
    fun drawerWidthIsMinOf390And92Percent() {
        assertEquals(390, ShellPolicy.layoutFor(800, touchDevice = false).panelWidthDp)
        // At <=600 dp the panel switches to full width instead of the drawer cap.
        assertEquals(500, ShellPolicy.layoutFor(500, touchDevice = false).panelWidthDp)
        // 700 * 0.92 = 644 -> capped at the 390 dp drawer width.
        assertEquals(390, ShellPolicy.layoutFor(700, touchDevice = false).panelWidthDp)
    }

    @Test
    fun smallBreakpointAt600UsesFullWidthPanelAndFractions() {
        val layout = ShellPolicy.layoutFor(600, touchDevice = false)
        assertTrue(layout.small)
        assertFalse(layout.tiny)
        assertTrue(layout.drawerMode)
        assertEquals(600, layout.panelWidthDp)
        assertEquals(0, layout.shadowWidthDp)
        assertEquals((600 * 0.86f).toInt(), layout.stripMaxWidthDp)
        assertEquals((600 * 0.86f).toInt(), layout.captionMaxWidthDp)
    }

    @Test
    fun tinyBreakpointAt380ShrinksStripAndCaption() {
        val layout = ShellPolicy.layoutFor(380, touchDevice = false)
        assertTrue(layout.tiny)
        assertTrue(layout.small)
        assertEquals(380, layout.panelWidthDp)
        assertEquals((380 * 0.86f).toInt(), layout.stripMaxWidthDp)
        assertEquals((380 * 0.86f).toInt(), layout.captionMaxWidthDp)
    }

    @Test
    fun stripWidthMatchesSmallAndRegularFormulas() {
        val regular = ShellPolicy.layoutFor(800, touchDevice = false)
        assertEquals((800 * 0.72f).toInt(), regular.stripMaxWidthDp)
        val wide = ShellPolicy.layoutFor(1440, touchDevice = false)
        assertEquals(ShellPolicy.STRIP_WIDTH_MAX_DP, wide.stripMaxWidthDp)
        assertEquals((1440 * 0.76f).toInt(), wide.captionMaxWidthDp)
    }

    @Test
    fun coarsePointerRequestsTouchTargetsInSideMode() {
        assertTrue(ShellPolicy.layoutFor(1280, touchDevice = true).touchTargets)
        assertFalse(ShellPolicy.layoutFor(1280, touchDevice = false).touchTargets)
    }

    @Test
    fun widthIsClampedToPositiveMinimum() {
        val layout = ShellPolicy.layoutFor(0, touchDevice = false)
        assertEquals(1, layout.widthDp)
        assertTrue(layout.drawerMode)
        assertTrue(layout.small)
        assertTrue(layout.tiny)
        assertEquals(1, layout.panelWidthDp)
    }

    @Test
    fun playbackMetaMapsServiceStatus() {
        assertEquals(PlaybackMeta.RUNNING, ShellPolicy.playbackMeta(PlaybackStatus.PLAYING))
        assertEquals(PlaybackMeta.LOADING, ShellPolicy.playbackMeta(PlaybackStatus.LOADING))
        assertEquals(PlaybackMeta.PAUSED, ShellPolicy.playbackMeta(PlaybackStatus.PAUSED))
        assertEquals(PlaybackMeta.PAUSED, ShellPolicy.playbackMeta(PlaybackStatus.IDLE))
        assertEquals(PlaybackMeta.PAUSED, ShellPolicy.playbackMeta(PlaybackStatus.ERROR))
    }

    @Test
    fun beatGlowMetaMapsSwitchAndPlaying() {
        assertEquals(BeatGlowMeta.OFF, ShellPolicy.beatGlowMeta(enabled = false, playing = true))
        assertEquals(BeatGlowMeta.OFF, ShellPolicy.beatGlowMeta(enabled = false, playing = false))
        assertEquals(BeatGlowMeta.BEAT_SYNC, ShellPolicy.beatGlowMeta(enabled = true, playing = true))
        assertEquals(BeatGlowMeta.IDLE, ShellPolicy.beatGlowMeta(enabled = true, playing = false))
    }
}
