package org.infiniteworship.android.audio

import org.infiniteworship.android.model.PlaybackSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSettingsStoreTest {

    @Test
    fun prefsNameAndKeysMatchContract() {
        assertEquals("playback_settings", PlaybackSettingsStore.PREFS_NAME)
        val keys = PlaybackSettingsStore.encode(PlaybackSettings.DEFAULT).keys
        assertEquals(
            setOf(
                "remixLevel",
                "shortestJumpBars",
                "crossfadeBars",
                "jumpBackZoneBars",
                "jumpBackZoneLevel",
                "escapeHotLoopAfterMinutes",
            ),
            keys,
        )
    }

    @Test
    fun encodeDecodeRoundTripsAllSixSettings() {
        val settings = PlaybackSettings(
            remixLevel = 0.75,
            shortestJumpBars = 4.0,
            crossfadeBars = 8.0,
            jumpBackZoneBars = 16.0,
            jumpBackZoneLevel = 0.4,
            escapeHotLoopAfterMinutes = 9.0,
        )
        val encoded = PlaybackSettingsStore.encode(settings)
        assertEquals(settings, PlaybackSettingsStore.decode(encoded))
    }

    @Test
    fun encodeClampsBeforeWriting() {
        val outOfRange = PlaybackSettings(
            remixLevel = 9.0,
            shortestJumpBars = 0.0,
            crossfadeBars = 99.0,
            jumpBackZoneBars = 2.5,
            jumpBackZoneLevel = -1.0,
            escapeHotLoopAfterMinutes = 99.0,
        )
        val decoded = PlaybackSettingsStore.decode(PlaybackSettingsStore.encode(outOfRange))
        assertEquals(0.85, decoded.remixLevel, 0.0)
        assertEquals(1.0, decoded.shortestJumpBars, 0.0)
        assertEquals(8.0, decoded.crossfadeBars, 0.0)
        assertEquals(3.0, decoded.jumpBackZoneBars, 0.0)
        assertEquals(0.0, decoded.jumpBackZoneLevel, 0.0)
        assertEquals(10.0, decoded.escapeHotLoopAfterMinutes, 0.0)
    }

    @Test
    fun decodeClampsOutOfRangeStoredValues() {
        val values = mapOf(
            PlaybackSettingsStore.KEY_REMIX_LEVEL to "9.0",
            PlaybackSettingsStore.KEY_SHORTEST_JUMP_BARS to "-2",
            PlaybackSettingsStore.KEY_CROSSFADE_BARS to "99",
            PlaybackSettingsStore.KEY_JUMP_BACK_ZONE_BARS to "2.5",
            PlaybackSettingsStore.KEY_JUMP_BACK_ZONE_LEVEL to "-1",
            PlaybackSettingsStore.KEY_ESCAPE_HOT_LOOP_AFTER_MINUTES to "100",
        )
        val decoded = PlaybackSettingsStore.decode(values)
        assertEquals(0.85, decoded.remixLevel, 0.0)
        assertEquals(1.0, decoded.shortestJumpBars, 0.0)
        assertEquals(8.0, decoded.crossfadeBars, 0.0)
        assertEquals(3.0, decoded.jumpBackZoneBars, 0.0)
        assertEquals(0.0, decoded.jumpBackZoneLevel, 0.0)
        assertEquals(10.0, decoded.escapeHotLoopAfterMinutes, 0.0)
    }

    @Test
    fun decodeFallsBackToDefaultsForMissingMalformedAndNonFiniteValues() {
        assertEquals(PlaybackSettings.DEFAULT, PlaybackSettingsStore.decode(emptyMap()))
        val malformed = mapOf(
            PlaybackSettingsStore.KEY_REMIX_LEVEL to "oops",
            PlaybackSettingsStore.KEY_SHORTEST_JUMP_BARS to "NaN",
            PlaybackSettingsStore.KEY_CROSSFADE_BARS to "Infinity",
            PlaybackSettingsStore.KEY_JUMP_BACK_ZONE_BARS to "abc",
        )
        val decoded = PlaybackSettingsStore.decode(malformed)
        assertEquals(PlaybackSettings.DEFAULT.remixLevel, decoded.remixLevel, 0.0)
        assertEquals(PlaybackSettings.DEFAULT.shortestJumpBars, decoded.shortestJumpBars, 0.0)
        assertEquals(PlaybackSettings.DEFAULT.crossfadeBars, decoded.crossfadeBars, 0.0)
        assertEquals(PlaybackSettings.DEFAULT.jumpBackZoneBars, decoded.jumpBackZoneBars, 0.0)
        assertEquals(PlaybackSettings.DEFAULT.jumpBackZoneLevel, decoded.jumpBackZoneLevel, 0.0)
        assertEquals(PlaybackSettings.DEFAULT.escapeHotLoopAfterMinutes, decoded.escapeHotLoopAfterMinutes, 0.0)
    }
}
