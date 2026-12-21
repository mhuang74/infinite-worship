/**
 * Song Section preference jump simulation report (v2).
 *
 * Simulates 10 minutes of playback of every playable Imported Song
 * (`songs.source = 'sow' AND songs.status = 'ready'`) in two randomized arms:
 *
 * - Baseline: lyric alignment only (engine built without Song Sections).
 * - Song Section preference: automatic jumps remain lyric-aligned; each
 *   landing candidate's selection weight is multiplied ×20 when it stays in
 *   the same Song Section occurrence, ×5 when it lands in a different Song
 *   Section of the same normalized Section Type, and ×1 otherwise.
 *
 * Each arm runs 25 paired seeded trials per Song. The real `src/lib/audio.ts`
 * `AudioEngine` is transpiled with the in-repo TypeScript compiler and driven
 * by a fake audio clock / timer loop (same semantics as
 * `zen-tests/engine-harness.mjs`).
 *
 * Compares the new run with the previous report at
 * `docs/reports/song-section-mode-simulation.json` (required; the script fails
 * before writing output if it is missing or malformed) and writes new v2
 * files: `docs/reports/song-section-mode-simulation-v2.json` and `.html`. The
 * previous report files are left untouched.
 *
 * Requires DATABASE_URL (Infinite Worship) and `ffmpeg` on PATH (used to
 * measure the leading-silence offset δ from each Song's real audio). Run from
 * application/frontend:
 *   node --env-file=<path-to-.env.local> scripts/simulate-song-section-mode.mjs
 */
