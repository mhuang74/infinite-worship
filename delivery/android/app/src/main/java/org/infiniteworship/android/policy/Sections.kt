package org.infiniteworship.android.policy

import org.infiniteworship.android.data.Json
import org.infiniteworship.android.data.Json.JsonException
import org.infiniteworship.android.model.SongSection
import java.util.Locale

/**
 * Song Sections (web `sections.ts`). A Song's timed labelled sections live on
 * its ORIGINAL recording timeline, copied from SOW at Import. Client-safe and
 * pure JVM.
 */

/**
 * Normalize a raw SOW `recordings.sections` text value or an already-decoded
 * IW `songs.sections` jsonb value into `List<SongSection>`, or null when
 * unusable. Accepts either a JSON string or a decoded value. Returns null for
 * parse failures on strings, non-arrays, empty arrays, or any entry that is not
 * a plain object with a non-empty string `label` and finite numeric
 * `start`/`end`. Entries keep their original order; touching, overlapping
 * sections and gaps are allowed; ranges need not cover the song.
 */
fun parseSongSections(raw: Any?): List<SongSection>? {
    var value: Any? = raw
    if (raw is String) {
        value = try {
            Json.parse(raw)
        } catch (_: JsonException) {
            return null
        }
    }
    val array = value as? List<*> ?: return null
    if (array.isEmpty()) return null
    val sections = ArrayList<SongSection>(array.size)
    for (entry in array) {
        val obj = entry as? Map<*, *> ?: return null
        val label = obj["label"] as? String ?: return null
        if (label.isEmpty()) return null
        val start = finiteNumber(obj["start"]) ?: return null
        val end = finiteNumber(obj["end"]) ?: return null
        sections.add(SongSection(label = label, start = start, end = end))
    }
    return sections
}

/**
 * The Song Section sounding at [sourceTime] (seconds on the original
 * recording timeline): the first section whose `[start, end)` contains it in
 * array order, or null in a gap / outside every section. Label verbatim.
 */
fun sectionAt(sections: List<SongSection>, sourceTime: Double): SongSection? {
    for (section in sections) {
        if (sourceTime >= section.start && sourceTime < section.end) {
            return section
        }
    }
    return null
}

/**
 * The Section Type of a Song Section label: lowercase, every character that
 * is not a Unicode letter or number removed (spaces, hyphens, underscores and
 * punctuation disappear: `pre-chorus` = `Pre Chorus` = `pre_chorus` ->
 * `prechorus`), and trailing digits stripped (`Verse 1` -> `verse`,
 * `chorus (2)` -> `chorus`). If stripping trailing digits leaves an empty
 * string, the folded label is returned (`1` stays `1`). `prechorus` remains
 * distinct from `chorus`.
 */
fun sectionType(label: String): String {
    val lower = label.lowercase(Locale.ROOT)
    val folded = StringBuilder(lower.length)
    var i = 0
    while (i < lower.length) {
        val cp = lower.codePointAt(i)
        val type = Character.getType(cp)
        val isLetter = type in Character.UPPERCASE_LETTER..Character.OTHER_LETTER
        val isNumber = type in Character.DECIMAL_DIGIT_NUMBER..Character.OTHER_NUMBER
        if (isLetter || isNumber) folded.appendCodePoint(cp)
        i += Character.charCount(cp)
    }
    val foldedLabel = folded.toString()
    val stripped = TRAILING_DIGITS.replace(foldedLabel, "")
    return stripped.ifEmpty { foldedLabel }
}

/** Web `prepareAlignment` section filter: finite entries with `end > start`. */
fun normalizePlaybackSections(rawSections: List<SongSection>?): List<SongSection> {
    if (rawSections == null || rawSections.isEmpty()) return emptyList()
    val valid = ArrayList<SongSection>(rawSections.size)
    for (section in rawSections) {
        if (!section.start.isFinite() || !section.end.isFinite() || section.end <= section.start) {
            continue
        }
        valid.add(section)
    }
    return valid
}

/** Web `TRAILING_DIGITS = /\d+$/`: ECMAScript `\d` is ASCII `[0-9]`. */
private val TRAILING_DIGITS = Regex("[0-9]+$")

private fun finiteNumber(value: Any?): Double? {
    val number = value as? Number ?: return null
    val d = number.toDouble()
    return if (d.isFinite()) d else null
}
