/**
 * Pure per-trial playback metrics for the Playback Unevenness experiment.
 *
 * Input:
 * - `beats`: Analysis `segments` array (`{ id, start, duration, ... }[]`).
 * - `beatEvents`: `{ index, timeSec }[]` in audible order (onBeatChange timeline).
 * - `jumps`: `{ timeSec }[]` (onJump with count > 0).
 * - `playbackSeconds`: audible window `[0, playbackSeconds)`.
 *
 * A beat event contributes audible time equal to the overlap of its
 * `[timeSec, timeSec + beat.duration)` with the playback window. Occupancy is
 * the per-beat sum of those overlaps; played stretches are maximal source-order
 * runs in `beatEvents` where each index is the previous index + 1.
 */

/**
 * Audible overlap of one beat event with `[0, playbackSeconds)`. Only events
 * starting inside the window (`0 <= time < playbackSeconds`) count.
 */
function clippedEventTime(event, beats, playbackSeconds) {
  const time = event.timeSec;
  if (!(time >= 0 && time < playbackSeconds)) {
    return 0;
  }
  const beat = beats[event.index];
  if (!beat) {
    return 0;
  }
  const end = Math.min(time + beat.duration, playbackSeconds);
  return Math.max(0, end - Math.max(time, 0));
}

/** Smallest contiguous span whose occupancy sum is >= `half` (leftmost tie-break). */
function minimumHalfSpan(occupancy, half) {
  const n = occupancy.length;
  let best = null;
  let left = 0;
  let sum = 0;
  for (let right = 0; right < n; right++) {
    sum += occupancy[right];
    while (left <= right && sum - occupancy[left] >= half) {
      sum -= occupancy[left];
      left++;
    }
    if (sum >= half) {
      const width = right - left + 1;
      if (best === null || width < best.width) {
        best = { startIndex: left, endIndex: right, width };
      }
    }
  }
  return best;
}

/** Maximum occupancy share in any contiguous window of `windowSize` beats. */
function maxWindowShare(occupancy, totalAudible, windowSize) {
  const n = occupancy.length;
  if (n === 0 || totalAudible <= 0) {
    return 0;
  }
  const width = Math.min(Math.max(1, windowSize), n);
  const prefix = new Array(n + 1).fill(0);
  for (let i = 0; i < n; i++) {
    prefix[i + 1] = prefix[i] + occupancy[i];
  }
  let best = 0;
  for (let start = 0; start + width <= n; start++) {
    const sum = prefix[start + width] - prefix[start];
    if (sum > best) {
      best = sum;
    }
  }
  return best / totalAudible;
}

/**
 * Analyze one trial.
 *
 * @param {{ beats: Array<{id: number, start: number, duration: number}>,
 *           beatEvents: Array<{index: number, timeSec: number}>,
 *           jumps: Array<{timeSec: number}>,
 *           playbackSeconds: number }} input
 */