import { createRequire } from 'node:module';
import { spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import pg from 'pg';

const { Pool } = pg;

const TRIALS = 25;
const PLAYBACK_MS = 600_000;
const SAMPLE_RATE = 44_100;
const T95_DF24 = 2.0639;
const SEED_BASE = 20261221;

const scriptDir = path.dirname(fileURLToPath(import.meta.url)); // application/frontend/scripts
const frontend = path.dirname(scriptDir);
const repoRoot = path.resolve(frontend, '..', '..');
const reportsDir = path.join(repoRoot, 'docs', 'reports');

const log = console.log.bind(console);
const warn = console.warn.bind(console);

async function main() {
  const connectionString = process.env.DATABASE_URL;
  if (!connectionString) {
    throw new Error('Missing required env var: DATABASE_URL');
  }

  const pool = new Pool({
    connectionString,
    ssl: /sslmode=disable/.test(connectionString) ? undefined : { rejectUnauthorized: true },
    max: 5,
  });

  process.env.NODE_ENV = 'production';

  const tempDir = mkdtempSync(path.join(tmpdir(), 'iw-sim-'));
  try {
    installFakeEnvironment();
    const {
      AudioEngine,
      estimateLeadingSilenceOffset,
      parseLrc,
      parseSongSections,
      sectionAt,
      sectionType,
      buildLyricAlignment,
      isLyricEntryClean,
      isLyricExitClean,
    } = await importModules(loadModules(tempDir));
    const previousReport = loadPreviousReport();

    const rows = await querySongs(pool);
    const candidates = [];
    const excluded = [];
    for (const row of rows) {
      if (row.status !== 'ready') {
        excluded.push({
          song_id: row.song_id,
          title: row.title,
          status: row.status,
          reason: row.failure_reason ? `status=${row.status}: ${row.failure_reason}` : `status=${row.status}`,
        });
        continue;
      }
      if (!row.audio_url || !row.analysis_url) {
        excluded.push({
          song_id: row.song_id,
          title: row.title,
          status: row.status,
          reason: 'missing audio_url or analysis_url',
        });
        continue;
      }
      const sections = parseSongSections(row.sections);
      if (!sections || sections.length === 0) {
        excluded.push({
          song_id: row.song_id,
          title: row.title,
          status: row.status,
          reason: 'no usable Song Sections',
        });
        continue;
      }
      candidates.push({ row, sections });
    }

    if (candidates.length === 0) {
      throw new Error('No candidate Songs to simulate');
    }

    log(`Simulating ${candidates.length} Song(s); ${excluded.length} excluded.`);

    const results = [];
    for (let songIndex = 0; songIndex < candidates.length; songIndex++) {
      const { row, sections } = candidates[songIndex];
      log(`[${songIndex + 1}/${candidates.length}] ${row.title} (${row.song_id})`);

      const analysis = await fetchAnalysis(row.analysis_url);
      const lyrics = await fetchLyrics(row.lyrics_url, parseLrc);
      const deltaSec = await measureLeadingSilenceOffset(row.audio_url, estimateLeadingSilenceOffset);
      const engineBuffer = bufferWithExactOffset(deltaSec);
      const measured = estimateLeadingSilenceOffset(engineBuffer);
      if (!(Math.abs(measured - deltaSec) < 1e-9)) {
        throw new Error(
          `Leading-silence round-trip mismatch for ${row.song_id}: expected ${deltaSec}, got ${measured}`,
        );
      }

      const baselineTrials = [];
      const sectionModeTrials = [];
      const sectionModeRelations = { sameSection: [], sameType: [], other: [] };
      for (let trial = 0; trial < TRIALS; trial++) {
        const seed = SEED_BASE + songIndex * 100 + trial;
        const baselineResult = runTrial({
          AudioEngine,
          ctxFactory: () => new FakeAudioContext(),
          engineBuffer,
          analysis,
          lyrics,
          sections,
          sectionMode: false,
          seed,
          deltaSec,
          sectionAt,
          sectionType,
        });
        baselineTrials.push(baselineResult.total);
        const sectionResult = runTrial({
          AudioEngine,
          ctxFactory: () => new FakeAudioContext(),
          engineBuffer,
          analysis,
          lyrics,
          sections,
          sectionMode: true,
          seed,
          deltaSec,
          sectionAt,
          sectionType,
        });
        sectionModeTrials.push(sectionResult.total);
        sectionModeRelations.sameSection.push(sectionResult.sameSection);
        sectionModeRelations.sameType.push(sectionResult.sameType);
        sectionModeRelations.other.push(sectionResult.other);
      }

      const baseline = describe(baselineTrials);
      const sectionMode = describe(sectionModeTrials);
      const sectionModeRelationSummary = summarizeRelations(sectionModeRelations, sectionMode.mean);
      const deltaMean = sectionMode.mean - baseline.mean;
      const percentChange = baseline.mean === 0 ? null : (deltaMean / baseline.mean) * 100;
      const candidateProfile = {
        duration: row.duration,
        ...computeCandidateProfile({
          beats: analysis.segments,
          lyrics,
          sections,
          deltaSec,
          buildLyricAlignment,
          isLyricEntryClean,
          isLyricExitClean,
          sectionAt,
          sectionType,
        }),
      };

      results.push({
        song_id: row.song_id,
        title: row.title,
        duration: row.duration,
        sectionCount: sections.length,
        lyricLineCount: lyrics ? lyrics.length : null,
        leadingSilenceOffsetSec: deltaSec,
        baselineTrials,
        sectionModeTrials,
        baseline,
        sectionMode,
        sectionModeRelations,
        sectionModeRelationSummary,
        deltaMean,
        percentChange,
        candidateProfile,
      });
      log(
        `  baseline mean ${baseline.mean.toFixed(2)} vs section-preference mean ${sectionMode.mean.toFixed(2)}` +
          ` (delta ${deltaMean.toFixed(2)}, ${percentChange === null ? 'n/a' : `${percentChange.toFixed(1)}%`})` +
          ` · relations same-section ${sectionModeRelationSummary.sameSection.mean.toFixed(2)},` +
          ` same-type ${sectionModeRelationSummary.sameType.mean.toFixed(2)},` +
          ` other ${sectionModeRelationSummary.other.mean.toFixed(2)}`,
      );
    }

    const aggregateBaseline = results.reduce((sum, s) => sum + s.baseline.mean, 0) / results.length;
    const aggregateSection = results.reduce((sum, s) => sum + s.sectionMode.mean, 0) / results.length;
    const aggregateDelta = aggregateSection - aggregateBaseline;
    const aggregatePercent =
      aggregateBaseline === 0 ? null : (aggregateDelta / aggregateBaseline) * 100;
    const aggregateRelationSummary = summarizeRelationClassMeans(
      results.map((s) => s.sectionModeRelationSummary.sameSection.mean),
      results.map((s) => s.sectionModeRelationSummary.sameType.mean),
      results.map((s) => s.sectionModeRelationSummary.other.mean),
      aggregateSection,
    );
    const comparison = buildComparison(previousReport, results, aggregateBaseline, aggregateSection);

    const report = {
      generatedAt: new Date().toISOString(),
      method: {
        trialsPerSongPerMode: TRIALS,
        playbackSeconds: PLAYBACK_MS / 1000,
        baseline: 'lyric-aligned only (engine built without Song Sections)',
        sectionMode:
          'Song Section preference (lyric-aligned exits/entries; section-preferred weights)',
        sectionPreferenceWeights: { sameSection: 20, sameType: 5, other: 1 },
        sectionTypeNormalization:
          'lowercase; strip non-letter/number characters; strip trailing digits; fallback to stripped label if empty',
        relationDefinition: {
          sameSection: 'from and to beats in the same Song Section occurrence',
          sameType: 'different Song Section occurrences with equal sectionType(label)',
          other: 'outside sections or different types',
        },
        plot:
          'Single SVG timeline chart, all Songs as lanes, x = Song position (seconds); cumulative candidate edges normalized to each Song potential total; series: potential edges, baseline lyric-aligned eligible edges, Song Section preference eligible edges split into same-section/same-type/other; section bands colored by Section Type',
        seedFormula: '20261221 + songIndex * 100 + trial',
        prng: 'mulberry32',
        countedEvent: 'onJump with count > 0',
      },
      songs: results,
      excluded,
      aggregate: {
        baselineMean: aggregateBaseline,
        sectionModeMean: aggregateSection,
        deltaMean: aggregateDelta,
        percentChange: aggregatePercent,
        sectionModeRelationSummary: aggregateRelationSummary,
      },
      comparison,
    };

    mkdirSync(reportsDir, { recursive: true });
    writeFileSync(
      path.join(reportsDir, 'song-section-mode-simulation-v2.json'),
      `${JSON.stringify(report, null, 2)}\n`,
    );
    writeFileSync(
      path.join(reportsDir, 'song-section-mode-simulation-v2.html'),
      renderHtml(report),
    );
    log(`Wrote ${path.join('docs', 'reports', 'song-section-mode-simulation-v2.json')} and .html`);
  } finally {
    rmSync(tempDir, { recursive: true, force: true });
    await pool.end();
  }
}

// --- module loading through the in-repo TypeScript compiler -----------------

function loadModules(tempDir) {
  const require = createRequire(import.meta.url);
  const ts = require(path.join(frontend, 'node_modules', 'typescript'));
  const options = {
    module: ts.ModuleKind.CommonJS,
    target: ts.ScriptTarget.ES2021,
    esModuleInterop: true,
  };
  const transpile = (srcRel, outName) => {
    const source = readFileSync(path.join(frontend, srcRel), 'utf8');
    const out = ts.transpileModule(source, { compilerOptions: options });
    const file = path.join(tempDir, outName);
    writeFileSync(file, out.outputText);
    return pathToFileURL(file).href;
  };
  transpile('src/lib/types.ts', 'types.js');
  const audioUrl = transpile('src/lib/audio.ts', 'audio.js');
  const lrcUrl = transpile('src/lib/lrc.ts', 'lrc.js');
  const sectionsUrl = transpile('src/lib/sections.ts', 'sections.js');
  return {
    audioUrl,
    lrcUrl,
    sectionsUrl,
  };
}

async function importModules({ audioUrl, lrcUrl, sectionsUrl }) {
  const audioMod = await import(audioUrl);
  const lrcMod = await import(lrcUrl);
  const sectionsMod = await import(sectionsUrl);
  return {
    AudioEngine: audioMod.AudioEngine,
    estimateLeadingSilenceOffset: audioMod.estimateLeadingSilenceOffset,
    buildLyricAlignment: audioMod.buildLyricAlignment,
    isLyricEntryClean: audioMod.isLyricEntryClean,
    isLyricExitClean: audioMod.isLyricExitClean,
    parseLrc: lrcMod.parseLrc,
    parseSongSections: sectionsMod.parseSongSections,
    sectionAt: sectionsMod.sectionAt,
    sectionType: sectionsMod.sectionType,
  };
}

// --- previous report + candidate pool profile -------------------------------

function loadPreviousReport() {
  const previousPath = path.join(reportsDir, 'song-section-mode-simulation.json');
  let raw;
  try {
    raw = readFileSync(previousPath, 'utf8');
  } catch (err) {
    throw new Error(
      `Previous report cannot be read at ${previousPath}: ${err instanceof Error ? err.message : err}`,
    );
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch (err) {
    throw new Error(
      `Previous report is not valid JSON at ${previousPath}: ${err instanceof Error ? err.message : err}`,
    );
  }
  if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.songs)) {
    throw new Error(`Previous report at ${previousPath} is malformed: expected a songs array`);
  }
  return parsed;
}

function classifySectionRelation(validSections, fromTime, toTime, sectionAt, sectionType) {
  const fromSection = sectionAt(validSections, fromTime);
  const toSection = sectionAt(validSections, toTime);
  if (fromSection && toSection) {
    if (validSections.indexOf(fromSection) === validSections.indexOf(toSection)) {
      return 'sameSection';
    }
    const fromType = sectionType(fromSection.label);
    if (fromType !== '' && fromType === sectionType(toSection.label)) {
      return 'sameType';
    }
  }
  return 'other';
}

