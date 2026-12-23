/**
 * Landing Fatigue tests: each automatic jump landing on a beat halves that
 * beat's candidate weight for later automatic jumps in the same playback
 * session (weight × 0.5^landings, soft ceiling 1/128 after seven). Shared
 * across exit points; manual jumps, pause, seek, and the Song-end crossfade
 * preserve it; stop/restart clears it.
 *
 * Every scenario runs the REAL engine through the harness: strict scripted
 * Math.random, manually advanced audio clock, recorded source offsets.
 */
import assert from 'node:assert/strict';
import {
  beat,
  standardBeats,
  makeEngine,
  pumpUntil,
  drawsConsumed,
  resetDrawCount,
  setRandomScript,
} from './engine-harness.mjs';

function beatsWithCandidates({ count = 200, duration = 0.5, candidatesByIndex = {} }) {
  const beats = standardBeats({ count, duration });
  for (const [idx, ids] of Object.entries(candidatesByIndex)) {
    const i = Number(idx);
    beats[i] = beat(i, i * duration, duration, ids);
  }
  return beats;
}

// Candidates [50, 70] on beats 10 and 60.
const CANDIDATES = { 10: [50, 70], 60: [50, 70] };

// Draws for seven automatic landings on beat 50: jump 1 from beat 10, then
// six jumps from beat 60, all landing 50.
function sevenLandingRandoms() {
  const randoms = [];
  for (let i = 0; i < 7; i++) randoms.push(0, 0);
  return randoms;
}

// Seven automatic landings on beat 50, then leave fatigue at 7.
function reachSevenLandingsOn50() {
  const beats = beatsWithCandidates({ candidatesByIndex: CANDIDATES });
  const setup = makeEngine({ beats, randoms: sevenLandingRandoms() });
  setup.engine.play();
  assert.ok(
    pumpUntil(() => setup.events.jumps.length >= 7),
    'seven automatic landings on beat 50 complete'
  );
  for (let i = 0; i < 7; i++) {
    assert.equal(setup.events.jumps[i].to.id, 50, `landing ${i + 1} is on beat 50`);
  }
  return { ...setup, beats };
}

// --- 1. One prior landing halves the candidate weight -----------------------
// Beats 10 and 60 both offer [50, 70]. Jump 1 lands 50 (draw 0). At beat 60,
// beat 50 is damped (22500 → 11250) below beat 70 (16900), so draw 0.5 picks
// 70 where the undamped 22500 would have won.

{
  const beats = beatsWithCandidates({ candidatesByIndex: CANDIDATES });
  const { engine, events } = makeEngine({ beats, randoms: [0, 0, 0, 0.5] });
  resetDrawCount();
  engine.play();
  assert.ok(pumpUntil(() => events.jumps.length >= 2), 'two automatic jumps complete');
  assert.equal(events.jumps[0].from.id, 10);
  assert.equal(events.jumps[0].to.id, 50);
  assert.equal(events.jumps[1].from.id, 60);
  assert.equal(events.jumps[1].to.id, 70, 'one prior landing halves beat 50 below beat 70');
}

// --- 2. Seven landings shared across exit beats, soft ceiling still eligible -
// Run A: seven landings on beat 50 (from beats 10 and 60); the eighth attempt
// [0, 0.5] picks 70 because beat 50 now weighs 22500/128 ≈ 175.8 vs 16900
// (undamped draw 0.5 would pick 50).
// Run B: the eighth pair is [0, 0]; beat 50 is still listed and positive-weight,
// so it remains selectable — the ceiling is soft, not a hard exclusion.

