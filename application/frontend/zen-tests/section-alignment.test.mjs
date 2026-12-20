/**
 * Song Section Mode tests.
 *
 * Song Sections arrive as an immutable constructor parameter (parallel to
 * lyrics); Song Section Mode is toggled live via `setSectionMode`. While
 * active, an automatic jump's cut must sit within 0.5 s of a section end and
 * its landing within the beat-scaled entry window at/before a section start
 * (plus the leading-silence offset δ) — replacing lyric alignment entirely,
 * with no lyric-style coverage exemptions.
 *
 * Every engine scenario runs the REAL engine through the harness: scripted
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
  silentBuffer,
  bufferWithLeadingSilence,
  pumpUntil,
  drawsConsumed,
  resetDrawCount,
  parseSongSections,
  sectionAt,
} from './engine-harness.mjs';

/**
 * One automatic-jump attempt through the real engine. The attempt beat is
 * the only one with jump candidates; script [gate, roulette] with 0.0 gate
 * (always passes) and 0.0 roulette (first valid candidate wins). An extra
 * draw throws.
 */
function attempt({
  attemptIndex,
  candidateIds,
  sections = null,
  lyrics = null,
  sectionMode = true,
  beatDuration = 0.5,
  beatCount = 96,
  buffer,
}) {
  const beats = standardBeats({ count: beatCount, duration: beatDuration });
  beats[attemptIndex] = beat(attemptIndex, attemptIndex * beatDuration, beatDuration, candidateIds);
  resetDrawCount();
  const { engine, ctx, events } = makeEngine({
    beats,
    lyrics,
    sections,
    sectionMode,
    buffer,
    randoms: [0, 0],
  });
  engine.play();
  return {
    ctx,
    events,
    run: () => pumpUntil(() => events.jumps.length > 0 || ctx.sources.length >= beatCount),
  };
}

// --- Parsing + sectionAt (pure helpers) -------------------------------------

{
  // Rejected shapes → null.
  assert.equal(parseSongSections(null), null);
  assert.equal(parseSongSections(undefined), null);
  assert.equal(parseSongSections('not json'), null);
  assert.equal(parseSongSections('{'), null);
  assert.equal(parseSongSections('{}'), null);
  assert.equal(parseSongSections('[]'), null);
  assert.equal(parseSongSections([]), null);
  assert.equal(parseSongSections({ label: 'verse', start: 0, end: 1 }), null);
  assert.equal(parseSongSections('"a string"'), null);
  // Invalid entries.
  assert.equal(parseSongSections([{ label: '', start: 0, end: 1 }]), null);
  assert.equal(parseSongSections([{ label: 7, start: 0, end: 1 }]), null);
  assert.equal(parseSongSections([{ label: 'verse', start: '0', end: 1 }]), null);
  assert.equal(parseSongSections([{ label: 'verse', start: 0, end: null }]), null);
  assert.equal(parseSongSections([{ label: 'verse', start: NaN, end: 1 }]), null);
  assert.equal(parseSongSections([{ label: 'verse', start: 0, end: Infinity }]), null);
  assert.equal(parseSongSections([null]), null);
  assert.equal(parseSongSections([['verse', 0, 1]]), null);
  assert.equal(parseSongSections([{ label: 'verse', start: 0, end: 1 }, 'bad']), null);

  // Valid: string (SOW text) and decoded (IW jsonb) forms both normalize and
  // preserve order; touching and overlapping ranges are allowed.
  const raw = [
    { label: 'Verse 1', start: 10, end: 20 },
    { label: 'Chorus', start: 20, end: 30 },
    { label: 'Overlap', start: 25, end: 35 },
  ];
  const expected = [
    { label: 'Verse 1', start: 10, end: 20 },
    { label: 'Chorus', start: 20, end: 30 },
    { label: 'Overlap', start: 25, end: 35 },
  ];
  assert.deepEqual(parseSongSections(raw), expected);
  assert.deepEqual(parseSongSections(JSON.stringify(raw)), expected);
  assert.deepEqual(parseSongSections([{ label: 'Intro', start: 0, end: 5, extra: true }]), [
    { label: 'Intro', start: 0, end: 5 },
  ]);

  // sectionAt: [start, end) in array order; null in gaps; label verbatim.
  const sections = parseSongSections(raw);
  assert.equal(sectionAt(sections, 10)?.label, 'Verse 1'); // start inclusive
  assert.equal(sectionAt(sections, 19.999)?.label, 'Verse 1');
  assert.equal(sectionAt(sections, 20)?.label, 'Chorus'); // end exclusive
  assert.equal(sectionAt(sections, 25)?.label, 'Chorus'); // first containing in order
  assert.equal(sectionAt(sections, 30)?.label, 'Overlap');
  assert.equal(sectionAt(sections, 9.5), null);
  assert.equal(sectionAt(sections, 35), null);
}

