/**
 * Song Section Mode jump simulation report.
 *
 * Simulates 10 minutes of playback of every playable Imported Song
 * (`songs.source = 'sow' AND songs.status = 'ready'`) in two randomized arms:
 *
 * - Baseline: current Player default (lyric-aligned, Song Section Mode off).
 * - Song Section Mode on: the same engine with the Song's Song Sections
 *   (section alignment replaces lyric alignment).
 *
 * Each arm runs 25 paired seeded trials per Song. The real `src/lib/audio.ts`
 * `AudioEngine` is transpiled with the in-repo TypeScript compiler and driven
 * by a fake audio clock / timer loop (same semantics as
 * `zen-tests/engine-harness.mjs`).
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
    const { AudioEngine, estimateLeadingSilenceOffset, parseLrc, parseSongSections } =
      await importModules(loadModules(tempDir));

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
      for (let trial = 0; trial < TRIALS; trial++) {
        const seed = SEED_BASE + songIndex * 100 + trial;
        baselineTrials.push(
          runTrial({
            AudioEngine,
            ctxFactory: () => new FakeAudioContext(),
            engineBuffer,
            analysis,
            lyrics,
            sections,
            sectionMode: false,
            seed,
          }),
        );
        sectionModeTrials.push(
          runTrial({
            AudioEngine,
            ctxFactory: () => new FakeAudioContext(),
            engineBuffer,
            analysis,
            lyrics,
            sections,
            sectionMode: true,
            seed,
          }),
        );
      }

      const baseline = describe(baselineTrials);
      const sectionMode = describe(sectionModeTrials);
      const deltaMean = sectionMode.mean - baseline.mean;
      const percentChange = baseline.mean === 0 ? null : (deltaMean / baseline.mean) * 100;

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
        deltaMean,
        percentChange,
      });
      log(
        `  baseline mean ${baseline.mean.toFixed(2)} vs section-mode mean ${sectionMode.mean.toFixed(2)}` +
          ` (delta ${deltaMean.toFixed(2)}, ${percentChange === null ? 'n/a' : `${percentChange.toFixed(1)}%`})`,
      );
    }

    const aggregateBaseline = results.reduce((sum, s) => sum + s.baseline.mean, 0) / results.length;
    const aggregateSection = results.reduce((sum, s) => sum + s.sectionMode.mean, 0) / results.length;
    const aggregateDelta = aggregateSection - aggregateBaseline;
    const aggregatePercent =
      aggregateBaseline === 0 ? null : (aggregateDelta / aggregateBaseline) * 100;

    const report = {
      generatedAt: new Date().toISOString(),
      method: {
        trialsPerSongPerMode: TRIALS,
        playbackSeconds: PLAYBACK_MS / 1000,
        baseline: 'lyric-aligned default (Song Section Mode off)',
        sectionMode: 'Song Section Mode on',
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
      },
    };

    mkdirSync(reportsDir, { recursive: true });
    writeFileSync(
      path.join(reportsDir, 'song-section-mode-simulation.json'),
      `${JSON.stringify(report, null, 2)}\n`,
    );
    writeFileSync(path.join(reportsDir, 'song-section-mode-simulation.html'), renderHtml(report));
    log(`Wrote ${path.join('docs', 'reports', 'song-section-mode-simulation.json')} and .html`);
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
    parseLrc: lrcMod.parseLrc,
    parseSongSections: sectionsMod.parseSongSections,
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

function runTrial({ AudioEngine, engineBuffer, analysis, lyrics, sections, sectionMode, seed }) {
  nowMs = 0;
  timers.clear();
  nextHandle = 1;
  Math.random = mulberry32(seed);

  const origLog = console.log;
  console.log = () => {};
  try {
    const ctx = new FakeAudioContext();
    let jumps = 0;
    const engine = new AudioEngine(
      ctx,
      engineBuffer,
      analysis.segments,
      () => {},
      (jump) => {
        if (jump.count > 0) jumps++;
      },
      undefined,
      lyrics,
      sections,
    );
    engine.setSectionMode(sectionMode);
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
    return jumps;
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

function fmt1(value) {
  return value.toFixed(1);
}

function fmtSigned(value) {
  const s = value.toFixed(1);
  return value > 0 ? `+${s}` : s;
}

function fmtPercent(value) {
  if (value === null || value === undefined) return 'n/a';
  const s = value.toFixed(1);
  return value > 0 ? `+${s}%` : `${s}%`;
}

function renderHtml(report) {
  const generated = escapeHtml(report.generatedAt);
  const songCount = report.songs.length;
  const agg = report.aggregate;

  const rows = report.songs
    .map((s) => {
      const title = escapeHtml(s.title);
      const duration = s.duration === null || s.duration === undefined ? '—' : fmt1(Number(s.duration));
      const lyricLines = s.lyricLineCount === null ? '0' : String(s.lyricLineCount);
      const baseMean = fmt1(s.baseline.mean);
      const baseCi = `[${fmt1(s.baseline.ci95[0])}, ${fmt1(s.baseline.ci95[1])}]`;
      const secMean = fmt1(s.sectionMode.mean);
      const secCi = `[${fmt1(s.sectionMode.ci95[0])}, ${fmt1(s.sectionMode.ci95[1])}]`;
      const delta = `${fmtSigned(s.deltaMean)} (${fmtPercent(s.percentChange)})`;
      return `        <tr>
          <td>${title}</td>
          <td class="num">${duration}</td>
          <td class="num">${s.sectionCount}</td>
          <td class="num">${lyricLines}</td>
          <td class="num">${baseMean} ${baseCi}</td>
          <td class="num">${secMean} ${secCi}</td>
          <td class="num">${delta}</td>
        </tr>`;
    })
    .join('\n');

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
      ? `    <h2>Excluded imported Songs</h2>
    <table>
      <thead>
        <tr><th>Song</th><th>Status</th><th>Reason</th></tr>
      </thead>
      <tbody>
${excludedRows}
      </tbody>
    </table>`
      : `    <h2>Excluded imported Songs</h2>
    <p>None.</p>`;

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Song Section Mode — Simulated Jumps Report</title>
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
    .meta { color: #555; font-size: 0.9rem; }
    .table-wrap { overflow-x: auto; }
    table { border-collapse: collapse; width: 100%; margin-top: 12px; font-variant-numeric: tabular-nums; }
    th, td { border: 1px solid #ccc; padding: 6px 10px; text-align: left; vertical-align: top; }
    th { background: #f2f2f2; font-weight: 600; }
    td.num, th.num { text-align: right; white-space: nowrap; }
    .summary { margin-top: 16px; font-size: 1rem; }
    .method ol { padding-left: 20px; }
    code { background: #f2f2f2; padding: 1px 4px; border-radius: 3px; }
  </style>
</head>
<body>
  <h1>Song Section Mode — Simulated Jumps Report</h1>
  <p class="meta">Generated ${generated} · ${songCount} simulated Song${songCount === 1 ? '' : 's'} · ${report.method.trialsPerSongPerMode} trials per arm · ${report.method.playbackSeconds / 60}-minute playback window</p>

  <p>Scope: ${songCount} ready Imported Song${songCount === 1 ? '' : 's'} simulated; ${report.excluded.length} failed or unusable Imported Song${report.excluded.length === 1 ? '' : 's'} listed as excluded below. Baseline is the current Player default (lyric alignment, Song Section Mode off).</p>

  <p class="summary">
    Aggregate expected jumps per 10 minutes: baseline <strong>${fmt1(agg.baselineMean)}</strong>, Song Section Mode <strong>${fmt1(agg.sectionModeMean)}</strong> — change <strong>${fmtSigned(agg.deltaMean)}</strong> (${fmtPercent(agg.percentChange)}).
  </p>

  <h2>Per-Song results</h2>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Song</th>
          <th class="num">Duration (s)</th>
          <th class="num">Sections</th>
          <th class="num">Lyric lines</th>
          <th class="num">Baseline mean (95% CI)</th>
          <th class="num">Song Section Mode mean (95% CI)</th>
          <th class="num">Change</th>
        </tr>
      </thead>
      <tbody>
${rows}
      </tbody>
    </table>
  </div>

${excludedSection}

  <h2>Methodology</h2>
  <div class="method">
    <ol>
      <li>The real <code>src/lib/audio.ts</code> <code>AudioEngine</code> is transpiled with the in-repo TypeScript compiler and executed against a fake audio clock (timer-driven <code>currentTime</code>) and a stub <code>AudioContext</code>.</li>
      <li>Each arm runs ${report.method.trialsPerSongPerMode} seeded <code>mulberry32</code> trials per Song with paired seeds (seed = ${escapeHtml(report.method.seedFormula)}), identically shared between baseline and Song Section Mode arms.</li>
      <li>Each trial simulates ${report.method.playbackSeconds} seconds of playback (${report.method.playbackSeconds / 60} minutes) on the audio clock.</li>
      <li>Jump count is the number of <code>onJump</code> events with <code>count &gt; 0</code>; the end-of-array crossfade wrap and <code>restart()</code>'s <code>count: 0</code> reset are not jumps.</li>
      <li>Leading-silence offset δ is measured from each Song's real audio via <code>ffmpeg</code> and fed to the engine through an exact-δ synthetic buffer so the engine's own <code>estimateLeadingSilenceOffset</code> reproduces the same δ.</li>
      <li>Statistics are computed over the ${report.method.trialsPerSongPerMode} trials per Song per arm: mean (expected jumps), median, min, max, sample standard deviation (n − 1), and 95% confidence interval using t<sub>24</sub> (2.0639). Percent change is relative to the baseline mean; <code>n/a</code> when the baseline mean is 0.</li>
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
