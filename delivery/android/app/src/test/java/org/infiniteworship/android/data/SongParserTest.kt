package org.infiniteworship.android.data

import org.infiniteworship.android.model.SongStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BFF-row parsing and Song Sections validation that issue #85's seed Song
 * model depends on. Pure JVM: no Android framework or org.json.
 */
class SongParserTest {

    @Test
    fun parseSongReadsLibraryRowFields() {
        val song = SongParser.parseSong(
            Json.parse(
                """
                {
                  "song_id": "imp_abc",
                  "title": "齊來讚美",
                  "duration": 216.23582,
                  "status": "ready",
                  "audio_url": "https://media.example/media/imp_abc",
                  "analysis_url": "https://media.example/analysis/abc.json",
                  "lyrics_url": "https://media.example/media/imp_abc.lrc",
                  "failure_reason": null,
                  "source": "sow",
                  "sow_recording_id": "abc",
                  "sections": [{"label":"chorus","start":56.29,"end":105.19}],
                  "created_at": "2026-12-24T02:17:50.577Z"
                }
                """.trimIndent(),
            ),
        )
        assertEquals("imp_abc", song.songId)
        assertEquals("齊來讚美", song.title)
        assertEquals(216.23582, song.duration!!, 1e-9)
        assertEquals(SongStatus.READY, song.status)
        assertEquals("https://media.example/media/imp_abc", song.audioUrl)
        assertEquals("https://media.example/media/imp_abc.lrc", song.lyricsUrl)
        assertNull(song.failureReason)
        assertEquals("sow", song.source)
        assertEquals("abc", song.sowRecordingId)
        assertEquals(1, song.sections!!.size)
        assertEquals("chorus", song.sections!![0].label)
        assertEquals(56.29, song.sections!![0].start, 1e-9)
        assertEquals(105.19, song.sections!![0].end, 1e-9)
        assertTrue(!song.seedLocal)
    }

    @Test
    fun parseSongSectionsRejectsUnusableShapes() {
        assertNull(SongParser.parseSongSections(null))
        assertNull(SongParser.parseSongSections(Json.parse("[]")))
        assertNull(SongParser.parseSongSections(Json.parse("[1]")))
        assertNull(SongParser.parseSongSections("""[{"label":"","start":0,"end":1}]"""))
        assertNull(SongParser.parseSongSections("""[{"label":"v","start":"0","end":1}]"""))
        assertNull(SongParser.parseSongSections("""[{"label":"v","start":0}]"""))
        assertNull(SongParser.parseSongSections("not json"))
    }

    @Test
    fun parseSongSectionsKeepsValidEntriesInOrder() {
        val sections = SongParser.parseSongSections(
            Json.parse(
                """
                [
                  {"label":"verse 1","start":0,"end":10},
                  {"label":"chorus (2)","start":10,"end":20}
                ]
                """.trimIndent(),
            ),
        )!!
        assertEquals(listOf("verse 1", "chorus (2)"), sections.map { it.label })
    }

    @Test
    fun parseSongRejectsUnknownStatus() {
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseSong(Json.parse("""{"song_id":"x","title":"t","status":"bogus"}"""))
        }
    }

    @Test
    fun parseSongListReturnsOrderedRows() {
        val songs = SongParser.parseSongList(
            """{"songs":[{"song_id":"a","title":"A","status":"ready"},{"song_id":"b","title":"B","status":"pending"}]}""",
        )
        assertEquals(listOf("a", "b"), songs.map { it.songId })
        assertEquals(SongStatus.PENDING, songs[1].status)
    }
}
