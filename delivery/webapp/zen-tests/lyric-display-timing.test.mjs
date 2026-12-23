/**
 * Zen lyric display timing: line changes snap to the PREVIOUS beat boundary.
 *
 * ZenMode selects the active lyric with `lyricAtBefore(lyrics, beat.start +
 * beat.duration)` — the last line strictly before the beat's exclusive end.
 * A line timestamp falling inside a beat is therefore shown from that beat's
 * start (up to one beat early) rather than delayed until the next beat.
 */
import assert from 'node:assert/strict';
import { beat, line, lyricAt, lyricAtBefore } from './engine-harness.mjs';

/** What ZenMode displays for a beat: the line before the beat's exclusive end. */
function displayedOn(beatStart, beatDuration, lines) {
  return lyricAtBefore(lines, beatStart + beatDuration);
}

// 0.5 s beats (120 BPM), lines at 0.2, 0.7, 1.0, 10.2.
const lines = [line(0.2, 'a'), line(0.7, 'b'), line(1.0, 'c'), line(10.2, 'd')];

// Beat [0.5, 1.0): the 0.7 line is snapped to the 0.5 beat start.
{
  const b = beat(1, 0.5, 0.5);
  assert.equal(displayedOn(b.start, b.duration, lines)?.text, 'b');
  // The old beat.start lookup would have shown the previous line (0.2).
  assert.equal(lyricAt(lines, b.start)?.text, 'a');
}

// Beat [0.0, 0.5): still selects the 0.2 line (no earlier line exists).
{
  const b = beat(0, 0.0, 0.5);
  assert.equal(displayedOn(b.start, b.duration, lines)?.text, 'a');
}

// A line exactly at the next beat start is excluded by the previous beat and
// selected by the beat that starts on it.
{
  const before = beat(1, 0.5, 0.5); // [0.5, 1.0)
  const at = beat(2, 1.0, 0.5); // [1.0, 1.5)
  assert.equal(displayedOn(before.start, before.duration, lines)?.text, 'b');
  assert.equal(displayedOn(at.start, at.duration, lines)?.text, 'c');
}

// A jump landing beat [10.0, 10.5) shows the 10.2 line immediately on landing.
{
  const landing = beat(20, 10.0, 0.5);
  assert.equal(displayedOn(landing.start, landing.duration, lines)?.text, 'd');
  assert.equal(lyricAt(lines, landing.start)?.text, 'c'); // old lookup lagged
}

// A Gap Placeholder (empty text) falling inside the beat wins and renders blank.
{
  const gapLines = [line(0.2, 'a'), line(0.7, ''), line(2.0, 'e')];
  const b = beat(1, 0.5, 0.5);
  const active = displayedOn(b.start, b.duration, gapLines);
  assert.ok(active);
  assert.equal(active.time, 0.7);
  assert.equal(active.text, '');
}

// Before the first line returns null (both empty input and a cutoff at or
// before the first timestamp).
{
  assert.equal(lyricAtBefore([], 0.5), null);
  const solo = [line(0.2, 'a'), line(1.0, 'b')];
  assert.equal(lyricAtBefore(solo, 0.1), null);
  assert.equal(lyricAtBefore(solo, 0.2), null);
}

// Duplicate timestamps: the LAST line at that time wins.
{
  const dupes = [line(0.2, 'first'), line(0.2, 'second'), line(1.0, 'later')];
  assert.equal(lyricAtBefore(dupes, 0.5)?.text, 'second');
  assert.equal(displayedOn(0.0, 0.5, dupes)?.text, 'second');
}

console.log('lyric-display-timing.test.mjs OK');
