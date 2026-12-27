package org.infiniteworship.android.seed

import org.infiniteworship.android.data.Json
import org.infiniteworship.android.data.Json.asNullableFiniteDouble
import org.infiniteworship.android.data.Json.asNullableString
import org.infiniteworship.android.data.Json.asString
import org.infiniteworship.android.data.SongParser
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongStatus
import java.io.File

/**
 * Parses the bundled seed `song.json` (v3 §1/§2) into a ready, local [Song].
 *
 * The seed file replaces the BFF row's remote `audio_url`/`analysis_url`/
 * `lyrics_url` with local asset filenames (`audio_file`, `analysis_file`,
 * `lyrics_file`); this parser resolves them against the installed seed
 * directory so playback reads `filesDir/seed/` and never the network.
 */
object SeedSongParser {

    const val SEED_CONTENT_HASH = "3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364"
    const val SEED_SONG_ID = "imp_$SEED_CONTENT_HASH"
    const val SEED_DIR_NAME = "seed"

    /** Parse `song.json` from [seedDir] and expose the canonical seed Song. */
    fun parse(seedDir: File): Song = parseJson(File(seedDir, "song.json").readText(Charsets.UTF_8), seedDir)

    /** Parse a `song.json` string, resolving local asset filenames against [seedDir]. */
    fun parseJson(jsonText: String, seedDir: File): Song {
        val obj = Json.parseObject(jsonText)
        val audioFile = obj["audio_file"].asString("audio_file")
        val analysisFile = obj["analysis_file"].asString("analysis_file")
        val lyricsFile = obj["lyrics_file"].asNullableString("lyrics_file")

        return Song(
            songId = obj["song_id"].asNullableString("song_id") ?: SEED_SONG_ID,
            title = obj["title"].asString("title"),
            duration = obj["duration"].asNullableFiniteDouble("duration"),
            status = SongStatus.READY,
            audioUrl = File(seedDir, audioFile).absolutePath,
            analysisUrl = File(seedDir, analysisFile).absolutePath,
            lyricsUrl = lyricsFile?.let { File(seedDir, it).absolutePath },
            failureReason = obj["failure_reason"].asNullableString("failure_reason"),
            source = obj["source"].asNullableString("source") ?: "sow",
            sowRecordingId = obj["sow_recording_id"].asNullableString("sow_recording_id"),
            sections = SongParser.parseSongSections(obj["sections"]),
            createdAt = obj["created_at"].asNullableString("created_at"),
            seedLocal = true,
            composer = obj["composer"].asNullableString("composer"),
        )
    }
}
