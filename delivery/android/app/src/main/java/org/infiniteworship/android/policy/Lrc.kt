package org.infiniteworship.android.policy

import org.infiniteworship.android.model.LyricLine
import kotlin.math.pow

/**
 * LRC parsing for playback sync (web `lrc.ts`):
 *
 * - LRC timestamps are on the ORIGINAL recording's timeline - the same bytes
 *   the worker analyzed - so a line maps to playback via the current beat's
 *   `start` (source position), never wall-clock.
 * - Gap Placeholder lines are timestamped lines with empty text: KEPT and
 *   rendered blank so instrumental passages don't show stale lyrics.
 * - Metadata tags (`[ti:...]`, `[ar:...]`, `[offset:...]`, ...) are ignored -
 *   including an `[offset:...]` time shift, which SOW's writer never emits.
 * - Validity bar: >=2 timestamped lines, else the LRC is unusable for sync
 *   and playback runs lyric-less.
 */

/**
 * Parse LRC text into sorted timed lines, or null when the content is not
 * usable for sync (fewer than two timestamped lines). Multi-timestamp lines
 * (`[00:01.00][00:04.00] text`) are expanded - each timestamp becomes its own
 * line. Unparseable non-empty lines are dropped, not fatal.
 */
fun parseLrc(text: String): List<LyricLine>? {
    val lines = ArrayList<LyricLine>()
    for (raw in text.split(LINE_BREAK)) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) continue

        // Split leading timestamps off the line; whatever remains is the text.
        var rest = trimmed
        val stamps = ArrayList<Double>()
        while (true) {
            val match = LEADING_TAG.matchEntire(rest) ?: break
            val tag = match.groupValues[1]
            val timeMatch = TIME_RE.matchEntire(tag)
            if (timeMatch != null) {
                val minutes = timeMatch.groupValues[1].toDouble()
                val seconds = timeMatch.groupValues[2].toDouble()
                // 2 digits = centiseconds, 3 = milliseconds (SOW's writer emits 2).
                val fractionRaw = timeMatch.groupValues[3]
                val fraction = if (fractionRaw.isEmpty()) {
                    0.0
                } else {
                    fractionRaw.toDouble() / 10.0.pow(fractionRaw.length)
                }
                stamps.add(minutes * 60.0 + seconds + fraction)
                rest = match.groupValues[2]
            } else if (METADATA_TAG.matches(tag)) {
                rest = match.groupValues[2]
            } else {
                // Unknown bracketed tag: not a timestamp, not metadata - treat the
                // whole line as lyric text (SOW lyrics may contain bracketed words).
                break
            }
        }

        if (stamps.isEmpty()) continue // plain text / enhanced-word tags: drop
        val textContent = rest.trim()
        for (time in stamps) lines.add(LyricLine(time = time, text = textContent))
    }

    if (lines.size < 2) return null
    return lines.sortedBy { it.time }
}

/**
 * The lyric line sounding at [sourceTime] (seconds on the original recording
 * timeline), or null before the first line / with no lyrics. The LAST line
 * whose timestamp is <= [sourceTime] wins - an LRC line stays on screen until
 * the next one starts; gap placeholders (empty text) win like any other line.
 */
fun lyricAt(lines: List<LyricLine>, sourceTime: Double): LyricLine? {
    if (lines.isEmpty()) return null
    var lo = 0
    var hi = lines.size - 1
    var found = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].time <= sourceTime) {
            found = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return if (found == -1) null else lines[found]
}

/**
 * The lyric line to display for the beat interval ending at [exclusiveTime]
 * (seconds on the original recording's timeline): the LAST line whose
 * timestamp is strictly < [exclusiveTime]. A line exactly at the next beat's
 * start belongs to that next beat, not this one - so a line falling inside
 * this beat is snapped to this beat's start rather than delayed until the
 * following beat. Gap placeholders (empty text) win like any other line.
 */
fun lyricAtBefore(lines: List<LyricLine>, exclusiveTime: Double): LyricLine? {
    if (lines.isEmpty()) return null
    var lo = 0
    var hi = lines.size - 1
    var found = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].time < exclusiveTime) {
            found = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return if (found == -1) null else lines[found]
}

private val LINE_BREAK = Regex("\\r\\n|\\n|\\r")
private val LEADING_TAG = Regex("^\\[([^\\]]*)](.*)$")
private val TIME_RE = Regex("^(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?$")
private val METADATA_TAG = Regex("^(ti|ar|al|by|offset|length|re|ve):.*$", RegexOption.IGNORE_CASE)
