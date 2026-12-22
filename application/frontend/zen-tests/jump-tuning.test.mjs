/**
 * Jump tuning tests: user-tunable Shortest Jump Distance (4–16 beats, default
 * 8), the Song-End Window (final 32 beats: certain attempts, cooldown and
 * lyric-alignment gates bypassed, final 16 crossfade beats excluded as
 * landings), and quadratic Earlier-Song Preference over landing candidates.
 *
 * Every scenario runs the REAL engine through the harness: scripted
 * Math.random (strict queue — unexpected draws throw), manually advanceable
 * audio clock, recorded buffer-source starts.
 */
import assert from 'node:assert/strict';
import {
  beat,
  standardBeats,
  line,
  section,
  makeEngine,
  pumpUntil,
  drawsConsumed,
  resetDrawCount,
} from './engine-harness.mjs';

function beatsWithCandidates({ count = 200, duration = 0.5, candidatesByIndex = {} }) {
  const beats = standardBeats({ count, duration });
  for (const [idx, ids] of Object.entries(candidatesByIndex)) {
    const i = Number(idx);
    beats[i] = beat(i, i * duration, duration, ids);
  }
  return beats;
}

/**
 * Run one automatic-jump scenario. The attempt beat is the only beat with
 * jump candidates. `pump(ctx)` is the fallback termination predicate when no
 * jump fires (default: the whole array has been scheduled).
 */
function attemptJump({
  attemptIndex,
  candidateIds,
  beatCount = 200,
  beatDuration = 0.5,
  lyrics = null,
  sections = null,
  randoms,
  minJumpBeats,
  pump = (ctx) => ctx.sources.length >= beatCount,
}) {
  const beats = beatsWithCandidates({
    count: beatCount,
    duration: beatDuration,
    candidatesByIndex: { [attemptIndex]: candidateIds },
  });
  const { engine, ctx, events } = makeEngine({ beats, lyrics, sections, randoms });
  resetDrawCount();
  if (minJumpBeats !== undefined) engine.setMinJumpBeats(minJumpBeats);
  engine.play();
  const done = pumpUntil(() => events.jumps.length > 0 || pump(ctx));
  return { engine, ctx, events, done };
}

// --- 1. Shortest distance default/bounds ------------------------------------
// 200 beats, attempt beat 10 (outside the end window). Distances below the
// configured minimum are rejected (gate draw only); the boundary distance is
// accepted.

{
  const cases = [
    // default 8
    { min: undefined, rejected: 17, accepted: 18 },
    // explicit 16
    { min: 16, rejected: 25, accepted: 26 },
    // explicit 4
    { min: 4, rejected: 13, accepted: 14 },
    // below MIN_JUMP_BEATS clamps up to 4
    { min: 2, rejected: 13, accepted: 14 },
  ];

  for (const { min, rejected, accepted } of cases) {
    const rejectedRun = attemptJump({
      attemptIndex: 10,
      candidateIds: [rejected],
      randoms: [0],
      minJumpBeats: min,
    });
    assert.ok(rejectedRun.done, `min=${min}: rejected run reaches the end`);
    assert.equal(rejectedRun.events.jumps.length, 0, `min=${min}: distance to beat ${rejected} rejected`);
    assert.equal(drawsConsumed(), 1, `min=${min}: rejected candidate consumes only the gate draw`);

    const acceptedRun = attemptJump({
      attemptIndex: 10,
      candidateIds: [accepted],
      randoms: [0, 0],
      minJumpBeats: min,
    });
    assert.ok(acceptedRun.done, `min=${min}: accepted run jumps`);
    assert.equal(acceptedRun.events.jumps.length, 1, `min=${min}: distance to beat ${accepted} accepted`);
    assert.equal(acceptedRun.events.jumps[0].from.id, 10);
    assert.equal(acceptedRun.events.jumps[0].to.id, accepted);
  }
}

// --- 2. Probability boundary ------------------------------------------------
// 200 beats: end window is [168, 184) = L−32 .. L−17. Beat 167 (L−33) uses the
// normal gate probability (default 0.45: draw 0.44 passes, draw 0.5 fails);
// beat 168 (L−32) and beat 183 (L−17) pass at 100% (draw 0.999 < 1).

{
  let t = attemptJump({ attemptIndex: 167, candidateIds: [20], randoms: [0.5] });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 0, 'beat L−33 outside the end window fails at draw 0.5');
  assert.equal(drawsConsumed(), 1);

  t = attemptJump({ attemptIndex: 167, candidateIds: [20], randoms: [0.44, 0] });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1, 'beat L−33 outside the end window passes the default 0.45 gate at draw 0.44');
  assert.equal(t.events.jumps[0].from.id, 167);
  assert.equal(t.events.jumps[0].to.id, 20);
  assert.equal(drawsConsumed(), 2);

  t = attemptJump({ attemptIndex: 168, candidateIds: [20], randoms: [0.999, 0] });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1, 'beat L−32 is inside the end window');
  assert.equal(t.events.jumps[0].from.id, 168);
  assert.equal(t.events.jumps[0].to.id, 20);
  assert.equal(drawsConsumed(), 2);

  t = attemptJump({ attemptIndex: 183, candidateIds: [20], randoms: [0.999, 0] });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1, 'beat L−17 is inside the end window');
  assert.equal(t.events.jumps[0].from.id, 183);
  assert.equal(t.events.jumps[0].to.id, 20);
  assert.equal(drawsConsumed(), 2);
}

