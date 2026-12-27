package org.infiniteworship.android.data

import org.infiniteworship.android.data.Json.JsonException
import org.infiniteworship.android.data.Json.asArray
import org.infiniteworship.android.data.Json.asBoolean
import org.infiniteworship.android.data.Json.asFiniteDouble
import org.infiniteworship.android.data.Json.asFiniteInt
import org.infiniteworship.android.data.Json.asNullableFiniteDouble
import org.infiniteworship.android.data.Json.asNullableString
import org.infiniteworship.android.data.Json.asObject
import org.infiniteworship.android.data.Json.asString
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.CatalogResponse
import org.infiniteworship.android.model.CatalogSong
import org.infiniteworship.android.model.DeleteResponse
import org.infiniteworship.android.model.ImportResponse
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.policy.parseSongSections as parseSectionsPolicy

/**
 * JSON parsing for BFF payloads and Analysis JSON (v3 §2): `/api/catalog`
 * (`enabled`, `songs`), `/api/songs` (`songs`), catalog import
 * (`song_id`, `status`), `DELETE /api/songs/{id}`, the seed row shape, and
 * Analysis (`segments`). Pure Kotlin over [Json] so JVM tests exercise it
 * directly.
 */
object SongParser {

    /**
     * Normalize a raw IW `songs.sections` value into `List<SongSection>`, or
     * null when unusable (mirrors web `parseSongSections`): non-arrays, empty
     * arrays, non-object entries, non-string/empty `label`, or non-finite
     * numeric `start`/`end` all return null. Entries keep their original
     * order; touching, overlapping sections and gaps are allowed.
     */
    fun parseSongSections(raw: Any?): List<SongSection>? = parseSectionsPolicy(raw)

    /** Parse one `/api/songs` row into a [Song]. */
    fun parseSong(value: Any?): Song {
        val obj = value.asObject("song")
        return Song(
            songId = obj["song_id"].asString("song_id"),
            title = obj["title"].asString("title"),
            duration = obj["duration"].asNullableFiniteDouble("duration"),
            status = parseStatus(obj["status"], "status"),
            audioUrl = obj["audio_url"].asNullableString("audio_url"),
            analysisUrl = obj["analysis_url"].asNullableString("analysis_url"),
            lyricsUrl = obj["lyrics_url"].asNullableString("lyrics_url"),
            failureReason = obj["failure_reason"].asNullableString("failure_reason"),
            source = obj["source"].asNullableString("source") ?: "upload",
            sowRecordingId = obj["sow_recording_id"].asNullableString("sow_recording_id"),
            sections = parseSongSections(obj["sections"]),
            createdAt = obj["created_at"].asNullableString("created_at"),
            seedLocal = false,
            composer = obj["composer"].asNullableString("composer"),
        )
    }

    /** Parse `GET /api/songs` into its ordered `songs` list. */
    fun parseSongList(body: String): List<Song> {
        val root = Json.parseObject(body)
        val songs = root["songs"].asArray("songs")
        return songs.map { parseSong(it) }
    }

    /** Parse `GET /api/catalog` into its enabled flag and ordered songs. */
    fun parseCatalog(body: String): CatalogResponse {
        val root = Json.parseObject(body)
        val enabled = root["enabled"].asBoolean("enabled")
        val songs = root["songs"].asArray("songs")
        return CatalogResponse(
            enabled = enabled,
            songs = songs.map { parseCatalogSong(it) },
        )
    }

    /** Parse one Catalog row from a decoded JSON value. */
    fun parseCatalogSong(value: Any?): CatalogSong {
        val obj = value.asObject("catalogSong")
        return CatalogSong(
            songId = obj["song_id"].asString("song_id"),
            title = obj["title"].asString("title"),
            titlePinyin = obj["title_pinyin"].asNullableString("title_pinyin"),
            composer = obj["composer"].asNullableString("composer"),
            lyricist = obj["lyricist"].asNullableString("lyricist"),
            albumName = obj["album_name"].asNullableString("album_name"),
            musicalKey = obj["musical_key"].asNullableString("musical_key"),
            contentHash = obj["content_hash"].asString("content_hash"),
            hashPrefix = obj["hash_prefix"].asString("hash_prefix"),
            tempoBpm = obj["tempo_bpm"].asNullableFiniteDouble("tempo_bpm"),
            durationSeconds = obj["duration_seconds"].asNullableFiniteDouble("duration_seconds"),
            importedAt = obj["imported_at"].asNullableString("imported_at"),
            lyricsPreview = obj["lyrics_preview"].asNullableString("lyrics_preview"),
        )
    }

    /** Parse `POST /api/catalog/import` response (`song_id`, `status`). */
    fun parseImportResponse(body: String): ImportResponse {
        val obj = Json.parseObject(body)
        return ImportResponse(
            songId = obj["song_id"].asString("song_id"),
            status = parseStatus(obj["status"], "status"),
        )
    }

    /** Parse a successful `DELETE /api/songs/{id}` response. */
    fun parseDeleteResponse(body: String): DeleteResponse {
        val obj = Json.parseObject(body)
        return DeleteResponse(
            songId = obj["song_id"].asString("song_id"),
            removed = obj["removed"].asBoolean("removed"),
        )
    }

    /**
     * Parse Analysis JSON (`segments`) into beats. Rejects a missing/empty
     * segments array, non-object entries, missing/non-numeric/non-finite or
     * non-integral required beat fields (`id`, `start`, `duration`, `cluster`,
     * `segment`, `quartile`), and malformed `jump_candidates`. A missing or
     * null `jump_candidates` becomes an empty list. Top-level diagnostics
     * (`filename`, `duration`, `tempo`, `sample_rate`) are ignored.
     */
    fun parseAnalysis(body: String): List<Beat> {
        val root = Json.parseObject(body)
        return parseAnalysisSegments(root["segments"])
    }

    /** Parse an already-decoded Analysis root object's `segments` value. */
    fun parseAnalysisSegments(segments: Any?): List<Beat> {
        val entries = segments.asArray("segments")
        if (entries.isEmpty()) throw JsonException("segments: analysis has no beats")
        return entries.mapIndexed { index, entry ->
            val obj = entry.asObject("segments[$index]")
            val prefix = "segments[$index]"
            Beat(
                id = obj["id"].asFiniteInt("$prefix.id"),
                start = obj["start"].asFiniteDouble("$prefix.start"),
                duration = obj["duration"].asFiniteDouble("$prefix.duration"),
                cluster = obj["cluster"].asFiniteInt("$prefix.cluster"),
                segment = obj["segment"].asFiniteInt("$prefix.segment"),
                jumpCandidates = parseJumpCandidates(obj["jump_candidates"], "$prefix.jump_candidates"),
                quartile = obj["quartile"].asFiniteInt("$prefix.quartile"),
            )
        }
    }

    private fun parseJumpCandidates(value: Any?, path: String): List<Int> {
        if (value == null) return emptyList()
        val array = value.asArray(path)
        return array.mapIndexed { index, entry ->
            entry.asFiniteInt("$path[$index]")
        }
    }

    private fun parseStatus(value: Any?, path: String): SongStatus =
        try {
            SongStatus.fromWire(value.asString(path))
        } catch (e: IllegalArgumentException) {
            throw JsonException("Unknown Song status: ${e.message}")
        }
}
