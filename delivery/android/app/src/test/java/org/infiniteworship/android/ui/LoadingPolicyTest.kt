package org.infiniteworship.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LoadingPolicyTest {

    @Test
    fun idleSignalsYieldNoPhase() {
        assertNull(LoadingPolicy.phase(LoadingSignals()))
    }

    @Test
    fun eachSignalMapsToItsPhase() {
        assertEquals(
            LoadingPhase.LOADING_SONG,
            LoadingPolicy.phase(LoadingSignals(playbackLoading = true)),
        )
        assertEquals(
            LoadingPhase.PREPARING_SONG,
            LoadingPolicy.phase(LoadingSignals(songPreparing = true)),
        )
        assertEquals(
            LoadingPhase.PREPARING_SONG,
            LoadingPolicy.phase(LoadingSignals(songSwitching = true)),
        )
        assertEquals(
            LoadingPhase.ENTERING_WORSHIP,
            LoadingPolicy.phase(LoadingSignals(worshipEntering = true)),
        )
        assertEquals(
            LoadingPhase.BUILDING_CHARACTER,
            LoadingPolicy.phase(LoadingSignals(characterBuilding = true)),
        )
        assertEquals(
            LoadingPhase.BUILDING_CHARACTER,
            LoadingPolicy.phase(LoadingSignals(traceResolving = true)),
        )
        assertEquals(
            LoadingPhase.REFRESHING_LIBRARY,
            LoadingPolicy.phase(LoadingSignals(libraryRefreshing = true)),
        )
        assertEquals(
            LoadingPhase.REFRESHING_LIBRARY,
            LoadingPolicy.phase(LoadingSignals(catalogLoading = true)),
        )
        assertEquals(
            LoadingPhase.ANALYZING_SONG,
            LoadingPolicy.phase(LoadingSignals(catalogPending = true)),
        )
    }

    @Test
    fun worshipEnteringClearsWhenPlaybackAlreadyActive() {
        val activeWithEntering = LoadingSignals(
            playbackLoading = false,
            worshipEntering = true,
            characterBuilding = false,
        )
        assertEquals(LoadingPhase.ENTERING_WORSHIP, LoadingPolicy.phase(activeWithEntering))
        assertNull(
            LoadingPolicy.phase(
                activeWithEntering.copy(worshipEntering = false),
            ),
        )
        val loadingWhileEntering = activeWithEntering.copy(playbackLoading = true)
        assertEquals(LoadingPhase.LOADING_SONG, LoadingPolicy.phase(loadingWhileEntering))
    }

    @Test
    fun priorityOrderingPicksHighestRankedPhase() {
        val all = LoadingSignals(
            playbackLoading = true,
            songSwitching = true,
            songPreparing = true,
            worshipEntering = true,
            characterBuilding = true,
            traceResolving = true,
            libraryRefreshing = true,
            catalogLoading = true,
            catalogPending = true,
        )
        assertEquals(LoadingPhase.LOADING_SONG, LoadingPolicy.phase(all))
        assertEquals(
            LoadingPhase.PREPARING_SONG,
            LoadingPolicy.phase(all.copy(playbackLoading = false)),
        )
        assertEquals(
            LoadingPhase.ENTERING_WORSHIP,
            LoadingPolicy.phase(all.copy(playbackLoading = false, songSwitching = false, songPreparing = false)),
        )
        assertEquals(
            LoadingPhase.BUILDING_CHARACTER,
            LoadingPolicy.phase(
                all.copy(
                    playbackLoading = false,
                    songSwitching = false,
                    songPreparing = false,
                    worshipEntering = false,
                ),
            ),
        )
        assertEquals(
            LoadingPhase.REFRESHING_LIBRARY,
            LoadingPolicy.phase(
                all.copy(
                    playbackLoading = false,
                    songSwitching = false,
                    songPreparing = false,
                    worshipEntering = false,
                    characterBuilding = false,
                    traceResolving = false,
                ),
            ),
        )
        assertEquals(
            LoadingPhase.ANALYZING_SONG,
            LoadingPolicy.phase(
                all.copy(
                    playbackLoading = false,
                    songSwitching = false,
                    songPreparing = false,
                    worshipEntering = false,
                    characterBuilding = false,
                    traceResolving = false,
                    libraryRefreshing = false,
                    catalogLoading = false,
                ),
            ),
        )
    }
}