// --- Mode off + sections present: identical to no-section baseline ----------

{
  const run = (sections) => {
    const beats = standardBeats();
    beats[7] = beat(7, 3.5, 0.5, [40, 44]);
    resetDrawCount();
    const { engine, ctx, events } = makeEngine({
      beats,
      sections,
      sectionMode: false,
      randoms: [0, 0.9], // gate pass; roulette picks the second candidate
    });
    engine.play();
    pumpUntil(() => events.jumps.length > 0 || ctx.sources.length >= 96);
    return { sources: JSON.parse(JSON.stringify(ctx.sources)), jumps: events.jumps, draws: drawsConsumed() };
  };
  const baseline = run(null);
  const withSections = run([section('verse', 0, 30), section('chorus', 30, 100)]);
  assert.deepEqual(withSections.sources, baseline.sources);
  assert.deepEqual(withSections.jumps, baseline.jumps);
  assert.equal(withSections.draws, baseline.draws);
  assert.equal(baseline.jumps[0].to.id, 44);
}

// --- Exit window edges (symmetric ±0.5 s, inclusive) ------------------------
// Sections: verse [10, 20], chorus [20, 30], bridge [30, 40]. Ends [20, 30, 40],
// starts [10, 20, 30]. Attempt beats around the section end 20 (beat 39 exits
// at 20.0); the candidate lands at beat 60 (start 30.0, section start 30).

{
  const sections = [section('verse', 10, 20), section('chorus', 20, 30), section('bridge', 30, 40)];

  // Exit exactly at e = 20 (beat 39: 19.5 + 0.5) → clean.
  let t = attempt({ attemptIndex: 39, candidateIds: [60], sections });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 60);

  // Exit at e − 0.5 (beat 38: exit 19.5, boundary inclusive) → clean.
  t = attempt({ attemptIndex: 38, candidateIds: [60], sections });
  t.run();
  assert.equal(t.events.jumps.length, 1);

  // Exit at e + 0.5 (beat 40: exit 20.5, boundary inclusive) → clean.
  t = attempt({ attemptIndex: 40, candidateIds: [60], sections });
  t.run();
  assert.equal(t.events.jumps.length, 1);

  // Exit at e − 1.0 (beat 37: exit 19.0) → suppressed before the roulette:
  // only the gate draw was consumed.
  resetDrawCount();
  t = attempt({ attemptIndex: 37, candidateIds: [60], sections });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1, 'suppressed exit must consume no roulette draw');

  // Exit at e + 1.0 (beat 41: exit 21.0) → suppressed; gate draw only.
  resetDrawCount();
  t = attempt({ attemptIndex: 41, candidateIds: [60], sections });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1);
}

// --- Landing window: [start − entry, start]; labels need not match ----------
// 120 BPM: entry = max(0.5, 0.5) = 0.5 s. Attempt beat 39 exits at 20.0, a
// section end (verse [10, 20]). Section starts: 20 (chorus), 30 (bridge).
// Landing at 30.0 / 29.5 admitted regardless of the cut section's label.

{
  const sections = [section('verse', 10, 20), section('chorus', 20, 30), section('bridge', 30, 40)];

  // Landing exactly at the section start (beat 60, start 30.0) → admitted.
  let t = attempt({ attemptIndex: 39, candidateIds: [60], sections });
  t.run();
  assert.equal(t.events.jumps.length, 1, 'landing at a section start of another label must fire');
  assert.equal(t.events.jumps[0].to.id, 60);

  // Landing at start − entryWindow (beat 59, start 29.5; inclusive) → admitted.
  t = attempt({ attemptIndex: 39, candidateIds: [59], sections });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 59);

  // Landing at 29.0 = start − entryWindow − ε → outside the window → suppressed.
  t = attempt({ attemptIndex: 39, candidateIds: [58], sections });
  t.run();
  assert.equal(t.events.jumps.length, 0);

  // Landing just-after the start (beat 61, start 30.5) → suppressed.
  t = attempt({ attemptIndex: 39, candidateIds: [61], sections });
  t.run();
  assert.equal(t.events.jumps.length, 0);
}

// --- No lyric-style coverage exemptions -------------------------------------
// Instrumental stretches jump freely in lyric mode; in section mode they are
// suppressed like any moment outside a section boundary window.

