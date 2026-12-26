package org.infiniteworship.android.data

import org.infiniteworship.android.data.Json.JsonException
import org.infiniteworship.android.data.Json.asArray
import org.infiniteworship.android.data.Json.asFiniteDouble
import org.infiniteworship.android.data.Json.asNullableFiniteDouble
import org.infiniteworship.android.data.Json.asNullableString
import org.infiniteworship.android.data.Json.asObject
import org.infiniteworship.android.data.Json.asString
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.model.SongStatus

/**
 * JSON parsing for BFF payloads (v3 §2): `/api/catalog` (`enabled`, `songs`),
 * `/api/songs` (`songs`), import responses (`song_id`, `status`), and the
 * seed row shape. Pure Kotlin over [Json] so JVM tests exercise it directly.
 */
object SongParser {

    /**
     * Normalize a raw IW `songs.sections` value into `List<SongSection>`, or
     * null when unusable (mirrors web `parseSongSections`): non-arrays, empty
     * arrays, non-object entries, non-string/empty `label`, or non-finite
     * numeric `start`/`end` all return null. Entries keep their original
     * order; touching, overlapping sections and gaps are allowed.
     */
    fun parseSongSections(raw: Any?): List<SongSection>? {
        if (raw == null) return null
        if (raw is String) {
            val decoded = try {
                Json.parse(raw)
            } catch (_: JsonException) {
                return null
            }
            return parseSongSections(decoded)
        }
        val array = raw as? List<*> ?: return null
        if (array.isEmpty()) return null
        val sections = ArrayList<SongSection>(array.size)
        for ((index, entry) in array.withIndex()) {
            val obj = entry as? Map<*, *> ?: return null
            val label = obj["label"] as? String ?: return null
            if (label.isEmpty()) return null
            val start = finiteNumber(obj["start"]) ?: return null
            val end = finiteNumber(obj["end"]) ?: return null
            sections.add(SongSection(label = label, start = start, end = end))
        }
        return sections
    }

    /** Parse one `/api/songs` row into a [Song]. */
    fun parseSong(value: Any?): Song {
        val obj = value.asObject("song")
        return Song(
            songId = obj["song_id"].asString("song_id"),
            title = obj["title"].asString("title"),
            duration = obj["duration"].asNullableFiniteDouble("duration"),
            status = try {
                SongStatus.fromWire(obj["status"].asString("status"))
            } catch (e: IllegalArgumentException) {
                throw JsonException("Unknown Song status: ${e.message}")
            },
            audioUrl = obj["audio_url"].asNullableString("audio_url"),
            analysisUrl = obj["analysis_url"].asNullableString("analysis_url"),
            lyricsUrl = obj["lyrics_url"].asNullableString("lyrics_url"),
            failureReason = obj["failure_reason"].asNullableString("failure_reason"),
            source = obj["source"].asNullableString("source") ?: "upload",
            sowRecordingId = obj["sow_recording_id"].asNullableString("sow_recording_id"),
            sections = parseSongSections(obj["sections"]),
            createdAt = obj["created_at"].asNullableString("created_at"),
            seedLocal = false,
        )
    }

    /** Parse `GET /api/songs` into its ordered `songs` list. */
    fun parseSongList(body: String): List<Song> {
        val root = Json.parseObject(body)
        val songs = root["songs"].asArray("songs")
        return songs.map { parseSong(it) }
    }

    private fun finiteNumber(value: Any?): Double? {
        val number = value as? Number ?: return null
        val d = number.toDouble()
        return if (d.isFinite()) d else null
    }
}
