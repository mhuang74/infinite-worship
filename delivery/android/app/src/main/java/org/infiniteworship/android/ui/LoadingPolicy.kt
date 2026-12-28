package org.infiniteworship.android.ui

/** Indeterminate loading phase shown on the main stage. */
enum class LoadingPhase {
    LOADING_SONG,
    PREPARING_SONG,
    ENTERING_WORSHIP,
    BUILDING_CHARACTER,
    REFRESHING_LIBRARY,
    ANALYZING_SONG,
}

/** Raw loading signals collected from playback, character build, and repositories. */
data class LoadingSignals(
    val playbackLoading: Boolean = false,
    val songSwitching: Boolean = false,
    val songPreparing: Boolean = false,
    val worshipEntering: Boolean = false,
    val characterBuilding: Boolean = false,
    val traceResolving: Boolean = false,
    val libraryRefreshing: Boolean = false,
    val catalogLoading: Boolean = false,
    val catalogPending: Boolean = false,
)

object LoadingPolicy {
    fun phase(signals: LoadingSignals): LoadingPhase? {
        if (signals.playbackLoading || signals.songSwitching || signals.songPreparing) {
            return if (signals.playbackLoading) LoadingPhase.LOADING_SONG else LoadingPhase.PREPARING_SONG
        }
        if (signals.worshipEntering) return LoadingPhase.ENTERING_WORSHIP
        if (signals.characterBuilding || signals.traceResolving) return LoadingPhase.BUILDING_CHARACTER
        if (signals.catalogLoading || signals.libraryRefreshing) return LoadingPhase.REFRESHING_LIBRARY
        if (signals.catalogPending) return LoadingPhase.ANALYZING_SONG
        return null
    }
}
