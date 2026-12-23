import { sectionAt, sectionType } from './sections.js';
import { HotLoopTracker } from './hotLoop.js';
export const createAudioBuffer = async (file, audioContext) => {
    const arrayBuffer = await file.arrayBuffer();
    return audioContext.decodeAudioData(arrayBuffer);
};
/**
 * Estimate the leading-silence offset δ between the worker's trimmed analysis
 * timeline (beat `start` values, `remixatron.py` `librosa.effects.trim`) and
 * the original recording (LRC line times, the full decoded buffer the player
 * plays). δ = the time of the first frame whose max |sample| exceeds the
 * global peak by −60 dB — approximating the trim's default `top_db=60`
 * frame-RMS trim — scanned over 1024-sample frames with a 512-sample hop
 * (channel 0 is enough). Frame accuracy ≈23 ms at 44.1 kHz, an order of
 * magnitude inside the 500 ms alignment windows. Returns 0 for exact-zero and
 * all-silence buffers (degenerate); trailing silence does not shift beat
 * starts and is ignored. Alignment-only: playback timing never uses δ.
 */
export function estimateLeadingSilenceOffset(audioBuffer) {
    const data = audioBuffer.getChannelData(0);
    const frame = 1024;
    const hop = 512;
    const sampleRate = audioBuffer.sampleRate;
    let peak = 0;
    // Strided pass over frame maxima: peak = max frame max (the global peak can
    // only be ≥ any frame max, and a frame max > 0 implies the global peak > 0).
    const frameMaxes = [];
    for (let offset = 0; offset + frame <= data.length; offset += hop) {
        let m = 0;
        for (let i = offset; i < offset + frame; i++) {
            const a = Math.abs(data[i]);
            if (a > m)
                m = a;
        }
        frameMaxes.push(m);
        if (m > peak)
            peak = m;
    }
    if (peak === 0) {
        return 0; // exact zero or all-silence degenerate
    }
    const threshold = peak * Math.pow(10, -60 / 20); // global peak − 60 dB
    for (let f = 0; f < frameMaxes.length; f++) {
        if (frameMaxes[f] > threshold) {
            return f * hop / sampleRate;
        }
    }
    return 0; // content never exceeds the threshold (pure near-silence noise)
}
const SAME_SECTION_WEIGHT = 20;
const SAME_TYPE_WEIGHT = 5;
const MAX_CONSECUTIVE_STRETCH_PLAYS = 8;
/** Per-landing candidate-weight decay for Landing Fatigue (0.5^count). */
const LANDING_FATIGUE_DECAY = 0.5;
export const BEATS_PER_BAR = 4;
export const MIN_REMIX_LEVEL = 0.15;
export const MAX_REMIX_LEVEL = 0.85;
export const MIN_SHORTEST_JUMP_BARS = 1;
export const MAX_SHORTEST_JUMP_BARS = 4;
export const MIN_CROSSFADE_BARS = 1;
export const MAX_CROSSFADE_BARS = 8;
export const MIN_JUMP_BACK_ZONE_BARS = 1;
export const MAX_JUMP_BACK_ZONE_BARS = 16;
export const MIN_JUMP_BACK_ZONE_LEVEL = 0;
export const MAX_JUMP_BACK_ZONE_LEVEL = 1;
export const MIN_ESCAPE_HOT_LOOP_MINUTES = 1;
export const MAX_ESCAPE_HOT_LOOP_MINUTES = 10;
export const DEFAULT_PLAYBACK_SETTINGS = {
    remixLevel: 0.45,
    shortestJumpBars: 2,
    crossfadeBars: 5,
    jumpBackZoneBars: 8,
    jumpBackZoneLevel: 0.9,
    escapeHotLoopAfterMinutes: 3,
};
function clampSetting(value, min, max, fallback, integer) {
    if (!Number.isFinite(value))
        return fallback;
    const rounded = integer ? Math.round(value) : value;
    return Math.min(max, Math.max(min, rounded));
}
export function clampPlaybackSettings(settings) {
    const s = settings ?? DEFAULT_PLAYBACK_SETTINGS;
    return {
        remixLevel: clampSetting(s.remixLevel, MIN_REMIX_LEVEL, MAX_REMIX_LEVEL, DEFAULT_PLAYBACK_SETTINGS.remixLevel, false),
        shortestJumpBars: clampSetting(s.shortestJumpBars, MIN_SHORTEST_JUMP_BARS, MAX_SHORTEST_JUMP_BARS, DEFAULT_PLAYBACK_SETTINGS.shortestJumpBars, true),
        crossfadeBars: clampSetting(s.crossfadeBars, MIN_CROSSFADE_BARS, MAX_CROSSFADE_BARS, DEFAULT_PLAYBACK_SETTINGS.crossfadeBars, true),
        jumpBackZoneBars: clampSetting(s.jumpBackZoneBars, MIN_JUMP_BACK_ZONE_BARS, MAX_JUMP_BACK_ZONE_BARS, DEFAULT_PLAYBACK_SETTINGS.jumpBackZoneBars, true),
        jumpBackZoneLevel: clampSetting(s.jumpBackZoneLevel, MIN_JUMP_BACK_ZONE_LEVEL, MAX_JUMP_BACK_ZONE_LEVEL, DEFAULT_PLAYBACK_SETTINGS.jumpBackZoneLevel, false),
        escapeHotLoopAfterMinutes: clampSetting(s.escapeHotLoopAfterMinutes, MIN_ESCAPE_HOT_LOOP_MINUTES, MAX_ESCAPE_HOT_LOOP_MINUTES, DEFAULT_PLAYBACK_SETTINGS.escapeHotLoopAfterMinutes, true),
    };
}
export const DEFAULT_JUMP_POLICY = {
    remainingWeight: 'quadratic',
    sameSectionWeight: SAME_SECTION_WEIGHT,
    sameTypeWeight: SAME_TYPE_WEIGHT,
    landingFatigueDecay: LANDING_FATIGUE_DECAY,
    maxConsecutiveStretchPlays: MAX_CONSECUTIVE_STRETCH_PLAYS,
    localExposure: null,
};
/**
 * Build the immutable lyric alignment constants once from Lyrics, the beat
 * grid and the leading-silence offset δ: line times in array order, the LRC's
 * own estimate of line duration (median consecutive gap, capped at 8 s so a
 * sparse LRC cannot blanket-cover the song), the beat-scaled entry window (a
 * fixed 0.5 s is narrower than the beat grid on slow worship songs and would
 * starve half the Line Boundaries as landings), and the fixed 0.5 s exit
 * window. Returns null unless there are at least two timestamped lyric lines.
 */