{
  const sections = [section('verse', 10, 20)]; // starts [10], ends [20]

  // Attempt exit 30.5 (beat 60) is outside every section end (in lyric mode
  // with no lyrics this fires freely); candidate beat 19 (start 9.5) is a
  // clean section landing. Exit suppression decides: 0 jumps, gate draw only.
  resetDrawCount();
  let t = attempt({ attemptIndex: 60, candidateIds: [19], sections });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1);

  // Attempt beat 39 exits at 20.0 (section end, clean); candidate beat 80
  // (start 40.0) is not near any section start → filtered out; no valid
  // candidates → suppressed (gate draw only; no roulette).
  resetDrawCount();
  t = attempt({ attemptIndex: 39, candidateIds: [80], sections });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1);
}

// --- Section mode replaces lyric alignment; runtime toggle on one engine ----
// Sections: A [5, 10.5], B [20, 32], C [50, 60]. Starts [5, 20, 50],
// ends [10.5, 32, 60]. Lyrics [12, 40, 42]: median gap 15 → extent capped 8,
// covered spans [11.5, 20] ∪ [39.5, 48] ∪ [41.5, 50].
//  - Attempt beat 20 (exit 10.5 = A's end, clean in section mode; lyric mode
//    sees exit 10.5 uncovered → clean, but candidate beat 40 at start 20.0 is
//    lyric-covered by line 12's tail and not near a line boundary → rejected).
//  - Attempt beat 63 (exit 32 = B's end; candidate beat 100 at start 50.0 is
//    lyric-covered by line 42's tail with no line ≥ 50 → rejected).

{
  const sections = [section('A', 5, 10.5), section('B', 20, 32), section('C', 50, 60)];
  const lyrics = [line(12), line(40), line(42)];
  const beats = standardBeats({ count: 200 });
  beats[20] = beat(20, 10.0, 0.5, [40]);
  beats[63] = beat(63, 31.5, 0.5, [100]);

  resetDrawCount();
  const { engine, ctx, events } = makeEngine({
    beats,
    lyrics,
    sections,
    sectionMode: true,
    randoms: [0, 0, 0], // attempt 1: gate + roulette; attempt 2 (mode off): gate only
  });
  engine.play();

  // Mode on: the section-clean attempt fires despite lyric alignment.
  pumpUntil(() => events.jumps.length > 0);
  assert.equal(events.jumps.length, 1, 'section-clean attempt must fire under section mode');
  assert.equal(events.jumps[0].from.id, 20);
  assert.equal(events.jumps[0].to.id, 40);
  assert.equal(drawsConsumed(), 2);

  // Runtime toggle on the SAME engine/setup: no rebuild, no restart. The next
  // section-clean attempt is now judged by lyric alignment and suppressed.
  engine.setSectionMode(false);
  pumpUntil(() => events.jumps.length > 1 || events.beats.some((b) => b.id === 70));
  assert.equal(events.jumps.length, 1, 'after setSectionMode(false) the lyric-unclean attempt must be suppressed');
  assert.equal(drawsConsumed(), 3, 'gate of the suppressed attempt only; no roulette draw');
  assert.ok(ctx.sources.length > 0);
}

// --- Slow song: entry window scales with beats; exit window stays 0.5 s -----
// Beat duration 0.92 s → entry = max(0.5, 0.92) = 0.92 s, exit = 0.5 s.
// Sections: A [20, 46.0], B [64.0, 80]. Ends [46.0, 80], starts [20, 64.0].
// Attempt beat 49 (start 45.08, exit 46.0 = A's end → clean).

{
  const sections = [section('A', 20, 46.0), section('B', 64.0, 80)];

  // Candidate beat 69 starts at 63.48: 64.0 − 63.48 = 0.52 s — inside the
  // beat-scaled 0.92 s entry window (a fixed 0.5 s window would reject it).
  let t = attempt({ attemptIndex: 49, candidateIds: [69], sections, beatDuration: 0.92 });
  t.run();
  assert.equal(t.events.jumps.length, 1, 'entry window must scale with the beat grid for section starts');
  assert.equal(t.events.jumps[0].to.id, 69);

  // Candidate beat 68 starts at 62.56: 1.44 s before the start → suppressed.
  t = attempt({ attemptIndex: 49, candidateIds: [68], sections, beatDuration: 0.92 });
  t.run();
  assert.equal(t.events.jumps.length, 0);

  // Exit window stays FIXED at 0.5 s: attempt beat 50 exits at 46.92, 0.92 s
  // after A's end — inside the beat-scaled entry window but outside the fixed
  // exit window → suppressed before the roulette (gate draw only).
  resetDrawCount();
  t = attempt({ attemptIndex: 50, candidateIds: [70], sections, beatDuration: 0.92 });
  t.run();
  assert.equal(t.events.jumps.length, 0, 'exit window must stay 0.5 s on slow songs');
  assert.equal(drawsConsumed(), 1);
}

