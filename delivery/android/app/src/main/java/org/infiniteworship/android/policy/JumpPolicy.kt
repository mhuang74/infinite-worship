package org.infiniteworship.android.policy

import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.SongSection
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** Web `JumpPolicy.remainingWeight`: quadratic earlier-beat preference or uniform. */
enum class RemainingWeight {
    QUADRATIC,
    UNIFORM,
}

/**
 * Automatic-jump policy parameters (web `JumpPolicy` in audio.ts). The dead
 * runtime `localExposure` field is intentionally omitted (v3 §2).
 *
 * [maxConsecutiveStretchPlays] is a Double so tests can disable the Stretch
 * Repeat Cap with `Double.POSITIVE_INFINITY`, matching web `Infinity`.
 */
data class JumpPolicy(
    val remainingWeight: RemainingWeight = RemainingWeight.QUADRATIC,
    val sameSectionWeight: Double = 20.0,
    val sameTypeWeight: Double = 5.0,
    val landingFatigueDecay: Double = 0.5,
    val maxConsecutiveStretchPlays: Double = 8.0,
)

val DEFAULT_JUMP_POLICY: JumpPolicy = JumpPolicy()

/**
 * Clamp/round persisted or UI playback settings exactly like web
 * `clampPlaybackSettings`: non-finite values fall back to their defaults,
 * bar/minute controls round (JS `Math.round`, half up), then every field is
 * clamped to its range. A null input returns the defaults.
 */
fun clampPlaybackSettings(settings: PlaybackSettings?): PlaybackSettings {
    val s = settings ?: PlaybackSettings.DEFAULT
    return PlaybackSettings(
        remixLevel = clampSetting(
            s.remixLevel,
            PlaybackSettings.MIN_REMIX_LEVEL,
            PlaybackSettings.MAX_REMIX_LEVEL,
            PlaybackSettings.DEFAULT.remixLevel,
            integer = false,
        ),
        shortestJumpBars = clampSetting(
            s.shortestJumpBars,
            PlaybackSettings.MIN_SHORTEST_JUMP_BARS,
            PlaybackSettings.MAX_SHORTEST_JUMP_BARS,
            PlaybackSettings.DEFAULT.shortestJumpBars,
            integer = true,
        ),
        crossfadeBars = clampSetting(
            s.crossfadeBars,
            PlaybackSettings.MIN_CROSSFADE_BARS,
            PlaybackSettings.MAX_CROSSFADE_BARS,
            PlaybackSettings.DEFAULT.crossfadeBars,
            integer = true,
        ),
        jumpBackZoneBars = clampSetting(
            s.jumpBackZoneBars,
            PlaybackSettings.MIN_JUMP_BACK_ZONE_BARS,
            PlaybackSettings.MAX_JUMP_BACK_ZONE_BARS,
            PlaybackSettings.DEFAULT.jumpBackZoneBars,
            integer = true,
        ),
        jumpBackZoneLevel = clampSetting(
            s.jumpBackZoneLevel,
            PlaybackSettings.MIN_JUMP_BACK_ZONE_LEVEL,
            PlaybackSettings.MAX_JUMP_BACK_ZONE_LEVEL,
            PlaybackSettings.DEFAULT.jumpBackZoneLevel,
            integer = false,
        ),
        escapeHotLoopAfterMinutes = clampSetting(
            s.escapeHotLoopAfterMinutes,
            PlaybackSettings.MIN_ESCAPE_HOT_LOOP_MINUTES,
            PlaybackSettings.MAX_ESCAPE_HOT_LOOP_MINUTES,
            PlaybackSettings.DEFAULT.escapeHotLoopAfterMinutes,
            integer = true,
        ),
    )
}

private fun clampSetting(
    value: Double,
    min: Double,
    max: Double,
    fallback: Double,
    integer: Boolean,
): Double {
    if (!value.isFinite()) return fallback
    // JS Math.round(x): floor(x + 0.5), except x + 0.5 can round up to the
    // next integer when x is the largest double just below a half (e.g.
    // 0.49999999999999994 must round to 0, not 1). Compare the fractional
    // part directly to preserve that boundary and negative zero handling.
    val rounded = if (integer) {
        val whole = floor(value)
        if (value - whole >= 0.5) whole + 1.0 else whole
    } else {
        value
    }
    return min(max, max(min, rounded))
}