export function buildLyricAlignment(lyrics, beats, timelineOffsetSec) {
    if (lyrics === null || lyrics.length < 2) {
        return null;
    }
    const lineTimes = lyrics.map(l => l.time);
    const gaps = [];
    for (let i = 1; i < lineTimes.length; i++) {
        gaps.push(lineTimes[i] - lineTimes[i - 1]);
    }
    gaps.sort((a, b) => a - b);
    const gapMid = gaps.length >> 1;
    const medianLineGap = gaps.length % 2 ? gaps[gapMid] : (gaps[gapMid - 1] + gaps[gapMid]) / 2;
    // Both in seconds: the 8 s cap keeps a sparse LRC (few section-marker
    // lines, huge gaps) from blanket-covering the whole song.
    const lineExtent = Math.min(medianLineGap, 8);
    const durations = beats.map(b => b.duration).sort((a, b) => a - b);
    const durMid = durations.length >> 1;
    const medianBeatDuration = durations.length % 2
        ? durations[durMid]
        : (durations[durMid - 1] + durations[durMid]) / 2;
    const entryWindowSec = Math.max(0.5, medianBeatDuration);
    return {
        lineTimes,
        lineExtent,
        entryWindowSec,
        exitWindowSec: 0.5,
        timelineOffsetSec,
    };
}
/**
 * Binary search: the index of the last line time ≤ `t`, or −1. Mirrors
 * `lyricAt`'s lo/hi walk in lrc.ts — O(log n), no allocation.
 */
function lineIndexAtOrBefore(a, t) {
    let lo = 0;
    let hi = a.lineTimes.length - 1;
    let found = -1;
    while (lo <= hi) {
        const mid = (lo + hi) >> 1;
        if (a.lineTimes[mid] <= t) {
            found = mid;
            lo = mid + 1;
        }
        else {
            hi = mid - 1;
        }
    }
    return found;
}
/**
 * A moment `m` on the TRIMMED analysis timeline is lyric-covered iff, on the
 * original recording (`m + δ`), it lies within
 * `[l − exitWindow, l + lineExtent]` of some line time `l` (issue #69 Part
 * 2). Sung lines and their musical tails are covered; intro, mid-song
 * instrumental breaks, and the true outro (past the final line's extent) are
 * not — uncovered moments jump freely, exactly as a lyric-less song does.
 */
function isLyricCovered(a, m) {
    const t = m + a.timelineOffsetSec;
    const i = lineIndexAtOrBefore(a, t + a.exitWindowSec); // latest line that could cover t
    return i !== -1 && t <= a.lineTimes[i] + a.lineExtent;
}
/**
 * A covered landing beat with source start `bs` is lyric-clean iff it starts
 * at or just-before a Line Boundary: `bs + δ ∈ [l − entryWindow, l]` for
 * some line `l`. A just-after landing would play the previous line's tail
 * with no beginning. Uncovered landings are instrumental — always clean.
 */
export function isLyricEntryClean(a, beatStart) {
    if (!isLyricCovered(a, beatStart)) {
        return true;
    }
    const t = beatStart + a.timelineOffsetSec;
    // First line AT OR AFTER t (lower bound): the boundary the landing sits at
    // or just-before. t ≤ l must hold; l − t ≤ entry makes it "just before".
    let lo = 0;
    let hi = a.lineTimes.length;
    while (lo < hi) {
        const mid = (lo + hi) >> 1;
        if (a.lineTimes[mid] < t) {
            lo = mid + 1;
        }
        else {
            hi = mid;
        }
    }
    return lo < a.lineTimes.length && a.lineTimes[lo] - t <= a.entryWindowSec;
}
/**
 * A covered exit moment `m` (a beat's `start + duration`) is lyric-clean iff
 * it sits within the fixed exit window of some Line Boundary — just-started
 * and about-to-start cuts are both acceptable; only deep mid-line cuts are
 * suppressed. Uncovered exits are instrumental — always clean.
 */
