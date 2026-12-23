/**
 * Zen pause/jump regression tests (tap-to-pause + click/tap-to-jump).
 *
 * Contract: ZenMode converts a client click/tap point back to the ring tile
 * index LAYOUT_RING placed there via the real TILE_INDEX_AT helper in
 * src/lib/zen/draw.ts. These tests round-trip every tile of real layouts
 * through that conversion — screen-space (x, y) → atan2 → un-rotate by
 * START_ANGLE → normalize → nearest slot — plus the ring-band inner/outer
 * hit boundaries with the ±RING_HIT_FUDGE_PX forgiveness.
 */
import assert from 'node:assert/strict';
import { compileTs } from './harness.mjs';

const drawUrl = compileTs('src/lib/zen/draw.ts');
const {
  LAYOUT_RING,
  TILE_DIAMETER_FOR,
  START_ANGLE,
  TILE_INDEX_AT,
  RING_HIT_FUDGE_PX,
} = await import(drawUrl);

function makeBeat(id) {
  return { id, start: id * 0.5, duration: 0.5, cluster: 0, segment: 0, jump_candidates: [] };
}

for (const n of [4, 37, 200]) {
  const beats = Array.from({ length: n }, (_, i) => makeBeat(i));
  const layout = LAYOUT_RING(beats, { width: 800, height: 600, margin: 32 });
  assert.equal(layout.tiles.length, n);

  for (let i = 0; i < n; i++) {
    const tile = layout.tiles[i];
    // Tap exactly on the tile center → must land back on tile i.
    const hit = TILE_INDEX_AT(layout, tile.x, tile.y);
    assert.equal(hit, i, `tile ${i}/${n}: center tap resolved to ${hit}`);
    // Jitter within the band half-width (finger-scale slop) still resolves.
    const band = TILE_DIAMETER_FOR(n, layout.radius);
    const jitter = Math.min(band / 2, band) * 0.35;
    const hitJitter = TILE_INDEX_AT(layout, tile.x + jitter, tile.y + jitter);
    assert.equal(hitJitter, i, `tile ${i}/${n}: jittered tap resolved to ${hitJitter}`);
  }
}

{ // Cardinal sanity at 4 beats: 12 o'clock → 0, 3 o'clock → 1, 6 o'clock → 2, 9 o'clock → 3.
  const beats = [0, 1, 2, 3].map(makeBeat);
  const layout = LAYOUT_RING(beats, { width: 200, height: 200, margin: 12 });
  const { center, radius } = layout;
  const at = (x, y) => TILE_INDEX_AT(layout, x, y);
  assert.equal(at(center.x, center.y - radius), 0, '12 o-clock is tile 0');
  assert.equal(at(center.x + radius, center.y), 1, '3 o-clock is tile 1');
  assert.equal(at(center.x, center.y + radius), 2, '6 o-clock is tile 2');
  assert.equal(at(center.x - radius, center.y), 3, '9 o-clock is tile 3');
}

{ // Band boundaries: inside inner/outer fudge edges hits; beyond them is a miss.
  const beats = Array.from({ length: 37 }, (_, i) => makeBeat(i));
  const layout = LAYOUT_RING(beats, { width: 800, height: 800, margin: 32 });
  const band = TILE_DIAMETER_FOR(37, layout.radius);
  const bandHalf = band / 2 + RING_HIT_FUDGE_PX;
  const { center } = layout;
  // Straight up (tile 0's direction): inside outer edge → hit; outside → null.
  assert.equal(TILE_INDEX_AT(layout, center.x, center.y - (layout.radius + bandHalf - 0.5)), 0);
  assert.equal(TILE_INDEX_AT(layout, center.x, center.y - (layout.radius + bandHalf + 0.5)), null);
  // Inside inner edge → hit; closer to the center → null.
  assert.equal(TILE_INDEX_AT(layout, center.x, center.y - (layout.radius - bandHalf + 0.5)), 0);
  assert.equal(TILE_INDEX_AT(layout, center.x, center.y - (layout.radius - bandHalf - 0.5)), null);
  // Page center and far corner: outside the band → no jump target.
  assert.equal(TILE_INDEX_AT(layout, center.x, center.y), null);
  assert.equal(TILE_INDEX_AT(layout, 5, 5), null);
}

{ // Empty layout: no tiles → no hit target.
  const beats = [0, 1, 2, 3].map(makeBeat);
  const layout = LAYOUT_RING(beats, { width: 200, height: 200, margin: 12 });
  assert.equal(TILE_INDEX_AT({ ...layout, tiles: [] }, layout.center.x, layout.center.y - layout.radius), null);
}

{ // Wrap-around: tile 0's angle sits at ±π seam — a tap slightly counterclockwise of 12 o'clock must still resolve to 0 (or n-1's direction), never a mirrored index.
  const n = 12;
  const beats = Array.from({ length: n }, (_, i) => makeBeat(i));
  const layout = LAYOUT_RING(beats, { width: 400, height: 400, margin: 24 });
  const slot = (Math.PI * 2) / n;
  const { center, radius } = layout;
  // Epsilon counterclockwise of 12 o'clock: nearest slot is tile 0.
  const eps = slot / 4;
  const x = center.x + Math.cos(START_ANGLE - eps) * radius;
  const y = center.y + Math.sin(START_ANGLE - eps) * radius;
  assert.equal(TILE_INDEX_AT(layout, x, y), 0, 'counterclockwise of 12 o-clock stays tile 0');
  // Just past the midpoint toward tile 1 resolves to tile 1 (the exact
  // half-slot is a Math.round knife-edge — not a contract).
  const x1 = center.x + Math.cos(START_ANGLE + slot / 2 + 1e-6) * radius;
  const y1 = center.y + Math.sin(START_ANGLE + slot / 2 + 1e-6) * radius;
  assert.equal(TILE_INDEX_AT(layout, x1, y1), 1, 'clockwise past the midpoint is tile 1');
}

console.log('pause-jump.test.mjs OK');
