package org.infiniteworship.android.policy

import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.SongSection
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Lyric alignment constants and predicates ported from web `audio.ts`.
 *
 * The worker's analysis timeline is trimmed relative to the original recording
 * (LRC line times and Song Section times live on the original timeline). The
 * leading-silence offset delta maps beat starts onto that timeline; playback
 * timing never uses delta, only alignment/policy decisions do.
 */

/**
 * Estimate the leading-silence offset delta between the worker's trimmed
 * analysis timeline and the original recording. delta = the time of the first
 * frame whose max |sample| exceeds the global peak by -60 dB, scanned over
 * 1024-sample frames with a 512-sample hop (channel 0 is enough). Returns 0
 * for exact-zero and all-silence buffers; trailing silence does not shift beat
 * starts and is ignored.
 */
fun estimateLeadingSilenceOffset(samples: FloatArray, sampleRate: Int): Double {
    if (sampleRate <= 0) return 0.0
    val length = samples.size
    val frame = 1024
    val hop = 512
    var peak = 0.0
    var offset = 0
    while (offset + frame <= length) {
        var frameMax = 0.0
        var i = offset
        val end = offset + frame
        while (i < end) {
            val a = abs(samples[i].toDouble())
            if (a > frameMax) frameMax = a
            i++
        }
        if (frameMax > peak) peak = frameMax
        offset += hop
    }
    if (peak == 0.0) return 0.0
    val threshold = peak * 10.0.pow(-60.0 / 20.0)
    offset = 0
    while (offset + frame <= length) {
        var frameMax = 0.0
        var i = offset
        val end = offset + frame
        while (i < end) {
            val a = abs(samples[i].toDouble())
            if (a > frameMax) frameMax = a
            i++
        }
        if (frameMax > threshold) return offset.toDouble() / sampleRate
        offset += hop
    }
    return 0.0
}

/**
 * Allocation-free variant of [estimateLeadingSilenceOffset] over a channel
 * stream: [sampleAt] returns channel-0 sample `i`, where `0 <= i < length`.
 */
fun estimateLeadingSilenceOffset(length: Int, sampleRate: Int, sampleAt: (Int) -> Float): Double {
    if (sampleRate <= 0) return 0.0
    val frame = 1024
    val hop = 512
    var peak = 0.0
    var offset = 0
    while (offset + frame <= length) {
        var frameMax = 0.0
        var i = offset
        val end = offset + frame
        while (i < end) {
            val a = abs(sampleAt(i).toDouble())
            if (a > frameMax) frameMax = a
            i++
        }
        if (frameMax > peak) peak = frameMax
        offset += hop
    }
    if (peak == 0.0) return 0.0
    val threshold = peak * 10.0.pow(-60.0 / 20.0)
    offset = 0
    while (offset + frame <= length) {
        var frameMax = 0.0
        var i = offset
        val end = offset + frame
        while (i < end) {
            val a = abs(sampleAt(i).toDouble())
            if (a > frameMax) frameMax = a
            i++
        }
        if (frameMax > threshold) return offset.toDouble() / sampleRate
        offset += hop
    }
    return 0.0
}

/** Web `LyricAlignment`: immutable constants built once from Lyrics/beats/delta. */
data class LyricAlignment(
    val lineTimes: List<Double>,
    val lineExtent: Double,
    val entryWindowSec: Double,
    val exitWindowSec: Double,
    val timelineOffsetSec: Double,
)

/**
 * Build the immutable lyric alignment constants once from Lyrics, the beat
 * grid and the leading-silence offset delta: line times in array order, the
 * LRC's own estimate of line duration (median consecutive gap, capped at 8 s
 * so a sparse LRC cannot blanket-cover the song), the beat-scaled entry window
 * (a fixed 0.5 s is narrower than the beat grid on slow worship songs and
 * would starve half the Line Boundaries as landings), and the fixed 0.5 s exit
 * window. Returns null unless there are at least two timestamped lyric lines.
 */
fun buildLyricAlignment(
    lyrics: List<LyricLine>?,
    beats: List<Beat>,
    timelineOffsetSec: Double,
): LyricAlignment? {
    if (lyrics == null || lyrics.size < 2) return null
    val lineTimes = lyrics.map { it.time }
    val gaps = ArrayList<Double>(lineTimes.size - 1)
    for (i in 1 until lineTimes.size) gaps.add(lineTimes[i] - lineTimes[i - 1])
    gaps.sort()
    val medianLineGap = median(gaps)
    // Both in seconds: the 8 s cap keeps a sparse LRC (few section-marker
    // lines, huge gaps) from blanket-covering the whole song.
    val lineExtent = min(medianLineGap, 8.0)

    val durations = beats.map { it.duration }.sorted()
    // Guard the empty-beat case explicitly; web's median expression has no
    // such guard (and would produce NaN for an empty grid).
    val medianBeatDuration = if (durations.isEmpty()) 0.0 else median(durations)
    val entryWindowSec = max(0.5, medianBeatDuration)

    return LyricAlignment(
        lineTimes = lineTimes,
        lineExtent = lineExtent,
        entryWindowSec = entryWindowSec,
        exitWindowSec = 0.5,
        timelineOffsetSec = timelineOffsetSec,
    )
}