// --- Leading-silence δ: section boundaries live on the original timeline ----
// Buffer carries 1.0 s of leading silence (δ ≈ 0.9985). Section [22.0, 31.5].
// Attempt beat 60 exits at 30.5 on the trimmed timeline → 30.5 + δ ≈ 31.4985,
// inside 0.5 s of the section end 31.5 → clean.
// Candidate beat 42 (start 21.0) → 21.9985: 0.0015 s before section start 22.0
// → admitted. Without δ it sits 1.0 s before the start → would be suppressed.

{
  const buf = bufferWithLeadingSilence(1.0, 60);
  const sections = [section('verse', 22.0, 31.5)];

  let t = attempt({ attemptIndex: 60, candidateIds: [42], sections, buffer: buf });
  t.run();
  assert.equal(t.events.jumps.length, 1, 'landing boundary-clean only after +δ must be admitted');
  assert.equal(t.events.jumps[0].to.id, 42);

  // Negative control one grid step earlier: 20.5 + δ = 21.4985, 0.5015 s
  // before the section start → outside the window → suppressed.
  t = attempt({ attemptIndex: 60, candidateIds: [41], sections, buffer: buf });
  t.run();
  assert.equal(t.events.jumps.length, 0);
}

// --- Runtime toggle changes the next automatic jump; no-sections no-op ------
// Sections: verse [10, 20]. Attempt beat 20 (exit 10.5 — not a section end)
// with candidate beat 40 (start 20.0) and no lyrics: mode off fires freely,
// section mode suppresses before the roulette.

{
  const makeBeats = () => {
    const beats = standardBeats();
    beats[20] = beat(20, 10.0, 0.5, [40]);
    return beats;
  };
  const sections = [section('verse', 10, 20)];

  // Mode off (default): fires like a lyric-less engine.
  resetDrawCount();
  {
    const { engine, ctx, events } = makeEngine({
      beats: makeBeats(),
      sections,
      randoms: [0, 0],
    });
    engine.play();
    pumpUntil(() => events.jumps.length > 0 || ctx.sources.length >= 96);
    assert.equal(events.jumps.length, 1);
    assert.equal(drawsConsumed(), 2);
  }

  // Same setup, setSectionMode(true) called after construction (no rebuild):
  // the exit is not a section end → suppressed, gate draw only.
  resetDrawCount();
  {
    const { engine, ctx, events } = makeEngine({
      beats: makeBeats(),
      sections,
      randoms: [0, 0],
    });
    engine.setSectionMode(true);
    engine.play();
    pumpUntil(() => events.jumps.length > 0 || ctx.sources.length >= 96);
    assert.equal(events.jumps.length, 0);
    assert.equal(drawsConsumed(), 1);
  }

  // Enabling with no valid sections is a no-op: null, empty, and malformed
  // section arrays all leave the engine in baseline behavior.
  for (const absent of [null, [], [section('bad', 5, 5)], [section('bad', 10, 5)]]) {
    resetDrawCount();
    const { engine, ctx, events } = makeEngine({
      beats: makeBeats(),
      sections: absent,
      sectionMode: true,
      randoms: [0, 0],
    });
    engine.setSectionMode(true);
    engine.play();
    pumpUntil(() => events.jumps.length > 0 || ctx.sources.length >= 96);
    assert.equal(events.jumps.length, 1, `no-op enable for sections=${JSON.stringify(absent)}`);
    assert.equal(drawsConsumed(), 2);
  }
}

// --- User-initiated jumps remain unrestricted in section mode ---------------

{
  const sections = [section('verse', 10, 20)];
  const beats = standardBeats();

  // jumpToBeat: beat 50 (start 25.0) is not near any section boundary.
  const { engine, events } = makeEngine({ beats, sections, sectionMode: true, randoms: [] });
  engine.play();
  engine.jumpToBeat(beats[50]);
  assert.equal(events.jumps.length, 1);
  assert.equal(events.jumps[0].to.id, 50);

  // seekToTime: same exemption — the user chose the destination.
  const { engine: e2, events: ev2 } = makeEngine({ beats, sections, sectionMode: true, randoms: [] });
  e2.play();
  e2.seekToTime(25.3);
  assert.equal(ev2.beats[ev2.beats.length - 1].id, 50);
}

// Keep the silent-buffer helper exercised via a plain sanity check.
assert.equal(silentBuffer(1).duration, 1);

console.log('section-alignment.test.mjs OK');
