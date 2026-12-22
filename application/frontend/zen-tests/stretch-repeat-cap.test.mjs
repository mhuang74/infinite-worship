/**
 * Stretch Repeat Cap tests: automatic playback plays the same Played Stretch
 * (same first and last beat, no jumps inside) at most 7 consecutive times;
 * after the seventh play, an automatic jump may not land on that stretch's
 * first beat. Playback never stops (sequential fallthrough when no other
 * candidate remains); manual jumps bypass and reset the count.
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

// --- 1. Cap at 7 total, then sequential fallthrough -------------------------
// 200 beats; beat 8 jumps only to beat 0. Seven plays of stretch 0-8 sound
// (beats 0..8 seven times), then the eighth attempt is capped: the gate draw
// is consumed, no roulette draw happens, and playback falls through to beat 9.

{
  const beats = beatsWithCandidates({ candidatesByIndex: { 8: [0] } });
  const randoms = [];
  for (let i = 0; i < 6; i++) randoms.push(0, 0); // six successful jumps
  randoms.push(0); // capped seventh completion: gate draw only
  const { engine, ctx, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => ctx.sources.length >= 64);
  assert.ok(done, 'playback reaches beat 9 after the seventh stretch');

  const offsets = ctx.sources.map((s) => s.offset);
  const stretch = [0, 0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0];
  for (let play = 0; play < 7; play++) {
    assert.deepEqual(
      offsets.slice(play * 9, play * 9 + 9),
      stretch,
      `play ${play + 1} is beats 0-8 in source order`
    );
  }
  assert.notEqual(offsets[63], 0, 'no eighth copy of beat 0');
  assert.equal(offsets[63], 4.5, 'after the seventh 4.0, playback continues at beat 9');
  assert.equal(drawsConsumed(), 13, 'six gate+roulette pairs plus one gate-only capped attempt');
  assert.equal(events.jumps.length, 6, 'only six automatic jumps fired');
}

// --- 2. Cap chooses another candidate ----------------------------------------
// Same seven plays, but beat 8 also has candidate 20. On the seventh
// completion beat 0 is filtered out before the roulette; the remaining
// candidate 20 wins and the jump event lands on beat 20.

{
  const beats = beatsWithCandidates({ candidatesByIndex: { 8: [0, 20] } });
  const randoms = [];
  for (let i = 0; i < 6; i++) randoms.push(0, 0);
  randoms.push(0, 0); // seventh completion: gate + roulette over remaining candidate
  const { engine, ctx, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(
    () => events.jumps.length >= 7 && ctx.sources.some((s) => s.offset === 10.0)
  );
  assert.ok(done, 'seventh completion jumps to beat 20');

  const offsets = ctx.sources.map((s) => s.offset);
  assert.equal(offsets.filter((o) => o === 0).length, 7, 'beat 0 played exactly 7 times');
  assert.equal(offsets[62], 4.0, 'seventh stretch ends at beat 8');
  assert.equal(offsets[63], 10.0, 'next source is beat 20 at offset 10.0');
  assert.equal(events.jumps.length, 7);
  assert.equal(events.jumps[6].to.id, 20, 'seventh jump lands on beat 20');
  assert.equal(drawsConsumed(), 14, 'seven gate+roulette pairs');
}

// --- 3. Alternating different stretches is not capped -----------------------
// Stretch A = beats 0-8 (beat 8 jumps to 16); stretch B = beats 16-24 (beat 24
// jumps to 0). The cap counts only consecutive identical Played Stretches, so
// every alternation succeeds and beat 0 plays more than 7 total times.

{
  const beats = beatsWithCandidates({
    candidatesByIndex: { 8: [16], 24: [0] },
  });
  const randoms = [];
  for (let i = 0; i < 16; i++) randoms.push(0, 0);
  const { engine, ctx, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length >= 16);
  assert.ok(done, 'all 16 alternating automatic jumps succeed');
  assert.equal(events.jumps.length, 16);
  for (let i = 0; i < 16; i++) {
    assert.equal(events.jumps[i].from.id, i % 2 === 0 ? 8 : 24, `jump ${i} leaves the expected stretch`);
    assert.equal(events.jumps[i].to.id, i % 2 === 0 ? 16 : 0, `jump ${i} lands as expected`);
  }
  assert.ok(
    ctx.sources.filter((s) => s.offset === 0).length > 7,
    'beat 0 plays more than 7 total times across non-consecutive stretches'
  );
}

// --- 4. Same first beat, different end beat resets the count ----------------
// All jumps land on beat 0. Even cycles leave at beat 8; odd cycles fail the
// beat-8 gate (draw 0.5) and leave at beat 9. Stretches 0-8 and 0-9 are
// different Played Stretches, so each return to beat 0 keeps succeeding.

{
  const beats = beatsWithCandidates({
    candidatesByIndex: { 8: [0], 9: [0] },
  });
  const randoms = [];
  for (let cycle = 0; cycle < 8; cycle++) {
    if (cycle % 2 === 0) {
      randoms.push(0, 0); // exit at beat 8
    } else {
      randoms.push(0.5, 0, 0); // beat-8 gate fails; exit at beat 9
    }
  }
  const { engine, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length >= 8);
  assert.ok(done, 'all 8 alternating-end stretches return to beat 0');
  assert.equal(events.jumps.length, 8);
  for (let i = 0; i < 8; i++) {
    assert.equal(events.jumps[i].from.id, i % 2 === 0 ? 8 : 9, `jump ${i} exit beat`);
    assert.equal(events.jumps[i].to.id, 0, `jump ${i} returns to beat 0`);
  }
}

// --- 5. Manual jump bypasses the cap and resets it --------------------------
// Reach the capped state from case 1 (seven plays of 0-8, fallthrough to beat
// 9), then manually jump to beat 0. The manual jump is never cap-filtered and
// resets the count; the next automatic completion can jump to beat 0 again.

{
  const beats = beatsWithCandidates({ candidatesByIndex: { 8: [0] } });
  const randoms = [];
  for (let i = 0; i < 6; i++) randoms.push(0, 0);
  randoms.push(0); // capped seventh completion: gate only
  const { engine, ctx, events } = makeEngine({ beats, randoms });
  resetDrawCount();
  engine.play();
  assert.ok(
    pumpUntil(() => ctx.sources.some((s) => s.offset === 4.5)),
    'reaches the capped state and falls through to beat 9'
  );
  assert.equal(events.jumps.length, 6);
  assert.equal(drawsConsumed(), 13);

  const jumpsBefore = events.jumps.length;
  const zerosBefore = ctx.sources.filter((s) => s.offset === 0).length;
  setRandomScript([0, 0]); // fresh auto jump after the manual jump resets the count
  engine.jumpToBeat(beats[0]);
  assert.equal(events.jumps.length, jumpsBefore + 1, 'manual jump fires a jump event immediately');
  assert.equal(events.jumps[events.jumps.length - 1].to.id, 0, 'manual jump lands on beat 0');

  const done = pumpUntil(() => events.jumps.length >= jumpsBefore + 2);
  assert.ok(done, 'automatic jump to beat 0 succeeds again after the manual jump');
  assert.equal(events.jumps[events.jumps.length - 1].from.id, 8);
  assert.equal(events.jumps[events.jumps.length - 1].to.id, 0);
  assert.ok(
    ctx.sources.filter((s) => s.offset === 0).length > zerosBefore,
    'manual jump resumes playback at beat 0'
  );
}

console.log('stretch-repeat-cap.test.mjs OK');