export function isLyricExitClean(a, exitMoment) {
    if (!isLyricCovered(a, exitMoment)) {
        return true;
    }
    const t = exitMoment + a.timelineOffsetSec;
    const i = lineIndexAtOrBefore(a, t + a.exitWindowSec);
    // i = latest line that could satisfy t ≥ l − exit; the remaining bound is
    // t ≤ l + exit (about-to-start side).
    return i !== -1 && t <= a.lineTimes[i] + a.exitWindowSec;
}
export class AudioEngine {
    constructor(audioContext, audioBuffer, beats, onBeatChange, onJump, onPlaybackStarted, lyrics = null, sections = null) {
        this.beats = [];
        this.onPlaybackStarted = null;
        this.playbackSettings = clampPlaybackSettings(DEFAULT_PLAYBACK_SETTINGS);
        this.minJumpBeats = DEFAULT_PLAYBACK_SETTINGS.shortestJumpBars * BEATS_PER_BAR;
        this.jumpBackZoneBeats = DEFAULT_PLAYBACK_SETTINGS.jumpBackZoneBars * BEATS_PER_BAR;
        this.effectiveCrossfadeBeats = DEFAULT_PLAYBACK_SETTINGS.crossfadeBars * BEATS_PER_BAR;
        this.pendingBeatIntervals = [];
        this.lastTrackedClockTime = null;
        this.unrefreshedAudibleSeconds = 0;
        this.nextBeatTime = 0;
        this.currentBeatIndex = 0;
        this.isPlaying = false;
        this.lookaheadSeconds = 2.0; // 2s lookahead: survives main-thread stalls up to 2s
        this.beatsSinceLastJump = 0;
        this.totalJumps = 0;
        this.hasPlaybackStarted = false;
        this.uiTimers = new Map();
        this.nextUiSeq = 0;
        // Lyric alignment (issue #69): immutable, precomputed at construction; null
        // short-circuits every predicate so uploads behave exactly as before.
        this.lyricAlignment = null;
        // Song Section preference: immutable section data. Empty arrays mean no
        // usable section data.
        this.sections = [];
        this.sectionTypeKeys = [];
        this.beatSectionIndex = [];
        // Stretch Repeat Cap: track the last completed Played Stretch (by first and
        // last beat index — a Played Stretch contains no jumps, so equal endpoints
        // mean the identical ordered run) and how many consecutive times it played.
        this.completedStretch = null;
        this.completedStretchPlays = 0;
        this.currentStretchStartIndex = 0;
        // Landing Fatigue: automatic jump landings per landing beat id in this
        // playback session; candidate weight is multiplied by 0.5^count.
        this.landingFatigue = new Map();
        // Automatic-jump policy; default reproduces the Player's built-in policy.
        this.jumpPolicy = { ...DEFAULT_JUMP_POLICY };
        // Local Exposure Penalty: audible plays per beat index in this session.
        this.beatPlayCounts = [];
        this.audioContext = audioContext;
        this.audioBuffer = audioBuffer;
        this.beats = beats;
        this.onBeatChange = onBeatChange;
        this.onJump = onJump;
        this.onPlaybackStarted = onPlaybackStarted || null;
        this.mainGain = this.audioContext.createGain();
        this.mainGain.connect(this.audioContext.destination);
        this.epochGain = this.audioContext.createGain();
        this.epochGain.connect(this.mainGain);
        this.hotLoopTracker = new HotLoopTracker(this.beats.length, DEFAULT_PLAYBACK_SETTINGS.escapeHotLoopAfterMinutes * 60);
        this.prepareAlignment(lyrics, sections);
        this.computeEffectiveCrossfade();
    }
    /**
     * Precompute every alignment constant once at construction (issue #69
     * spec Part 1, extended by Song Section preference): the leading-silence offset δ
     * between the worker's trimmed timeline and the original recording the
     * LRC/section timestamps live on, the lyric alignment constants (line
     * times, line extent, entry/exit windows; see `buildLyricAlignment`), and
     * the per-beat Song Section index (`beat.start + δ` on the original
     * recording timeline, matching `sectionAt`'s array-order rule for
     * overlaps; -1 in a gap/outside every section). Line/section times are
     * compared against beats as `beat.start + δ`. All lookups later are O(1)
     * arrays or binary searches — no allocation, safe inside the 25 ms
     * scheduling loop.
     * When neither valid lyrics nor valid sections exist (uploads, LRC
     * failures), everything short-circuits: no predicates, no offset scan,
     * behavior identical to a lyric-less, section-less engine.
     */
    prepareAlignment(lyrics, rawSections) {
        // Song Sections: normalize to finite entries with end > start in their
        // original array order. Malformed/empty sections behave as absent.
        if (rawSections && rawSections.length > 0) {
            const valid = [];
            for (const section of rawSections) {
                const { start, end } = section;
                if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start)
                    continue;
                valid.push(section);
            }
            this.sections = valid;
            this.sectionTypeKeys = valid.map(s => sectionType(s.label));
        }
        const hasLyrics = lyrics !== null && lyrics.length >= 2;
        if (!hasLyrics && this.sections.length === 0) {
            return;
        }
        const deltaSec = estimateLeadingSilenceOffset(this.audioBuffer);
        if (process.env.NODE_ENV !== 'production') {
            console.log(`[align] leading-silence offset δ = ${(deltaSec * 1000).toFixed(1)} ms`);
        }
        // Lyrics: unchanged validity bar (≥2 timestamped lines).
        this.lyricAlignment = buildLyricAlignment(lyrics, this.beats, deltaSec);
        this.beatSectionIndex =
            this.sections.length === 0
                ? []
                : this.beats.map(b => {
                    const s = sectionAt(this.sections, b.start + deltaSec);
                    return s ? this.sections.indexOf(s) : -1;
                });
    }
    /**
     * Kill ALL audio already queued on the audio clock, instantly, by cutting the
     * generation's bus. Disconnected sources keep "playing" into nothing and
     * self-GC when their scheduled end time passes. Called on every control-plane
     * action (pause/stop/restart/seek/jump/play-from-idle) so no stale audio from
     * the previous generation survives the action.
     */
    newEpoch() {
        this.epochGain.disconnect();
        this.epochGain = this.audioContext.createGain();
        this.epochGain.connect(this.mainGain);
    }
    /**
     * Defer a UI callback to an audio-clock time so visuals pulse when the beat
     * is heard, not when it was scheduled. Fires immediately when the tab is
     * hidden (background timers are clamped to ≥1s and the visuals are invisible
     * anyway — state stays roughly current on return).
     */
    scheduleUiDispatch(when, cb) {
        const delay = Math.max(0, (when - this.audioContext.currentTime) * 1000);
        if (typeof document !== 'undefined' && document.visibilityState === 'hidden') {
            cb(); // clamped timers would lag ≥1s; state is invisible when hidden anyway
            return;
        }
        const seq = this.nextUiSeq++;
        this.uiTimers.set(seq, window.setTimeout(() => { this.uiTimers.delete(seq); cb(); }, delay));
    }
    /** Clear every pending scheduler/watchdog/UI timer. */
    cancelTimers() {
        if (this.scheduleTimer !== undefined) {
            clearTimeout(this.scheduleTimer);
            this.scheduleTimer = undefined;
        }
        if (this.watchdogTimer !== undefined) {
            clearTimeout(this.watchdogTimer);
            this.watchdogTimer = undefined;
        }
        this.uiTimers.forEach(t => clearTimeout(t));
        this.uiTimers.clear();
        // A decided-but-undelivered jump must not fire into the next epoch: its
        // landing beat was just killed (the dispatch timer above is cleared with
        // it), so drop the carry.
        this.pendingJump = undefined;
    }
    setPlaybackSettings(settings) {
        const clamped = clampPlaybackSettings(settings);
        this.playbackSettings = clamped;
        this.minJumpBeats = clamped.shortestJumpBars * BEATS_PER_BAR;
        this.jumpBackZoneBeats = clamped.jumpBackZoneBars * BEATS_PER_BAR;
        this.hotLoopTracker.setWindowSeconds(clamped.escapeHotLoopAfterMinutes * 60);
        this.computeEffectiveCrossfade();
    }
    /**
     * Earliest beat index in `[fromIndex, toIndex]` whose start lies within
     * `exitWindowSec` of any Line Boundary mapped onto the trimmed analysis
     * timeline, or null if none. Per boundary the nearest beat wins; an exact
     * half-way tie chooses the earlier beat. Pure, O(lineTimes · log(beats)).
     */
    findEarliestLyricAlignedBeat(fromIndex, toIndex) {
        const alignment = this.lyricAlignment;
        if (alignment === null)
            return null;
        const start = Math.max(0, fromIndex);
        const end = Math.min(this.beats.length - 1, toIndex);
        if (start > end)
            return null;
        let earliest = null;
        for (const lineTime of alignment.lineTimes) {
            const target = lineTime - alignment.timelineOffsetSec;
            let lo = start;
            let hi = end + 1;
            while (lo < hi) {
                const mid = (lo + hi) >> 1;
                if (this.beats[mid].start < target) {
                    lo = mid + 1;
                }
                else {
                    hi = mid;
                }
            }
            let best = null;
            let bestDiff = Infinity;
            if (lo <= end) {
                best = lo;
                bestDiff = Math.abs(this.beats[lo].start - target);
            }
            if (lo - 1 >= start) {
                const earlier = lo - 1;
                const diff = Math.abs(this.beats[earlier].start - target);
                if (diff <= bestDiff) {
                    best = earlier;
                    bestDiff = diff;
                }
            }
            if (best !== null && bestDiff <= alignment.exitWindowSec) {
                if (earliest === null || best < earliest)
                    earliest = best;
            }
        }
        return earliest;
    }
    /**
     * Effective crossfade suffix. First shortened exactly as before to expose
     * the latest jump-capable departure beat (never below one bar), then its
     * start moves later to the earliest beat within ±`exitWindowSec` of a Line
     * Boundary inside that jump-permitted suffix — never earlier, so every
     * jump opportunity is preserved. If no eligible lyric-aligned start exists,
     * including Songs without Lyrics, only the final one bar is crossfaded.
     */
    computeEffectiveCrossfade() {
        const nominal = this.playbackSettings.crossfadeBars * BEATS_PER_BAR;
        const beatCount = this.beats.length;
        if (beatCount <= 0) {
            this.effectiveCrossfadeBeats = 1;
            return 1;
        }
        const maxCrossfade = Math.min(nominal, Math.max(1, beatCount - 1));
        const minCrossfade = Math.min(BEATS_PER_BAR, maxCrossfade);
        const zoneStart = Math.max(0, beatCount - this.jumpBackZoneBeats);
        const scanEnd = Math.max(0, beatCount - maxCrossfade);
        let jumpEffective = maxCrossfade;
        for (let i = beatCount - minCrossfade - 1; i >= scanEnd; i--) {
            if (this.hasJumpOpportunityAt(i, zoneStart)) {
                jumpEffective = Math.max(minCrossfade, Math.min(maxCrossfade, beatCount - i - 1));
                break;
            }
        }
        const jumpBoundary = beatCount - jumpEffective;
        const latestAllowedStart = beatCount - minCrossfade;
        const aligned = this.lyricAlignment !== null
            ? this.findEarliestLyricAlignedBeat(jumpBoundary, latestAllowedStart)
            : null;
        const effective = aligned !== null ? beatCount - aligned : minCrossfade;
        this.effectiveCrossfadeBeats = effective;
        return effective;
    }
    /**
     * Structural jump-opportunity check for one departure beat: ignores runtime
     * jump-spacing cooldown and Stretch Repeat Cap.
     */
    hasJumpOpportunityAt(departureIndex, zoneStart) {
        const departure = this.beats[departureIndex];
        if (!departure || !departure.jump_candidates || departure.jump_candidates.length === 0) {
            return false;
        }
        const inZone = departureIndex >= zoneStart;
        const alignment = this.lyricAlignment;
        if (inZone) {
            if (this.playbackSettings.jumpBackZoneLevel <= 0)
                return false;
        }
        else {
            if (this.playbackSettings.remixLevel <= 0)
                return false;
            if (alignment !== null && !isLyricExitClean(alignment, departure.start + departure.duration)) {
                return false;
            }
        }
        for (const beatId of departure.jump_candidates) {
            const candidateIndex = this.beats.findIndex(b => b.id === beatId);
            if (candidateIndex === -1 || candidateIndex >= departureIndex)
                continue;
            if (departureIndex - candidateIndex < this.minJumpBeats)
                continue;
            if (!inZone &&
                alignment !== null &&
                !isLyricEntryClean(alignment, this.beats[candidateIndex].start)) {
                continue;
            }
            return true;
        }
        return false;
    }
    /** Clear Hot Loop history and pending audible intervals. */
    resetHotLoopTracking() {
        this.hotLoopTracker.reset();
        this.pendingBeatIntervals = [];
        this.lastTrackedClockTime = null;
        this.unrefreshedAudibleSeconds = 0;
    }
    /**
     * Account for audio that has actually become audible since the previous
     * scheduler tick: intersect scheduled beat intervals with the elapsed
     * audio-clock range. Lookahead beats are never recorded early.
     */
    recordAudibleTime() {
        const now = this.audioContext.currentTime;
        if (this.lastTrackedClockTime === null) {
            this.lastTrackedClockTime = now;
            return;
        }
        const from = this.lastTrackedClockTime;
        if (now <= from) {
            return;
        }
        let recorded = 0;
        const remaining = [];
        for (const interval of this.pendingBeatIntervals) {
            const overlap = Math.min(interval.endTime, now) - Math.max(interval.startTime, from);
            if (overlap > 0) {
                this.hotLoopTracker.record(interval.beatIndex, overlap);
                recorded += overlap;
            }
            if (interval.endTime > now) {
                remaining.push(interval);
            }
        }
        this.pendingBeatIntervals = remaining;
        this.lastTrackedClockTime = now;
        this.unrefreshedAudibleSeconds += recorded;
        if (this.unrefreshedAudibleSeconds >= 1) {
            this.hotLoopTracker.refresh();
            this.unrefreshedAudibleSeconds = 0;
        }
    }
    /** Replace the automatic-jump policy; call before `play()`. */
    setJumpPolicy(policy) {
        this.jumpPolicy = policy;
        this.beatPlayCounts = policy.localExposure
            ? new Array(this.beats.length).fill(0)
            : [];
    }
    /** Consecutive plays the stretch currently sounding would have if it ended at `endIndex`. */
    completedStretchPlaysAt(endIndex) {
        return this.completedStretch !== null &&
            this.completedStretch.startIndex === this.currentStretchStartIndex &&
            this.completedStretch.endIndex === endIndex
            ? this.completedStretchPlays + 1
            : 1;
    }
    /** Close the currently sounding Played Stretch ending at `endIndex`; next play starts at `nextStartIndex`. */
    recordStretchCompletion(endIndex, nextStartIndex) {
        const plays = this.completedStretchPlaysAt(endIndex);
        this.completedStretch = { startIndex: this.currentStretchStartIndex, endIndex };
        this.completedStretchPlays = plays;
        this.currentStretchStartIndex = nextStartIndex;
    }
    /** Start a fresh repeat count at a discontinuity or control action. */
    resetStretchRepeats(startIndex) {
        this.completedStretch = null;
        this.completedStretchPlays = 0;
        this.currentStretchStartIndex = startIndex;
    }
    play() {
        if (this.isPlaying) {
            return;
        }
        this.cancelTimers();
        this.newEpoch();
        this.isPlaying = true;
        this.pendingBeatIntervals = [];
        this.lastTrackedClockTime = null;
        this.nextBeatTime = this.audioContext.currentTime;
        this.resetStretchRepeats(this.currentBeatIndex);
        this.scheduleNextBeat();
    }
    pause() {
        this.recordAudibleTime();
        this.cancelTimers();
        this.newEpoch();
        this.pendingBeatIntervals = [];
        this.lastTrackedClockTime = null;
        // Rewind to the beat that was audible when the user hit pause. The
        // scheduling loop already queued beats ~lookaheadSeconds ahead, so
        // currentBeatIndex points ~2s past what was sounding; resuming from there
        // would skip that content.
        while (this.currentBeatIndex > 0 &&
            this.nextBeatTime - this.beats[this.currentBeatIndex].duration >= this.audioContext.currentTime) {
            this.nextBeatTime -= this.beats[this.currentBeatIndex].duration;
            this.currentBeatIndex--;
        }
        this.resetStretchRepeats(this.currentBeatIndex);
        this.nextBeatTime = Math.max(this.nextBeatTime, this.audioContext.currentTime);
        this.isPlaying = false;
        this.hasPlaybackStarted = false;
    }
    stop() {
        this.cancelTimers();
        this.newEpoch();
        this.resetHotLoopTracking();
        this.isPlaying = false;
        this.currentBeatIndex = 0;
        this.resetStretchRepeats(0);
        this.landingFatigue.clear();
        this.beatPlayCounts.fill(0);
        this.hasPlaybackStarted = false;
    }
    restart() {
        this.stop();
        this.totalJumps = 0;
        // Zeroed event: the counter reset, not a jump — no beats were left or
        // landed on. Consumers that keep a jump LIST must filter count > 0.
        this.onJump({ count: 0, from: this.beats[0], to: this.beats[0] });
        this.play();
    }
    seekToTime(time) {
        this.cancelTimers();
        this.newEpoch();
        this.resetHotLoopTracking();
        // Find the beat that contains the target time
        const targetBeatIndex = this.beats.findIndex(beat => beat.start <= time && time < beat.start + beat.duration);
        if (targetBeatIndex === -1) {
            console.warn(`No beat found for time ${time}`);
            // Timers were already cancelled and the epoch cut above; a failed lookup
            // must not strand a playing engine in silence — resume scheduling from
            // where playback was.
            if (this.isPlaying) {
                this.resetStretchRepeats(this.currentBeatIndex);
                this.scheduleNextBeat();
            }
            return;
        }
        // Update the current beat index
        this.currentBeatIndex = targetBeatIndex;
        this.resetStretchRepeats(targetBeatIndex);
        // Set next beat time to current audio context time (immediate scheduling)
        this.nextBeatTime = this.audioContext.currentTime;
        // Update the UI with the new current beat
        this.onBeatChange(this.beats[targetBeatIndex]);
        // If playing, restart the scheduling from the new position
        if (this.isPlaying) {
            this.scheduleNextBeat();
        }
    }
    /**
     * Jump playback to a specific beat (Zen mode click/tap on the ring). Fires the
     * real jump event (arc + energy beam + counter) exactly like a probabilistic
     * jump. No-op when the beat is unknown or playback is not running.
     */
    jumpToBeat(beat) {
        const targetIndex = this.beats.indexOf(beat);
        if (targetIndex === -1 || !this.isPlaying)
            return;
        this.cancelTimers();
        this.newEpoch();
        this.resetHotLoopTracking();
        const from = this.beats[this.currentBeatIndex];
        this.currentBeatIndex = targetIndex;
        this.resetStretchRepeats(targetIndex);
        this.nextBeatTime = this.audioContext.currentTime;
        this.totalJumps++;
        this.onJump({ count: this.totalJumps, from, to: beat });
        this.onBeatChange(beat);
        // Drain nothing; next scheduled tick reschedules from the new index/time.
        this.scheduleNextBeat();
    }
    getDuration() {
        return this.audioBuffer.duration;
    }
    /** Fell off the beat array without a crossfade: stop and arm the restart watchdog. */
    armEndOfArrayWatchdog() {
        this.isPlaying = false;
        this.watchdogTimer = window.setTimeout(() => this.restart(), 3000);
    }
    scheduleNextBeat() {
        if (!this.isPlaying) {
            return;
        }
        this.recordAudibleTime();
        // After any main-thread stall longer than the lookahead: skip forward to
        // the first beat whose start time is still in the future. Skipped beats are
        // silent (they were "played" during the stall in wall-clock terms) — do NOT
        // backfill them: backfilling means source.start(pastTime), the exact glitch
        // this redesign eliminates.
        let skippedBeats = false;
        while (this.nextBeatTime < this.audioContext.currentTime) {
            // The walk must honor the crossfade boundary exactly like the normal
            // loop: the fade times are recomputed from the (future) nextBeatTime, so
            // the wrap stays on-grid instead of running off the array.
            if (this.currentBeatIndex >= this.beats.length - this.effectiveCrossfadeBeats) {
                this.scheduleCrossfade();
                return;
            }
            const skipped = this.beats[this.currentBeatIndex];
            this.nextBeatTime += skipped.duration;
            this.currentBeatIndex++;
            skippedBeats = true;
            // no playBeat, no onBeatChange: not audible, not visible
            if (this.currentBeatIndex >= this.beats.length) {
                // Ran off the array end during the skip walk (only reachable if the
                // boundary check above was bypassed by a jump landing past it).
                this.armEndOfArrayWatchdog();
                return;
            }
        }
        if (skippedBeats) {
            // Skipped beats were not heard; the audible run starts at the next beat.
            this.resetStretchRepeats(this.currentBeatIndex);
        }
        let scheduled = 0;
        while (this.nextBeatTime < this.audioContext.currentTime + this.lookaheadSeconds) {
            if (scheduled >= AudioEngine.MAX_BEATS_PER_WAKE) {
                // Pathological beat arrays: continue draining the lookahead next tick.
                break;
            }
            // Check if it's time to start the crossfade
            if (this.currentBeatIndex >= this.beats.length - this.effectiveCrossfadeBeats) {
                this.scheduleCrossfade();
                // The crossfade scheduling will take over from here
                return;
            }
            const currentBeat = this.beats[this.currentBeatIndex];
            // UI fires when the beat is heard, not when it is scheduled.
            this.scheduleUiDispatch(this.nextBeatTime, () => this.onBeatChange(currentBeat));
            // Trigger playback started callback on first beat
            if (!this.hasPlaybackStarted && this.onPlaybackStarted) {
                this.onPlaybackStarted();
                this.hasPlaybackStarted = true;
            }
            this.playBeat(this.currentBeatIndex, this.nextBeatTime, this.epochGain);
            this.pendingBeatIntervals.push({
                beatIndex: this.currentBeatIndex,
                startTime: this.nextBeatTime,
                endTime: this.nextBeatTime + currentBeat.duration,
            });
            this.beatsSinceLastJump++;
            scheduled++;
            if (process.env.NODE_ENV !== 'production') {
                console.log(`Adding beat ${this.currentBeatIndex} to buffer at ${this.nextBeatTime.toFixed(2)}s. Nominal time: ${currentBeat.start.toFixed(2)}s`);
            }
            const hasJumpCandidates = currentBeat.jump_candidates && currentBeat.jump_candidates.length > 0;
            const inJumpBackZone = this.isJumpBackZone(this.currentBeatIndex);
            const baseJumpProbability = inJumpBackZone
                ? this.playbackSettings.jumpBackZoneLevel
                : this.playbackSettings.remixLevel;
            const effectiveJumpProbability = this.hotLoopTracker.isHot ? 0 : baseJumpProbability;
            const shouldJump = hasJumpCandidates &&
                effectiveJumpProbability > 0 &&
                Math.random() < effectiveJumpProbability &&
                (inJumpBackZone || this.beatsSinceLastJump >= 8);
            let nextBeat;
            if (shouldJump) {
                const jumpCandidate = this.getJumpCandidate(currentBeat, inJumpBackZone);
                if (jumpCandidate) {
                    const jumpCandidateIndex = this.beats.indexOf(jumpCandidate);
                    this.recordStretchCompletion(this.currentBeatIndex, jumpCandidateIndex);
                    this.landingFatigue.set(jumpCandidate.id, (this.landingFatigue.get(jumpCandidate.id) ?? 0) + 1);
                    nextBeat = jumpCandidate;
                    this.beatsSinceLastJump = 0;
                    this.totalJumps++;
                    // The arc/glow fires when the landing beat sounds, so carry the
                    // event to the next loop iteration (the landing beat's dispatch).
                    this.pendingJump = { count: this.totalJumps, from: currentBeat, to: jumpCandidate };
                }
                else {
                    nextBeat = this.beats[this.currentBeatIndex + 1];
                }
            }
            else {
                nextBeat = this.beats[this.currentBeatIndex + 1];
            }
            if (nextBeat) {
                this.nextBeatTime += currentBeat.duration;
                this.currentBeatIndex = this.beats.indexOf(nextBeat);
                if (this.pendingJump) {
                    const jump = this.pendingJump;
                    this.pendingJump = undefined;
                    this.scheduleUiDispatch(this.nextBeatTime, () => this.onJump(jump));
                }
            }
            else {
                // This part should ideally not be reached due to the crossfade
                this.armEndOfArrayWatchdog();
                break;
            }
        }
        this.scheduleTimer = window.setTimeout(() => this.scheduleNextBeat(), 25);
    }
    scheduleCrossfade() {
        if (process.env.NODE_ENV !== 'production') {
            console.log("Starting crossfade...");
        }
        // Crossfade beats are not tracked; tracking restarts at the first
        // post-crossfade normal beat.
        this.resetHotLoopTracking();
        // Never schedule the fade into the past: the skip-forward walk (Part 1b)
        // can hand off while nextBeatTime is still behind the audio clock; the
        // fade times recompute from here, so clamp to the audible present.
        const fadeStartTime = Math.max(this.nextBeatTime, this.audioContext.currentTime);
        const crossfadeBeats = this.effectiveCrossfadeBeats;
        let fadeTime = fadeStartTime;
        // 1. Create GainNodes for fade-out and fade-in
        const fadeOutGain = this.audioContext.createGain();
        fadeOutGain.connect(this.epochGain);
        const fadeInGain = this.audioContext.createGain();
        fadeInGain.connect(this.epochGain);
        // 2. Schedule the final crossfadeBeats beats to fade out
        for (let i = 0; i < crossfadeBeats; i++) {
            const beatIndex = this.beats.length - crossfadeBeats + i;
            const beat = this.beats[beatIndex];
            this.playBeat(beatIndex, fadeTime, fadeOutGain);
            fadeTime += beat.duration;
        }
        const fadeEndTime = fadeTime;
        // 3. Schedule the exponential fade-out
        fadeOutGain.gain.setValueAtTime(1.0, fadeStartTime);
        fadeOutGain.gain.exponentialRampToValueAtTime(0.0001, fadeEndTime);
        // 4. Schedule the first crossfadeBeats beats to fade in simultaneously
        let fadeInPlayTime = fadeStartTime;
        for (let i = 0; i < crossfadeBeats; i++) {
            const beat = this.beats[i];
            this.scheduleUiDispatch(fadeInPlayTime, () => this.onBeatChange(beat));
            this.playBeat(i, fadeInPlayTime, fadeInGain);
            fadeInPlayTime += beat.duration;
        }
        // 5. Schedule a faster exponential fade-in over half the effective
        // crossfade window.
        const fadeInRampBeats = Math.max(1, Math.floor(crossfadeBeats / 2));
        const fadeInDuration = this.beats
            .slice(0, fadeInRampBeats)
            .reduce((acc, beat) => acc + beat.duration, 0);
        const fadeInEndTime = fadeStartTime + fadeInDuration;
        fadeInGain.gain.setValueAtTime(0.0001, fadeStartTime);
        fadeInGain.gain.exponentialRampToValueAtTime(1.0, fadeInEndTime);
        // 6. Continue playback from the first beat after the fade-in completes
        this.currentBeatIndex = crossfadeBeats;
        this.resetStretchRepeats(crossfadeBeats);
        this.nextBeatTime = fadeInPlayTime; // Use the end time of the crossfade fade-in
        // A jump that lands at the crossfade boundary: its landing beat is a
        // fade-in beat, so deliver the carried event on that beat's sound time.
        if (this.pendingJump) {
            const jump = this.pendingJump;
            this.pendingJump = undefined;
            this.scheduleUiDispatch(fadeStartTime, () => this.onJump(jump));
        }
        // 7. Resume normal scheduling a full lookahead before the fade-in's final
        // beat so the resumed loop re-enters while the post-fade beats are still
        // schedulable. The fade-in beats were already scheduled here
        // (currentBeatIndex is left at crossfadeBeats), so the resumed loop starts
        // at the first post-fade beat and never double-schedules. If less than 25ms
        // remains before that deadline, a 25ms floor would fire late (past the
        // deadline) and punch a silent hole in the fade-in region — re-enter
        // immediately instead.
        const resumeDelayMs = (fadeInPlayTime - this.lookaheadSeconds - this.audioContext.currentTime) * 1000;
        this.scheduleTimer = window.setTimeout(() => {
            this.scheduleNextBeat();
        }, resumeDelayMs <= 0 ? 0 : Math.max(25, resumeDelayMs));
    }
    playBeat(beatIndex, time, destination) {
        const beat = this.beats[beatIndex];
        const source = this.audioContext.createBufferSource();
        source.buffer = this.audioBuffer;
        source.connect(destination);
        source.start(time, beat.start, beat.duration);
        if (this.jumpPolicy.localExposure !== null) {
            this.beatPlayCounts[beatIndex] = (this.beatPlayCounts[beatIndex] ?? 0) + 1;
        }
        // Dev-only instrumentation: lead time (audio-clock seconds) of every
        // scheduled beat, in a 512-entry ring on window.__iwSchedLog. Same data
        // shape as the 2026-10-06 incident probe, so the external CDP watcher
        // consumes it unchanged. placement: playBeat holds this.audioContext (a
        // prototype-patch of AudioBufferSourceNode.start could not) and sees
        // normal + crossfade beats uniformly.
        if (process.env.NODE_ENV !== 'production') {
            const ahead = time - this.audioContext.currentTime;
            const w = window;
            const log = (w.__iwSchedLog ?? (w.__iwSchedLog = []));
            log.push(ahead);
            if (log.length > 512)
                log.shift();
            if (ahead < 0)
                console.warn(`late schedule: ${(-ahead * 1000).toFixed(1)}ms`);
        }
    }
    isJumpBackZone(beatIndex) {
        const zoneStart = Math.max(0, this.beats.length - this.jumpBackZoneBeats);
        const zoneEnd = this.beats.length - this.effectiveCrossfadeBeats;
        return beatIndex >= zoneStart && beatIndex < zoneEnd;
    }
    getJumpCandidate(beat, inJumpBackZone) {
        if (!beat.jump_candidates || beat.jump_candidates.length === 0) {
            console.log(`No jump candidates available for beat ${beat.id}.`);
            return null;
        }
        const currentIndex = this.beats.indexOf(beat);
        const stretchPlays = this.completedStretchPlaysAt(currentIndex);
        const atStretchCap = stretchPlays >= this.jumpPolicy.maxConsecutiveStretchPlays;
        // Exit gate (issue #69 Part 3): if this attempt's own exit cuts mid-line,
        // suppress before the roulette — no random draw is consumed and the
        // caller's fall-through keeps beatsSinceLastJump counting. Bypassed
        // inside the Jump-Back Zone.
        if (!inJumpBackZone && this.lyricAlignment !== null) {
            const exitMoment = beat.start + beat.duration;
            if (!isLyricExitClean(this.lyricAlignment, exitMoment)) {
                return null;
            }
        }
        const validCandidates = beat.jump_candidates.filter(beatId => {
            const candidateBeat = this.beats.find(b => b.id === beatId);
            if (!candidateBeat)
                return false;
            const candidateIndex = this.beats.indexOf(candidateBeat);
            if (Math.abs(candidateIndex - currentIndex) < this.minJumpBeats)
                return false;
            // Inside the Jump-Back Zone automatic attempts target earlier beats only.
            if (inJumpBackZone && candidateIndex >= currentIndex)
                return false;
            // The final effective-crossfade beats are never automatic landing targets.
            if (candidateIndex >= this.beats.length - this.effectiveCrossfadeBeats)
                return false;
            // Lyric alignment: the landing must start at/just-before a Line
            // Boundary (or be instrumental). Unfiltered when lyrics are null.
            const lyricClean = inJumpBackZone ||
                this.lyricAlignment === null ||
                isLyricEntryClean(this.lyricAlignment, candidateBeat.start);
            if (!lyricClean)
                return false;
            // Stretch Repeat Cap: after the eighth consecutive play of the current
            // Played Stretch, an automatic jump may not land on its first beat.
            return !(atStretchCap && candidateIndex === this.currentStretchStartIndex);
        });
        if (validCandidates.length === 0) {
            console.log(`No valid jump candidates at least ${this.minJumpBeats} beats away for beat ${beat.id}.`);
            return null;
        }
        const fromSection = this.beatSectionIndex[currentIndex] ?? -1;
        const fromTypeKey = fromSection !== -1 ? this.sectionTypeKeys[fromSection] ?? '' : '';
        // Assign weights: quadratic preference for earlier beats (larger remaining
        // runway, lower index); Song Section preference multiplies by a preference
        // factor — same Song Section occurrence ×20, different Song Section of the
        // same Section Type ×5, otherwise ×1 (different type or a beat outside
        // every section).
        const candidatesWithWeights = validCandidates.map(beatId => {
            const candidateBeat = this.beats.find(b => b.id === beatId);
            const candidateIndex = this.beats.indexOf(candidateBeat);
            const remaining = this.beats.length - candidateIndex;
            const remainingFactor = this.jumpPolicy.remainingWeight === 'quadratic' ? remaining * remaining : 1;
            let sectionFactor = 1;
            if (fromSection !== -1) {
                const toSection = this.beatSectionIndex[candidateIndex] ?? -1;
                if (toSection === fromSection) {
                    sectionFactor = this.jumpPolicy.sameSectionWeight;
                }
                else if (toSection !== -1 &&
                    fromTypeKey !== '' &&
                    this.sectionTypeKeys[toSection] === fromTypeKey) {
                    sectionFactor = this.jumpPolicy.sameTypeWeight;
                }
            }
            const fatigue = this.landingFatigue.get(beatId) ?? 0;
            const fatigueFactor = Math.pow(this.jumpPolicy.landingFatigueDecay, fatigue);
            let localFactor = 1;
            const localExposure = this.jumpPolicy.localExposure;
            if (localExposure !== null) {
                const lo = Math.max(0, candidateIndex - localExposure.radiusBeats);
                const hi = Math.min(this.beats.length - 1, candidateIndex + localExposure.radiusBeats);
                let localPlays = 0;
                for (let i = lo; i <= hi; i++) {
                    localPlays += this.beatPlayCounts[i] ?? 0;
                }
                localFactor = Math.pow(localExposure.decay, localPlays / (hi - lo + 1));
            }
            const weight = remainingFactor * sectionFactor * fatigueFactor * localFactor;
            return {
                beatId,
                weight,
                adjFactor: sectionFactor * fatigueFactor * localFactor,
            };
        });
        // Weighted random selection
        const totalWeight = candidatesWithWeights.reduce((sum, c) => sum + c.weight, 0);
        let random = Math.random() * totalWeight;
        let chosenBeatId;
        for (const candidate of candidatesWithWeights) {
            random -= candidate.weight;
            if (random <= 0) {
                chosenBeatId = candidate.beatId;
                break;
            }
        }
        const chosenBeat = this.beats.find(b => b.id === chosenBeatId);
        if (chosenBeat) {
            const maxWeight = candidatesWithWeights.reduce((max, c) => Math.max(max, c.weight), 0);
            const ranked = candidatesWithWeights.slice().sort((a, b) => b.weight - a.weight);
            const contenders = ranked.slice(0, 3);
            const chosenEntry = candidatesWithWeights.find(c => c.beatId === chosenBeat.id);
            if (chosenEntry && !contenders.includes(chosenEntry)) {
                contenders.push(chosenEntry);
            }
            const entries = contenders.map(entry => {
                const score = entry.weight === maxWeight
                    ? '100%'
                    : `${((entry.weight / maxWeight) * 100).toFixed(1)}%`;
                const picked = entry.beatId === chosenBeat.id ? ' (picked)' : '';
                return `${entry.beatId}[${score}, ${entry.adjFactor}]${picked}`;
            });
            console.log(`beat ${beat.id} will jump to chosen candidate ${chosenBeat.id}: ${entries.join(', ')}.`);
        }
        return chosenBeat || null;
    }
}
/** Cap on beats scheduled per wake; protects against pathological beat arrays with near-zero durations. */
AudioEngine.MAX_BEATS_PER_WAKE = 64;
