/**
 * Shared SOW Catalog read/copy/validate helpers for the weekly admin sync
 * CLI (`scripts/sync-sow-lyrics-sections.mjs`). Plain Node ESM (`.mjs`) so
 * the CLI can import it directly without a TypeScript build step — the same
 * reason `scripts/backfill-song-sections.mjs` inlines its parser.
 *
 * Validity rules MUST mirror the client/server modules:
 * - `parseLrcForSync` mirrors `src/lib/lrc.ts` `parseLrc` (`lines.length < 2`
 *   → unusable).
 * - `parseSongSectionsForSync` mirrors `src/lib/sections.ts` `parseSongSections`.
 */
import { createHash } from 'node:crypto';
import {
  S3Client,
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from '@aws-sdk/client-s3';

/** One `[mm:ss.xx]` or `[mm:ss.xxx]` timestamp tag (mirrors lrc.ts TIME_RE). */
const TIME_RE = /^(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?$/;

/** Metadata tags (mirrors lrc.ts METADATA_TAG_RE). */
const METADATA_TAG_RE = /^(ti|ar|al|by|offset|length|re|ve):.*$/i;

/**
 * True when LRC text is usable for sync: ≥2 timestamped lines, ignoring
 * metadata tags. Multi-timestamp lines count once per timestamp; blank text
 * lines (Gap Placeholders) still count. Mirrors `parseLrc` validity in
 * `src/lib/lrc.ts`.
 */
export function parseLrcForSync(text) {
  let count = 0;
  for (const raw of text.split(/\r\n|\n|\r/)) {
    const trimmed = raw.trim();
    if (trimmed === '') continue;
    let rest = trimmed;
    let stamps = 0;
    for (;;) {
      const match = /^\[([^\]]*)\](.*)$/.exec(rest);
      if (!match) break;
      const tag = match[1];
      if (TIME_RE.test(tag)) {
        stamps += 1;
        rest = match[2];
      } else if (METADATA_TAG_RE.test(tag)) {
        rest = match[2];
      } else {
        break;
      }
    }
    count += stamps;
  }
  return count >= 2;
}

/**
 * Normalize a raw SOW `recordings.sections` text value or a decoded value
 * into `SongSection[]`, or null when unusable. Mirrors `parseSongSections`
 * in `src/lib/sections.ts`.
 */
export function parseSongSectionsForSync(raw) {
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

/** Bytes-derived IW lyrics object key: `media/<song_id>.<sha12>.lrc`. */
export function lyricsObjectKey(songId, lrcSha256) {
  return `media/${songId}.${lrcSha256.slice(0, 12)}.lrc`;
}

/** Public URL of the bytes-derived IW lyrics object. */
export function lyricsUrlFor(publicBase, songId, lrcSha256) {
  return `${publicBase.replace(/\/+$/, '')}/${lyricsObjectKey(songId, lrcSha256)}`;
}

function missingEnv(env, names) {
  const missing = names.filter((name) => !env[name]);
  if (missing.length > 0) {
    throw new Error(`Missing required env vars: ${missing.join(', ')}`);
  }
}

/** IW R2 client from `R2_ENDPOINT` (or `R2_ACCOUNT_ID`) + `R2_*` creds. */
export function iwR2Client(env = process.env) {
  const endpoint =
    env.R2_ENDPOINT || (env.R2_ACCOUNT_ID ? `https://${env.R2_ACCOUNT_ID}.r2.cloudflarestorage.com` : undefined);
  const missing = ['R2_ACCESS_KEY_ID', 'R2_SECRET_ACCESS_KEY'].filter((name) => !env[name]);
  if (!endpoint) missing.unshift('R2_ENDPOINT (or R2_ACCOUNT_ID)');
  if (missing.length > 0) {
    throw new Error(`Missing required R2 env vars: ${missing.join(', ')}`);
  }
  return new S3Client({
    region: 'auto',
    endpoint,
    credentials: {
      accessKeyId: env.R2_ACCESS_KEY_ID,
      secretAccessKey: env.R2_SECRET_ACCESS_KEY,
    },
    forcePathStyle: true,
  });
}

/** SOW catalog R2 read client from `SOW_CATALOG_R2_*`. */
export function sowR2Client(env = process.env) {
  missingEnv(env, [
    'SOW_CATALOG_R2_ENDPOINT_URL',
    'SOW_CATALOG_R2_ACCESS_KEY_ID',
    'SOW_CATALOG_R2_SECRET_ACCESS_KEY',
  ]);
  return new S3Client({
    region: 'auto',
    endpoint: env.SOW_CATALOG_R2_ENDPOINT_URL,
    credentials: {
      accessKeyId: env.SOW_CATALOG_R2_ACCESS_KEY_ID,
      secretAccessKey: env.SOW_CATALOG_R2_SECRET_ACCESS_KEY,
    },
    forcePathStyle: true,
  });
}

function isMissingKey(err) {
  return (
    err?.name === 'NoSuchKey' ||
    err?.Code === 'NoSuchKey' ||
    err?.$metadata?.httpStatusCode === 404 ||
    err?.statusCode === 404
  );
}

/**
 * Read SOW's curated `${hashPrefix}/lyrics.lrc` and validate it. Returns
 * `{ text, sha256 }`; throws Error('missing lyrics') on NoSuchKey/404,
 * Error('lyrics have fewer than two timestamped lines') when invalid, and
 * propagates any other R2 error.
 */
export async function readSowLyrics(s3, bucket, hashPrefix) {
  let text;
  try {
    const obj = await s3.send(new GetObjectCommand({ Bucket: bucket, Key: `${hashPrefix}/lyrics.lrc` }));
    text = obj.Body ? await obj.Body.transformToString('utf-8') : '';
  } catch (err) {
    if (isMissingKey(err)) throw new Error('missing lyrics');
    throw err;
  }
  if (!parseLrcForSync(text)) {
    throw new Error('lyrics have fewer than two timestamped lines');
  }
  const sha256 = createHash('sha256').update(text, 'utf8').digest('hex');
  return { text, sha256 };
}

/** Validate SOW raw sections; throws Error('missing or invalid song sections'). */
export function readSowSections(sectionsRaw) {
  const sections = parseSongSectionsForSync(sectionsRaw);
  if (sections === null) {
    throw new Error('missing or invalid song sections');
  }
  return sections;
}

/** Write the LRC bytes into IW's bucket at the bytes-derived key. */
export async function putIwLyrics(s3, bucket, songId, lyrics) {
  await s3.send(
    new PutObjectCommand({
      Bucket: bucket,
      Key: lyricsObjectKey(songId, lyrics.sha256),
      Body: lyrics.text,
      ContentType: 'text/plain; charset=utf-8',
    }),
  );
}

/** Hash-derived IW beat-grid object key: `beat-grids/<content_hash>.json`. */
export function beatGridObjectKey(contentHash) {
  return `beat-grids/${contentHash}.json`;
}

/**
 * True when IW already has `beat-grids/<content_hash>.json`; false for
 * NoSuchKey/404, propagating any other R2 error.
 */
export async function iwBeatGridExists(s3, bucket, contentHash) {
  try {
    await s3.send(
      new HeadObjectCommand({ Bucket: bucket, Key: beatGridObjectKey(contentHash) }),
    );
    return true;
  } catch (err) {
    if (isMissingKey(err)) return false;
    throw err;
  }
}

/**
 * Read SOW's curated `${hashPrefix}/beat_grid.json` as raw bytes. Throws
 * Error('missing beat grid') on NoSuchKey/404 and propagates other R2 errors.
 * JSON validity is intentionally left to the Worker (madmom fallback).
 */
export async function readSowBeatGrid(s3, bucket, hashPrefix) {
  try {
    const obj = await s3.send(
      new GetObjectCommand({ Bucket: bucket, Key: `${hashPrefix}/beat_grid.json` }),
    );
    if (!obj.Body) throw new Error('missing beat grid');
    return await obj.Body.transformToByteArray();
  } catch (err) {
    if (isMissingKey(err)) throw new Error('missing beat grid');
    throw err;
  }
}

/** Write beat-grid bytes into IW's bucket at `beat-grids/<content_hash>.json`. */
export async function putIwBeatGrid(s3, bucket, contentHash, bytes) {
  await s3.send(
    new PutObjectCommand({
      Bucket: bucket,
      Key: beatGridObjectKey(contentHash),
      Body: bytes,
      ContentType: 'application/json',
    }),
  );
}
