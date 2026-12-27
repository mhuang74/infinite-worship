package org.infiniteworship.android.model

/** Lifecycle of a Song through the analysis pipeline (web `SongStatus`). */
enum class SongStatus(val wire: String) {
    PENDING("pending"),
    PROCESSING("processing"),
    READY("ready"),
    FAILED("failed");

    companion object {
        fun fromWire(value: String): SongStatus =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("Unknown Song status: $value")
    }
}

/**
 * A Song as the Android app consumes it (v3 §2). For a bundled seed Song,
 * [seedLocal] is true and [audioUrl]/[analysisUrl]/[lyricsUrl] are absolute
 * paths to files under `filesDir/seed/`; for server Songs they are public R2
 * URLs. `seedLocal` keeps the two apart so seed playback never touches the
 * network.
 */
data class Song(
    val songId: String,
    val title: String,
    val duration: Double?,
    val status: SongStatus,
    val audioUrl: String?,
    val analysisUrl: String?,
    val lyricsUrl: String?,
    val failureReason: String?,
    val source: String,
    val sowRecordingId: String?,
    val sections: List<SongSection>?,
    val createdAt: String?,
    val seedLocal: Boolean,
    val composer: String? = null,
)