// --- 3. Final-16 exclusion and crossfade fallback ---------------------------
// 100 beats: the final 16 beats (84..99) are never automatic landing targets.
// Attempt beat 70 is inside the end window [68, 84).

{
  // Candidates [83, 84]: 84 is excluded, so only 83 can win. Draw 0.99 would
  // pick 84 if it were still in the roulette (weights 83:17²=289,
  // 84:16²=256; 0.99×545 = 539.55 > 289 → 84).
  let t = attemptJump({
    attemptIndex: 70,
    candidateIds: [83, 84],
    beatCount: 100,
    randoms: [0, 0.99],
    // Wait for the jump event: the crossfade can be scheduled before the
    // landing beat 83 sounds (sources would hit beatCount first).
    pump: () => false,
  });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 83);
  assert.equal(drawsConsumed(), 2);

  // Candidate [84] only: no eligible landing → no jump, one gate draw, and
  // normal playback falls through to the crossfade (fade-out starts at beat
  // 84, whose source offset is 42.0 s).
  t = attemptJump({
    attemptIndex: 70,
    candidateIds: [84],
    beatCount: 100,
    randoms: [0],
    pump: (ctx) => ctx.sources.some((s) => s.offset === 42.0),
  });
  assert.ok(t.done, 'playback reaches the crossfade');
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1, 'excluded candidate consumes only the gate draw');
  assert.ok(t.ctx.sources.some((s) => s.offset === 42.0), 'crossfade fade-out plays beat 84 at offset 42.0');
}

// --- 4. Cooldown bypass only inside the end window --------------------------
// 100 beats. Beat 66 (before the window) has candidate [74]; beat 74 (inside
// the window [68, 84)) has candidate [20]. Draws [0,0,0,0].

{
  const beats = beatsWithCandidates({
    count: 100,
    candidatesByIndex: { 66: [74], 74: [20] },
  });
  const { engine, ctx, events } = makeEngine({ beats, randoms: [0, 0, 0, 0] });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length >= 2 || ctx.sources.length >= 100);
  assert.ok(done);
  assert.equal(events.jumps.length, 2);
  assert.equal(events.jumps[0].from.id, 66);
  assert.equal(events.jumps[0].to.id, 74);
  assert.equal(events.jumps[1].from.id, 74);
  assert.equal(events.jumps[1].to.id, 20);
  assert.equal(drawsConsumed(), 4);
}

// --- 5. Lyric-alignment bypass only inside the end window -------------------
// 100 beats, lines [10, 33, 50, 67, 84, 101] (lineExtent capped at 8 s).
// Candidate beat 21 (start 10.5) is covered by line 10's tail but unclean to
// enter. Beat 67 (exit 34.0, covered by line 33's tail, outside every exit
// window) is before the window → suppressed. Beat 68 (end-window start) →
// gates bypassed → jumps to beat 21.

{
  const lyrics = [10, 33, 50, 67, 84, 101].map((t) => line(t));

  let t = attemptJump({
    attemptIndex: 67,
    candidateIds: [21],
    beatCount: 100,
    lyrics,
    randoms: [0],
  });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 0, 'beat 67 outside the end window is exit-suppressed');
  assert.equal(drawsConsumed(), 1);

  t = attemptJump({
    attemptIndex: 68,
    candidateIds: [21],
    beatCount: 100,
    lyrics,
    randoms: [0, 0],
  });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1, 'beat 68 at the end-window start bypasses lyric gates');
  assert.equal(t.events.jumps[0].from.id, 68);
  assert.equal(t.events.jumps[0].to.id, 21);
  assert.equal(drawsConsumed(), 2);
}

// --- 6. Quadratic earlier-landing preference applies globally ---------------
// 200 beats, attempt beat 10 (outside the end window).

{
  // Candidates [20, 180]: squared weights 180² = 32400 vs 20² = 400 (total
  // 32800). Draw 0.95×32800 = 31160 ≤ 32400 picks beat 20. The old linear
  // weights (180 vs 20) would pick beat 180 at this draw.
  let t = attemptJump({
    attemptIndex: 10,
    candidateIds: [20, 180],
    beatCount: 200,
    randoms: [0, 0.95],
  });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 20);

  // Song Section multiplier still applies on top of the squared base weight:
  // attempt beat 10 in section [5, 100] (start 5.0). Candidate beat 0 (start
  // 0.0, outside every section): 200² = 40000 ×1. Candidate beat 80 (start
  // 40.0, same section): 120² = 14400 ×20 = 288000. Total 328000.
  // Draw 0.5×328000 = 164000 > 40000 → beat 80; draw 0.1×328000 = 32800 ≤
  // 40000 → beat 0. Without the Section multiplier beat 0 would win at 0.5
  // (0.5×(40000+14400) = 27200 ≤ 40000).
  const sections = [section('verse', 5, 100)];

  t = attemptJump({
    attemptIndex: 10,
    candidateIds: [0, 80],
    beatCount: 200,
    sections,
    randoms: [0, 0.5],
  });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 80);

  t = attemptJump({
    attemptIndex: 10,
    candidateIds: [0, 80],
    beatCount: 200,
    sections,
    randoms: [0, 0.1],
  });
  assert.ok(t.done);
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 0);
}

console.log('jump-tuning.test.mjs OK');