function computeCandidateProfile({
  beats,
  lyrics,
  sections,
  deltaSec,
  buildLyricAlignment,
  isLyricEntryClean,
  isLyricExitClean,
  sectionAt,
  sectionType,
}) {
  const validSections = sections.filter(
    (s) => Number.isFinite(s.start) && Number.isFinite(s.end) && s.end > s.start,
  );
  const beatById = new Map();
  beats.forEach((b, i) => {
    if (!beatById.has(b.id)) beatById.set(b.id, { beat: b, index: i });
  });
  const alignment = buildLyricAlignment(lyrics, beats, deltaSec);
  const points = [];
  const totals = {
    potential: 0,
    baselineEligible: 0,
    sectionModeEligible: 0,
    sameSection: 0,
    sameType: 0,
    other: 0,
  };
  for (let i = 0; i < beats.length; i++) {
    const b = beats[i];
    const candidateIds = b.jump_candidates ?? [];
    if (candidateIds.length === 0) continue;
    const exitClean = alignment === null || isLyricExitClean(alignment, b.start + b.duration);
    let potential = 0;
    let baselineEligible = 0;
    let sameSection = 0;
    let sameType = 0;
    let other = 0;
    for (const beatId of candidateIds) {
      const resolved = beatById.get(beatId);
      if (!resolved) continue;
      potential++;
      const candidate = resolved.beat;
      if (Math.abs(resolved.index - i) < 16) continue;
      // Both arms apply the lyric exit/entry gates: the baseline arm has no
      // Song Sections, while the preference arm adds section weighting over
      // the same lyric-clean candidates.
      const entryClean = alignment === null || isLyricEntryClean(alignment, candidate.start);
      if (!exitClean || !entryClean) continue;
      const relation = classifySectionRelation(
        validSections,
        b.start + deltaSec,
        candidate.start + deltaSec,
        sectionAt,
        sectionType,
      );
      baselineEligible++;
      if (relation === 'sameSection') sameSection++;
      else if (relation === 'sameType') sameType++;
      else other++;
    }
    if (potential > 0) {
      points.push({ t: b.start, potential, baselineEligible, sameSection, sameType, other });
    }
  }
  points.sort((a, b) => a.t - b.t);
  for (const p of points) {
    totals.potential += p.potential;
    totals.baselineEligible += p.baselineEligible;
    totals.sameSection += p.sameSection;
    totals.sameType += p.sameType;
    totals.other += p.other;
  }
  totals.sectionModeEligible = totals.sameSection + totals.sameType + totals.other;
  return {
    sections: validSections.map((s) => ({
      label: s.label,
      type: sectionType(s.label),
      start: s.start,
      end: s.end,
    })),
    points,
    totals,
  };
}

function summarizeRelations(relations, totalMean) {
  const avg = (values) =>
    values.length === 0 ? 0 : values.reduce((acc, v) => acc + v, 0) / values.length;
  const summarize = (values) => {
    const mean = avg(values);
    return { mean, percent: totalMean === 0 ? 0 : (mean / totalMean) * 100 };
  };
  return {
    sameSection: summarize(relations.sameSection),
    sameType: summarize(relations.sameType),
    other: summarize(relations.other),
  };
}

function summarizeRelationClassMeans(sameSectionMeans, sameTypeMeans, otherMeans, totalMean) {
  const avg = (values) =>
    values.length === 0 ? 0 : values.reduce((acc, v) => acc + v, 0) / values.length;
  const summarize = (values) => {
    const mean = avg(values);
    return { mean, percent: totalMean === 0 ? 0 : (mean / totalMean) * 100 };
  };
  return {
    sameSection: summarize(sameSectionMeans),
    sameType: summarize(sameTypeMeans),
    other: summarize(otherMeans),
  };
}

function buildComparison(previousReport, results, aggregateBaseline, aggregateSection) {
  const previousSongs = Array.isArray(previousReport.songs) ? previousReport.songs : [];
  const previousById = new Map(previousSongs.map((song) => [song.song_id, song]));
  const songs = results.map((song) => {
    const previous = previousById.get(song.song_id);
    const previousBaselineMean =
      previous && previous.baseline && typeof previous.baseline.mean === 'number'
        ? previous.baseline.mean
        : null;
    const previousSectionModeMean =
      previous && previous.sectionMode && typeof previous.sectionMode.mean === 'number'
        ? previous.sectionMode.mean
        : null;
    const previousSectionModeCi95 =
      previous &&
      previous.sectionMode &&
      Array.isArray(previous.sectionMode.ci95) &&
      previous.sectionMode.ci95.length === 2
        ? previous.sectionMode.ci95
        : null;
    const deltaMean =
      previousSectionModeMean === null ? null : song.sectionMode.mean - previousSectionModeMean;
    const percentChange =
      previousSectionModeMean === null || previousSectionModeMean === 0
        ? null
        : (deltaMean / previousSectionModeMean) * 100;
    return {
      song_id: song.song_id,
      title: song.title,
      previousBaselineMean,
      previousSectionModeMean,
      previousSectionModeCi95,
      newBaselineMean: song.baseline.mean,
      newSectionModeMean: song.sectionMode.mean,
      deltaMean,
      percentChange,
    };
  });
  const previousAggregate =
    previousReport.aggregate && typeof previousReport.aggregate === 'object'
      ? previousReport.aggregate
      : {};
  const previousBaselineMean =
    typeof previousAggregate.baselineMean === 'number' ? previousAggregate.baselineMean : null;
  const previousSectionModeMean =
    typeof previousAggregate.sectionModeMean === 'number'
      ? previousAggregate.sectionModeMean
      : null;
  const deltaMean =
    previousSectionModeMean === null ? null : aggregateSection - previousSectionModeMean;
  const percentChange =
    previousSectionModeMean === null || previousSectionModeMean === 0
      ? null
      : (deltaMean / previousSectionModeMean) * 100;
  return {
    previousReport: 'docs/reports/song-section-mode-simulation.json',
    aggregate: {
      previousGeneratedAt:
        typeof previousReport.generatedAt === 'string' ? previousReport.generatedAt : null,
      previousBaselineMean,
      previousSectionModeMean,
      newBaselineMean: aggregateBaseline,
      newSectionModeMean: aggregateSection,
      deltaMean,
      percentChange,
    },
    songs,
  };
}

// --- fake clock / window / AudioContext -------------------------------------

let nowMs = 0;
const timers = new Map(); // handle -> { fn, at }
let nextHandle = 1;
let fakeEnvInstalled = false;

function installFakeEnvironment() {
  if (fakeEnvInstalled) return;
  fakeEnvInstalled = true;

  globalThis.window = {
    setTimeout(fn, ms = 0) {
      const handle = nextHandle++;
      timers.set(handle, { fn, at: nowMs + ms });
      return handle;
    },
  };

  const nativeClearTimeout = globalThis.clearTimeout;
  globalThis.clearTimeout = (handle) => {
    if (timers.delete(handle)) return;
    nativeClearTimeout?.(handle);
  };
}

function advanceOneTimer() {
  let bestHandle = -1;
  let best = null;
  for (const [h, t] of timers) {
    if (!best || t.at < best.at) {
      best = t;
      bestHandle = h;
    }
  }
  if (!best) return false;
  timers.delete(bestHandle);
  nowMs = Math.max(nowMs, best.at);
  best.fn();
  return true;
}

class FakeAudioContext {
  constructor() {
    this.destination = {};
  }

  get currentTime() {
    return nowMs / 1000;
  }

  createGain() {
    return {
      gain: {
        value: 1,
        setValueAtTime() {},
        exponentialRampToValueAtTime() {},
        linearRampToValueAtTime() {},
      },
      connect() {},
      disconnect() {},
    };
  }

  createBufferSource() {
    return {
      buffer: null,
      connect() {},
      start() {},
    };
  }
}

