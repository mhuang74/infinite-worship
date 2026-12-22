/**
 * Hot Loop tests: audible playback whose window (default 3 minutes) reaches
 * the configured duration with at least half of that time in a contiguous
 * source-beat span under 25% of the Song's beats is hot. While hot, automatic
 * jump attempts for normal and Jump-Back Zone beats consume no random draw
 * and do not jump; manual jumps still work; crossfade/restart reset it.
 */
import assert from 'node:assert/strict';
import {
  DEFAULT_HOT_LOOP_WINDOW_SECONDS,
  HOT_LOOP_HALF_SPAN_FRACTION,
  isHotLoopWindow,
  HotLoopTracker,
  DEFAULT_PLAYBACK_SETTINGS,
  DEFAULT_JUMP_POLICY,
  beat,
  standardBeats,
  makeEngine,
  pumpUntil,
  drawsConsumed,
  resetDrawCount,
  setRandomScript,
} from './engine-harness.mjs';

function concentratedSlices(beatCount, startIndex, width, seconds) {
  const count = Math.max(0, Math.min(width, beatCount - startIndex));
  const each = count > 0 ? seconds / count : 0;
  return Array.from({ length: count }, (_, i) => ({
    beatIndex: startIndex + i,
    seconds: each,
  }));
}

function spreadSlices(beatCount, seconds) {
  const each = seconds / beatCount;
  return Array.from({ length: beatCount }, (_, i) => ({
    beatIndex: i,
    seconds: each,
  }));
}

// --- 1. Detector criterion --------------------------------------------------
assert.equal(DEFAULT_HOT_LOOP_WINDOW_SECONDS, 180);
assert.equal(HOT_LOOP_HALF_SPAN_FRACTION, 0.25);

{
  // Default 3-minute window: 179 s in a 16-beat loop is below the window and
  // not hot; 180 s in the same region of a 200-beat Song is hot.
  assert.equal(
    isHotLoopWindow(
      concentratedSlices(200, 0, 16, 179),
      200,
      DEFAULT_HOT_LOOP_WINDOW_SECONDS
    ),
    false,
    '179 seconds concentrated is below the 180-second window'
  );
  assert.equal(
    isHotLoopWindow(
      concentratedSlices(200, 0, 16, 180),
      200,
      DEFAULT_HOT_LOOP_WINDOW_SECONDS
    ),
    true,
    '180 seconds in a 16-beat region of a 200-beat Song is hot'
  );
  assert.equal(
    isHotLoopWindow(spreadSlices(200, 180), 200, DEFAULT_HOT_LOOP_WINDOW_SECONDS),
    false,
    '180 seconds spread across the Song is not hot'
  );
}

