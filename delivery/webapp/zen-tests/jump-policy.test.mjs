/**
 * Jump policy tests: the automatic-jump policy hook reproduces the default
 * quadratic earlier-song preference and switches to uniform candidate weights
 * when configured, consuming the same gate + roulette draws. It also covers
 * the configurable Jump-Back Zone level and crossfade length.
 */
import assert from 'node:assert/strict';
import {
  beat,
  standardBeats,
  makeEngine,
  pumpUntil,
  drawsConsumed,
  resetDrawCount,
  DEFAULT_JUMP_POLICY,
  DEFAULT_PLAYBACK_SETTINGS,
} from './engine-harness.mjs';

function beatsWithCandidates() {
  return standardBeats({ count: 100, duration: 0.5 }).map((b, i) =>
    i === 8 ? beat(8, 4.0, 0.5, [20, 40]) : b
  );
}

// --- 1. Default quadratic weights pick beat 20 at roulette draw 0.55 -------
// Candidate 20 has weight (100-20)^2 = 6400; candidate 40 has (100-40)^2 =
// 3600; total 10000. Draw 0.55 * 10000 = 5500 falls inside candidate 20.
{
  const beats = beatsWithCandidates();
  const { engine, events } = makeEngine({ beats, randoms: [0, 0.55] });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length > 0);
  assert.ok(done, 'default policy jump fires');
  assert.equal(events.jumps[0].to.id, 20, 'quadratic weights land on beat 20');
  assert.equal(drawsConsumed(), 2, 'default jump consumes gate + roulette draws');
}

// --- 2. Uniform weights pick beat 40 with the same draws --------------------
// Uniform weights are 1 and 1; 0.55 * 2 = 1.1 passes candidate 20 (weight 1)
// and lands on candidate 40.
{
  const beats = beatsWithCandidates();
  const { engine, events } = makeEngine({ beats, randoms: [0, 0.55] });
  engine.setJumpPolicy({
    ...DEFAULT_JUMP_POLICY,
    remainingWeight: 'uniform',
    sameSectionWeight: 1,
    sameTypeWeight: 1,
  });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length > 0);
  assert.ok(done, 'uniform policy jump fires');
  assert.equal(events.jumps[0].to.id, 40, 'uniform weights land on beat 40');
  assert.equal(drawsConsumed(), 2, 'uniform jump consumes the same two draws');
}

// --- 3. Jump-Back Zone level is configurable --------------------------------
// 100 beats: zone is [68, 84); beat 68 has candidate [20]. A 0.8 level
// fails a 0.81 draw without reaching the roulette, and passes a 0.79 draw.
{
  const beats = standardBeats({ count: 100, duration: 0.5 }).map((b, i) =>
    i === 68 ? beat(68, 34.0, 0.5, [20]) : b
  );

  {
    const { engine, ctx, events } = makeEngine({ beats, randoms: [0.81] });
    engine.setPlaybackSettings({ ...DEFAULT_PLAYBACK_SETTINGS, jumpBackZoneLevel: 0.8 });
    resetDrawCount();
    engine.play();
    const done = pumpUntil(() => ctx.sources.some((s) => s.offset === beats[69].start));
    assert.ok(done, 'zone-level 0.8 failure falls through to beat 69');
    assert.equal(events.jumps.length, 0, 'zone draw 0.81 fails the 0.8 probability gate');
    assert.equal(drawsConsumed(), 1, 'failed zone probability consumes only the gate draw');
  }

  {
    const { engine, events } = makeEngine({ beats, randoms: [0.79, 0] });
    engine.setPlaybackSettings({ ...DEFAULT_PLAYBACK_SETTINGS, jumpBackZoneLevel: 0.8 });
    resetDrawCount();
    engine.play();
    const done = pumpUntil(() => events.jumps.length > 0);
    assert.ok(done, 'zone-level 0.8 jump fires');
    assert.equal(events.jumps[0].from.id, 68);
    assert.equal(events.jumps[0].to.id, 20);
    assert.equal(drawsConsumed(), 2, 'passing zone gate consumes gate + roulette draws');
  }
}

// --- 4. Crossfade length controls landing exclusion and the fade boundary --
// 100 beats: with crossfadeBars = 1 (4 beats), the final 4 beats (96..99)
// are excluded as landings instead of the final 16 (84..99). Attempt beat 60
// (outside the zone [68, 96)) has candidates [85, 96]. Draw 0.99 would pick
// 96 if it were still in the roulette (weights 85:15²=225, 96:4²=16;
// 0.99×241 = 238.59 > 225 → 96); with 96 excluded only 85 remains.
{
  const beats = standardBeats({ count: 100, duration: 0.5 }).map((b, i) =>
    i === 60 ? beat(60, 30.0, 0.5, [85, 96]) : b
  );
  const { engine, events } = makeEngine({ beats, randoms: [0, 0.99] });
  engine.setPlaybackSettings({ ...DEFAULT_PLAYBACK_SETTINGS, crossfadeBars: 1 });
  resetDrawCount();
  engine.play();
  const done = pumpUntil(() => events.jumps.length > 0);
  assert.ok(done, 'crossfade-4 jump fires');
  assert.equal(events.jumps[0].to.id, 85, 'beat 85 is eligible with final-4 exclusion; beat 96 is not');
  assert.equal(drawsConsumed(), 2);
}

// With crossfadeBars = 1 (4 beats), reaching beat 96 triggers a 4-beat
// fade-out (96..99) overlapped with a 4-beat fade-in (0..3), then resumes at
// beat 4.
{
  const beats = standardBeats({ count: 100, duration: 0.5 });
  const { engine, ctx } = makeEngine({ beats, randoms: [] });
  engine.setPlaybackSettings({ ...DEFAULT_PLAYBACK_SETTINGS, crossfadeBars: 1 });
  engine.play();
  const done = pumpUntil(() => ctx.sources.some((s) => s.offset === beats[4].start && s.time === 50));
  assert.ok(done, 'crossfade-4 wraps and resumes at beat 4');
  const fadeOutOffsets = [48, 48.5, 49, 49.5];
  const fadeInOffsets = [0, 0.5, 1, 1.5];
  for (let i = 0; i < 4; i++) {
    const t = 48 + i * 0.5;
    assert.ok(
      ctx.sources.some((s) => s.offset === fadeOutOffsets[i] && s.time === t),
      `fade-out beat ${96 + i} scheduled at ${t}`,
    );
    assert.ok(
      ctx.sources.some((s) => s.offset === fadeInOffsets[i] && s.time === t),
      `fade-in beat ${i} scheduled at ${t}`,
    );
  }
}

console.log('jump-policy.test.mjs OK');
