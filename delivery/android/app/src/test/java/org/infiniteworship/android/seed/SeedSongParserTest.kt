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
 * `status=ready`, `seedLocal=true`, with the canonical `imp_<hash>` id.
 */
class SeedSongParserTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun writeSeed(sections: String = """[{"label":"chorus","start":10.0,"end":20.0}]"""): File {
        val dir = temp.newFolder("seed")
        File(dir, "song.json").writeText(
            """
            {
              "song_id": "imp_${SeedSongParser.SEED_CONTENT_HASH}",
              "title": "齊來讚美",
              "composer": "游智婷",
              "lyricist": "鄭懋柔",
              "album_name": "從心合一",
              "musical_key": "F",
              "content_hash": "${SeedSongParser.SEED_CONTENT_HASH}",
              "duration": 216.23582,
              "status": "ready",
              "audio_file": "audio.mp3",
              "analysis_file": "analysis.json",
              "lyrics_file": "lyrics.lrc",
              "failure_reason": null,
              "source": "sow",
              "sow_recording_id": "${SeedSongParser.SEED_CONTENT_HASH}",
              "sections": $sections,
              "created_at": "2026-12-24T02:17:50.577Z"
            }
            """.trimIndent(),
        )
        return dir
    }

    @Test
    fun parseExposesReadyLocalSeedSong() {
        val dir = writeSeed()
        val song = SeedSongParser.parse(dir)

        assertEquals(SeedSongParser.SEED_SONG_ID, song.songId)
        assertEquals("齊來讚美", song.title)
        assertEquals(SongStatus.READY, song.status)
        assertTrue(song.seedLocal)
        assertEquals(216.23582, song.duration!!, 1e-9)
        assertEquals("sow", song.source)
        assertEquals(SeedSongParser.SEED_CONTENT_HASH, song.sowRecordingId)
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
              "song_id": "imp_${SeedSongParser.SEED_CONTENT_HASH}",
              "title": "齊來讚美",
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
}