// --- deterministic PRNG ------------------------------------------------------

function mulberry32(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// --- exact-δ engine buffer ---------------------------------------------------

function bufferWithExactOffset(deltaSec, sampleRate = 44_100) {
  const frame = 1024;
  const hop = 512;
  const f = Math.round((deltaSec * sampleRate) / hop);
  const firstNonZero = f * hop + frame - 1;
  const length = Math.max(firstNonZero + 1, 1);
  const data = new Float32Array(length);
  data.fill(0.9, firstNonZero);
  return { sampleRate, duration: length / sampleRate, length, getChannelData: () => data };
}

// --- database and media ------------------------------------------------------

async function querySongs(pool) {
  const result = await pool.query(
    `SELECT song_id, title, duration, status, audio_url, analysis_url, lyrics_url,
            failure_reason, sections
       FROM songs
      WHERE source = 'sow'
      ORDER BY title`,
  );
  return result.rows;
}

async function fetchAnalysis(url) {
  const res = await fetch(url);
  if (!res.ok) {
    throw new Error(`Analysis fetch failed for ${url}: ${res.status} ${res.statusText}`);
  }
  let analysis;
  try {
    analysis = await res.json();
  } catch (err) {
    throw new Error(`Malformed Analysis JSON at ${url}: ${err instanceof Error ? err.message : err}`);
  }
  if (!analysis || !Array.isArray(analysis.segments) || analysis.segments.length === 0) {
    throw new Error(`Analysis at ${url} has no segments`);
  }
  return analysis;
}

async function fetchLyrics(url, parseLrc) {
  if (!url) return null;
  let res;
  try {
    res = await fetch(url);
  } catch (err) {
    warn(`LRC fetch failed for ${url}; continuing without lyrics: ${err instanceof Error ? err.message : err}`);
    return null;
  }
  if (!res.ok) {
    warn(`LRC fetch failed (${res.status}) for ${url}; continuing without lyrics`);
    return null;
  }
  const text = await res.text();
  try {
    return parseLrc(text);
  } catch (err) {
    warn(`LRC parse failed for ${url}; continuing without lyrics: ${err instanceof Error ? err.message : err}`);
    return null;
  }
}

function decodeAudio(audioUrl) {
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn('ffmpeg', ['-v', 'error', '-i', audioUrl, '-ac', '1', '-ar', String(SAMPLE_RATE), '-f', 'f32le', 'pipe:1']);
    } catch (err) {
      reject(new Error(`Failed to spawn ffmpeg: ${err instanceof Error ? err.message : err}`));
      return;
    }
    const chunks = [];
    let stderr = '';
    child.stdout.on('data', (chunk) => chunks.push(chunk));
    child.stderr.on('data', (chunk) => {
      stderr += chunk.toString();
    });
    child.on('error', (err) => {
      reject(new Error(`ffmpeg failed to run: ${err.message}`));
    });
    child.on('close', (code) => {
      if (code !== 0) {
        reject(new Error(`ffmpeg exited with code ${code} for ${audioUrl}: ${stderr.trim()}`));
        return;
      }
      const bytes = Buffer.concat(chunks);
      if (bytes.length === 0) {
        reject(new Error(`ffmpeg produced no audio for ${audioUrl}`));
        return;
      }
      const aligned = bytes.subarray(0, bytes.length - (bytes.length % 4));
      const ab = new ArrayBuffer(aligned.length);
      new Uint8Array(ab).set(aligned);
      resolve(new Float32Array(ab));
    });
  });
}

async function measureLeadingSilenceOffset(audioUrl, estimateLeadingSilenceOffset) {
  const samples = await decodeAudio(audioUrl);
  const buffer = {
    sampleRate: SAMPLE_RATE,
    duration: samples.length / SAMPLE_RATE,
    length: samples.length,
    getChannelData: () => samples,
  };
  return estimateLeadingSilenceOffset(buffer);
}

// --- trials -------------------------------------------------------------------

function runTrial({
  AudioEngine,
  engineBuffer,
  analysis,
  lyrics,
  sections,
  sectionMode,
  seed,
  deltaSec,
  sectionAt,
  sectionType,
}) {
  nowMs = 0;
  timers.clear();
  nextHandle = 1;
  Math.random = mulberry32(seed);

  const validSections = sections.filter(
    (s) => Number.isFinite(s.start) && Number.isFinite(s.end) && s.end > s.start,
  );
  const origLog = console.log;
  console.log = () => {};
  try {
    const ctx = new FakeAudioContext();
    let total = 0;
    let sameSection = 0;
    let sameType = 0;
    let other = 0;
    const engine = new AudioEngine(
      ctx,
      engineBuffer,
      analysis.segments,
      () => {},
      (jump) => {
        if (jump.count > 0) {
          total++;
          const relation = classifySectionRelation(
            validSections,
            jump.from.start + deltaSec,
            jump.to.start + deltaSec,
            sectionAt,
            sectionType,
          );
          if (relation === 'sameSection') sameSection++;
          else if (relation === 'sameType') sameType++;
          else other++;
        }
      },
      undefined,
      lyrics,
      sectionMode ? sections : null,
    );
    engine.play();

    let steps = 0;
    while (nowMs < PLAYBACK_MS) {
      if (!advanceOneTimer()) {
        throw new Error('No timer pending before playback window ended');
      }
      steps++;
      if (steps > 1_000_000) {
        throw new Error('Timer step cap exceeded');
      }
    }
    return { total, sameSection, sameType, other };
  } finally {
    console.log = origLog;
  }
}

// --- statistics ---------------------------------------------------------------

