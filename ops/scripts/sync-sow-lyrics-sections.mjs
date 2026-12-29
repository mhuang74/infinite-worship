/**
 * Admin sync (CLI, weekly): refresh Lyrics and Song Sections for every Song
 * imported from the SOW Song Catalog when SOW's curated `${hash_prefix}/lyrics.lrc`
 * or `recordings.sections` changed since Import.
 *
 * Copies the LRC bytes into IW's bucket at a bytes-derived key
 * (`media/<song_id>.<sha12>.lrc`), sets `songs.lyrics_url` and
 * `songs.sections`. Audio, Analysis, and Song status are never touched, and
 * old LRC objects are never deleted. Unusable SOW sources (missing lyrics,
 * <2 timestamped lines, invalid sections, missing/uncurated recording) are
 * reported as PROBLEM and leave the Song untouched.
 *
 * Usage (from the repository root):
 *   node ops/scripts/sync-sow-lyrics-sections.mjs [--apply] [--song <song_id>]... [--json]
 *
 * --apply performs writes (default dry-run). --json replaces the human table
 * on stdout with one JSON object; diagnostics go to stderr.
 *
 * Required env: DATABASE_URL, R2_PUBLIC_BASE, R2_BUCKET,
 * SOW_CATALOG_DATABASE_URL, SOW_CATALOG_R2_BUCKET, plus the IW `R2_*`
 * (R2_ENDPOINT or R2_ACCOUNT_ID) and `SOW_CATALOG_R2_*` credentials.
 */
import pg from 'pg';
import {
  iwR2Client,
  lyricsKeyFromUrl,
  lyricsObjectKey,
  lyricsUrlFor,
  parseSongSectionsForSync,
  putIwLyrics,
  readIwLyrics,
  readSowLyrics,
  readSowSections,
  sowR2Client,
  unifiedLrcDiff,
} from './lib/sowCatalogSync.mjs';

const { Pool } = pg;

const IW_SQL = `
  SELECT song_id, sow_recording_id, status, lyrics_url, sections
    FROM songs
   WHERE source = 'sow' AND sow_recording_id IS NOT NULL`;

// Same pick/gating rule as PICK_SQL in src/lib/sowImport.ts, minus the
// BPM/duration gates (existing Songs were already imported). content_hash is
// unique per recording. Sync intentionally does NOT require
// `r.lrc_status = 'completed'`: existing Imported Songs should refresh
// whenever SOW has a valid `${hash_prefix}/lyrics.lrc`, regardless of its
// recorded LRC status. The import/catalog pickers in src/lib/sowImport.ts and
// src/lib/sowCatalog.ts remain unchanged and continue to require
// `lrc_status = 'completed'`.
const SOW_SQL = `
  SELECT DISTINCT ON (s.id)
    r.content_hash, r.hash_prefix, r.sections
  FROM recordings r
  JOIN songs s ON s.id = r.song_id
  WHERE r.content_hash = ANY($1::text[])
    AND s.deleted_at IS NULL
    AND r.deleted_at IS NULL
    AND r.visibility_status IN ('published', 'review')
  ORDER BY s.id,
    (r.visibility_status = 'published') DESC,
    r.imported_at::timestamptz DESC NULLS LAST,
    r.created_at DESC NULLS LAST,
    r.content_hash DESC
`;

function parseArgs(argv) {
  const args = { apply: false, json: false, songIds: [] };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--apply') {
      args.apply = true;
    } else if (arg === '--json') {
      args.json = true;
    } else if (arg === '--song') {
      const value = argv[++i];
      if (!value || value.startsWith('--')) {
        throw new Error('--song requires a song_id argument');
      }
      args.songIds.push(value);
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  args.songIds = [...new Set(args.songIds)];
  return args;
}

function requireEnv(env, names) {
  const missing = names.filter((name) => !env[name]);
  if (missing.length > 0) {
    throw new Error(`Missing required env vars: ${missing.join(', ')}`);
  }
}

