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

    @Test
    fun parseCatalogReadsEnabledFlagAndRows() {
        val catalog = SongParser.parseCatalog(
            """
            {
              "enabled": true,
              "songs": [
                {
                  "song_id": "sow-1",
                  "title": "Song",
                  "title_pinyin": "ge",
                  "composer": "Composer",
                  "lyricist": "Lyricist",
                  "album_name": "Album",
                  "musical_key": "F",
                  "content_hash": "abc123",
                  "hash_prefix": "abc",
                  "tempo_bpm": 78.5,
                  "duration_seconds": 210.5,
                  "imported_at": "2026-12-24T00:00:00.000Z",
                  "lyrics_preview": "first line"
                }
              ]
            }
            """.trimIndent(),
        )
        assertTrue(catalog.enabled)
        assertEquals(1, catalog.songs.size)
        val song = catalog.songs[0]
        assertEquals("sow-1", song.songId)
        assertEquals("Song", song.title)
        assertEquals("ge", song.titlePinyin)
        assertEquals("Composer", song.composer)
        assertEquals("Lyricist", song.lyricist)
        assertEquals("Album", song.albumName)
        assertEquals("F", song.musicalKey)
        assertEquals("abc123", song.contentHash)
        assertEquals("abc", song.hashPrefix)
        assertEquals(78.5, song.tempoBpm!!, 0.0)
        assertEquals(210.5, song.durationSeconds!!, 0.0)
        assertEquals("2026-12-24T00:00:00.000Z", song.importedAt)
        assertEquals("first line", song.lyricsPreview)

        val disabled = SongParser.parseCatalog("""{"enabled":false,"songs":[]}""")
        assertEquals(false, disabled.enabled)
        assertTrue(disabled.songs.isEmpty())

        assertThrows(Json.JsonException::class.java) {
            SongParser.parseCatalog("""{"songs":[]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseCatalog("""{"enabled":true}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseCatalog("""{"enabled":true,"songs":[{"song_id":"s"}]}""")
        }
    }

    @Test
    fun parseCatalogSongAcceptsNullOptionalFields() {
        val song = SongParser.parseCatalogSong(
            Json.parse(
                """
                {
                  "song_id": "s",
                  "title": "T",
                  "title_pinyin": null,
                  "composer": null,
                  "lyricist": null,
                  "album_name": null,
                  "musical_key": null,
                  "content_hash": "hash",
                  "hash_prefix": "hp",
                  "tempo_bpm": null,
                  "duration_seconds": null,
                  "imported_at": null,
                  "lyrics_preview": null
                }
                """.trimIndent(),
            ),
        )
        assertEquals("s", song.songId)
        assertNull(song.titlePinyin)
        assertNull(song.tempoBpm)
        assertNull(song.durationSeconds)
        assertNull(song.lyricsPreview)
    }

    @Test
    fun parseImportAndDeleteResponses() {
        val imported = SongParser.parseImportResponse("""{"song_id":"imp_abc","status":"processing"}""")
        assertEquals("imp_abc", imported.songId)
        assertEquals(SongStatus.PROCESSING, imported.status)
        val ready = SongParser.parseImportResponse("""{"song_id":"imp_abc","status":"ready"}""")
        assertEquals(SongStatus.READY, ready.status)
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseImportResponse("""{"song_id":"imp_abc","status":"bogus"}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseImportResponse("""{"status":"ready"}""")
        }

        val deleted = SongParser.parseDeleteResponse("""{"song_id":"imp_abc","removed":true}""")
        assertEquals("imp_abc", deleted.songId)
        assertTrue(deleted.removed)
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseDeleteResponse("""{"song_id":"imp_abc"}""")
        }
    }

    @Test
    fun parseAnalysisReadsBeatsAndDefaultsMissingJumpCandidates() {
        val beats = SongParser.parseAnalysis(
            """
            {
              "filename": "ignored",
              "duration": 1.0,
              "tempo": 120,
              "sample_rate": 22050,
              "segments": [
                {"id": 0, "start": 0.0, "duration": 0.5, "cluster": 2, "segment": 0, "quartile": 0},
                {"id": 1, "start": 0.5, "duration": 0.25, "cluster": 3, "segment": 1,
                 "jump_candidates": [0, 2], "quartile": 1}
              ]
            }
            """.trimIndent(),
        )
        assertEquals(2, beats.size)
        assertEquals(0, beats[0].id)
        assertEquals(0.0, beats[0].start, 0.0)
        assertEquals(0.5, beats[0].duration, 0.0)
        assertEquals(2, beats[0].cluster)
        assertEquals(0, beats[0].segment)
        assertEquals(emptyList<Int>(), beats[0].jumpCandidates)
        assertEquals(0, beats[0].quartile)
        assertEquals(listOf(0, 2), beats[1].jumpCandidates)
        assertEquals(1, beats[1].quartile)
    }

    @Test
    fun parseAnalysisRejectsMissingSegmentsAndNonFiniteRequiredValues() {
        assertThrows(Json.JsonException::class.java) { SongParser.parseAnalysis("{}") }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysis("""{"segments":[]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysis("""{"segments":[null]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysis("""{"segments":[{"id":0,"start":1e999,"duration":1,"cluster":0,"segment":0,"quartile":0}]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysis("""{"segments":[{"id":0,"start":0,"duration":1e999,"cluster":0,"segment":0,"quartile":0}]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysis("""{"segments":[{"id":0.5,"start":0,"duration":1,"cluster":0,"segment":0,"quartile":0}]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysis("""{"segments":[{"id":0,"start":0,"duration":1,"cluster":0,"segment":0,"quartile":0,"jump_candidates":["x"]}]}""")
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysisSegments(
                listOf(
                    mapOf(
                        "id" to 0,
                        "start" to Double.NaN,
                        "duration" to 1.0,
                        "cluster" to 0,
                        "segment" to 0,
                        "quartile" to 0,
                    ),
                ),
            )
        }
        assertThrows(Json.JsonException::class.java) {
            SongParser.parseAnalysisSegments(
                listOf(
                    mapOf(
                        "id" to 0,
                        "start" to 0.0,
                        "duration" to Double.POSITIVE_INFINITY,
                        "cluster" to 0,
                        "segment" to 0,
                        "quartile" to 0,
                    ),
                ),
            )
        }
    }
}