export function analyzeTrial({ beats, beatEvents, jumps, playbackSeconds }) {
  const n = beats.length;
  const occupancy = new Array(n).fill(0);
  const beatPlayCounts = new Array(n).fill(0);

  for (const event of beatEvents) {
    const index = event.index;
    if (index >= 0 && index < n) {
      const time = event.timeSec;
      if (time < playbackSeconds) {
        beatPlayCounts[index]++;
      }
      const clipped = clippedEventTime(event, beats, playbackSeconds);
      if (clipped > 0) {
        occupancy[index] += clipped;
      }
    }
  }

  let totalAudible = 0;
  for (let i = 0; i < n; i++) {
    totalAudible += occupancy[i];
  }
  if (!(totalAudible > 0)) {
    throw new Error('Trial has no audible time');
  }

  // --- half playback span ---------------------------------------------------
  const half = 0.5 * totalAudible;
  const span = minimumHalfSpan(occupancy, half);
  const fractionOfBeats = span.width / n;
  const halfPlaybackSpan = {
    startIndex: span.startIndex,
    endIndex: span.endIndex,
    widthBeats: span.width,
    fractionOfBeats,
  };
  const targetPass = fractionOfBeats >= 0.5;
  const hotLoop = fractionOfBeats < 0.25;

  // --- balanced beat fraction ----------------------------------------------
  let totalPlays = 0;
  for (let i = 0; i < n; i++) {
    totalPlays += beatPlayCounts[i];
  }
  const meanCount = totalPlays / n;
  let balancedCount = 0;
  if (meanCount > 0) {
    const low = 0.5 * meanCount;
    const high = 2 * meanCount;
    for (let i = 0; i < n; i++) {
      const count = beatPlayCounts[i];
      if (count >= low && count <= high) {
        balancedCount++;
      }
    }
  }
  const balancedBeatFraction = meanCount === 0 ? 0 : balancedCount / n;

  // --- concentration windows ------------------------------------------------
  const max25PercentWindowShare = maxWindowShare(
    occupancy,
    totalAudible,
    Math.max(1, Math.ceil(0.25 * n))
  );
  const max64BeatWindowShare = maxWindowShare(
    occupancy,
    totalAudible,
    Math.min(64, n)
  );

  // --- played stretches (source-order runs) ---------------------------------
  const runs = [];
  let runStartIndex = null;
  let runEndIndex = null;
  let runSeconds = 0;
  let previousIndex = null;

  const flushRun = () => {
    if (runStartIndex !== null) {
      runs.push({
        startIndex: runStartIndex,
        endIndex: runEndIndex,
        seconds: runSeconds,
        key: `${runStartIndex}:${runEndIndex}`,
      });
    }
  };

  for (const event of beatEvents) {
    const index = event.index;
    const eventSeconds = clippedEventTime(event, beats, playbackSeconds);
    if (previousIndex !== null && index === previousIndex + 1) {
      runEndIndex = index;
      runSeconds += eventSeconds;
    } else {
      flushRun();
      runStartIndex = index;
      runEndIndex = index;
      runSeconds = eventSeconds;
    }
    previousIndex = index;
  }
  flushRun();

  const keyStats = new Map();
  let maxStretchTimeShare = 0;
  let maxConsecutiveIdenticalStretchPlays = 0;
  let longestConsecutiveStretch = null;
  let previousRunKey = null;
  let streakCount = 0;
  let streakSeconds = 0;

  for (const run of runs) {
    let stat = keyStats.get(run.key);
    if (!stat) {
      stat = {
        startIndex: run.startIndex,
        endIndex: run.endIndex,
        totalSeconds: 0,
        plays: 0,
        maxConsecutivePlays: 0,
      };
      keyStats.set(run.key, stat);
    }
    stat.plays++;
    stat.totalSeconds += run.seconds;

    if (run.key === previousRunKey) {
      streakCount++;
      streakSeconds += run.seconds;
    } else {
      previousRunKey = run.key;
      streakCount = 1;
      streakSeconds = run.seconds;
    }

    if (streakCount > stat.maxConsecutivePlays) {
      stat.maxConsecutivePlays = streakCount;
    }
    if (streakCount > maxConsecutiveIdenticalStretchPlays) {
      maxConsecutiveIdenticalStretchPlays = streakCount;
      longestConsecutiveStretch = {
        startIndex: run.startIndex,
        endIndex: run.endIndex,
        consecutivePlays: streakCount,
        seconds: streakSeconds,
      };
    }
  }

  const topStretches = [...keyStats.values()]
    .map((stat) => {
      const totalShare = stat.totalSeconds / totalAudible;
      if (totalShare > maxStretchTimeShare) {
        maxStretchTimeShare = totalShare;
      }
      return {
        startIndex: stat.startIndex,
        endIndex: stat.endIndex,
        plays: stat.plays,
        totalShare,
        maxConsecutivePlays: stat.maxConsecutivePlays,
      };
    })
    .sort(
      (a, b) =>
        b.totalShare - a.totalShare ||
        a.startIndex - b.startIndex ||
        a.endIndex - b.endIndex
    )
    .slice(0, 5);

  // --- diversity ------------------------------------------------------------
  let distinctBeats = 0;
  for (let i = 0; i < n; i++) {
    if (beatPlayCounts[i] > 0) {
      distinctBeats++;
    }
  }
  const distinctBeatFraction = distinctBeats / n;

  let normalizedEntropy = 0;
  if (n > 1) {
    let entropy = 0;
    for (let i = 0; i < n; i++) {
      const value = occupancy[i];
      if (value > 0) {
        const p = value / totalAudible;
        entropy -= p * Math.log(p);
      }
    }
    normalizedEntropy = entropy / Math.log(n);
  }

  const jumpCount = jumps.filter((j) => j.timeSec < playbackSeconds).length;

  return {
    occupancy,
    beatPlayCounts,
    totalAudible,
    halfPlaybackSpan,
    targetPass,
    hotLoop,
    balancedBeatFraction,
    max25PercentWindowShare,
    max64BeatWindowShare,
    maxStretchTimeShare,
    maxConsecutiveIdenticalStretchPlays,
    longestConsecutiveStretch,
    topStretches,
    distinctBeatFraction,
    normalizedEntropy,
    jumpCount,
  };
}
