package org.infiniteworship.android.seed

import org.infiniteworship.android.model.SongStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Seed `song.json` parsing: local asset filenames resolve under the installed
 * seed directory to absolute playback paths, and the exposed Song is
 * `status=ready`, `seedLocal=true`, with the id declared by `song.json`.
 */
class SeedSongParserTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun writeSeed(sections: String = """[{"label":"chorus","start":10.0,"end":20.0}]"""): File {
        val dir = temp.newFolder("seed")
        File(dir, "song.json").writeText(
            """
            {
              "song_id": "$SEED_SONG_ID",
              "title": "安靜",
              "composer": "游智婷",
              "lyricist": "鄭懋柔",
              "album_name": "新的事將要成就",
              "musical_key": "D",
              "content_hash": "$SEED_CONTENT_HASH",
              "duration": 287.27728,
              "status": "ready",
              "audio_file": "audio.mp3",
              "analysis_file": "analysis.json",
              "lyrics_file": "lyrics.lrc",
              "failure_reason": null,
              "source": "sow",
              "sow_recording_id": "$SEED_CONTENT_HASH",
              "sections": $sections,
              "created_at": "2026-12-27T11:03:05.697Z"
            }
            """.trimIndent(),
        )
        return dir
    }

    @Test
    fun parseExposesReadyLocalSeedSong() {
        val dir = writeSeed()
        val song = SeedSongParser.parse(dir)

        assertEquals(SEED_SONG_ID, song.songId)
        assertEquals("安靜", song.title)
        assertEquals(SongStatus.READY, song.status)
        assertTrue(song.seedLocal)
        assertEquals(287.27728, song.duration!!, 1e-9)
        assertEquals("sow", song.source)
        assertEquals(SEED_CONTENT_HASH, song.sowRecordingId)
        assertEquals(File(dir, "audio.mp3").absolutePath, song.audioUrl)
        assertEquals(File(dir, "analysis.json").absolutePath, song.analysisUrl)
        assertEquals(File(dir, "lyrics.lrc").absolutePath, song.lyricsUrl)
        assertEquals(1, song.sections!!.size)
        assertEquals("chorus", song.sections!![0].label)
    }

    @Test
    fun parseAcceptsExplicitNullSectionsAndLyrics() {
        val dir = temp.newFolder("seed-null")
        File(dir, "song.json").writeText(
            """
            {
              "song_id": "$SEED_SONG_ID",
              "title": "安靜",
              "duration": null,
              "status": "ready",
              "audio_file": "audio.mp3",
              "analysis_file": "analysis.json",
              "lyrics_file": null,
              "source": "sow",
              "sow_recording_id": null,
              "sections": null,
              "created_at": null
            }
            """.trimIndent(),
        )
        val song = SeedSongParser.parse(dir)
        assertNull(song.sections)
        assertNull(song.lyricsUrl)
        assertNull(song.duration)
        assertFalse(song.sections != null)
        assertEquals(SongStatus.READY, song.status)
        assertTrue(song.seedLocal)
    }

    @Test
    fun parsePreservesInstalledSeedIdentity() {
        val dir = temp.newFolder("seed-old")
        File(dir, "song.json").writeText(
            """
            {
              "song_id": "$OLD_SEED_SONG_ID",
              "title": "齊來讚美",
              "composer": "游智婷",
              "lyricist": "鄭懋柔",
              "album_name": "從心合一",
              "musical_key": "F",
              "content_hash": "$OLD_SEED_CONTENT_HASH",
              "duration": 216.23582,
              "status": "ready",
              "audio_file": "audio.mp3",
              "analysis_file": "analysis.json",
              "lyrics_file": "lyrics.lrc",
              "failure_reason": null,
              "source": "sow",
              "sow_recording_id": "$OLD_SEED_CONTENT_HASH",
              "sections": null,
              "created_at": "2026-12-24T02:17:50.577Z"
            }
            """.trimIndent(),
        )
        val song = SeedSongParser.parse(dir)

        assertEquals(OLD_SEED_SONG_ID, song.songId)
        assertEquals("齊來讚美", song.title)
        assertEquals(OLD_SEED_CONTENT_HASH, song.sowRecordingId)
        assertEquals(SongStatus.READY, song.status)
        assertTrue(song.seedLocal)
    }

    private companion object {
        const val SEED_CONTENT_HASH = "1862ddfb0e81ef72ee2086d74e0c6a45cba6f34a0248b15000a48c7b0cbd1b18"
        const val SEED_SONG_ID = "imp_$SEED_CONTENT_HASH"
        const val OLD_SEED_CONTENT_HASH = "3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364"
        const val OLD_SEED_SONG_ID = "imp_$OLD_SEED_CONTENT_HASH"
    }
}