// --- 2. Tracker FIFO, replacement, and window changes -----------------------
{
  const tracker = new HotLoopTracker(200, DEFAULT_HOT_LOOP_WINDOW_SECONDS);
  for (const slice of concentratedSlices(200, 0, 16, 180)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  tracker.refresh();
  assert.equal(tracker.isHot, true, '180 seconds concentrated is hot');

  // Replacing the window with spread playback clears it.
  for (const slice of spreadSlices(200, 180)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  tracker.refresh();
  assert.equal(tracker.isHot, false, 'spread playback replaces the concentrated window');
}

{
  // 1-minute configured window: 59 s is not hot; 60 s is hot.
  const tracker = new HotLoopTracker(200, 60);
  for (const slice of concentratedSlices(200, 0, 16, 59)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  tracker.refresh();
  assert.equal(tracker.isHot, false, '59 seconds is below the 1-minute window');
  tracker.record(0, 1);
  tracker.refresh();
  assert.equal(tracker.isHot, true, '60 seconds concentrated reaches the 1-minute window');
}

{
  // Shortening the window trims history from the front and recomputes.
  const tracker = new HotLoopTracker(200, 180);
  for (const slice of spreadSlices(160, 60)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  for (const slice of concentratedSlices(200, 0, 16, 60)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  tracker.refresh();
  assert.equal(tracker.isHot, false, '120 seconds in a 180-second window is not full');
  tracker.setWindowSeconds(60);
  assert.equal(tracker.isHot, true, 'shortening to 60 s trims the older spread playback');
}

{
  // Shortening trims the oldest slice partially when necessary.
  const tracker = new HotLoopTracker(200, 60);
  tracker.record(0, 40);
  tracker.record(100, 40);
  tracker.refresh();
  assert.equal(tracker.isHot, true, 'partial trim leaves 20 s at beat 0 + 40 s at beat 100');
}

{
  // Lengthening keeps existing slices and stays not-hot until refilled.
  const tracker = new HotLoopTracker(200, 60);
  for (const slice of concentratedSlices(200, 0, 16, 60)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  tracker.refresh();
  assert.equal(tracker.isHot, true);
  tracker.setWindowSeconds(120);
  assert.equal(tracker.isHot, false, 'longer window is not yet full');
  for (const slice of concentratedSlices(200, 0, 16, 60)) {
    tracker.record(slice.beatIndex, slice.seconds);
  }
  tracker.refresh();
  assert.equal(tracker.isHot, true, 'existing 60 s slices were retained');
}

// --- 3. Engine: normal beats stop drawing and jumping while hot -------------
{
  const beats = standardBeats({ count: 200, duration: 0.5 }).map((b, i) =>
    i === 15 ? beat(15, 7.5, 0.5, [0]) : b
  );
  const randoms = [];
  for (let i = 0; i < 12; i++) randoms.push(0, 0);
  const { engine, ctx, events } = makeEngine({
    beats,
    randoms,
    settings: { ...DEFAULT_PLAYBACK_SETTINGS, escapeHotLoopAfterMinutes: 1 },
  });
  engine.setJumpPolicy({ ...DEFAULT_JUMP_POLICY, maxConsecutiveStretchPlays: Infinity });
  resetDrawCount();
  engine.play();
  assert.ok(pumpUntil(() => ctx.currentTime >= 66, 20000), 'playback reaches hot state');

  const jumpsAt66 = events.jumps.length;
  const drawsAt66 = drawsConsumed();
  assert.ok(jumpsAt66 > 0, 'automatic jumps fire before the loop becomes hot');
  assert.equal(drawsAt66, jumpsAt66 * 2, 'only pre-hot attempts consume draws');

  assert.ok(pumpUntil(() => ctx.currentTime >= 72, 20000));
  assert.equal(events.jumps.length, jumpsAt66, 'no automatic jump fires while hot');
  assert.equal(drawsConsumed(), drawsAt66, 'hot attempts consume no random draw');

  // Manual jumps remain unrestricted and clear the tracker.
  engine.jumpToBeat(beats[100]);
  const manual = events.jumps[events.jumps.length - 1];
  assert.equal(manual.to.id, 100, 'manual jump works while hot');
  assert.equal(drawsConsumed(), drawsAt66, 'manual jump consumes no draw');
}

// --- 4. Engine: Jump-Back Zone beats also stop drawing/jumping while hot ----
{
  const beats = standardBeats({ count: 200, duration: 1 }).map((b, i) =>
    i === 176 ? beat(176, 176, 1, [168]) : b
  );
  const randoms = [];
  for (let i = 0; i < 10; i++) randoms.push(0, 0);
  const { engine, ctx, events } = makeEngine({
    beats,
    randoms,
    settings: { ...DEFAULT_PLAYBACK_SETTINGS, escapeHotLoopAfterMinutes: 1 },
  });
  resetDrawCount();
  engine.play();
  engine.jumpToBeat(beats[168]);
  assert.ok(pumpUntil(() => ctx.currentTime >= 66, 20000), 'zone loop reaches hot state');

  const automaticJumps = events.jumps.filter((j) => j.count > 0 && j.from.id === 176);
  assert.equal(automaticJumps.length, 6, 'six pre-hot zone jumps fire; the 62 s attempt is suppressed');
  assert.equal(drawsConsumed(), 12, 'the post-hot zone attempt consumes no random draw');
  assert.ok(
    automaticJumps.every((j) => j.from.id === 176 && j.to.id === 168),
    'zone loop jumped back before hot'
  );
}

// --- 5. Restart resets the tracker ------------------------------------------
{
  const beats = standardBeats({ count: 200, duration: 0.5 }).map((b, i) =>
    i === 15 ? beat(15, 7.5, 0.5, [0]) : b
  );
  const randoms = [];
  for (let i = 0; i < 10; i++) randoms.push(0, 0);
  const { engine, ctx, events } = makeEngine({
    beats,
    randoms,
    settings: { ...DEFAULT_PLAYBACK_SETTINGS, escapeHotLoopAfterMinutes: 1 },
  });
  engine.setJumpPolicy({ ...DEFAULT_JUMP_POLICY, maxConsecutiveStretchPlays: Infinity });
  engine.play();
  assert.ok(pumpUntil(() => ctx.currentTime >= 66, 20000), 'reaches hot state');

  const jumpsBefore = events.jumps.length;
  setRandomScript([0, 0]);
  resetDrawCount();
  engine.restart();
  const jumped = pumpUntil(
    () =>
      events.jumps
        .slice(jumpsBefore)
        .some((j) => j.count > 0 && j.from.id === 15 && j.to.id === 0),
    2000
  );
  assert.ok(jumped, 'automatic jump resumes immediately after restart');
  assert.equal(drawsConsumed(), 2, 'post-restart attempt consumes gate + roulette');
}

// --- 6. Crossfade resets the tracker ----------------------------------------
{
  // 40 beats of 2 s: a 9-beat zone loop (beats 8..16, 22.5% of the Song)
  // becomes hot, the Stretch Repeat Cap lets it fall through at beat 16,
  // crossfade resets the tracker, and beat 16's post-crossfade attempt jumps.
  const beats = standardBeats({ count: 40, duration: 2 }).map((b, i) =>
    i === 16 ? beat(16, 32, 2, [8, 4]) : b
  );
  const randoms = [];
  for (let i = 0; i < 8; i++) randoms.push(0, 0);
  const { engine, events } = makeEngine({
    beats,
    randoms,
    settings: { ...DEFAULT_PLAYBACK_SETTINGS, escapeHotLoopAfterMinutes: 1 },
  });
  resetDrawCount();
  engine.play();
  engine.jumpToBeat(beats[8]);
  const postCrossfadeJump = pumpUntil(
    () => events.jumps.filter((j) => j.from.id === 16 && j.to.id === 8).length >= 4,
    12000
  );
  assert.ok(postCrossfadeJump, 'post-crossfade beat 16 attempts and jumps after tracker reset');
  assert.equal(drawsConsumed(), 8, 'three pre-hot loop jumps (6 draws) + one post-crossfade jump (2)');
}

console.log('hot-loop.test.mjs OK');
