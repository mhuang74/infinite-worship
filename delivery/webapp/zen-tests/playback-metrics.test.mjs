/**
 * Playback metrics tests: half-playback span, balanced-beat fraction,
 * windowed concentration, and Played Stretch repetition, using plain Node
 * assert and the pure metrics module.
 */
import assert from 'node:assert/strict';
import { analyzeTrial } from '../../../ops/scripts/lib/playback-metrics.mjs';

function makeBeats(count = 100, duration = 0.5) {
  return Array.from({ length: count }, (_, i) => ({
    id: i,
    start: i * duration,
    duration,
  }));
}

// --- 1. Uniform case --------------------------------------------------------
// 100 beats, each played once for 0.5 s: any equal 50-beat span carries half
// of the 50 s total audible time.
{
  const beats = makeBeats();
  const beatEvents = beats.map((_, i) => ({ index: i, timeSec: i * 0.5 }));
  const result = analyzeTrial({
    beats,
    beatEvents,
    jumps: [],
    playbackSeconds: 50,
  });
  assert.ok(
    Math.abs(result.halfPlaybackSpan.fractionOfBeats - 0.5) < 1e-9,
    `expected fraction 0.5, got ${result.halfPlaybackSpan.fractionOfBeats}`
  );
  assert.equal(result.halfPlaybackSpan.widthBeats, 50);
  assert.equal(result.halfPlaybackSpan.startIndex, 0);
  assert.equal(result.halfPlaybackSpan.endIndex, 49);
  assert.equal(result.targetPass, true);
  assert.equal(result.hotLoop, false);
  assert.equal(result.balancedBeatFraction, 1);
}

// --- 2. Hot-loop case -------------------------------------------------------
// 100 beats; occupancy only in 10 consecutive beats, each carrying 10% of
// total audible time. The 50% threshold is reached by 5 equal beats, so the
// minimum half-span is width 5 (fraction 0.05), still a hot loop (<25%).
{
  const beats = makeBeats();
  const beatEvents = [];
  for (let k = 0; k < 10; k++) {
    for (let i = 10; i < 20; i++) {
      beatEvents.push({ index: i, timeSec: k * 100 + (i - 10) * 0.5 });
    }
  }
  const result = analyzeTrial({
    beats,
    beatEvents,
    jumps: [],
    playbackSeconds: 1000,
  });
  assert.equal(result.halfPlaybackSpan.widthBeats, 5);
  assert.ok(
    Math.abs(result.halfPlaybackSpan.fractionOfBeats - 0.05) < 1e-9,
    `expected fraction 0.05, got ${result.halfPlaybackSpan.fractionOfBeats}`
  );
  assert.equal(result.targetPass, false);
  assert.equal(result.hotLoop, true);
}

// --- 3. Single-beat dominance ----------------------------------------------
{
  const beats = makeBeats();
  const result = analyzeTrial({
    beats,
    beatEvents: [{ index: 5, timeSec: 0 }],
    jumps: [],
    playbackSeconds: 100,
  });
  assert.equal(result.halfPlaybackSpan.widthBeats, 1);
  assert.equal(result.halfPlaybackSpan.startIndex, 5);
  assert.equal(result.halfPlaybackSpan.endIndex, 5);
  assert.ok(
    Math.abs(result.halfPlaybackSpan.fractionOfBeats - 0.01) < 1e-9
  );
  assert.equal(result.targetPass, false);
  assert.equal(result.hotLoop, true);
}

// --- 4. Balanced beat counts ------------------------------------------------
// Five plays on every beat -> meanCount 5, every count in [2.5, 10] -> 1.
// Ten plays on 10 beats and zero elsewhere -> meanCount 1, no count in
// [0.5, 2] -> 0.
{
  const beats = makeBeats();

  const uniformEvents = [];
  for (let i = 0; i < 100; i++) {
    for (let k = 0; k < 5; k++) {
      uniformEvents.push({ index: i, timeSec: i * 10 + k * 0.5 });
    }
  }
  const uniform = analyzeTrial({
    beats,
    beatEvents: uniformEvents,
    jumps: [],
    playbackSeconds: 10_000,
  });
  assert.equal(uniform.balancedBeatFraction, 1);

  const sparseEvents = [];
  for (let i = 0; i < 10; i++) {
    for (let k = 0; k < 10; k++) {
      sparseEvents.push({ index: i, timeSec: i * 10 + k * 0.5 });
    }
  }
  const sparse = analyzeTrial({
    beats,
    beatEvents: sparseEvents,
    jumps: [],
    playbackSeconds: 10_000,
  });
  assert.equal(sparse.balancedBeatFraction, 0);
}

