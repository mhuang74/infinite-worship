/**
 * Song Section preference tests.
 *
 * Song Sections arrive as an immutable constructor parameter (parallel to
 * lyrics). Automatic jumps always require a lyric-clean exit and landing when
 * the Song has usable Lyrics; with usable Song Sections, each landing
 * candidate's selection weight is multiplied ×20 when it stays in the same
 * Song Section occurrence, ×5 when it lands in a different Song Section of the
 * same normalized Section Type, and ×1 otherwise (different type or outside
 * every section). Songs without Lyrics remain unrestricted.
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
  sectionType,
} from './engine-harness.mjs';

/**
 * One automatic-jump attempt through the real engine. The attempt beat is
 * the only one with jump candidates; script [gate, roulette] with 0.0 gate
 * (always passes) and a roulette draw selecting the weighted candidate. An
 * extra draw throws.
 */
function attempt({
  attemptIndex,
  candidateIds,
  sections = null,
  lyrics = null,
  beatDuration = 0.5,
  beatCount = 96,
  buffer,
  randoms = [0, 0],
}) {
  const beats = standardBeats({ count: beatCount, duration: beatDuration });
  beats[attemptIndex] = beat(attemptIndex, attemptIndex * beatDuration, beatDuration, candidateIds);
  resetDrawCount();
  const { engine, ctx, events } = makeEngine({
    beats,
    lyrics,
    sections,
    buffer,
    randoms,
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

// --- sectionType normalization (pure helper) --------------------------------

{
  assert.equal(sectionType('Verse 1'), 'verse');
  assert.equal(sectionType('verse1'), 'verse');
  assert.equal(sectionType('Verse 2'), 'verse');
  assert.equal(sectionType('verse2'), 'verse');
  assert.equal(sectionType('bridge 1'), 'bridge');
  assert.equal(sectionType('bridge 2'), 'bridge');
  assert.equal(sectionType('pre-chorus'), 'prechorus');
  assert.equal(sectionType('Pre Chorus'), 'prechorus');
  assert.equal(sectionType('pre_chorus'), 'prechorus');
  assert.equal(sectionType('chorus'), 'chorus');
  assert.equal(sectionType('chorus (2)'), 'chorus');
  assert.equal(sectionType('free worship'), 'freeworship');
  assert.equal(sectionType('free-worship'), 'freeworship');
  assert.equal(sectionType('1'), '1');
}

// --- Lyric-less Songs: exits and entries remain unrestricted ----------------
// 96 beats at 0.5 s: attempt beat 10 starts at 5.0 and exits at 5.5 (mid-verse
// 0–15); candidate beat 45 starts at 22.5 (mid-chorus 20–35). With no Lyrics
// there are no boundary gates — the landing is governed by weights only.

{
  const sections = [section('verse', 0, 15), section('chorus', 20, 35)];
  const t = attempt({ attemptIndex: 10, candidateIds: [45], sections });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 45);
}

// --- Weights: same section ×20, same type ×5, other ×1 ---------------------
// 200 beats (0.5 s), attempt beat 7 (start 3.5, Verse 1 [0, 15] — the first
// beat where the default 8-beat shortest distance allows a jump); candidates
// with squared earlier-song base weights (remaining beats²), then the Section
// multiplier:
//   beat 23 (start 11.5, Verse 1 → same section, 177² × 20 = 626580)
//   beat 47 (start 23.5, Verse 2 → same type,   153² ×  5 = 117045)
//   beat 87 (start 43.5, Chorus  → other,       113² ×  1 =  12769)
// Total weight 756394; roulette thresholds ≈0.828 / ≈0.983.

{
  const sections = [
    section('Verse 1', 0, 15),
    section('Verse 2', 20, 35),
    section('Chorus', 40, 55),
  ];

  let t = attempt({ attemptIndex: 7, candidateIds: [23, 47, 87], sections, beatCount: 200, randoms: [0, 0.5] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 23);

  t = attempt({ attemptIndex: 7, candidateIds: [23, 47, 87], sections, beatCount: 200, randoms: [0, 0.85] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 47);

  t = attempt({ attemptIndex: 7, candidateIds: [23, 47, 87], sections, beatCount: 200, randoms: [0, 0.99] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 87);
}

// --- Same section is the exact occurrence, not merely the same label --------
// Two distinct `chorus` sections: [0, 15] (index 0) and [20, 35] (index 1).
// Attempt beat 7 (start 3.5) is in chorus #0; candidates beat 23 (11.5, same
// occurrence → 177² × 20 = 626580) and beat 47 (23.5, other occurrence of the
// same type → 153² × 5 = 117045). Total 743625 (same-occurrence share ≈0.843).
// At draw 0.55 the same-occurrence candidate wins (if beat 47 were wrongly
// "same section" ×20 it would).

{
  const sections = [section('chorus', 0, 15), section('chorus', 20, 35)];

  let t = attempt({ attemptIndex: 7, candidateIds: [23, 47], sections, beatCount: 200, randoms: [0, 0.55] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 23);

  t = attempt({ attemptIndex: 7, candidateIds: [23, 47], sections, beatCount: 200, randoms: [0, 0.9] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 47);
}

// --- Normalized types match; pre-chorus is distinct from chorus -------------
// `Verse 1` and `verse2` normalize to the same type `verse`. With candidates
// beat 23 (same section, 177² × 20 = 626580) and beat 47 (Verse 2, same type,
// 153² × 5 = 117045), draw 0.9 picks beat 47 because the same-type boost
// applies (without it beat 23's larger squared base weight would win).
// `chorus` vs `pre-chorus`: `prechorus` is a different type, so with the same
// draw 0.9 the same-section beat 23 wins instead of beat 47.

{
  const normalized = [section('Verse 1', 0, 15), section('verse2', 20, 35)];
  let t = attempt({ attemptIndex: 7, candidateIds: [23, 47], sections: normalized, beatCount: 200, randoms: [0, 0.9] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 47);

  const distinct = [section('chorus', 0, 15), section('pre-chorus', 20, 35)];
  t = attempt({ attemptIndex: 7, candidateIds: [23, 47], sections: distinct, beatCount: 200, randoms: [0, 0.9] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 23);
}

// --- Always on: unclean exit is suppressed ---------------------------------
// Lyrics [10, 20]: median gap 10 → lineExtent capped at 8 s. Attempt beat 21
// (start 10.5, exit 11.0) exits inside line 10's tail, past its 0.5 s exit
// window; clean candidate beat 40 (start 20.0) must not be reached — zero
// jumps and exactly one gate draw (no roulette draw).

{
  const lyrics = [line(10), line(20)];
  const t = attempt({ attemptIndex: 21, candidateIds: [40], lyrics, randoms: [0] });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1, 'suppressed exit must consume only the gate draw');
}

// --- Always on: unclean landing is suppressed ------------------------------
// Lyrics [12, 40, 42]: median gap 15 → lineExtent capped at 8 s → covered
// spans [11.5, 20] ∪ [39.5, 48] ∪ [41.5, 50]. Attempt beat 20 (start 10.0,
// exit 10.5) is uncovered/clean; candidate beat 40 (start 20.0) is covered by
// line 12's tail and not near a Line Boundary → rejected before the roulette:
// zero jumps, one gate draw.

{
  const lyrics = [line(12), line(40), line(42)];
  const t = attempt({ attemptIndex: 20, candidateIds: [40], lyrics, randoms: [0] });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1, 'filtered landing must consume only the gate draw');
}

// --- Clean lyric ends still jump and weight by Section ----------------------
// Sections: Verse [0, 15], Chorus [20, 35]. Lyrics [4, 11.5, 23.5], 200 beats
// of 0.5 s. Attempt beat 7 (start 3.5, exit 4.0 at line 4 — clean) with clean
// landings beat 23 (start 11.5, Verse, 177² × 20 = 626580) and beat 47 (start
// 23.5, Chorus, 153² × 1 = 23409). Total 649989; roulette draw 0.5 picks
// beat 23.

{
  const sections = [section('Verse', 0, 15), section('Chorus', 20, 35)];
  const lyrics = [line(4), line(11.5), line(23.5)];
  const t = attempt({
    attemptIndex: 7,
    candidateIds: [23, 47],
    sections,
    lyrics,
    beatCount: 200,
    randoms: [0, 0.5],
  });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 23);
}

// --- Leading-silence δ drives preference classification ---------------------
// Buffer carries 1.0 s of leading silence (δ ≈ 0.9985). Sections: verse
// [0, 25], chorus [25, 40]; 200 beats (0.5 s). Attempt beat 20 (start 10.0;
// + δ ≈ 11.0 in verse). Candidates beat 45 (22.5 + δ ≈ 23.5 → verse, same
// section, 155² × 20 = 480500) and beat 49 (24.5 + δ ≈ 25.5 → chorus, other,
// 151² × 1 = 22801). Total 503301; draw 0.7 picks beat 45. Without δ, beat 49
// would classify as verse (same section ×20) and win this draw instead.

{
  const buf = bufferWithLeadingSilence(1.0, 60);
  const sections = [section('verse', 0, 25), section('chorus', 25, 40)];
  const t = attempt({
    attemptIndex: 20,
    candidateIds: [45, 49],
    sections,
    beatCount: 200,
    buffer: buf,
    randoms: [0, 0.7],
  });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 45);
}

// --- Outside-section beats are "other" --------------------------------------
// Section verse [10, 20] only. Attempt beat 7 (start 3.5, in a gap) has no
// section preference: candidates beat 30 (start 15.0, verse; base 170² =
// 28900) and beat 60 (start 30.0, gap; base 140² = 19600) stay at ×1. Draw
// 0.5 (total 48500 ⇒ 24250) picks beat 30. A `-1 === -1` bug would boost
// beat 60 ×20 and pick it at this draw.

{
  const sections = [section('verse', 10, 20)];
  const t = attempt({ attemptIndex: 7, candidateIds: [30, 60], sections, randoms: [0, 0.5] });
  t.run();
  assert.equal(t.events.jumps.length, 1);
  assert.equal(t.events.jumps[0].to.id, 30);
}

// --- No valid candidates within the default shortest jump distance ---------
// Candidate distance 1 is below the default 8-beat Shortest Jump Distance.

{
  const sections = [section('verse', 0, 30)];
  const t = attempt({ attemptIndex: 7, candidateIds: [8], sections, randoms: [0] });
  t.run();
  assert.equal(t.events.jumps.length, 0);
  assert.equal(drawsConsumed(), 1, 'no valid candidates must consume only the gate draw');
}

// --- No-section / malformed-section no-op -----------------------------------

{
  const makeBeats = () => {
    const beats = standardBeats();
    beats[20] = beat(20, 10.0, 0.5, [40]);
    return beats;
  };
  // No usable sections: null, empty, and malformed section arrays all leave
  // the engine in baseline behavior.
  for (const absent of [null, [], [section('bad', 5, 5)], [section('bad', 10, 5)]]) {
    resetDrawCount();
    const { engine, ctx, events } = makeEngine({
      beats: makeBeats(),
      sections: absent,
      randoms: [0, 0],
    });
    engine.play();
    pumpUntil(() => events.jumps.length > 0 || ctx.sources.length >= 96);
    assert.equal(events.jumps.length, 1, `no-op enable for sections=${JSON.stringify(absent)}`);
    assert.equal(drawsConsumed(), 2);
  }
}

// --- User-initiated jumps remain unrestricted -------------------------------

{
  const sections = [section('verse', 10, 20)];
  const beats = standardBeats();

  // jumpToBeat: beat 50 (start 25.0) is not near any section boundary.
  const { engine, events } = makeEngine({ beats, sections, randoms: [] });
  engine.play();
  engine.jumpToBeat(beats[50]);
  assert.equal(events.jumps.length, 1);
  assert.equal(events.jumps[0].to.id, 50);

  // seekToTime: same exemption — the user chose the destination.
  const { engine: e2, events: ev2 } = makeEngine({ beats, sections, randoms: [] });
  e2.play();
  e2.seekToTime(25.3);
  assert.equal(ev2.beats[ev2.beats.length - 1].id, 50);
}

// Keep the silent-buffer helper exercised via a plain sanity check.
assert.equal(silentBuffer(1).duration, 1);

console.log('section-alignment.test.mjs OK');