/**
 * Binary search: the index of the last line time <= [t], or -1. Mirrors
 * `lyricAt`'s lo/hi walk in lrc.ts - O(log n), no allocation.
 */
fun lineIndexAtOrBefore(a: LyricAlignment, t: Double): Int {
    var lo = 0
    var hi = a.lineTimes.size - 1
    var found = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (a.lineTimes[mid] <= t) {
            found = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return found
}

/**
 * A moment [m] on the TRIMMED analysis timeline is lyric-covered iff, on the
 * original recording (`m + delta`), it lies within
 * `[l - exitWindow, l + lineExtent]` of some line time `l`. Sung lines and
 * their musical tails are covered; intro, mid-song instrumental breaks, and
 * the true outro (past the final line's extent) are not - uncovered moments
 * jump freely, exactly as a lyric-less song does.
 */
fun isLyricCovered(a: LyricAlignment, m: Double): Boolean {
    val t = m + a.timelineOffsetSec
    val i = lineIndexAtOrBefore(a, t + a.exitWindowSec) // latest line that could cover t
    return i != -1 && t <= a.lineTimes[i] + a.lineExtent
}

/**
 * A covered landing beat with source start [beatStart] is lyric-clean iff it
 * starts at or just-before a Line Boundary: `beatStart + delta in
 * [l - entryWindow, l]` for some line `l`. A just-after landing would play the
 * previous line's tail with no beginning. Uncovered landings are instrumental
 * - always clean.
 */
fun isLyricEntryClean(a: LyricAlignment, beatStart: Double): Boolean {
    if (!isLyricCovered(a, beatStart)) return true
    val t = beatStart + a.timelineOffsetSec
    // First line AT OR AFTER t (lower bound): the boundary the landing sits at
    // or just-before. t <= l must hold; l - t <= entry makes it "just before".
    var lo = 0
    var hi = a.lineTimes.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (a.lineTimes[mid] < t) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }
    return lo < a.lineTimes.size && a.lineTimes[lo] - t <= a.entryWindowSec
}

/**
 * A covered exit moment [m] (a beat's `start + duration`) is lyric-clean iff
 * it sits within the fixed exit window of some Line Boundary - just-started
 * and about-to-start cuts are both acceptable; only deep mid-line cuts are
 * suppressed. Uncovered exits are instrumental - always clean.
 */
fun isLyricExitClean(a: LyricAlignment, exitMoment: Double): Boolean {
    if (!isLyricCovered(a, exitMoment)) return true
    val t = exitMoment + a.timelineOffsetSec
    val i = lineIndexAtOrBefore(a, t + a.exitWindowSec)
    // i = latest line that could satisfy t >= l - exit; remaining bound is
    // t <= l + exit (about-to-start side).
    return i != -1 && t <= a.lineTimes[i] + a.exitWindowSec
}

/** Immutable alignment/section data precomputed for one Song. */
data class AlignmentData(
    val lyricAlignment: LyricAlignment?,
    val sections: List<SongSection>,
    val sectionTypeKeys: List<String>,
    val beatSectionIndex: List<Int>,
)

/**
 * Web `prepareAlignment`: normalize Song Sections (finite `end > start`),
 * short-circuit when neither valid Lyrics nor valid Sections exist, otherwise
 * build lyric alignment and per-beat section occurrence indices using
 * `beat.start + delta` on the original recording timeline.
 */
fun prepareAlignment(
    lyrics: List<LyricLine>?,
    rawSections: List<SongSection>?,
    beats: List<Beat>,
    timelineOffsetSec: Double,
): AlignmentData {
    val sections = normalizePlaybackSections(rawSections)
    val hasLyrics = lyrics != null && lyrics.size >= 2
    if (!hasLyrics && sections.isEmpty()) {
        return AlignmentData(
            lyricAlignment = null,
            sections = emptyList(),
            sectionTypeKeys = emptyList(),
            beatSectionIndex = emptyList(),
        )
    }

    val sectionTypeKeys = sections.map { sectionType(it.label) }
    val lyricAlignment = buildLyricAlignment(lyrics, beats, timelineOffsetSec)
    val beatSectionIndex = if (sections.isEmpty()) {
        emptyList()
    } else {
        beats.map { beat ->
            val section = sectionAt(sections, beat.start + timelineOffsetSec)
            if (section == null) -1 else sections.indexOf(section)
        }
    }
    return AlignmentData(
        lyricAlignment = lyricAlignment,
        sections = sections,
        sectionTypeKeys = sectionTypeKeys,
        beatSectionIndex = beatSectionIndex,
    )
}

private fun median(sorted: List<Double>): Double {
    if (sorted.isEmpty()) return 0.0
    val mid = sorted.size ushr 1
    return if (sorted.size % 2 == 1) {
        sorted[mid]
    } else {
        (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}
