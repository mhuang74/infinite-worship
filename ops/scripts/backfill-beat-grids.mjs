/**
 * Admin backfill (CLI): copy SOW's curated `${hash_prefix}/beat_grid.json`
 * into IW's R2 cache at `beat-grids/<content_hash>.json` for every Song
 * imported from the SOW Song Catalog that is missing its IW beat grid.
 *
 * Idempotent: an existing IW grid is never overwritten, and no Song rows,
 * audio, Analysis JSON, or statuses are touched.
 *
 * Usage (from the repository root):
 *   node ops/scripts/backfill-beat-grids.mjs [--apply] [--song <song_id>]... [--json]
 *
 * --apply performs writes (default dry-run). --song filters to the listed
 * imported SOW Songs; unknown IDs are reported and fail the run. --json
 * replaces the human lines on stdout with one JSON object.
 *
 * Required env: DATABASE_URL, R2_BUCKET, SOW_CATALOG_R2_BUCKET, plus the IW
 * `R2_*` (R2_ENDPOINT or R2_ACCOUNT_ID) and `SOW_CATALOG_R2_*` credentials.
 */
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import pg from 'pg';
import {
  iwBeatGridExists,
  iwR2Client,
  putIwBeatGrid,
  readSowBeatGrid,
  sowR2Client,
} from './lib/sowCatalogSync.mjs';

const { Pool } = pg;

const IW_SQL = `
  SELECT song_id, sow_recording_id
    FROM songs
   WHERE source = 'sow' AND sow_recording_id IS NOT NULL`;

const CONTENT_HASH_RE = /^[0-9a-f]{64}$/;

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

function errorMessage(err) {
  return err instanceof Error ? err.message : String(err);
}

/**
 * Test seam: process the selected imported SOW Songs and return
 * `{ report, summary, exitCode }` without closing the pool or clients or
 * printing per-song stdout lines.
 */
export async function runBackfill({
  args,
  iwPool,
  iwS3,
  sowS3,
  iwBucket,
  sowBucket,
}) {
  const report = [];
  const summary = { stale: 0, copied: 0, unchanged: 0, problems: 0, errors: 0 };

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
      return { report, summary, exitCode: 1 };
    }
  }

  for (const row of selected.rows) {
    const contentHash = row.sow_recording_id;
    if (typeof contentHash !== 'string' || !CONTENT_HASH_RE.test(contentHash)) {
      summary.errors++;
      const message = 'invalid sow_recording_id';
      report.push({
        song_id: row.song_id,
        content_hash: contentHash ?? null,
        action: 'error',
        message,
      });
      continue;
    }

    let exists;
    try {
      exists = await iwBeatGridExists(iwS3, iwBucket, contentHash);
    } catch (err) {
      summary.errors++;
      report.push({
        song_id: row.song_id,
        content_hash: contentHash,
        action: 'error',
        message: errorMessage(err),
      });
      continue;
    }
    if (exists) {
      summary.unchanged++;
      report.push({
        song_id: row.song_id,
        content_hash: contentHash,
        action: 'unchanged',
        message: null,
      });
      continue;
    }

    let bytes;
    try {
      bytes = await readSowBeatGrid(sowS3, sowBucket, contentHash.slice(0, 12));
    } catch (err) {
      if (err instanceof Error && err.message === 'missing beat grid') {
        summary.problems++;
        report.push({
          song_id: row.song_id,
          content_hash: contentHash,
          action: 'problem',
          message: 'missing SOW beat grid',
        });
      } else {
        summary.errors++;
        report.push({
          song_id: row.song_id,
          content_hash: contentHash,
          action: 'error',
          message: errorMessage(err),
        });
      }
      continue;
    }

    if (!args.apply) {
      summary.stale++;
      report.push({
        song_id: row.song_id,
        content_hash: contentHash,
        action: 'stale',
        message: null,
      });
      continue;
    }

    try {
      await putIwBeatGrid(iwS3, iwBucket, contentHash, bytes);
      summary.copied++;
      report.push({
        song_id: row.song_id,
        content_hash: contentHash,
        action: 'copied',
        message: null,
      });
    } catch (err) {
      summary.errors++;
      report.push({
        song_id: row.song_id,
        content_hash: contentHash,
        action: 'error',
        message: errorMessage(err),
      });
    }
  }

  return {
    report,
    summary,
    exitCode: args.apply && summary.errors > 0 ? 1 : 0,
  };
}

function formatLine(entry) {
  switch (entry.action) {
    case 'unchanged':
      return `UNCHANGED ${entry.song_id}`;
    case 'stale':
      return `STALE ${entry.song_id} beat-grid`;
    case 'copied':
      return `COPIED ${entry.song_id} beat-grid`;
    case 'problem':
      return `PROBLEM ${entry.song_id} ${entry.message}`;
    case 'error':
      return `ERROR ${entry.song_id} ${entry.message}`;
    default:
      throw new Error(`Unknown action: ${entry.action}`);
  }
}

const isMain =
  typeof process.argv[1] === 'string' &&
  pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;

if (isMain) {
  const args = parseArgs(process.argv.slice(2));
  const env = process.env;
  requireEnv(env, ['DATABASE_URL', 'R2_BUCKET', 'SOW_CATALOG_R2_BUCKET']);

  const iwPool = new Pool({
    connectionString: env.DATABASE_URL,
    ssl: sslFor(env.DATABASE_URL),
    max: 5,
  });
  const iwS3 = iwR2Client(env);
  const sowS3 = sowR2Client(env);

  let result = { report: [], summary: null, exitCode: 0 };
  try {
    result = await runBackfill({
      args,
      iwPool,
      iwS3,
      sowS3,
      iwBucket: env.R2_BUCKET,
      sowBucket: env.SOW_CATALOG_R2_BUCKET,
    });
  } finally {
    await iwPool.end();
    iwS3.destroy();
    sowS3.destroy();
  }

  if (args.json) {
    console.log(
      JSON.stringify(
        { apply: args.apply, songs: result.report, summary: result.summary },
        null,
        2,
      ),
    );
  } else {
    for (const entry of result.report) {
      console.log(formatLine(entry));
    }
    if (args.apply) {
      console.log(
        `Summary: copied=${result.summary.copied} unchanged=${result.summary.unchanged} problems=${result.summary.problems} errors=${result.summary.errors}`,
      );
    } else {
      console.log(
        `Summary: stale=${result.summary.stale} unchanged=${result.summary.unchanged} problems=${result.summary.problems} errors=${result.summary.errors}`,
      );
    }
  }
  process.exitCode = result.exitCode;
}
