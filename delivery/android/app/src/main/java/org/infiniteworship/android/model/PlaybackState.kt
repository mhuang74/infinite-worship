package org.infiniteworship.android.model

/** Playback lifecycle exposed by the playback service to the Activity. */
enum class PlaybackStatus {
    IDLE,
    LOADING,
    PLAYING,
    PAUSED,
    ERROR,
}

/**
 * Immutable playback state snapshot (v3 §2). The service reports state changes
 * through this snapshot; the current beat is the last audible beat, if any.
 */
data class PlaybackState(
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val song: Song? = null,
    val currentBeat: Beat? = null,
    val error: String? = null,
) {
    val isPlaying: Boolean get() = status == PlaybackStatus.PLAYING
    val isLoading: Boolean get() = status == PlaybackStatus.LOADING
}
