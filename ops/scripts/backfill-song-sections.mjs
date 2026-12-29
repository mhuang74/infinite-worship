/**
 * Backfill Song Sections for existing Imported Songs (migration 0004).
 *
 * Selects IW Songs sourced from SOW that still have `sections IS NULL`,
 * fetches the matching SOW `recordings.sections` text, validates it with the
 * same rules as `src/lib/sections.ts` (inlined: an .mjs script cannot import
 * the TS module), and updates only rows still NULL — idempotent, never
 * overwrites. Missing/malformed/empty SOW sections are skipped and left NULL.
 *
 * Requires DATABASE_URL (Infinite Worship) and SOW_CATALOG_DATABASE_URL
 * (read-only SOW catalog role). Run from the repository root:
 *   node ops/scripts/backfill-song-sections.mjs
 */
import pg from 'pg';

const { Pool } = pg;

const iwConnectionString = process.env.DATABASE_URL;
if (!iwConnectionString) {
  throw new Error('Missing required env var: DATABASE_URL');
}
const sowConnectionString = process.env.SOW_CATALOG_DATABASE_URL;
if (!sowConnectionString) {
  throw new Error('Missing required env var: SOW_CATALOG_DATABASE_URL');
}

/** Parse JSON text (or a decoded value) into normalized sections, or null. */
function parseSections(raw) {
  let value = raw;
  if (typeof raw === 'string') {
    try {
      value = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!Array.isArray(value) || value.length === 0) return null;
  const sections = [];
  for (const entry of value) {
    if (typeof entry !== 'object' || entry === null || Array.isArray(entry)) return null;
    const { label, start, end } = entry;
    if (typeof label !== 'string' || label.length === 0) return null;
    if (typeof start !== 'number' || !Number.isFinite(start)) return null;
    if (typeof end !== 'number' || !Number.isFinite(end)) return null;
    sections.push({ label, start, end });
  }
  return sections;
}

const sslFor = (connectionString) =>
  /sslmode=disable/.test(connectionString) ? undefined : { rejectUnauthorized: true };

const iwPool = new Pool({ connectionString: iwConnectionString, ssl: sslFor(iwConnectionString), max: 5 });
const sowPool = new Pool({ connectionString: sowConnectionString, ssl: sslFor(sowConnectionString), max: 5 });

async function main() {
  const pending = await iwPool.query(
    `SELECT song_id, sow_recording_id
       FROM songs
      WHERE source = 'sow' AND sow_recording_id IS NOT NULL AND sections IS NULL`,
  );

  let updated = 0;
  let skipped = 0;

  if (pending.rows.length > 0) {
    const hashes = [...new Set(pending.rows.map((row) => row.sow_recording_id))];
    const source = await sowPool.query(
      `SELECT content_hash, sections
         FROM recordings
        WHERE content_hash = ANY($1::text[])
          AND sections IS NOT NULL`,
      [hashes],
    );
    const sectionsByHash = new Map();
    for (const row of source.rows) {
      const parsed = parseSections(row.sections);
      if (parsed !== null && !sectionsByHash.has(row.content_hash)) {
        sectionsByHash.set(row.content_hash, parsed);
      }
    }

    for (const row of pending.rows) {
      const sections = sectionsByHash.get(row.sow_recording_id);
      if (!sections) {
        skipped++;
        continue;
      }
      const result = await iwPool.query(
        `UPDATE songs
            SET sections = $2::jsonb
          WHERE song_id = $1 AND sections IS NULL`,
        [row.song_id, JSON.stringify(sections)],
      );
      if (result.rowCount > 0) {
        updated++;
      } else {
        skipped++;
      }
    }
  }

  console.log(`Backfill complete: ${updated} updated, ${skipped} skipped.`);
}

try {
  await main();
} finally {
  await Promise.all([iwPool.end(), sowPool.end()]);
}
