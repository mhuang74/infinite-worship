/**
 * Dynamic crossfade tests: 100 beats with nominal 16-beat crossfade and
 * minimum 4 beats derives effective 16 with no jump opportunity, 9 for a
 * sole opportunity at beat 90 (L-10), and 4 for one at beat 95 (L-5).
 * Opportunity detection ignores candidates closer than Shortest Jump
 * Distance or later than the departure beat, and zone level 0 prevents
 * shortening via zone attempts. The crossfade starts at L-effective, final
 * effective beats are excluded as landings, and an exposed zone beat can
 * jump back.
 */
import assert from 'node:assert/strict';
import {
  beat,
  standardBeats,
  makeEngine,
  pumpUntil,
  drawsConsumed,
  resetDrawCount,
  DEFAULT_PLAYBACK_SETTINGS,
} from './engine-harness.mjs';

const COUNT = 100;
const DURATION = 0.5;

function beatsWithCandidates(candidatesByIndex) {
  const beats = standardBeats({ count: COUNT, duration: DURATION });
  for (const [index, candidateIds] of Object.entries(candidatesByIndex)) {
    const i = Number(index);
    beats[i] = beat(i, i * DURATION, DURATION, candidateIds);
  }
  return beats;
}

function assertFadeStartsAtBoundary(beats, ctx, boundaryIndex, message) {
  const fadeTime = boundaryIndex * DURATION;
  assert.ok(
    ctx.sources.some((s) => s.offset === beats[boundaryIndex].start && s.time === fadeTime),
    `${message}: fade-out starts at beat ${boundaryIndex} (t=${fadeTime})`
  );
  assert.ok(
    ctx.sources.some((s) => s.offset === beats[0].start && s.time === fadeTime),
    `${message}: fade-in starts at beat 0 (t=${fadeTime})`
  );
}

// --- 1. No opportunity keeps nominal crossfade 16 ---------------------------
{
  const beats = beatsWithCandidates({});
  const { engine, ctx } = makeEngine({ beats, randoms: [] });
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === 0 && s.time === 42), 20000);
  assert.ok(done, 'playback reaches crossfade with no opportunity');
  assertFadeStartsAtBoundary(beats, ctx, 84, 'no opportunity');
}

// --- 2. Sole opportunity at L-10 (beat 90) shortens to 9 --------------------
{
  // Candidate beat 20 is earlier and 70 >= minJumpBeats away; beat 90 lies in
  // the default Jump-Back Zone [68, 91) once the crossfade shortens to 9.
  // Draw 0.99 fails the 0.9 zone gate so playback falls through to the fade.
  const beats = beatsWithCandidates({ 90: [20] });
  const { engine, ctx, events } = makeEngine({ beats, randoms: [0.99] });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === 0 && s.time === 45.5), 20000);
  assert.ok(done, 'playback reaches shortened crossfade at beat 91 (t=45.5)');
  assertFadeStartsAtBoundary(beats, ctx, 91, 'L-10 opportunity');
  assert.equal(events.jumps.length, 0, 'failed zone gate does not jump');
  assert.equal(drawsConsumed(), 1, 'zone gate consumes one draw');
}

// --- 3. Sole opportunity at L-5 (beat 95) shortens to 4 ---------------------
{
  const beats = beatsWithCandidates({ 95: [20] });
  const { engine, ctx, events } = makeEngine({ beats, randoms: [0.99] });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === 0 && s.time === 48), 20000);
  assert.ok(done, 'playback reaches shortened crossfade at beat 96 (t=48)');
  assertFadeStartsAtBoundary(beats, ctx, 96, 'L-5 opportunity');
  assert.equal(events.jumps.length, 0, 'failed zone gate does not jump');
  assert.equal(drawsConsumed(), 1, 'zone gate consumes one draw');
}

// --- 4. Closer-than-minJump candidate is not an opportunity -----------------
{
  // Beat 90 -> beat 85 is only 5 beats away (< default 8): ignore it, so the
  // crossfade remains nominal 16 and starts at beat 84.
  const beats = beatsWithCandidates({ 90: [85] });
  const { engine, ctx } = makeEngine({ beats, randoms: [0] });
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === 0 && s.time === 42), 20000);
  assert.ok(done, 'crossfade stays nominal when candidate is too close');
  assertFadeStartsAtBoundary(beats, ctx, 84, 'close candidate ignored');
}

// --- 5. Later candidate is not an opportunity -------------------------------
{
  // Beat 90 -> beat 98 is 8 beats away but later than the departure: ignore
  // it, so the crossfade remains nominal 16.
  const beats = beatsWithCandidates({ 90: [98] });
  const { engine, ctx } = makeEngine({ beats, randoms: [0] });
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === 0 && s.time === 42), 20000);
  assert.ok(done, 'crossfade stays nominal when candidate is later');
  assertFadeStartsAtBoundary(beats, ctx, 84, 'later candidate ignored');
}

// --- 6. Zone level 0 prevents shortening via zone attempts ------------------
{
  const beats = beatsWithCandidates({ 90: [20] });
  const { engine, ctx } = makeEngine({ beats, randoms: [] });
  engine.setPlaybackSettings({ ...DEFAULT_PLAYBACK_SETTINGS, jumpBackZoneLevel: 0 });
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === 0 && s.time === 42), 20000);
  assert.ok(done, 'zone level 0 ignores zone opportunity');
  assertFadeStartsAtBoundary(beats, ctx, 84, 'zone level 0');
}

// --- 7. Effective crossfade excludes final beats as landings and exposes a
//        zone beat that can jump back --------------------------------------
{
  // Beat 90 has earlier candidate 20, exposing effective crossfade 9 (boundary
  // 91). Beat 50 (outside the zone) has candidates [90, 91]: beat 91 is a final
  // effective beat and excluded; beat 90 is eligible. Weights are
  // 90:10²=100, 91:9²=81; draw 0.9×181 = 162.9 would pick 91 if it were still
  // in the roulette.
  // After landing on beat 90, the exposed zone beat attempts and jumps back
  // to earlier beat 20 (zone draws pass at 0, roulette 0).
  const beats = beatsWithCandidates({ 50: [90, 91], 90: [20] });
  const { engine, events } = makeEngine({ beats, randoms: [0, 0.9, 0, 0] });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length >= 2, 5000);
  assert.ok(done, 'beat 50 jumps to eligible beat 90 then beat 90 jumps back');
  assert.equal(events.jumps[0].from.id, 50);
  assert.equal(events.jumps[0].to.id, 90, 'beat 91 excluded as a final effective beat');
  assert.equal(events.jumps[1].from.id, 90);
  assert.equal(events.jumps[1].to.id, 20, 'exposed zone beat jumps back to an earlier beat');
  assert.equal(drawsConsumed(), 4, 'two automatic jumps consume gate + roulette each');
}

console.log('dynamic-crossfade.test.mjs OK');