{
  const beats = beatsWithCandidates({ candidatesByIndex: CANDIDATES });
  const randoms = [...sevenLandingRandoms(), 0, 0.5];
  const { engine, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  assert.ok(pumpUntil(() => events.jumps.length >= 8), 'eight automatic jumps complete (Run A)');
  assert.equal(events.jumps[0].from.id, 10);
  assert.equal(events.jumps[0].to.id, 50);
  for (let i = 1; i < 7; i++) {
    assert.equal(events.jumps[i].from.id, 60, `jump ${i + 1} exit beat`);
    assert.equal(events.jumps[i].to.id, 50, `jump ${i + 1} lands beat 50`);
  }
  assert.equal(events.jumps[7].from.id, 60);
  assert.equal(events.jumps[7].to.id, 70, 'eighth jump avoids the heavily damped beat 50');
}

{
  const beats = beatsWithCandidates({ candidatesByIndex: CANDIDATES });
  const randoms = [...sevenLandingRandoms(), 0, 0];
  const { engine, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  assert.ok(pumpUntil(() => events.jumps.length >= 8), 'eight automatic jumps complete (Run B)');
  assert.equal(events.jumps[7].from.id, 60);
  assert.equal(events.jumps[7].to.id, 50, 'beat 50 remains eligible at the soft ceiling');
}

// --- 3. Manual jumps do not add Landing Fatigue ------------------------------
// Only beat 30 offers [50, 70]. Manual jumps to 50 and 10 must not damp beat
// 50, so at beat 30 draw 0.55 picks 50 (undamped 22500 > 0.55 × 39400 =
// 21670); one manual landing would make 50 weigh 11250 and choose 70 instead.
// Only the gate and roulette at beat 30 consume draws.

{
  const beats = beatsWithCandidates({ candidatesByIndex: { 30: [50, 70] } });
  const { engine, events } = makeEngine({ beats, randoms: [0, 0.55] });
  resetDrawCount();
  engine.play();
  engine.jumpToBeat(beats[50]);
  engine.jumpToBeat(beats[10]);
  assert.ok(pumpUntil(() => events.jumps.length >= 3), 'automatic jump at beat 30 fires');
  const last = events.jumps[events.jumps.length - 1];
  assert.equal(last.from.id, 30);
  assert.equal(last.to.id, 50, 'manual landings did not damp beat 50');
  assert.equal(drawsConsumed(), 2, 'only gate + roulette at beat 30 drew');
}

// --- 4. Pause, seek, manual jump, and crossfade preserve Landing Fatigue ----
// Reach fatigue 7 on beat 50, then perform each transition in its own fresh
// run; the next automatic jump from beat 60 must still choose 70 on draw 0.5
// (undamped beat 50 at 22500 would win that draw).

{
  const { engine, events } = reachSevenLandingsOn50();
  setRandomScript([0, 0.5]);
  engine.pause();
  engine.play();
  assert.ok(pumpUntil(() => events.jumps.length >= 8), 'jump after pause/resume completes');
  assert.equal(events.jumps[7].from.id, 60);
  assert.equal(events.jumps[7].to.id, 70, 'pause/resume preserves Landing Fatigue');
}

{
  const { engine, events } = reachSevenLandingsOn50();
  setRandomScript([0, 0.5]);
  engine.seekToTime(25.0); // beat 50 starts at 50 × 0.5s
  assert.ok(pumpUntil(() => events.jumps.length >= 8), 'jump after seek completes');
  assert.equal(events.jumps[7].from.id, 60);
  assert.equal(events.jumps[7].to.id, 70, 'seek preserves Landing Fatigue');
}

{
  const { engine, events, beats } = reachSevenLandingsOn50();
  setRandomScript([0, 0.5]);
  engine.jumpToBeat(beats[50]); // manual jump appends event 8
  assert.equal(events.jumps.length, 8, 'manual jump event appended');
  assert.equal(events.jumps[7].to.id, 50);
  assert.ok(pumpUntil(() => events.jumps.length >= 9), 'jump after manual jump completes');
  const last = events.jumps[events.jumps.length - 1];
  assert.equal(last.from.id, 60);
  assert.equal(last.to.id, 70, 'manual jump preserves Landing Fatigue');
}

{
  // 100 beats: beat 10 jumps to 70 (weight 30² = 900 over 25² = 625), then
  // playback reaches the crossfade at beat 84, wraps to beat 16, and at beat
  // 60 offers [70, 75]: beat 70 is damped to 450 vs 625, so draw 0.5 picks 75.
  const beats = beatsWithCandidates({
    count: 100,
    candidatesByIndex: { 10: [70, 75], 60: [70, 75] },
  });
  const { engine, events } = makeEngine({ beats, randoms: [0, 0, 0, 0.5] });
  resetDrawCount();
  engine.play();
  assert.ok(pumpUntil(() => events.jumps.length >= 2), 'two jumps across the crossfade complete');
  assert.equal(events.jumps[0].from.id, 10);
  assert.equal(events.jumps[0].to.id, 70);
  assert.equal(events.jumps[1].from.id, 60);
  assert.equal(events.jumps[1].to.id, 75, 'Song-end crossfade preserves Landing Fatigue');
}

// --- 5. Stop/play and restart clear Landing Fatigue --------------------------
// After seven landings on 50, stop() clears the map, so playback from beat 0
// meets beat 10 with undamped weights: draw 0.5 picks 50 over 70. restart()
// also clears and zeroes the jump count, so the new jump is 10 → 50, count 1.

{
  const { engine, events } = reachSevenLandingsOn50();
  setRandomScript([0, 0.5]);
  engine.stop();
  engine.play();
  assert.ok(pumpUntil(() => events.jumps.length >= 8), 'jump after stop/play completes');
  assert.equal(events.jumps[7].from.id, 10);
  assert.equal(events.jumps[7].to.id, 50, 'stop/play clears Landing Fatigue');
}

{
  const { engine, events } = reachSevenLandingsOn50();
  setRandomScript([0, 0.5]);
  engine.restart();
  assert.equal(events.jumps[7].count, 0, 'restart emits the zeroed reset event');
  assert.ok(
    pumpUntil(() => events.jumps.length >= 9 && events.jumps[8].count > 0),
    'jump after restart completes'
  );
  assert.equal(events.jumps[8].from.id, 10);
  assert.equal(events.jumps[8].to.id, 50, 'restart clears Landing Fatigue');
  assert.equal(events.jumps[8].count, 1, 'restart zeroed the jump counter');
}

console.log('landing-fatigue.test.mjs OK');
