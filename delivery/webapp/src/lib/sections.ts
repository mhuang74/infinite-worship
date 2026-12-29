import type { SongSection } from './types';

/**
 * Song Sections (Song Section preference): a Song's timed labelled sections on its
 * ORIGINAL recording timeline, copied from SOW at Import (and refreshed by
 * the admin sync). Client/server-safe: no Node or server-only imports.
 *
 * Keep `parseSongSections`' normalization identical to
 * `parseSongSectionsForSync` in `ops/scripts/lib/sowCatalogSync.mjs` (the Node-side
 * mirror used by the weekly sync CLI — a `.mjs` script cannot import this TS).
 */

/**
 * Normalize a raw SOW `recordings.sections` text value or an already-decoded
 * IW `songs.sections` jsonb value into `SongSection[]`, or null when unusable.
 *
 * Accepts either a JSON string or a decoded value. Returns null for parse
 * failures on strings, non-arrays, empty arrays, or any entry that is not a
 * plain object with a non-empty string `label` and finite numeric `start`/`end`.
 * Entries are returned normalized and in their original order: touching,
 * overlapping sections and gaps are allowed; ranges need not cover the song.
 */
export function parseSongSections(raw: unknown): SongSection[] | null {
  let value: unknown = raw;
  if (typeof raw === 'string') {
    try {
      value = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!Array.isArray(value) || value.length === 0) {
    return null;
  }
  const sections: SongSection[] = [];
  for (const entry of value) {
    if (typeof entry !== 'object' || entry === null || Array.isArray(entry)) {
      return null;
    }
    const { label, start, end } = entry as Record<string, unknown>;
    if (typeof label !== 'string' || label.length === 0) {
      return null;
    }
    if (typeof start !== 'number' || !Number.isFinite(start)) {
      return null;
    }
    if (typeof end !== 'number' || !Number.isFinite(end)) {
      return null;
    }
    sections.push({ label, start, end });
  }
  return sections;
}

/**
 * The Song Section sounding at `sourceTime` (seconds on the original
 * recording timeline): the first section whose `[start, end)` contains it in
 * array order, or null in a gap / outside every section. Label verbatim.
 */
export function sectionAt(sections: SongSection[], sourceTime: number): SongSection | null {
  for (const section of sections) {
    if (sourceTime >= section.start && sourceTime < section.end) {
      return section;
    }
  }
  return null;
}

/**
 * The Section Type of a Song Section label: lowercase, with every character
 * that is not a Unicode letter or number removed (so spaces, hyphens,
 * underscores and punctuation disappear: `pre-chorus` = `Pre Chorus` =
 * `pre_chorus` → `prechorus`), and trailing digits stripped (`Verse 1` →
 * `verse`, `chorus (2)` → `chorus`). If stripping trailing digits leaves an
 * empty string, the folded label is returned (`1` stays `1`). `prechorus`
 * remains distinct from `chorus`. Pure; client/server-safe.
 */
// Built via the RegExp constructor so the ES5 TS target accepts the
// Unicode-property escape (modern runtimes support it; the literal `/u` form
// is rejected by TS1501 under this tsconfig's `target: es5`).
const NON_ALPHANUMERIC = new RegExp('[^\\p{L}\\p{N}]+', 'gu');
const TRAILING_DIGITS = /\d+$/;

export function sectionType(label: string): string {
  const folded = label.toLowerCase().replace(NON_ALPHANUMERIC, '');
  return folded.replace(TRAILING_DIGITS, '') || folded;
}