/** A valid landing candidate with its selection weight and factors. */
data class WeightedCandidate(
    val candidateIndex: Int,
    val beat: Beat,
    val weight: Double,
    val sectionFactor: Double,
    val fatigueFactor: Double,
)

/** Routlette result: chosen candidate plus the factors that produced its weight. */
data class JumpSelection(
    val beat: Beat,
    val candidateIndex: Int,
    val weight: Double,
    val sectionFactor: Double,
    val fatigueFactor: Double,
)

/**
 * Pure playback policy engine ported from web `audio.ts`. Owns immutable beat
 * and alignment data plus mutable session policy state (settings, effective
 * crossfade, stretch repeat tracking, landing fatigue) and uses an injected
 * [Random] for deterministic tests.
 */
class PlaybackPolicy(
    private val beats: List<Beat>,
    lyrics: List<LyricLine>? = null,
    rawSections: List<SongSection>? = null,
    settings: PlaybackSettings = PlaybackSettings.DEFAULT,
    private var jumpPolicy: JumpPolicy = DEFAULT_JUMP_POLICY,
    timelineOffsetSec: Double = 0.0,
    private val random: Random = Random.Default,
) {
    val alignment: AlignmentData = prepareAlignment(lyrics, rawSections, beats, timelineOffsetSec)
    val lyricAlignment: LyricAlignment? get() = alignment.lyricAlignment
    val sections: List<SongSection> get() = alignment.sections
    val sectionTypeKeys: List<String> get() = alignment.sectionTypeKeys
    val beatSectionIndex: List<Int> get() = alignment.beatSectionIndex

    var playbackSettings: PlaybackSettings = clampPlaybackSettings(settings)
        private set
    var minJumpBeats: Int = beatsPerBar(playbackSettings.shortestJumpBars)
        private set
    var jumpBackZoneBeats: Int = beatsPerBar(playbackSettings.jumpBackZoneBars)
        private set
    var effectiveCrossfadeBeats: Int = 1
        private set

    private val idToFirstIndex: Map<Int, Int> = buildMap {
        for ((index, beat) in beats.withIndex()) {
            if (!containsKey(beat.id)) put(beat.id, index)
        }
    }

    // Stretch Repeat Cap: track the last completed Played Stretch (first and
    // last beat index - a Played Stretch contains no jumps, so equal endpoints
    // mean the identical ordered run) and how many consecutive times it played.
    private var completedStretchStartIndex: Int? = null
    private var completedStretchEndIndex: Int = -1
    private var completedStretchPlays: Int = 0
    var currentStretchStartIndex: Int = 0
        private set

    // Landing Fatigue: automatic jump landings per landing beat id in this
    // playback session; candidate weight is multiplied by 0.5^count.
    private val landingFatigue = HashMap<Int, Int>()

    init {
        if (beats.isNotEmpty()) {
            computeEffectiveCrossfade()
        } else {
            effectiveCrossfadeBeats = 1
        }
    }

    /** Web `setPlaybackSettings`: clamp, update derived values, recompute fade. */
    fun setPlaybackSettings(settings: PlaybackSettings) {
        val clamped = clampPlaybackSettings(settings)
        playbackSettings = clamped
        minJumpBeats = beatsPerBar(clamped.shortestJumpBars)
        jumpBackZoneBeats = beatsPerBar(clamped.jumpBackZoneBars)
        computeEffectiveCrossfade()
    }

    /** Replace the automatic-jump policy (web `setJumpPolicy`). */
    fun setJumpPolicy(policy: JumpPolicy) {
        jumpPolicy = policy
    }

    /** Current automatic-jump policy. */
    fun jumpPolicy(): JumpPolicy = jumpPolicy

    /** Last automatic landing count for [beatId] (0 when never landed). */
    fun landingFatigueCount(beatId: Int): Int = landingFatigue[beatId] ?: 0

    val landingFatigueCounts: Map<Int, Int> get() = landingFatigue

    /** Record an automatic landing (manual jumps do not call this). */
    fun recordLanding(beatId: Int) {
        landingFatigue[beatId] = (landingFatigue[beatId] ?: 0) + 1
    }

    /** Clear all Landing Fatigue (stop/restart). */
    fun clearLandingFatigue() {
        landingFatigue.clear()
    }

    /**
     * Consecutive plays the stretch currently sounding would have if it ended
     * at [endIndex] (web `completedStretchPlaysAt`).
     */
    fun completedStretchPlaysAt(endIndex: Int): Int =
        if (completedStretchStartIndex != null &&
            completedStretchStartIndex == currentStretchStartIndex &&
            completedStretchEndIndex == endIndex
        ) {
            completedStretchPlays + 1
        } else {
            1
        }

    /**
     * Close the currently sounding Played Stretch ending at [endIndex]; the
     * next play starts at [nextStartIndex] (web `recordStretchCompletion`).
     */
    fun recordStretchCompletion(endIndex: Int, nextStartIndex: Int) {
        val plays = completedStretchPlaysAt(endIndex)
        completedStretchStartIndex = currentStretchStartIndex
        completedStretchEndIndex = endIndex
        completedStretchPlays = plays
        currentStretchStartIndex = nextStartIndex
    }

    /** Start a fresh repeat count at a discontinuity or control action. */
    fun resetStretchRepeats(startIndex: Int) {
        completedStretchStartIndex = null
        completedStretchEndIndex = -1
        completedStretchPlays = 0
        currentStretchStartIndex = startIndex
    }

    /** Web `isJumpBackZone`: zone start <= index < beats - effective crossfade. */
    fun isJumpBackZone(beatIndex: Int): Boolean {
        val zoneStart = max(0, beats.size - jumpBackZoneBeats)
        val zoneEnd = beats.size - effectiveCrossfadeBeats
        return beatIndex >= zoneStart && beatIndex < zoneEnd
    }

    /**
     * Web automatic-jump attempt gate: candidate presence, current effective
     * probability (0 while Hot Loop is hot), one random draw, then the
     * 8-beat spacing gate outside the Jump-Back Zone. Preserves JS short-circuit
     * and draw order exactly.
     */
    fun shouldAttemptAutomaticJump(
        beatIndex: Int,
        beatsSinceLastJump: Int,
        hot: Boolean,
    ): Boolean {
        val beat = beats.getOrNull(beatIndex) ?: return false
        val hasJumpCandidates = beat.jumpCandidates.isNotEmpty()
        val inJumpBackZone = isJumpBackZone(beatIndex)
        val baseJumpProbability = if (inJumpBackZone) {
            playbackSettings.jumpBackZoneLevel
        } else {
            playbackSettings.remixLevel
        }
        val effectiveJumpProbability = if (hot) 0.0 else baseJumpProbability
        return hasJumpCandidates &&
            effectiveJumpProbability > 0.0 &&
            random.nextDouble() < effectiveJumpProbability &&
            (inJumpBackZone || beatsSinceLastJump >= MIN_BEATS_BETWEEN_JUMPS)
    }

    /**
     * Web `hasJumpOpportunityAt`: structural jump-opportunity check for one
     * departure beat; ignores runtime spacing cooldown and Stretch Repeat Cap.
     */
    fun hasJumpOpportunityAt(departureIndex: Int, zoneStart: Int): Boolean {
        val departure = beats.getOrNull(departureIndex) ?: return false
        if (departure.jumpCandidates.isEmpty()) return false
        val inZone = departureIndex >= zoneStart
        val lyricAlignment = this.lyricAlignment
        if (inZone) {
            if (playbackSettings.jumpBackZoneLevel <= 0.0) return false
        } else {
            if (playbackSettings.remixLevel <= 0.0) return false
            if (lyricAlignment != null &&
                !isLyricExitClean(lyricAlignment, departure.start + departure.duration)
            ) {
                return false
            }
        }
        for (beatId in departure.jumpCandidates) {
            val candidateIndex = idToFirstIndex[beatId] ?: continue
            if (candidateIndex >= departureIndex) continue
            if (departureIndex - candidateIndex < minJumpBeats) continue
            if (!inZone &&
                lyricAlignment != null &&
                !isLyricEntryClean(lyricAlignment, beats[candidateIndex].start)
            ) {
                continue
            }
            return true
        }
        return false
    }

    /**
     * Earliest beat index in `[fromIndex, toIndex]` whose start lies within
     * `exitWindowSec` of any Line Boundary mapped onto the trimmed analysis
     * timeline, or null if none. Per boundary the nearest beat wins; an exact
     * half-way tie chooses the earlier beat.
     */
    fun findEarliestLyricAlignedBeat(fromIndex: Int, toIndex: Int): Int? {
        val lyricAlignment = this.lyricAlignment ?: return null
        val start = max(0, fromIndex)
        val end = min(beats.size - 1, toIndex)
        if (start > end) return null
        var earliest: Int? = null
        for (lineTime in lyricAlignment.lineTimes) {
            val target = lineTime - lyricAlignment.timelineOffsetSec
            var lo = start
            var hi = end + 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (beats[mid].start < target) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            var best: Int? = null
            var bestDiff = Double.POSITIVE_INFINITY
            if (lo <= end) {
                best = lo
                bestDiff = abs(beats[lo].start - target)
            }
            if (lo - 1 >= start) {
                val earlier = lo - 1
                val diff = abs(beats[earlier].start - target)
                if (diff <= bestDiff) {
                    best = earlier
                    bestDiff = diff
                }
            }
            if (best != null && bestDiff <= lyricAlignment.exitWindowSec) {
                if (earliest == null || best < earliest) earliest = best
            }
        }
        return earliest
    }

    /**
     * Web `computeEffectiveCrossfade`: first shorten the nominal suffix to
     * expose the latest jump-capable departure beat (never below one bar), then
     * move its start later to the earliest beat within +/- exitWindowSec of a
     * Line Boundary inside that jump-permitted suffix - never earlier, so every
     * jump opportunity is preserved. If no eligible lyric-aligned start exists,
     * including Songs without Lyrics, only the final one bar is crossfaded.
     */
    fun computeEffectiveCrossfade(): Int {
        val nominal = beatsPerBar(playbackSettings.crossfadeBars)
        val beatCount = beats.size
        if (beatCount <= 0) {
            effectiveCrossfadeBeats = 1
            return 1
        }
        val maxCrossfade = min(nominal, max(1, beatCount - 1))
        val minCrossfade = min(PlaybackSettings.BEATS_PER_BAR, maxCrossfade)
        val zoneStart = max(0, beatCount - jumpBackZoneBeats)
        val scanEnd = max(0, beatCount - maxCrossfade)
        var jumpEffective = maxCrossfade
        val scanStart = beatCount - minCrossfade - 1
        if (scanStart >= scanEnd) {
            for (i in scanStart downTo scanEnd) {
                if (hasJumpOpportunityAt(i, zoneStart)) {
                    jumpEffective = max(minCrossfade, min(maxCrossfade, beatCount - i - 1))
                    break
                }
            }
        }
        val jumpBoundary = beatCount - jumpEffective
        val latestAllowedStart = beatCount - minCrossfade
        val aligned = if (lyricAlignment != null) {
            findEarliestLyricAlignedBeat(jumpBoundary, latestAllowedStart)
        } else {
            null
        }
        val effective = if (aligned != null) beatCount - aligned else minCrossfade
        effectiveCrossfadeBeats = effective
        return effective
    }

    /**
     * Candidate IDs surviving automatic-jump filtering (web `getJumpCandidate`'s
     * `validCandidates`): keeps candidate order, first beat index per id,
     * shortest distance, earlier-only Jump-Back Zone, final effective-crossfade
     * landing exclusion, lyric entry gates outside the zone, and the Stretch
     * Repeat Cap on the first beat of the repeated stretch.
     */
    fun validJumpCandidates(
        fromIndex: Int,
        inJumpBackZone: Boolean,
        stretchPlays: Int? = null,
    ): List<Int> {
        val departure = beats.getOrNull(fromIndex) ?: return emptyList()
        val currentStretchStart = currentStretchStartIndex
        val plays = stretchPlays ?: completedStretchPlaysAt(fromIndex)
        val atStretchCap = plays >= jumpPolicy.maxConsecutiveStretchPlays
        val lyricAlignment = this.lyricAlignment
        val result = ArrayList<Int>()
        for (beatId in departure.jumpCandidates) {
            val candidateIndex = idToFirstIndex[beatId] ?: continue
            if (abs(candidateIndex - fromIndex) < minJumpBeats) continue
            // Inside the Jump-Back Zone automatic attempts target earlier beats only.
            if (inJumpBackZone && candidateIndex >= fromIndex) continue
            // The final effective-crossfade beats are never automatic landing targets.
            if (candidateIndex >= beats.size - effectiveCrossfadeBeats) continue
            // Lyric alignment: the landing must start at/just-before a Line
            // Boundary (or be instrumental). Unfiltered when lyrics are null.
            val lyricClean = inJumpBackZone ||
                lyricAlignment == null ||
                isLyricEntryClean(lyricAlignment, beats[candidateIndex].start)
            if (!lyricClean) continue
            // Stretch Repeat Cap: after the eighth consecutive play of the current
            // Played Stretch, an automatic jump may not land on its first beat.
            if (atStretchCap && candidateIndex == currentStretchStart) continue
            result.add(beatId)
        }
        return result
    }

    /**
     * Weights for valid landing candidates (web `getJumpCandidate`):
     * `remainingBeats^2 * sectionFactor * fatigueFactor`. Same Song Section
     * occurrence x20, different occurrence of the same Section Type x5,
     * otherwise x1; Landing Fatigue decays by `0.5^landings`.
     *
     * Like web `getJumpCandidate`, the independent departure lyric-exit gate
     * is applied by [selectJumpCandidate] before calling this method; callers
     * using weights for display only do not consume a roulette draw.
     */
    fun jumpCandidateWeights(
        fromIndex: Int,
        inJumpBackZone: Boolean,
        stretchPlays: Int? = null,
    ): List<WeightedCandidate> {
        val validCandidates = validJumpCandidates(fromIndex, inJumpBackZone, stretchPlays)
        val fromSection = beatSectionIndex.getOrElse(fromIndex) { -1 }
        val fromTypeKey = if (fromSection != -1) sectionTypeKeys.getOrElse(fromSection) { "" } else ""
        return validCandidates.map { beatId ->
            val candidateIndex = idToFirstIndex.getValue(beatId)
            val candidateBeat = beats[candidateIndex]
            val remaining = beats.size - candidateIndex
            val remainingFactor = if (jumpPolicy.remainingWeight == RemainingWeight.QUADRATIC) {
                remaining.toDouble() * remaining.toDouble()
            } else {
                1.0
            }
            var sectionFactor = 1.0
            if (fromSection != -1) {
                val toSection = beatSectionIndex.getOrElse(candidateIndex) { -1 }
                if (toSection == fromSection) {
                    sectionFactor = jumpPolicy.sameSectionWeight
                } else if (toSection != -1 &&
                    fromTypeKey.isNotEmpty() &&
                    sectionTypeKeys[toSection] == fromTypeKey
                ) {
                    sectionFactor = jumpPolicy.sameTypeWeight
                }
            }
            val fatigue = landingFatigue[beatId] ?: 0
            val fatigueFactor = jumpPolicy.landingFatigueDecay.pow(fatigue)
            WeightedCandidate(
                candidateIndex = candidateIndex,
                beat = candidateBeat,
                weight = remainingFactor * sectionFactor * fatigueFactor,
                sectionFactor = sectionFactor,
                fatigueFactor = fatigueFactor,
            )
        }
    }

    /**
     * Weighted selection (web `getJumpCandidate`): exit gate first (outside
     * the Jump-Back Zone, no random draw consumed when suppressed), then valid
     * candidates and one roulette draw. Candidate order is preserved.
     */
    fun selectJumpCandidate(
        fromIndex: Int,
        inJumpBackZone: Boolean,
        stretchPlays: Int? = null,
    ): JumpSelection? {
        val beat = beats.getOrNull(fromIndex) ?: return null
        if (beat.jumpCandidates.isEmpty()) return null

        if (!inJumpBackZone) {
            val lyricAlignment = this.lyricAlignment
            if (lyricAlignment != null) {
                val exitMoment = beat.start + beat.duration
                if (!isLyricExitClean(lyricAlignment, exitMoment)) return null
            }
        }

        val candidatesWithWeights = jumpCandidateWeights(fromIndex, inJumpBackZone, stretchPlays)
        if (candidatesWithWeights.isEmpty()) return null

        val totalWeight = candidatesWithWeights.sumOf { it.weight }
        var randomValue = random.nextDouble() * totalWeight
        for (candidate in candidatesWithWeights) {
            randomValue -= candidate.weight
            if (randomValue <= 0.0) {
                return JumpSelection(
                    beat = candidate.beat,
                    candidateIndex = candidate.candidateIndex,
                    weight = candidate.weight,
                    sectionFactor = candidate.sectionFactor,
                    fatigueFactor = candidate.fatigueFactor,
                )
            }
        }
        return null
    }

    /** Web-name convenience returning the chosen Beat or null. */
    fun getJumpCandidate(beat: Beat, inJumpBackZone: Boolean): Beat? {
        val index = beats.indexOf(beat)
        if (index == -1) return null
        return selectJumpCandidate(index, inJumpBackZone)?.beat
    }
}

private const val MIN_BEATS_BETWEEN_JUMPS = 8

private fun beatsPerBar(bars: Double): Int =
    (bars * PlaybackSettings.BEATS_PER_BAR).toInt()