function describe(trials) {
  const sorted = [...trials].sort((a, b) => a - b);
  const n = sorted.length;
  const mean = sorted.reduce((a, b) => a + b, 0) / n;
  const median = n % 2 ? sorted[(n - 1) / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
  const variance = sorted.reduce((acc, v) => acc + (v - mean) ** 2, 0) / (n - 1);
  const stddev = Math.sqrt(variance);
  const half = T95_DF24 * stddev / Math.sqrt(n);
  return {
    mean,
    median,
    min: sorted[0],
    max: sorted[n - 1],
    stddev,
    ci95: [mean - half, mean + half],
  };
}

// --- HTML rendering -----------------------------------------------------------

function escapeHtml(value) {
  return String(value)
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

function isFiniteNumber(value) {
  return value !== null && value !== undefined && Number.isFinite(Number(value));
}

function fmt1(value) {
  if (!isFiniteNumber(value)) return 'n/a';
  return Number(value).toFixed(1);
}

function fmtSigned(value) {
  if (!isFiniteNumber(value)) return 'n/a';
  const n = Number(value);
  const s = n.toFixed(1);
  return n > 0 ? `+${s}` : s;
}

function fmtPercent(value) {
  if (!isFiniteNumber(value)) return 'n/a';
  const n = Number(value);
  const s = n.toFixed(1);
  return n > 0 ? `+${s}%` : `${s}%`;
}

function fmtPct(value) {
  if (!isFiniteNumber(value)) return 'n/a';
  return `${Number(value).toFixed(1)}%`;
}

function fmtMean(value) {
  if (!isFiniteNumber(value)) return '—';
  return fmt1(value);
}

function fmtCi(mean, ci) {
  if (
    !isFiniteNumber(mean) ||
    !Array.isArray(ci) ||
    ci.length < 2 ||
    !isFiniteNumber(ci[0]) ||
    !isFiniteNumber(ci[1])
  ) {
    return '—';
  }
  return `${fmt1(mean)} [${fmt1(ci[0])}, ${fmt1(ci[1])}]`;
}

function fmtChange(delta, percent) {
  if (!isFiniteNumber(delta)) return 'n/a';
  return `${fmtSigned(delta)} (${fmtPercent(percent)})`;
}

const SECTION_TYPE_COLORS = {
  verse: '#ef4444',
  chorus: '#22c55e',
  prechorus: '#f59e0b', // normalized `pre-chorus`
  bridge: '#3b82f6',
  interlude: '#a855f7',
  freeworship: '#14b8a6',
  coda: '#ec4899',
};

const UNKNOWN_TYPE_PALETTE = [
  '#64748b',
  '#8b5cf6',
  '#0ea5e9',
  '#84cc16',
  '#f97316',
  '#d946ef',
  '#78716c',
  '#06b6d4',
];

const CHART_SERIES_COLORS = {
  potential: '#374151',
  baseline: '#f97316',
  sameSection: '#2563eb',
  sameType: '#38bdf8',
  other: '#9ca3af',
};

function fmtCoord(value) {
  return Number.isFinite(value) ? value.toFixed(1) : '0.0';
}

function buildSectionTypeColorMap(songs) {
  const presentTypes = new Set();
  for (const song of songs) {
    for (const section of song.candidateProfile?.sections ?? []) {
      presentTypes.add(section.type);
    }
  }
  const colorMap = { ...SECTION_TYPE_COLORS };
  const unknownTypes = [...presentTypes].filter((type) => !(type in SECTION_TYPE_COLORS)).sort();
  unknownTypes.forEach((type, i) => {
    colorMap[type] = UNKNOWN_TYPE_PALETTE[i % UNKNOWN_TYPE_PALETTE.length];
  });
  const orderedPresentTypes = [
    ...Object.keys(SECTION_TYPE_COLORS).filter((type) => presentTypes.has(type)),
    ...unknownTypes,
  ];
  return { colorMap, orderedPresentTypes };
}

function buildStepVertices(points, duration, increment) {
  const verts = [[0, 0]];
  let cum = 0;
  for (const point of points) {
    const x = Math.min(Math.max(point.t, 0), duration);
    const prev = verts[verts.length - 1];
    if (x > prev[0]) verts.push([x, cum]);
    const delta = increment(point);
    if (delta !== 0) {
      cum += delta;
      verts.push([x, cum]);
    }
  }
  const last = verts[verts.length - 1];
  if (last[0] < duration) verts.push([duration, cum]);
  return { verts, total: cum };
}

function stepLinePath(verts, xOf, yOf) {
  return verts
    .map(([x, count], i) => `${i === 0 ? 'M' : 'L'} ${fmtCoord(xOf(x))} ${fmtCoord(yOf(count))}`)
    .join(' ');
}

function stepAreaPath(upperVerts, lowerVerts, xOf, yOf) {
  const upper = stepLinePath(upperVerts, xOf, yOf);
  const lower = [...lowerVerts]
    .reverse()
    .map(([x, count]) => `L ${fmtCoord(xOf(x))} ${fmtCoord(yOf(count))}`)
    .join(' ');
  return `${upper} ${lower} Z`;
}

function renderCandidateChart(report) {
  const songs = report.songs;
  const { colorMap, orderedPresentTypes } = buildSectionTypeColorMap(songs);
  const durations = songs.map((song) => {
    const raw = song.candidateProfile?.duration ?? song.duration;
    return isFiniteNumber(raw) && Number(raw) > 0 ? Number(raw) : 0;
  });
  const maxDuration = Math.max(1, ...durations);
  const plotLeft = 270;
  const plotWidth = 680;
  const rightPad = 20;
  const svgWidth = plotLeft + plotWidth + rightPad;
  const lanesTop = 42;
  const laneHeight = 76;
  const bandHeight = 10;
  const bandOffset = 6;
  const plotTopOffset = 22;
  const plotHeight = 44;
  const svgHeight = lanesTop + songs.length * laneHeight + 18;

  const xOf = (seconds) => {
    const clamped = Math.min(Math.max(seconds, 0), maxDuration);
    return plotLeft + (clamped / maxDuration) * plotWidth;
  };

  const sectionLegendItems = orderedPresentTypes.map((type) => {
    const label = type === '' ? '(unnamed)' : type;
    const color = colorMap[type] ?? '#94a3b8';
    return `<span class="legend-item"><span class="swatch" style="background:${escapeHtml(color)}"></span>${escapeHtml(label)}</span>`;
  });
  const sectionLegendHtml = `  <div class="legend section-type-legend" aria-label="Section type legend">
    <strong>Section types:</strong>
    ${sectionLegendItems.join('\n    ')}
  </div>`;

  const poolTotals = {
    potential: 0,
    baselineEligible: 0,
    sameSection: 0,
    sameType: 0,
    other: 0,
  };
  for (const song of songs) {
    const totals = song.candidateProfile?.totals;
    if (!totals) continue;
    poolTotals.potential += totals.potential || 0;
    poolTotals.baselineEligible += totals.baselineEligible || 0;
    poolTotals.sameSection += totals.sameSection || 0;
    poolTotals.sameType += totals.sameType || 0;
    poolTotals.other += totals.other || 0;
  }
  const poolPct = (value) =>
    poolTotals.potential === 0 ? 0 : (value / poolTotals.potential) * 100;
  const sectionModePoolPct = poolPct(
    poolTotals.sameSection + poolTotals.sameType + poolTotals.other,
  );
  const seriesLegendHtml = `  <div class="legend series-legend" aria-label="Series legend">
    <strong>Series (% of potential):</strong>
    <span class="legend-item"><span class="line-swatch dashed" style="border-top-color:${CHART_SERIES_COLORS.potential}"></span>Potential jump-candidate edges (${escapeHtml(String(poolTotals.potential))} edges, 100%)</span>
    <span class="legend-item"><span class="line-swatch" style="border-top-color:${CHART_SERIES_COLORS.baseline}"></span>Baseline lyric-aligned eligible (${fmtPct(poolPct(poolTotals.baselineEligible))})</span>
    <span class="legend-item"><span class="area-swatch" style="background:${CHART_SERIES_COLORS.sameSection};opacity:0.55"></span>Section preference same-section (${fmtPct(poolPct(poolTotals.sameSection))})</span>
    <span class="legend-item"><span class="area-swatch" style="background:${CHART_SERIES_COLORS.sameType};opacity:0.65"></span>Section preference same-type (${fmtPct(poolPct(poolTotals.sameType))})</span>
    <span class="legend-item"><span class="area-swatch" style="background:${CHART_SERIES_COLORS.other};opacity:0.65"></span>Section preference other (${fmtPct(poolPct(poolTotals.other))})</span>
    <span class="legend-item">Section preference eligible total: <strong>${fmtPct(sectionModePoolPct)}</strong></span>
  </div>`;

  const svgParts = [];
  svgParts.push(
    `<svg role="img" aria-label="Jump candidate pool vs Song duration: cumulative candidate edges as a percentage of each Song's total potential edges, with Song Section bands colored by Section Type" viewBox="0 0 ${svgWidth} ${svgHeight}" width="${svgWidth}" height="${svgHeight}">`,
  );
  svgParts.push('  <title>Jump candidate pool vs Song duration</title>');

  const tickInterval = 60;
  const tickValues = [];
  for (let t = 0; t <= maxDuration; t += tickInterval) tickValues.push(t);
  const lastTick = tickValues[tickValues.length - 1];
  if (maxDuration - lastTick > 15) tickValues.push(maxDuration);
  svgParts.push(
    `  <text x="${plotLeft}" y="14" font-size="12" fill="#555">Song position (seconds)</text>`,
  );
  for (const tick of tickValues) {
    const x = xOf(tick);
    const label = Number.isInteger(tick) ? String(tick) : fmt1(tick);
    svgParts.push(
      `  <line x1="${fmtCoord(x)}" y1="34" x2="${fmtCoord(x)}" y2="${svgHeight - 6}" stroke="#e5e7eb" stroke-width="1" />`,
    );
    svgParts.push(
      `  <text x="${fmtCoord(x)}" y="30" font-size="10" fill="#555" text-anchor="middle">${escapeHtml(label)}</text>`,
    );
  }

  const laneMarkup = [];
  songs.forEach((song, laneIndex) => {
    const profile = song.candidateProfile;
    const duration = durations[laneIndex];
    const laneTop = lanesTop + laneIndex * laneHeight;
    const bandY = laneTop + bandOffset;
    const plotTop = laneTop + plotTopOffset;
    const plotBottom = plotTop + plotHeight;
    const totals = profile?.totals ?? {
      potential: 0,
      baselineEligible: 0,
      sectionModeEligible: 0,
      sameSection: 0,
      sameType: 0,
      other: 0,
    };
    const potentialTotal = totals.potential || 0;
    const lyricPct = potentialTotal === 0 ? 0 : (totals.baselineEligible / potentialTotal) * 100;
    const sectionPct =
      potentialTotal === 0 ? 0 : (totals.sectionModeEligible / potentialTotal) * 100;
    const laneLabelSummary = `potential ${totals.potential} · lyric ${fmtPct(lyricPct)} · section ${fmtPct(sectionPct)}`;
    const title = escapeHtml(song.title);

    const parts = [];
    parts.push(`  <g class="song-lane" data-song-id="${escapeHtml(song.song_id)}">`);
    parts.push(
      `    <text x="8" y="${fmtCoord(laneTop + 27)}" font-size="11" font-weight="600" fill="#1a1a1a"><title>${title}</title>${title}</text>`,
    );
    parts.push(
      `    <text x="8" y="${fmtCoord(laneTop + 42)}" font-size="10" fill="#555">${escapeHtml(laneLabelSummary)}</text>`,
    );
    parts.push(
      `    <line x1="${plotLeft}" y1="${fmtCoord(plotBottom)}" x2="${fmtCoord(plotLeft + plotWidth)}" y2="${fmtCoord(plotBottom)}" stroke="#e5e7eb" stroke-width="1" />`,
    );

    for (const section of profile?.sections ?? []) {
      if (!isFiniteNumber(section.start) || !isFiniteNumber(section.end)) continue;
      const start = Math.max(0, Number(section.start));
      const end = Math.min(duration, Number(section.end));
      if (!(end > start)) continue;
      const x = xOf(start);
      const width = xOf(end) - x;
      const color = colorMap[section.type] ?? '#94a3b8';
      parts.push(
        `    <rect x="${fmtCoord(x)}" y="${fmtCoord(bandY)}" width="${fmtCoord(width)}" height="${bandHeight}" rx="1" fill="${color}"><title>${escapeHtml(section.label)} (${fmt1(section.start)}–${fmt1(section.end)} s)</title></rect>`,
      );
    }

    if (potentialTotal > 0 && duration > 0) {
      const points = Array.isArray(profile.points) ? profile.points : [];
      const yOf = (count) => {
        const fraction = Math.min(Math.max(count / potentialTotal, 0), 1);
        return plotBottom - fraction * plotHeight;
      };
      const sameSectionUp = buildStepVertices(points, duration, (p) => p.sameSection);
      const sameTypeUp = buildStepVertices(
        points,
        duration,
        (p) => p.sameSection + p.sameType,
      );
      const otherUp = buildStepVertices(
        points,
        duration,
        (p) => p.sameSection + p.sameType + p.other,
      );
      const zeroVerts = [
        [0, 0],
        [duration, 0],
      ];
      parts.push(
        `    <path d="${stepAreaPath(sameSectionUp.verts, zeroVerts, xOf, yOf)}" fill="${CHART_SERIES_COLORS.sameSection}" fill-opacity="0.5" stroke="none" />`,
      );
      parts.push(
        `    <path d="${stepAreaPath(sameTypeUp.verts, sameSectionUp.verts, xOf, yOf)}" fill="${CHART_SERIES_COLORS.sameType}" fill-opacity="0.6" stroke="none" />`,
      );
      parts.push(
        `    <path d="${stepAreaPath(otherUp.verts, sameTypeUp.verts, xOf, yOf)}" fill="${CHART_SERIES_COLORS.other}" fill-opacity="0.6" stroke="none" />`,
      );
      const baselineVerts = buildStepVertices(points, duration, (p) => p.baselineEligible);
      parts.push(
        `    <path d="${stepLinePath(baselineVerts.verts, xOf, yOf)}" fill="none" stroke="${CHART_SERIES_COLORS.baseline}" stroke-width="1.8" />`,
      );
      const potentialVerts = buildStepVertices(points, duration, (p) => p.potential);
      parts.push(
        `    <path d="${stepLinePath(potentialVerts.verts, xOf, yOf)}" fill="none" stroke="${CHART_SERIES_COLORS.potential}" stroke-width="1.5" stroke-dasharray="4 3" />`,
      );
    }

    parts.push('  </g>');
    laneMarkup.push(parts.join('\n'));
  });
  svgParts.push(...laneMarkup);
  svgParts.push('</svg>');

  return { svg: svgParts.join('\n'), sectionLegendHtml, seriesLegendHtml };
}

function renderHtml(report) {
  const generated = escapeHtml(report.generatedAt);
  const songCount = report.songs.length;
  const agg = report.aggregate;
  const relAgg = agg.sectionModeRelationSummary ?? {
    sameSection: { mean: 0, percent: 0 },
    sameType: { mean: 0, percent: 0 },
    other: { mean: 0, percent: 0 },
  };
  const comparison = report.comparison ?? {
    previousReport: 'docs/reports/song-section-mode-simulation.json',
    aggregate: {},
    songs: [],
  };
  const cmpAgg = comparison.aggregate ?? {};
  const comparisonBySongId = new Map((comparison.songs ?? []).map((c) => [c.song_id, c]));
  const chart = renderCandidateChart(report);

  const rows = report.songs
    .map((s) => {
      const title = escapeHtml(s.title);
      const duration =
        s.duration === null || s.duration === undefined ? '—' : fmt1(Number(s.duration));
      const lyricLines =
        s.lyricLineCount === null || s.lyricLineCount === undefined
          ? '0'
          : String(s.lyricLineCount);
      return `        <tr>
          <td>${title}</td>
          <td class="num">${duration}</td>
          <td class="num">${s.sectionCount}</td>
          <td class="num">${lyricLines}</td>
          <td class="num">${fmtCi(s.baseline.mean, s.baseline.ci95)}</td>
          <td class="num">${fmtCi(s.sectionMode.mean, s.sectionMode.ci95)}</td>
          <td class="num">${fmtChange(s.deltaMean, s.percentChange)}</td>
        </tr>`;
    })
    .join('\n');

  const comparisonRows = report.songs
    .map((s) => {
      const c = comparisonBySongId.get(s.song_id) ?? {};
      return `        <tr>
          <td>${escapeHtml(s.title)}</td>
          <td class="num">${fmtCi(c.previousSectionModeMean, c.previousSectionModeCi95)}</td>
          <td class="num">${fmtCi(s.sectionMode.mean, s.sectionMode.ci95)}</td>
          <td class="num">${fmtChange(c.deltaMean, c.percentChange)}</td>
        </tr>`;
    })
    .join('\n');

  const relationRows = report.songs
    .map((s) => {
      const rel = s.sectionModeRelationSummary;
      const cell = (r) => `${fmt1(r.mean)} (${fmt1(r.percent)}%)`;
      return `        <tr>
          <td>${escapeHtml(s.title)}</td>
          <td class="num">${cell(rel.sameSection)}</td>
          <td class="num">${cell(rel.sameType)}</td>
          <td class="num">${cell(rel.other)}</td>
          <td class="num">${fmt1(s.sectionMode.mean)}</td>
        </tr>`;
    })
    .join('\n');
  const aggregateRelationRow = `        <tr>
          <td>Aggregate</td>
          <td class="num">${fmt1(relAgg.sameSection.mean)} (${fmt1(relAgg.sameSection.percent)}%)</td>
          <td class="num">${fmt1(relAgg.sameType.mean)} (${fmt1(relAgg.sameType.percent)}%)</td>
          <td class="num">${fmt1(relAgg.other.mean)} (${fmt1(relAgg.other.percent)}%)</td>
          <td class="num">${fmt1(agg.sectionModeMean)}</td>
        </tr>`;

  const baselineDelta =
    isFiniteNumber(cmpAgg.previousBaselineMean) && isFiniteNumber(cmpAgg.newBaselineMean)
      ? Number(cmpAgg.newBaselineMean) - Number(cmpAgg.previousBaselineMean)
      : null;
  const baselineChangePct =
    baselineDelta === null || Number(cmpAgg.previousBaselineMean) === 0
      ? null
      : (baselineDelta / Number(cmpAgg.previousBaselineMean)) * 100;
  const aggregateComparisonRows = `        <tr>
          <td>Baseline mean jumps per 10 minutes</td>
          <td class="num">${fmtMean(cmpAgg.previousBaselineMean)}</td>
          <td class="num">${fmtMean(cmpAgg.newBaselineMean)}</td>
          <td class="num">${fmtChange(baselineDelta, baselineChangePct)}</td>
        </tr>
        <tr>
          <td>Section preference mean jumps per 10 minutes</td>
          <td class="num">${fmtMean(cmpAgg.previousSectionModeMean)}</td>
          <td class="num">${fmtMean(cmpAgg.newSectionModeMean)}</td>
          <td class="num">${fmtChange(cmpAgg.deltaMean, cmpAgg.percentChange)}</td>
        </tr>`;

  const excludedRows = report.excluded
    .map(
      (e) => `        <tr>
          <td>${escapeHtml(e.title)}</td>
          <td>${escapeHtml(e.status)}</td>
          <td>${escapeHtml(e.reason)}</td>
        </tr>`,
    )
    .join('\n');

  const excludedSection =
    excludedRows.length > 0
      ? `  <h2>Excluded imported Songs</h2>
  <div class="table-wrap">
    <table>
      <thead>
        <tr><th>Song</th><th>Status</th><th>Reason</th></tr>
      </thead>
      <tbody>
${excludedRows}
      </tbody>
    </table>
  </div>`
      : `  <h2>Excluded imported Songs</h2>
  <p>None.</p>`;

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Song Section preference — Simulated Jumps Report (v2)</title>
  <style>
    :root { color-scheme: light; }
    body {
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
      max-width: 1100px;
      margin: 0 auto;
      padding: 24px 16px 48px;
      line-height: 1.5;
      color: #1a1a1a;
    }
    h1 { font-size: 1.6rem; margin-bottom: 4px; }
    h2 { font-size: 1.2rem; margin-top: 32px; }
    h3 { font-size: 1.02rem; margin-top: 20px; margin-bottom: 4px; }
    .meta { color: #555; font-size: 0.9rem; }
    .table-wrap { overflow-x: auto; }
    .chart-wrap { overflow-x: auto; margin-top: 12px; }
    .chart-wrap svg { display: block; }
    table { border-collapse: collapse; width: 100%; margin-top: 12px; font-variant-numeric: tabular-nums; }
    th, td { border: 1px solid #ccc; padding: 6px 10px; text-align: left; vertical-align: top; }
    th { background: #f2f2f2; font-weight: 600; }
    td.num, th.num { text-align: right; white-space: nowrap; }
    .summary { margin-top: 16px; font-size: 1rem; }
    .caption { color: #555; font-size: 0.85rem; margin-top: 8px; }
    .legend { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; margin-top: 12px; font-size: 0.85rem; color: #333; }
    .legend-item { display: inline-flex; align-items: center; gap: 6px; }
    .swatch { display: inline-block; width: 12px; height: 12px; border-radius: 2px; vertical-align: middle; }
    .line-swatch { display: inline-block; width: 20px; height: 0; border-top: 2px solid #374151; vertical-align: middle; }
    .line-swatch.dashed { border-top-style: dashed; }
    .area-swatch { display: inline-block; width: 16px; height: 10px; border-radius: 2px; vertical-align: middle; }
    .method ol { padding-left: 20px; }
    code { background: #f2f2f2; padding: 1px 4px; border-radius: 3px; }
  </style>
</head>
<body>
  <h1>Song Section preference — Simulated Jumps Report (v2)</h1>
  <p class="meta">Generated ${generated} · ${songCount} simulated Song${songCount === 1 ? '' : 's'} · ${report.method.trialsPerSongPerMode} trials per arm · ${report.method.playbackSeconds / 60}-minute playback window</p>

  <p>Scope: ${songCount} ready Imported Song${songCount === 1 ? '' : 's'} simulated; ${report.excluded.length} failed or unusable Imported Song${report.excluded.length === 1 ? '' : 's'} listed as excluded below. Baseline is lyric alignment only (the engine built without Song Sections). Song Section preference keeps automatic jumps lyric-aligned and weights each lyric-clean landing candidate ×20 when it stays in the same Song Section, ×5 when it lands in a different Song Section of the same Section Type, and ×1 otherwise. This report compares the new run with <code>${escapeHtml(comparison.previousReport)}</code>.</p>

  <p class="summary">
    Aggregate expected jumps per 10 minutes: baseline <strong>${fmt1(agg.baselineMean)}</strong>, previous Song Section Mode <strong>${fmtMean(cmpAgg.previousSectionModeMean)}</strong>, new Song Section preference <strong>${fmt1(agg.sectionModeMean)}</strong> — change new vs baseline <strong>${fmtSigned(agg.deltaMean)}</strong> (${fmtPercent(agg.percentChange)}), new vs previous <strong>${fmtSigned(cmpAgg.deltaMean)}</strong> (${fmtPercent(cmpAgg.percentChange)}). Jump relation mix (new Song Section preference): same-section <strong>${fmtPct(relAgg.sameSection.percent)}</strong>, same-type <strong>${fmtPct(relAgg.sameType.percent)}</strong>, other <strong>${fmtPct(relAgg.other.percent)}</strong>.
  </p>

  <h2>Jump candidate pool vs Song duration</h2>
${chart.sectionLegendHtml}
${chart.seriesLegendHtml}
  <div class="chart-wrap">
${chart.svg}
  </div>
  <p class="caption">Y = cumulative candidate edges as % of each Song's total potential edges (0% at lane bottom, 100% at lane top); Section preference classes are weights, not exclusions. Section bands sit at the top of each lane and are colored by normalized Section Type; each Song's lane width equals its duration on the shared seconds axis.</p>
  <p>Note: Song Section preference classes are <strong>weights, not exclusions</strong>: every eligible edge remains selectable; the section weights only change roulette odds. Both arms apply the same lyric leave/entry gates — the baseline arm is simply the engine built without Song Sections.</p>

  <h2>Comparison with previous run</h2>
  <p class="meta">Previous run: <code>${escapeHtml(comparison.previousReport)}</code>${cmpAgg.previousGeneratedAt ? ` (generated ${escapeHtml(cmpAgg.previousGeneratedAt)})` : ''}.</p>
  <h3>Aggregate comparison</h3>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Metric</th>
          <th class="num">Previous run</th>
          <th class="num">New run</th>
          <th class="num">Change</th>
        </tr>
      </thead>
      <tbody>
${aggregateComparisonRows}
      </tbody>
    </table>
  </div>
  <h3>Per-song comparison</h3>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Song</th>
          <th class="num">Previous Section Mode mean (95% CI)</th>
          <th class="num">New Song Section preference mean (95% CI)</th>
          <th class="num">Change vs previous</th>
        </tr>
      </thead>
      <tbody>
${comparisonRows}
      </tbody>
    </table>
  </div>

  <h2>Per-Song results (new run)</h2>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Song</th>
          <th class="num">Duration (s)</th>
          <th class="num">Sections</th>
          <th class="num">Lyric lines</th>
          <th class="num">Baseline mean (95% CI)</th>
          <th class="num">New Song Section preference mean (95% CI)</th>
          <th class="num">Change vs baseline</th>
        </tr>
      </thead>
      <tbody>
${rows}
      </tbody>
    </table>
  </div>

  <h2>Song Section preference jump relations (new run)</h2>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Song</th>
          <th class="num">Same section mean (%)</th>
          <th class="num">Same type mean (%)</th>
          <th class="num">Other mean (%)</th>
          <th class="num">Total mean</th>
        </tr>
      </thead>
      <tbody>
${relationRows}
${aggregateRelationRow}
      </tbody>
    </table>
  </div>

${excludedSection}

  <h2>Methodology</h2>
  <div class="method">
    <ol>
      <li>The real <code>src/lib/audio.ts</code> <code>AudioEngine</code> is transpiled with the in-repo TypeScript compiler and executed against a fake audio clock (timer-driven <code>currentTime</code>) and a stub <code>AudioContext</code>.</li>
      <li>Each arm runs ${report.method.trialsPerSongPerMode} seeded <code>mulberry32</code> trials per Song with paired seeds (seed = ${escapeHtml(report.method.seedFormula)}), identically shared between baseline and Song Section preference arms.</li>
      <li>Each trial simulates ${report.method.playbackSeconds} seconds of playback (${report.method.playbackSeconds / 60} minutes) on the audio clock.</li>
      <li>Jump count is the number of <code>onJump</code> events with <code>count &gt; 0</code>; the end-of-array crossfade wrap and <code>restart()</code>'s <code>count: 0</code> reset are not jumps.</li>
      <li>Song Section preference rule: automatic jumps remain lyric-aligned (an unclean exit is suppressed before the roulette and an unclean landing candidate is filtered out). Each lyric-clean landing candidate's selection weight is the existing earlier-beat weight (<code>beats.length − candidateIndex</code>) multiplied by ${report.method.sectionPreferenceWeights.sameSection} for the same Song Section occurrence, ${report.method.sectionPreferenceWeights.sameType} for a different Song Section with an equal normalized Section Type, and ${report.method.sectionPreferenceWeights.other} otherwise. Relation definitions: same-section = ${escapeHtml(report.method.relationDefinition.sameSection)}; same-type = ${escapeHtml(report.method.relationDefinition.sameType)}; other = ${escapeHtml(report.method.relationDefinition.other)}.</li>
      <li>Section Type normalization: ${escapeHtml(report.method.sectionTypeNormalization)}.</li>
      <li>Candidate pool chart: computed without random draws from each Analysis JSON's <code>jump_candidates</code>. Potential = all resolved candidate edges; eligible edges = those ≥16 beats away that pass the lyric exit/entry gates (both arms apply the same gates); Song Section preference classes split eligible edges into same-section/same-type/other. Section preference classes are weights, not exclusions: only the ≥16-beat distance filter and the lyric gates remove edges from the potential pool.</li>
      <li>Leading-silence offset δ is measured from each Song's real audio via <code>ffmpeg</code> and fed to the engine through an exact-δ synthetic buffer so the engine's own <code>estimateLeadingSilenceOffset</code> reproduces the same δ.</li>
      <li>Statistics are computed over the ${report.method.trialsPerSongPerMode} trials per Song per arm: mean (expected jumps), median, min, max, sample standard deviation (n − 1), and 95% confidence interval using t<sub>24</sub> (2.0639). Percent change is relative to the baseline mean in the per-Song results table, and relative to the previous run's Section Mode mean in the comparison; <code>n/a</code> when the denominator is 0 or previous data is absent.</li>
      <li>Previous-report comparison source: <code>${escapeHtml(comparison.previousReport)}</code>${cmpAgg.previousGeneratedAt ? ` (generated ${escapeHtml(cmpAgg.previousGeneratedAt)})` : ''}, matched by <code>song_id</code>; the previous files are not modified.</li>
    </ol>
    <p>Reproduction (run from <code>application/frontend</code>):</p>
    <pre><code>node --env-file=&lt;path-to-.env.local&gt; scripts/simulate-song-section-mode.mjs</code></pre>
  </div>
</body>
</html>
`;
}

// Invoked last: the engine harness's module-level state (fake clock, timer
// map, fake window) must be initialized before main() touches it.
main().catch((err) => {
  console.error(err instanceof Error ? (err.stack ?? err.message) : err);
  process.exitCode = 1;
});