const sslFor = (connectionString) =>
  /sslmode=disable/.test(connectionString) ? undefined : { rejectUnauthorized: true };

const args = parseArgs(process.argv.slice(2));
const env = process.env;
requireEnv(env, [
  'DATABASE_URL',
  'R2_PUBLIC_BASE',
  'R2_BUCKET',
  'SOW_CATALOG_DATABASE_URL',
  'SOW_CATALOG_R2_BUCKET',
]);

const iwPool = new Pool({ connectionString: env.DATABASE_URL, ssl: sslFor(env.DATABASE_URL), max: 5 });
const sowPool = new Pool({
  connectionString: env.SOW_CATALOG_DATABASE_URL,
  ssl: sslFor(env.SOW_CATALOG_DATABASE_URL),
  max: 5,
});
const iwS3 = iwR2Client(env);
const sowS3 = sowR2Client(env);

const report = [];
const summary = { stale: 0, updated: 0, unchanged: 0, problems: 0, errors: 0 };

function record(entry, humanLine) {
  report.push(entry);
  if (entry.lyrics_diff !== null) {
    console.error(`LRC DIFF ${entry.song_id}\n${entry.lyrics_diff}\n`);
  }
  if (!args.json && humanLine) console.log(humanLine);
}

async function main() {
  const selected = await iwPool.query(
    args.songIds.length > 0 ? `${IW_SQL} AND song_id = ANY($1)` : IW_SQL,
    args.songIds.length > 0 ? [args.songIds] : [],
  );

  if (args.songIds.length > 0) {
    const found = new Set(selected.rows.map((row) => row.song_id));
    const missing = args.songIds.filter((songId) => !found.has(songId));
    if (missing.length > 0) {
      for (const songId of missing) {
        console.error(`ERROR ${songId} not an imported SOW song`);
      }
      return 1;
    }
  }

  const hashes = [...new Set(selected.rows.map((row) => row.sow_recording_id))];
  const sowByHash = new Map();
  if (hashes.length > 0) {
    const sowResult = await sowPool.query(SOW_SQL, [hashes]);
    for (const row of sowResult.rows) {
      if (!sowByHash.has(row.content_hash)) sowByHash.set(row.content_hash, row);
    }
  }

  for (const row of selected.rows) {
    const sowRow = sowByHash.get(row.sow_recording_id);
    if (!sowRow) {
      summary.problems++;
      const message = 'source missing or no longer curated';
      record(
        {
          song_id: row.song_id,
          action: 'problem',
          lyrics_changed: false,
          lyrics_content_changed: false,
          sections_changed: false,
          lyrics_diff: null,
          message,
        },
        `PROBLEM ${row.song_id} ${message}`,
      );
      continue;
    }

    let lyrics;
    let desiredSections;
    try {
      desiredSections = readSowSections(sowRow.sections);
      lyrics = await readSowLyrics(sowS3, env.SOW_CATALOG_R2_BUCKET, sowRow.hash_prefix);
    } catch (err) {
      summary.problems++;
      const message = err instanceof Error ? err.message : String(err);
      record(
        {
          song_id: row.song_id,
          action: 'problem',
          lyrics_changed: false,
          lyrics_content_changed: false,
          sections_changed: false,
          lyrics_diff: null,
          message,
        },
        `PROBLEM ${row.song_id} ${message}`,
      );
      continue;
    }

    const newLyricsUrl = lyricsUrlFor(env.R2_PUBLIC_BASE, row.song_id, lyrics.sha256);
    const lyricsChanged = newLyricsUrl !== row.lyrics_url;
    const currentSections = parseSongSectionsForSync(row.sections);
    const sectionsChanged = JSON.stringify(desiredSections) !== JSON.stringify(currentSections);

    let lyricsContentChanged = false;
    let lyricsDiff = null;
    if (lyricsChanged) {
      const oldLyricsKey = lyricsKeyFromUrl(env.R2_PUBLIC_BASE, row.lyrics_url);
      const newLyricsKey = lyricsObjectKey(row.song_id, lyrics.sha256);
      let oldText = null;
      let readError = null;
      if (oldLyricsKey) {
        try {
          oldText = await readIwLyrics(iwS3, env.R2_BUCKET, oldLyricsKey);
        } catch (err) {
          readError = err instanceof Error ? err.message : String(err);
        }
      }
      if (readError !== null) {
        lyricsContentChanged = null;
        lyricsDiff = `(previous LRC unavailable: ${readError})`;
      } else if (oldText === null) {
        lyricsContentChanged = true;
        lyricsDiff = unifiedLrcDiff(null, lyrics.text, '(missing)', newLyricsKey);
      } else {
        lyricsDiff = unifiedLrcDiff(oldText, lyrics.text, oldLyricsKey, newLyricsKey);
        lyricsContentChanged = lyricsDiff !== '';
        if (lyricsDiff === '') lyricsDiff = null;
      }
    }

    if (!lyricsChanged && !sectionsChanged) {
      summary.unchanged++;
      record(
        {
          song_id: row.song_id,
          action: 'unchanged',
          lyrics_changed: false,
          lyrics_content_changed: false,
          sections_changed: false,
          lyrics_diff: null,
          message: null,
        },
        `UNCHANGED ${row.song_id}`,
      );
      continue;
    }

    const flags = `lyrics=${lyricsChanged ? 'changed' : 'same'} sections=${sectionsChanged ? 'changed' : 'same'}`;

    if (!args.apply) {
      summary.stale++;
      record(
        {
          song_id: row.song_id,
          action: 'stale',
          lyrics_changed: lyricsChanged,
          lyrics_content_changed: lyricsContentChanged,
          sections_changed: sectionsChanged,
          lyrics_diff: lyricsDiff,
          message: null,
        },
        `STALE ${row.song_id} ${flags}`,
      );
      continue;
    }

    try {
      if (lyricsChanged) {
        await putIwLyrics(iwS3, env.R2_BUCKET, row.song_id, lyrics);
      }
      await iwPool.query(
        `UPDATE songs
            SET lyrics_url = $2, sections = $3::jsonb
          WHERE song_id = $1 AND source = 'sow'`,
        [row.song_id, newLyricsUrl, JSON.stringify(desiredSections)],
      );
      summary.updated++;
      record(
        {
          song_id: row.song_id,
          action: 'updated',
          lyrics_changed: lyricsChanged,
          lyrics_content_changed: lyricsContentChanged,
          sections_changed: sectionsChanged,
          lyrics_diff: lyricsDiff,
          message: null,
        },
        `UPDATED ${row.song_id} ${flags}`,
      );
    } catch (err) {
      summary.errors++;
      const message = err instanceof Error ? err.message : String(err);
      record(
        {
          song_id: row.song_id,
          action: 'error',
          lyrics_changed: false,
          lyrics_content_changed: false,
          sections_changed: false,
          lyrics_diff: null,
          message,
        },
        `ERROR ${row.song_id} ${message}`,
      );
    }
  }

  if (args.json) {
    console.log(JSON.stringify({ apply: args.apply, songs: report, summary }, null, 2));
  } else if (args.apply) {
    console.log(
      `Summary: updated=${summary.updated} unchanged=${summary.unchanged} problems=${summary.problems} errors=${summary.errors}`,
    );
  } else {
    console.log(`Summary: stale=${summary.stale} unchanged=${summary.unchanged} problems=${summary.problems}`);
  }

  return args.apply && summary.errors > 0 ? 1 : 0;
}

let exitCode = 0;
try {
  exitCode = await main();
} finally {
  await Promise.all([iwPool.end(), sowPool.end()]);
  iwS3.destroy();
  sowS3.destroy();
}
process.exitCode = exitCode;