// --- 5. Stretch repetition --------------------------------------------------
// Event indices 0,1,2, 0,1,2, 0,1, 0 produce exact stretches (0,2) twice
// consecutively, then (0,1), then (0,0).
{
  const beats = makeBeats(5);
  const indices = [0, 1, 2, 0, 1, 2, 0, 1, 0];
  const beatEvents = indices.map((index, k) => ({ index, timeSec: k * 0.5 }));
  const result = analyzeTrial({
    beats,
    beatEvents,
    jumps: [],
    playbackSeconds: 100,
  });
  assert.equal(result.maxConsecutiveIdenticalStretchPlays, 2);
  assert.deepEqual(result.longestConsecutiveStretch, {
    startIndex: 0,
    endIndex: 2,
    consecutivePlays: 2,
    seconds: 3,
  });
  assert.equal(result.topStretches.length, 3);
  assert.deepEqual(
    result.topStretches.map((s) => [s.startIndex, s.endIndex, s.plays]),
    [
      [0, 2, 2],
      [0, 1, 1],
      [0, 0, 1],
    ]
  );
  assert.equal(result.topStretches[0].maxConsecutivePlays, 2);
}

// --- 6. Different consecutive stretches reset the consecutive count --------
// (0,1) followed by (0,2) are different exact stretches: max consecutive
// identical plays is 1, even though both start on beat 0.
{
  const beats = makeBeats(5);
  const indices = [0, 1, 0, 1, 2];
  const beatEvents = indices.map((index, k) => ({ index, timeSec: k * 0.5 }));
  const result = analyzeTrial({
    beats,
    beatEvents,
    jumps: [],
    playbackSeconds: 100,
  });
  assert.equal(result.maxConsecutiveIdenticalStretchPlays, 1);
  assert.equal(result.longestConsecutiveStretch.consecutivePlays, 1);
  assert.deepEqual(
    result.topStretches.map((s) => [s.startIndex, s.endIndex]).sort(),
    [
      [0, 1],
      [0, 2],
    ]
  );
  assert.equal(result.topStretches[0].startIndex, 0);
  assert.equal(result.topStretches[0].endIndex, 2);
  assert.equal(result.topStretches[0].maxConsecutivePlays, 1);
}

// --- 7. Window edges --------------------------------------------------------
{
  const oneBeat = [{ id: 0, start: 0, duration: 0.5 }];
  const result = analyzeTrial({
    beats: oneBeat,
    beatEvents: [{ index: 0, timeSec: 0 }],
    jumps: [{ timeSec: 0 }, { timeSec: 10 }],
    playbackSeconds: 10,
  });
  assert.equal(result.halfPlaybackSpan.widthBeats, 1);
  assert.equal(result.halfPlaybackSpan.fractionOfBeats, 1);
  assert.equal(result.targetPass, true);
  assert.equal(result.hotLoop, false);
  assert.equal(result.balancedBeatFraction, 1);
  assert.equal(result.max25PercentWindowShare, 1);
  assert.equal(result.max64BeatWindowShare, 1);
  assert.equal(result.distinctBeatFraction, 1);
  assert.equal(result.normalizedEntropy, 0);
  assert.equal(result.jumpCount, 1);
  const scalars = [
    result.halfPlaybackSpan.widthBeats,
    result.halfPlaybackSpan.fractionOfBeats,
    result.balancedBeatFraction,
    result.max25PercentWindowShare,
    result.max64BeatWindowShare,
    result.maxStretchTimeShare,
    result.maxConsecutiveIdenticalStretchPlays,
    result.distinctBeatFraction,
    result.normalizedEntropy,
    result.jumpCount,
  ];
  for (const value of scalars) {
    assert.ok(Number.isFinite(value), `expected finite metric, got ${value}`);
  }

  assert.throws(
    () =>
      analyzeTrial({
        beats: makeBeats(5),
        beatEvents: [],
        jumps: [],
        playbackSeconds: 10,
      }),
    /Trial has no audible time/
  );
}

console.log('playback-metrics.test.mjs OK');
