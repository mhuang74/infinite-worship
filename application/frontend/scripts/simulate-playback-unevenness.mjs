/**
 * Playback Unevenness simulation report.
 *
 * Simulates 15-minute playback sessions for every playable Imported Song
 * (`songs.source = 'sow'`) across seven automatic-jump policy arms and writes a
 * machine-readable JSON report plus a self-contained HTML findings report.
 *
 * The real `src/lib/audio.ts` `AudioEngine` is transpiled with the in-repo
 * TypeScript compiler and driven by a fake audio clock / timer loop (same
 * semantics as `zen-tests/engine-harness.mjs`). Each Song's leading-silence
 * offset δ is measured from its real audio via `ffmpeg` and fed to the engine
 * through an exact-δ synthetic buffer, matching the established Song Section
 * simulation harness.
 *
 * Arms (armIndex fixes seed):
 *   0 current                  Current Player (DEFAULT_JUMP_POLICY)
 *   1 uniform_reference        Uniform-eligible reference
 *   2 no_section_preference    No Song Section Preference
 *   3 fatigue_025              Landing Fatigue decay 0.25
 *   4 cap_2                    Stretch Repeat Cap 2
 *   5 local_exposure_penalty   Local Exposure Penalty (radius 16, decay 0.5)
 *   6 end_window_08_crossfade_4 Jump-Back Zone Level 0.8 / Crossfade 1 bar
 *
 * Requires DATABASE_URL (Infinite Worship) and `ffmpeg` on PATH. Run from
 * application/frontend:
 *   node scripts/simulate-playback-unevenness.mjs [--trials N] [--song-id ID]...
 *        [--reports-dir PATH] [--prefix NAME]
 */
import { createRequire } from 'node:module';
import { spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import pg from 'pg';
import { analyzeTrial } from './lib/playback-metrics.mjs';

const { Pool } = pg;

const SEED_BASE = 20261222;
const DEFAULT_TRIALS = 100;
const PLAYBACK_SECONDS = 900;
const PLAYBACK_MS = PLAYBACK_SECONDS * 1000;
const SAMPLE_RATE = 44_100;
const BOOTSTRAP_RESAMPLES = 10_000;
const PERMUTATION_RESAMPLES = 10_000;
const WILSON_Z = 1.959963984540054;
const FDR_ALPHA = 0.05;
const DEFAULT_PREFIX = 'playback-unevenness-simulation';
const REQUESTED_SONG_ID = 'imp_60152adbef554051b24d3eaadd6359c1839083b46ae0ed5de7d1bd242f7b3d98';
const REQUESTED_SONG_TITLE = '何等恩典';
const REQUESTED_BEAT_IDS = [223, 271];
const MITIGATION_ARM_IDS = [
  'no_section_preference',
  'fatigue_025',
  'cap_2',
  'local_exposure_penalty',
  'end_window_08_crossfade_4',
];
const SOURCE_QUERY =
  "SELECT song_id, title, duration, status, audio_url, analysis_url, lyrics_url, failure_reason, sections FROM songs WHERE source = 'sow' ORDER BY title";

const scriptDir = path.dirname(fileURLToPath(import.meta.url)); // application/frontend/scripts
const frontend = path.dirname(scriptDir);
const repoRoot = path.resolve(frontend, '..', '..');
const defaultReportsDir = path.join(repoRoot, 'docs', 'reports');

const log = console.log.bind(console);
const warn = console.warn.bind(console);

async function main() {
  const options = parseArgs(process.argv.slice(2));

  const connectionString = process.env.DATABASE_URL;
  if (!connectionString) {
    throw new Error('Missing required env var: DATABASE_URL');
  }
  await checkFfmpeg();

  process.env.NODE_ENV = 'production';

  const pool = new Pool({
    connectionString,
    ssl: /sslmode=disable/.test(connectionString) ? undefined : { rejectUnauthorized: true },
    max: 5,
  });
  const tempDir = mkdtempSync(path.join(tmpdir(), 'iw-uneven-'));
  try {
    installFakeEnvironment();
    const {
      AudioEngine,
      DEFAULT_JUMP_POLICY,
      DEFAULT_PLAYBACK_SETTINGS,
      estimateLeadingSilenceOffset,
      parseLrc,
      parseSongSections,
    } = await importModules(loadModules(tempDir));

    const arms = buildArms(DEFAULT_JUMP_POLICY, DEFAULT_PLAYBACK_SETTINGS);

    const rows = await querySongs(pool);
    let selectedRows = rows;
    if (options.songIds.length > 0) {
      const wanted = new Set(options.songIds);
      selectedRows = rows.filter((row) => wanted.has(row.song_id));
      const found = new Set(selectedRows.map((row) => row.song_id));
      const missing = [...new Set(options.songIds)].filter((id) => !found.has(id));
      if (missing.length > 0) {
        throw new Error(
          `Requested --song-id not found among source='sow' Songs: ${missing.join(', ')}`,
        );
      }
    }

    const candidates = [];
    const excluded = [];
    for (const row of selectedRows) {
      const baseExcluded = {
        song_id: row.song_id,
        title: row.title,
        status: row.status,
        ...(row.failure_reason ? { failure_reason: row.failure_reason } : {}),
      };
      if (row.status !== 'ready') {
        excluded.push({
          ...baseExcluded,
          reason: row.failure_reason
            ? `status=${row.status}: ${row.failure_reason}`
            : `status=${row.status}`,
        });
        continue;
      }
      if (!row.audio_url || !row.analysis_url) {
        excluded.push({
          ...baseExcluded,
          reason: 'missing audio_url or analysis_url',
        });
        continue;
      }
      // Fetch errors are fatal (never silently drop a ready Song whose
      // artifacts fail); a fetchable Analysis with no segments is an explicit
      // exclusion with a reason.
      const analysis = await fetchAnalysisJson(row.analysis_url);
      if (!analysis || !Array.isArray(analysis.segments) || analysis.segments.length === 0) {
        excluded.push({
          ...baseExcluded,
          reason: 'Analysis has no segments',
        });
        continue;
      }
      candidates.push({
        row,
        analysis,
        sections: parseSongSections(row.sections),
      });
    }

    if (candidates.length === 0) {
      throw new Error('No candidate Songs to simulate');
    }

    log(
      `Simulating ${candidates.length} Song(s) across ${arms.length} arms × ${options.trials} trials; ` +
        `${excluded.length} excluded.`,
    );

    const songs = [];
    for (let songIndex = 0; songIndex < candidates.length; songIndex++) {
      const { row, analysis, sections } = candidates[songIndex];
      const beats = analysis.segments;
      log(
        `[${songIndex + 1}/${candidates.length}] ${row.title} (${row.song_id}) — ` +
          `${beats.length} beats, sections=${sections ? sections.length : 0}`,
      );

      const lyrics = await fetchLyrics(row.lyrics_url, parseLrc);
      const deltaSec = await measureLeadingSilenceOffset(
        row.audio_url,
        estimateLeadingSilenceOffset,
      );
      const engineBuffer = bufferWithExactOffset(deltaSec);
      const measured = estimateLeadingSilenceOffset(engineBuffer);
      if (!(Math.abs(measured - deltaSec) < 1e-9)) {
        throw new Error(
          `Leading-silence round-trip mismatch for ${row.song_id}: expected ${deltaSec}, got ${measured}`,
        );
      }

      const beatIndexByObject = new Map();
      for (let i = 0; i < beats.length; i++) {
        if (!beatIndexByObject.has(beats[i])) beatIndexByObject.set(beats[i], i);
      }

      const armResults = {};
      for (let armIndex = 0; armIndex < arms.length; armIndex++) {
        const arm = arms[armIndex];
        const trialEntries = [];
        for (let trial = 0; trial < options.trials; trial++) {
          const seed =
            (SEED_BASE + songIndex * 1_000_000 + armIndex * 10_000 + trial) >>> 0;
          const metrics = runTrial({
            AudioEngine,
            engineBuffer,
            analysis,
            lyrics,
            sections,
            armPolicy: arm.policy,
            armSettings: arm.settings,
            seed,
            beatIndexByObject,
            playbackSeconds: PLAYBACK_SECONDS,
          });
          trialEntries.push({ trial, seed, metrics });
        }
        const armData = summarizeArm({
          trialEntries,
          beats,
          songIndex,
          armIndex,
          trials: options.trials,
        });
        armResults[arm.id] = {
          policy: serializePolicy(arm.policy, arm.settings),
          ...armData,
        };
        const hp = armData.summary.halfPlaybackSpan;
        log(
          `  arm ${armIndex} ${arm.id}: half-span mean=${hp.mean.toFixed(3)} ` +
            `target=${(hp.targetPassRate * 100).toFixed(1)}% ` +
            `hot=${(hp.hotLoopRate * 100).toFixed(1)}% ` +
            `jumps=${armData.summary.jumpCount.toFixed(1)}`,
        );
      }

      songs.push({
        song_id: row.song_id,
        title: row.title,
        duration: row.duration,
        beatCount: beats.length,
        beatIds: beats.map((b) => b.id),
        sectionCount: sections ? sections.length : 0,
        lyricLineCount: lyrics ? lyrics.length : null,
        leadingSilenceOffsetSec: deltaSec,
        arms: armResults,
      });
    }

    // --- primary + secondary significance -------------------------------------
    const primaryData = [];
    const secondaryData = {};
    for (const armId of MITIGATION_ARM_IDS) {
      secondaryData[armId] = [];
    }

    for (let songIndex = 0; songIndex < songs.length; songIndex++) {
      const song = songs[songIndex];
      const currentValues = song.arms.current.trials.map(
        (t) => t.halfPlaybackSpan.fractionOfBeats,
      );
      const uniformValues = song.arms.uniform_reference.trials.map(
        (t) => t.halfPlaybackSpan.fractionOfBeats,
      );
      const uniformTest = permutationTest(
        uniformValues,
        currentValues,
        SEED_BASE + songIndex * 100 + 9,
      );
      primaryData.push({
        observed: uniformTest.observed,
        pValue: uniformTest.pValue,
        meanCurrent: song.arms.current.summary.halfPlaybackSpan.mean,
        meanUniform: song.arms.uniform_reference.summary.halfPlaybackSpan.mean,
        differenceCi95: bootstrapDifferenceCi(
          uniformValues,
          currentValues,
          SEED_BASE + songIndex * 100 + 10,
        ),
      });

      for (let m = 0; m < MITIGATION_ARM_IDS.length; m++) {
        const armId = MITIGATION_ARM_IDS[m];
        const mitigationIndex = arms.findIndex((arm) => arm.id === armId);
        const armValues = song.arms[armId].trials.map(
          (t) => t.halfPlaybackSpan.fractionOfBeats,
        );
        const test = permutationTest(
          armValues,
          currentValues,
          SEED_BASE + songIndex * 100 + mitigationIndex * 10 + 9,
        );
        secondaryData[armId].push({
          observed: test.observed,
          pValue: test.pValue,
        });
      }
    }

    const primaryQ = benjaminiHochberg(primaryData.map((d) => d.pValue));
    const secondaryQ = {};
    for (const armId of MITIGATION_ARM_IDS) {
      secondaryQ[armId] = benjaminiHochberg(
        secondaryData[armId].map((d) => d.pValue),
      );
    }

    for (let songIndex = 0; songIndex < songs.length; songIndex++) {
      const song = songs[songIndex];
      const primary = primaryData[songIndex];
      const qValue = primaryQ[songIndex];
      song.verdict = {
        status: qValue < FDR_ALPHA && primary.observed > 0 ? 'FAIL' : 'PASS',
        pValue: primary.pValue,
        qValue,
        meanDifference: primary.observed,
        differenceCi95: primary.differenceCi95,
        meanUniform: primary.meanUniform,
        meanCurrent: primary.meanCurrent,
        percentOfUniform:
          primary.meanUniform === 0
            ? null
            : (primary.observed / primary.meanUniform) * 100,
      };
      song.armComparisons = {};
      for (const armId of MITIGATION_ARM_IDS) {
        const test = secondaryData[armId][songIndex];
        const q = secondaryQ[armId][songIndex];
        song.armComparisons[armId] = {
          pValue: test.pValue,
          qValue: q,
          meanDifference: test.observed,
          improves: q < FDR_ALPHA && test.observed > 0,
        };
      }
    }

    // --- aggregate across Songs per arm ---------------------------------------
    const aggregate = arms.map((arm, armIndex) => {
      const halfMeans = songs.map(
        (song) => song.arms[arm.id].summary.halfPlaybackSpan.mean,
      );
      const balancedMeans = songs.map(
        (song) => song.arms[arm.id].summary.balancedBeatFraction.mean,
      );
      const targetRates = songs.map(
        (song) => song.arms[arm.id].summary.halfPlaybackSpan.targetPassRate,
      );
      const hotRates = songs.map(
        (song) => song.arms[arm.id].summary.halfPlaybackSpan.hotLoopRate,
      );
      const songsImproved =
        arm.id === 'current'
          ? 0
          : songs.filter((song) => song.armComparisons[arm.id]?.improves).length;
      return {
        armIndex,
        id: arm.id,
        label: arm.label,
        policy: serializePolicy(arm.policy, arm.settings),
        halfPlaybackSpanMean: meanOf(halfMeans),
        balancedBeatFractionMean: meanOf(balancedMeans),
        targetPassRateMean: meanOf(targetRates),
        hotLoopRateMean: meanOf(hotRates),
        songsImproved,
        songCount: songs.length,
      };
    });

    const report = {
      generatedAt: new Date().toISOString(),
      method: {
        trialsPerSongPerArm: options.trials,
        playbackSeconds: PLAYBACK_SECONDS,
        arms: arms.map((arm, armIndex) => ({
          armIndex,
          id: arm.id,
          label: arm.label,
          policy: serializePolicy(arm.policy, arm.settings),
        })),
        metricDefinitions: buildMetricDefinitions(),
        statistics: buildStatisticsMetadata(),
        sourceQuery: SOURCE_QUERY,
        requestedSongId: REQUESTED_SONG_ID,
        requestedSongTitle: REQUESTED_SONG_TITLE,
        requestedBeatIds: REQUESTED_BEAT_IDS,
      },
      songs,
      excluded,
      aggregate,
    };

    // Render and serialize everything BEFORE touching the reports directory,
    // then write both files atomically (temp files + rename).
    const jsonText = `${JSON.stringify(report, null, 2)}\n`;
    const htmlText = renderHtml(report);

    mkdirSync(options.reportsDir, { recursive: true });
    const jsonPath = path.join(options.reportsDir, `${options.prefix}.json`);
    const htmlPath = path.join(options.reportsDir, `${options.prefix}.html`);
    const jsonTmp = `${jsonPath}.tmp-${process.pid}`;
    const htmlTmp = `${htmlPath}.tmp-${process.pid}`;
    try {
      writeFileSync(jsonTmp, jsonText);
      writeFileSync(htmlTmp, htmlText);
      renameSync(jsonTmp, jsonPath);
      renameSync(htmlTmp, htmlPath);
    } catch (err) {
      rmSync(jsonTmp, { force: true });
      rmSync(htmlTmp, { force: true });
      throw err;
    }
    log(`Wrote ${jsonPath} and ${htmlPath}`);

    const failCount = songs.filter((song) => song.verdict.status === 'FAIL').length;
    log(
      `Done: ${songs.length} simulated, ${excluded.length} excluded, ` +
        `${failCount} FAIL / ${songs.length - failCount} PASS.`,
    );
  } finally {
    rmSync(tempDir, { recursive: true, force: true });
    await pool.end();
  }
}

// --- CLI --------------------------------------------------------------------

function parseArgs(argv) {
  const options = {
    trials: DEFAULT_TRIALS,
    songIds: [],
    reportsDir: defaultReportsDir,
    prefix: DEFAULT_PREFIX,
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    const next = () => {
      if (i + 1 >= argv.length) throw new Error(`Missing value for ${arg}`);
      return argv[++i];
    };
    if (arg === '--trials') {
      const raw = next();
      const n = Number(raw);
      if (!Number.isInteger(n) || n <= 0) {
        throw new Error(`--trials must be a positive integer, got: ${raw}`);
      }
      options.trials = n;
    } else if (arg === '--song-id') {
      const raw = next();
      if (!raw) throw new Error('--song-id requires a non-empty value');
      options.songIds.push(raw);
    } else if (arg === '--reports-dir') {
      const raw = next();
      if (!raw) throw new Error('--reports-dir requires a non-empty value');
      options.reportsDir = path.resolve(raw);
    } else if (arg === '--prefix') {
      const raw = next();
      if (!raw) throw new Error('--prefix requires a non-empty value');
      options.prefix = raw;
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  return options;
}

function checkFfmpeg() {
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn('ffmpeg', ['-version'], { stdio: 'ignore' });
    } catch (err) {
      reject(
        new Error(`ffmpeg is required on PATH: ${err instanceof Error ? err.message : err}`),
      );
      return;
    }
    child.on('error', (err) => {
      reject(new Error(`ffmpeg is required on PATH: ${err.message}`));
    });
    child.on('close', (code) => {
      if (code === 0) {
        resolve();
      } else {
        reject(new Error(`ffmpeg -version exited with code ${code}`));
      }
    });
  });
}

// --- module loading through the in-repo TypeScript compiler -----------------

function loadModules(tempDir) {
  const require = createRequire(import.meta.url);
  const ts = require(path.join(frontend, 'node_modules', 'typescript'));
  const compilerOptions = {
    module: ts.ModuleKind.CommonJS,
    target: ts.ScriptTarget.ES2021,
    esModuleInterop: true,
  };
  const transpile = (srcRel, outName) => {
    const source = readFileSync(path.join(frontend, srcRel), 'utf8');
    const out = ts.transpileModule(source, { compilerOptions });
    const file = path.join(tempDir, outName);
    writeFileSync(file, out.outputText);
    return pathToFileURL(file).href;
  };
  transpile('src/lib/types.ts', 'types.js');
  const audioUrl = transpile('src/lib/audio.ts', 'audio.js');
  const lrcUrl = transpile('src/lib/lrc.ts', 'lrc.js');
  const sectionsUrl = transpile('src/lib/sections.ts', 'sections.js');
  return { audioUrl, lrcUrl, sectionsUrl };
}

async function importModules({ audioUrl, lrcUrl, sectionsUrl }) {
  const audioMod = await import(audioUrl);
  const lrcMod = await import(lrcUrl);
  const sectionsMod = await import(sectionsUrl);
  return {
    AudioEngine: audioMod.AudioEngine,
    DEFAULT_JUMP_POLICY: audioMod.DEFAULT_JUMP_POLICY,
    DEFAULT_PLAYBACK_SETTINGS: audioMod.DEFAULT_PLAYBACK_SETTINGS,
    estimateLeadingSilenceOffset: audioMod.estimateLeadingSilenceOffset,
    parseLrc: lrcMod.parseLrc,
    parseSongSections: sectionsMod.parseSongSections,
  };
}

// --- arms -------------------------------------------------------------------

function buildArms(DEFAULT_JUMP_POLICY, DEFAULT_PLAYBACK_SETTINGS) {
  const defaultSettings = { ...DEFAULT_PLAYBACK_SETTINGS };
  return [
    {
      id: 'current',
      label: 'Current Player',
      policy: { ...DEFAULT_JUMP_POLICY },
      settings: { ...defaultSettings },
    },
    {
      id: 'uniform_reference',
      label: 'Uniform-eligible reference',
      policy: {
        ...DEFAULT_JUMP_POLICY,
        remainingWeight: 'uniform',
        sameSectionWeight: 1,
        sameTypeWeight: 1,
        landingFatigueDecay: 1,
        maxConsecutiveStretchPlays: Infinity,
        localExposure: null,
      },
      settings: { ...defaultSettings },
    },
    {
      id: 'no_section_preference',
      label: 'No Song Section Preference',
      policy: {
        ...DEFAULT_JUMP_POLICY,
        sameSectionWeight: 1,
        sameTypeWeight: 1,
      },
      settings: { ...defaultSettings },
    },
    {
      id: 'fatigue_025',
      label: 'Landing Fatigue decay 0.25',
      policy: {
        ...DEFAULT_JUMP_POLICY,
        landingFatigueDecay: 0.25,
      },
      settings: { ...defaultSettings },
    },
    {
      id: 'cap_2',
      label: 'Stretch Repeat Cap 2',
      policy: {
        ...DEFAULT_JUMP_POLICY,
        maxConsecutiveStretchPlays: 2,
      },
      settings: { ...defaultSettings },
    },
    {
      id: 'local_exposure_penalty',
      label: 'Local Exposure Penalty',
      policy: {
        ...DEFAULT_JUMP_POLICY,
        localExposure: { radiusBeats: 16, decay: 0.5 },
      },
      settings: { ...defaultSettings },
    },
    {
      id: 'end_window_08_crossfade_4',
      label: 'Jump-Back Zone Level 0.8 / Crossfade 1 bar',
      policy: { ...DEFAULT_JUMP_POLICY },
      settings: {
        ...defaultSettings,
        jumpBackZoneLevel: 0.8,
        crossfadeBars: 1,
      },
    },
  ];
}

function serializeSettings(settings) {
  return {
    remixLevel: settings.remixLevel,
    shortestJumpBars: settings.shortestJumpBars,
    crossfadeBars: settings.crossfadeBars,
    jumpBackZoneBars: settings.jumpBackZoneBars,
    jumpBackZoneLevel: settings.jumpBackZoneLevel,
    escapeHotLoopAfterMinutes: settings.escapeHotLoopAfterMinutes,
  };
}

function serializePolicy(policy, settings) {
  return {
    remainingWeight: policy.remainingWeight,
    sameSectionWeight: policy.sameSectionWeight,
    sameTypeWeight: policy.sameTypeWeight,
    landingFatigueDecay: policy.landingFatigueDecay,
    maxConsecutiveStretchPlays: Number.isFinite(policy.maxConsecutiveStretchPlays)
      ? policy.maxConsecutiveStretchPlays
      : null,
    localExposure: policy.localExposure ? { ...policy.localExposure } : null,
    settings: serializeSettings(settings),
  };
}

function buildMetricDefinitions() {
  return {
    totalAudible:
      'Sum of per-beat occupancy; a trial with no audible time throws "Trial has no audible time".',
    occupancy:
      'Per beat index: sum over beat events of max(0, min(timeSec + beat.duration, playbackSeconds) - max(timeSec, 0)) for events with 0 <= timeSec < playbackSeconds.',
    halfPlaybackSpan:
      'Smallest number of contiguous source-beat indices whose summed occupancy is at least 0.5 * totalAudible; tie-break leftmost start. fractionOfBeats = widthBeats / beatCount. Lower means more concentrated.',
    targetPass: 'halfPlaybackSpan.fractionOfBeats >= 0.50.',
    hotLoop: 'halfPlaybackSpan.fractionOfBeats < 0.25.',
    balancedBeatFraction:
      'Fraction of beats whose beatPlayCount is in [0.5 * meanCount, 2 * meanCount]; 0 when meanCount === 0.',
    max25PercentWindowShare:
      'Maximum occupancy share in any contiguous window of max(1, ceil(0.25 * beatCount)) beats.',
    max64BeatWindowShare:
      'Maximum occupancy share in any contiguous window of min(64, beatCount) beats.',
    playedStretch:
      'Maximal source-order run in beatEvents where each next beat index equals the previous index + 1; exact stretch key = (startIndex, endIndex); time is the clipped overlap of its events.',
    maxStretchTimeShare:
      'Largest total trial time share for any identical exact stretch key.',
    maxConsecutiveIdenticalStretchPlays:
      'Largest consecutive run of the same exact stretch key.',
    topStretches:
      'Up to 5 exact stretch keys sorted by total trial time descending: { startIndex, endIndex, plays, totalShare, maxConsecutivePlays }.',
    topRepeatedStretches:
      'Per-Song-arm top 5 groups of each trial longest consecutive-reset stretch record by (startIndex, endIndex): { startIndex, endIndex, startBeatId, endBeatId, trialCount, maxConsecutivePlays, maxSeconds }.',
    distinctBeatFraction:
      'Fraction of beats with at least one beat event at timeSec < playbackSeconds.',
    normalizedEntropy:
      '-sum(p_i * ln(p_i)) / ln(beatCount) over occupancy shares; 0 when beatCount <= 1.',
    jumpCount: 'Count of onJump events with count > 0 and timeSec < playbackSeconds.',
    beatMeanTimeShare:
      'Element-wise mean across trials of occupancy[i] / totalAudible.',
  };
}

function buildStatisticsMetadata() {
  return {
    seedBase: SEED_BASE,
    prng: 'mulberry32',
    trialSeedFormula:
      '(20261222 + songIndex * 1000000 + armIndex * 10000 + trial) >>> 0',
    bootstrapResamples: BOOTSTRAP_RESAMPLES,
    bootstrapCi: 'percentile 2.5% / 97.5%',
    bootstrapSeedFormula: 'seedBase + songIndex * 100 + armIndex * 10 + 1',
    permutationResamples: PERMUTATION_RESAMPLES,
    primaryPermutationSeedFormula: 'seedBase + songIndex * 100 + 9',
    secondaryPermutationSeedFormula:
      'seedBase + songIndex * 100 + armIndex * 10 + 9',
    differenceBootstrapSeedFormula: 'seedBase + songIndex * 100 + 10',
    permutationPValue:
      '(1 + count of permutedDifference >= observed) / (10000 + 1)',
    primaryEndpoint: 'halfPlaybackSpan.fractionOfBeats',
    primaryTest:
      'One-sided permutation test on mean(uniform_reference) - mean(current) per Song.',
    secondaryTest:
      'One-sided permutation test on mean(mitigation arm) - mean(current) per Song.',
    fdr:
      'Benjamini-Hochberg step-up across simulated Songs (primary family once; secondary within each mitigation arm).',
    alpha: FDR_ALPHA,
    verdictRule:
      'FAIL iff qValue < 0.05 and meanDifference > 0; otherwise PASS (statistical only).',
    improveRule: 'improves iff qValue < 0.05 and meanDifference > 0.',
    rateCi: `95% Wilson interval with z = ${WILSON_Z}`,
    policySerialization:
      'maxConsecutiveStretchPlays: null represents Infinity (unbounded cap); settings carries the per-half complement PlaybackSettings (remixLevel, shortestJumpBars, crossfadeBars, jumpBackZoneBars, jumpBackZoneLevel, escapeHotLoopAfterMinutes).',
  };
}

// --- database and media -----------------------------------------------------

async function querySongs(pool) {
  const result = await pool.query(SOURCE_QUERY);
  return result.rows;
}

async function fetchAnalysisJson(url) {
  let res;
  try {
    res = await fetch(url);
  } catch (err) {
    throw new Error(
      `Analysis fetch failed for ${url}: ${err instanceof Error ? err.message : err}`,
    );
  }
  if (!res.ok) {
    throw new Error(
      `Analysis fetch failed for ${url}: ${res.status} ${res.statusText}`,
    );
  }
  try {
    return await res.json();
  } catch (err) {
    throw new Error(
      `Malformed Analysis JSON at ${url}: ${err instanceof Error ? err.message : err}`,
    );
  }
}

async function fetchLyrics(url, parseLrc) {
  if (!url) return null;
  let res;
  try {
    res = await fetch(url);
  } catch (err) {
    warn(
      `LRC fetch failed for ${url}; continuing without lyrics: ${err instanceof Error ? err.message : err}`,
    );
    return null;
  }
  if (!res.ok) {
    warn(`LRC fetch failed (${res.status} ${res.statusText}) for ${url}; continuing without lyrics`);
    return null;
  }
  let text;
  try {
    text = await res.text();
  } catch (err) {
    warn(
      `LRC read failed for ${url}; continuing without lyrics: ${err instanceof Error ? err.message : err}`,
    );
    return null;
  }
  try {
    return parseLrc(text);
  } catch (err) {
    warn(
      `LRC parse failed for ${url}; continuing without lyrics: ${err instanceof Error ? err.message : err}`,
    );
    return null;
  }
}

function decodeAudio(audioUrl) {
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn('ffmpeg', [
        '-v',
        'error',
        '-i',
        audioUrl,
        '-ac',
        '1',
        '-ar',
        String(SAMPLE_RATE),
        '-f',
        'f32le',
        'pipe:1',
      ]);
    } catch (err) {
      reject(
        new Error(`Failed to spawn ffmpeg: ${err instanceof Error ? err.message : err}`),
      );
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

// --- deterministic PRNG -----------------------------------------------------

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

// --- exact-δ engine buffer --------------------------------------------------

function bufferWithExactOffset(deltaSec, sampleRate = SAMPLE_RATE) {
  const frame = 1024;
  const hop = 512;
  const f = Math.round((deltaSec * sampleRate) / hop);
  const firstNonZero = f * hop + frame - 1;
  const length = Math.max(firstNonZero + 1, 1);
  const data = new Float32Array(length);
  data.fill(0.9, firstNonZero);
  return { sampleRate, duration: length / sampleRate, length, getChannelData: () => data };
}

// --- trials -----------------------------------------------------------------

function runTrial({
  AudioEngine,
  engineBuffer,
  analysis,
  lyrics,
  sections,
  armPolicy,
  armSettings,
  seed,
  beatIndexByObject,
  playbackSeconds,
}) {
  nowMs = 0;
  timers.clear();
  nextHandle = 1;
  Math.random = mulberry32(seed);

  const ctx = new FakeAudioContext();
  const beatEvents = [];
  const jumps = [];
  const origLog = console.log;
  console.log = () => {};
  try {
    const engine = new AudioEngine(
      ctx,
      engineBuffer,
      analysis.segments,
      (beat) => {
        if (nowMs >= PLAYBACK_MS) return;
        const index = beatIndexByObject.get(beat);
        if (index === undefined) {
          throw new Error(
            `Unmapped beat in onBeatChange callback (id=${beat?.id})`,
          );
        }
        beatEvents.push({ index, timeSec: nowMs / 1000 });
      },
      (jump) => {
        if (nowMs >= PLAYBACK_MS) return;
        if (jump.count > 0) {
          jumps.push({ timeSec: nowMs / 1000 });
        }
      },
      undefined,
      lyrics,
      sections,
    );
    engine.setPlaybackSettings(armSettings);
    engine.setJumpPolicy(armPolicy);
    engine.play();

    let steps = 0;
    while (true) {
      let bestHandle = -1;
      let best = null;
      for (const [handle, timer] of timers) {
        if (!best || timer.at < best.at) {
          best = timer;
          bestHandle = handle;
        }
      }
      if (!best) {
        throw new Error('No timer pending before playback window ended');
      }
      if (best.at >= PLAYBACK_MS) {
        nowMs = PLAYBACK_MS;
        break;
      }
      timers.delete(bestHandle);
      nowMs = Math.max(nowMs, best.at);
      best.fn();
      steps++;
      if (steps > 5_000_000) {
        throw new Error('Timer step cap exceeded');
      }
    }

    return analyzeTrial({
      beats: analysis.segments,
      beatEvents,
      jumps,
      playbackSeconds,
    });
  } finally {
    console.log = origLog;
  }
}

// --- summaries --------------------------------------------------------------

function summarizeArm({ trialEntries, beats, songIndex, armIndex, trials }) {
  const metricsList = trialEntries.map((entry) => entry.metrics);
  const halfValues = metricsList.map((m) => m.halfPlaybackSpan.fractionOfBeats);
  const described = describeValues(halfValues);
  const ci95 = bootstrapMeanCi(
    halfValues,
    SEED_BASE + songIndex * 100 + armIndex * 10 + 1,
  );
  const targetPassCount = metricsList.filter((m) => m.targetPass).length;
  const hotLoopCount = metricsList.filter((m) => m.hotLoop).length;
  const halfPlaybackSpan = {
    mean: described.mean,
    median: described.median,
    min: described.min,
    max: described.max,
    stddev: described.stddev,
    ci95,
    targetPassCount,
    targetPassRate: targetPassCount / trials,
    targetPassCi95: wilsonInterval(targetPassCount, trials, WILSON_Z),
    hotLoopCount,
    hotLoopRate: hotLoopCount / trials,
    hotLoopCi95: wilsonInterval(hotLoopCount, trials, WILSON_Z),
  };

  const balancedValues = metricsList.map((m) => m.balancedBeatFraction);
  const balancedSorted = [...balancedValues].sort((a, b) => a - b);
  const metricsSummary = {
    halfPlaybackSpan,
    balancedBeatFraction: {
      mean: meanOf(balancedValues),
      median: medianSorted(balancedSorted),
    },
    max25PercentWindowShare: meanOf(metricsList.map((m) => m.max25PercentWindowShare)),
    max64BeatWindowShare: meanOf(metricsList.map((m) => m.max64BeatWindowShare)),
    maxStretchTimeShare: meanOf(metricsList.map((m) => m.maxStretchTimeShare)),
    maxConsecutiveIdenticalStretchPlays: meanOf(
      metricsList.map((m) => m.maxConsecutiveIdenticalStretchPlays),
    ),
    distinctBeatFraction: meanOf(metricsList.map((m) => m.distinctBeatFraction)),
    normalizedEntropy: meanOf(metricsList.map((m) => m.normalizedEntropy)),
    jumpCount: meanOf(metricsList.map((m) => m.jumpCount)),
  };

  const beatCount = beats.length;
  const beatMeanTimeShare = new Array(beatCount).fill(0);
  for (const metrics of metricsList) {
    const total = metrics.totalAudible;
    for (let i = 0; i < beatCount; i++) {
      beatMeanTimeShare[i] += metrics.occupancy[i] / total;
    }
  }
  for (let i = 0; i < beatCount; i++) {
    beatMeanTimeShare[i] /= trialEntries.length;
  }

  const stretchGroups = new Map();
  for (const metrics of metricsList) {
    const record = metrics.longestConsecutiveStretch;
    if (!record) continue;
    const key = `${record.startIndex}:${record.endIndex}`;
    let group = stretchGroups.get(key);
    if (!group) {
      group = {
        startIndex: record.startIndex,
        endIndex: record.endIndex,
        trialCount: 0,
        maxConsecutivePlays: 0,
        maxSeconds: 0,
      };
      stretchGroups.set(key, group);
    }
    group.trialCount++;
    if (record.consecutivePlays > group.maxConsecutivePlays) {
      group.maxConsecutivePlays = record.consecutivePlays;
    }
    if (record.seconds > group.maxSeconds) {
      group.maxSeconds = record.seconds;
    }
  }
  const topRepeatedStretches = [...stretchGroups.values()]
    .map((group) => ({
      startIndex: group.startIndex,
      endIndex: group.endIndex,
      startBeatId: beats[group.startIndex] ? beats[group.startIndex].id : null,
      endBeatId: beats[group.endIndex] ? beats[group.endIndex].id : null,
      trialCount: group.trialCount,
      maxConsecutivePlays: group.maxConsecutivePlays,
      maxSeconds: group.maxSeconds,
    }))
    .sort(
      (a, b) =>
        b.trialCount - a.trialCount ||
        b.maxConsecutivePlays - a.maxConsecutivePlays ||
        b.maxSeconds - a.maxSeconds ||
        a.startIndex - b.startIndex ||
        a.endIndex - b.endIndex,
    )
    .slice(0, 5);

  const trialResults = trialEntries.map((entry) => {
    const m = entry.metrics;
    return {
      trial: entry.trial,
      seed: entry.seed,
      halfPlaybackSpan: m.halfPlaybackSpan,
      targetPass: m.targetPass,
      hotLoop: m.hotLoop,
      balancedBeatFraction: m.balancedBeatFraction,
      max25PercentWindowShare: m.max25PercentWindowShare,
      max64BeatWindowShare: m.max64BeatWindowShare,
      maxStretchTimeShare: m.maxStretchTimeShare,
      maxConsecutiveIdenticalStretchPlays: m.maxConsecutiveIdenticalStretchPlays,
      longestConsecutiveStretch: m.longestConsecutiveStretch,
      distinctBeatFraction: m.distinctBeatFraction,
      normalizedEntropy: m.normalizedEntropy,
      jumpCount: m.jumpCount,
    };
  });

  const summary = {
    ...metricsSummary,
    beatMeanTimeShare,
    topRepeatedStretches,
  };

  return {
    summary,
    metrics: metricsSummary,
    beatMeanTimeShare,
    topRepeatedStretches,
    trials: trialResults,
  };
}

function meanOf(values) {
  if (values.length === 0) return 0;
  let sum = 0;
  for (const value of values) sum += value;
  return sum / values.length;
}

function medianSorted(sorted) {
  const n = sorted.length;
  if (n === 0) return 0;
  return n % 2 ? sorted[(n - 1) / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
}

function describeValues(values) {
  const n = values.length;
  const mean = meanOf(values);
  const sorted = [...values].sort((a, b) => a - b);
  const variance =
    n > 1
      ? sorted.reduce((acc, value) => acc + (value - mean) ** 2, 0) / (n - 1)
      : 0;
  return {
    mean,
    median: medianSorted(sorted),
    min: sorted[0],
    max: sorted[n - 1],
    stddev: Math.sqrt(variance),
  };
}

function quantileSorted(sorted, p) {
  const n = sorted.length;
  if (n === 0) return 0;
  if (n === 1) return sorted[0];
  const index = p * (n - 1);
  const lo = Math.floor(index);
  const hi = Math.ceil(index);
  if (lo === hi) return sorted[lo];
  return sorted[lo] + (sorted[hi] - sorted[lo]) * (index - lo);
}

function bootstrapMeanCi(values, seed) {
  const rng = mulberry32(seed);
  const n = values.length;
  const resampledMeans = new Array(BOOTSTRAP_RESAMPLES);
  for (let b = 0; b < BOOTSTRAP_RESAMPLES; b++) {
    let sum = 0;
    for (let i = 0; i < n; i++) {
      sum += values[Math.floor(rng() * n)];
    }
    resampledMeans[b] = sum / n;
  }
  resampledMeans.sort((a, b) => a - b);
  return [
    quantileSorted(resampledMeans, 0.025),
    quantileSorted(resampledMeans, 0.975),
  ];
}

function bootstrapDifferenceCi(valuesA, valuesB, seed) {
  const rng = mulberry32(seed);
  const nA = valuesA.length;
  const nB = valuesB.length;
  const differences = new Array(BOOTSTRAP_RESAMPLES);
  for (let b = 0; b < BOOTSTRAP_RESAMPLES; b++) {
    let sumA = 0;
    for (let i = 0; i < nA; i++) {
      sumA += valuesA[Math.floor(rng() * nA)];
    }
    let sumB = 0;
    for (let i = 0; i < nB; i++) {
      sumB += valuesB[Math.floor(rng() * nB)];
    }
    differences[b] = sumA / nA - sumB / nB;
  }
  differences.sort((a, b) => a - b);
  return [
    quantileSorted(differences, 0.025),
    quantileSorted(differences, 0.975),
  ];
}

function wilsonInterval(count, trials, z) {
  if (trials <= 0) return [0, 0];
  const p = count / trials;
  const z2 = z * z;
  const denom = 1 + z2 / trials;
  const center = (p + z2 / (2 * trials)) / denom;
  const margin =
    (z * Math.sqrt((p * (1 - p) + z2 / (4 * trials)) / trials)) / denom;
  return [Math.max(0, center - margin), Math.min(1, center + margin)];
}

function permutationTest(valuesA, valuesB, seed) {
  const nA = valuesA.length;
  const nB = valuesB.length;
  const observed = meanOf(valuesA) - meanOf(valuesB);
  const pooled = [...valuesA, ...valuesB];
  const total = nA + nB;
  const rng = mulberry32(seed);
  let count = 0;
  for (let p = 0; p < PERMUTATION_RESAMPLES; p++) {
    for (let i = total - 1; i > 0; i--) {
      const j = Math.floor(rng() * (i + 1));
      const tmp = pooled[i];
      pooled[i] = pooled[j];
      pooled[j] = tmp;
    }
    let sumA = 0;
    for (let i = 0; i < nA; i++) sumA += pooled[i];
    let sumB = 0;
    for (let i = nA; i < total; i++) sumB += pooled[i];
    const difference = sumA / nA - sumB / nB;
    if (difference >= observed) count++;
  }
  return {
    observed,
    pValue: (1 + count) / (PERMUTATION_RESAMPLES + 1),
  };
}

function benjaminiHochberg(pValues) {
  const m = pValues.length;
  if (m === 0) return [];
  const ordered = pValues
    .map((p, index) => ({ p, index }))
    .sort((a, b) => a.p - b.p || a.index - b.index);
  const qValues = new Array(m);
  let running = 1;
  for (let rank = m; rank >= 1; rank--) {
    const entry = ordered[rank - 1];
    running = Math.min(running, (entry.p * m) / rank);
    qValues[entry.index] = Math.min(1, running);
  }
  return qValues;
}

// --- HTML rendering ---------------------------------------------------------

function escapeHtml(value) {
  return String(value ?? '')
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
  if (!isFiniteNumber(value)) return '—';
  return Number(value).toFixed(1);
}

function fmt3(value) {
  if (!isFiniteNumber(value)) return '—';
  return Number(value).toFixed(3);
}

function fmtSigned3(value) {
  if (!isFiniteNumber(value)) return '—';
  const n = Number(value);
  const s = n.toFixed(3);
  return n > 0 ? `+${s}` : s;
}

function fmtPctFromFraction(value) {
  if (!isFiniteNumber(value)) return '—';
  return `${(Number(value) * 100).toFixed(1)}%`;
}

function fmtProb(value) {
  if (!isFiniteNumber(value)) return '—';
  const n = Number(value);
  if (n < 0.0001) return '<0.0001';
  return n.toFixed(4);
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
  return `${fmt3(mean)} [${fmt3(ci[0])}, ${fmt3(ci[1])}]`;
}

function statusBadge(status) {
  const safe = status === 'FAIL' ? 'FAIL' : 'PASS';
  return `<span class="badge ${safe === 'FAIL' ? 'badge-fail' : 'badge-pass'}">${safe}</span>`;
}

function heatColor(normalized) {
  const t = Math.min(1, Math.max(0, normalized));
  const r = Math.round(248 + (220 - 248) * t);
  const g = Math.round(250 + (38 - 250) * t);
  const b = Math.round(252 + (38 - 252) * t);
  return `#${[r, g, b]
    .map((v) => v.toString(16).padStart(2, '0'))
    .join('')}`;
}

function renderHeatStrip(song) {
  const beatCount = song.beatCount;
  const rows = [
    {
      id: 'current',
      label: 'Current Player',
      values: song.arms.current.beatMeanTimeShare,
    },
    {
      id: 'uniform_reference',
      label: 'Uniform reference',
      values: song.arms.uniform_reference.beatMeanTimeShare,
    },
  ];
  const left = 132;
  const plotWidth = 838;
  const width = 1000;
  const rowHeight = 26;
  const rowGap = 10;
  const top = 24;
  const cellWidth = beatCount > 0 ? plotWidth / beatCount : plotWidth;
  const axisY = top + rows.length * rowHeight + (rows.length - 1) * rowGap + 10;
  const height = axisY + 38;

  const rowMarkup = [];
  const rowLegends = [];
  rows.forEach((row, rowIndex) => {
    const values = row.values;
    let maxValue = 0;
    let maxIndex = 0;
    for (let i = 0; i < values.length; i++) {
      if (values[i] > maxValue) {
        maxValue = values[i];
        maxIndex = i;
      }
    }
    const y = top + rowIndex * (rowHeight + rowGap);
    const cells = [];
    for (let i = 0; i < values.length; i++) {
      const normalized = maxValue > 0 ? values[i] / maxValue : 0;
      const x = left + i * cellWidth;
      cells.push(
        `<rect x="${x.toFixed(2)}" y="${y}" width="${cellWidth.toFixed(3)}" height="${rowHeight}" fill="${heatColor(normalized)}" />`,
      );
    }
    rowMarkup.push(
      `<text x="${left - 8}" y="${y + rowHeight / 2 + 4}" font-size="11" text-anchor="end" fill="#334155">${escapeHtml(row.label)}</text>`,
    );
    rowMarkup.push(cells.join(''));
    rowLegends.push(
      `<span class="legend-item"><span class="swatch" style="background:${heatColor(1)}"></span>${escapeHtml(row.label)} row max ${fmtPctFromFraction(maxValue)} per beat at beat index ${maxIndex}</span>`,
    );
  });

  const tickSet = new Set();
  if (beatCount <= 1) {
    tickSet.add(0);
  } else {
    const last = beatCount - 1;
    tickSet.add(0);
    tickSet.add(Math.round(last * 0.25));
    tickSet.add(Math.round(last * 0.5));
    tickSet.add(Math.round(last * 0.75));
    tickSet.add(last);
  }
  const ticks = [...tickSet].sort((a, b) => a - b);
  const tickMarkup = ticks.map((tick) => {
    const x = left + (tick + 0.5) * cellWidth;
    return `<line x1="${x.toFixed(2)}" y1="${axisY - 2}" x2="${x.toFixed(2)}" y2="${axisY + 3}" stroke="#94a3b8" /><text x="${x.toFixed(2)}" y="${axisY + 16}" font-size="10" text-anchor="middle" fill="#475569">${tick}</text>`;
  });

  const svg = `<svg viewBox="0 0 ${width} ${height}" width="100%" role="img" aria-label="Source-position heat strip for ${escapeHtml(song.title)}: current player and uniform-eligible reference rows over beat indices 0 to ${Math.max(0, beatCount - 1)}" shape-rendering="crispEdges">
  <title>Source-position heat strip — ${escapeHtml(song.title)}</title>
  <text x="${left}" y="14" font-size="11" fill="#475569">Beat index (0..${Math.max(0, beatCount - 1)}) · cell fill = mean audible time share, scaled to each row's maximum</text>
  ${rowMarkup.join('\n  ')}
  <line x1="${left}" y1="${axisY}" x2="${left + plotWidth}" y2="${axisY}" stroke="#94a3b8" />
  ${tickMarkup.join('\n  ')}
  <text x="${left + plotWidth}" y="${height - 6}" font-size="10" text-anchor="end" fill="#475569">beat index</text>
</svg>`;

  const legend = `<div class="legend">
    <span class="legend-item"><span class="heat-gradient"></span>low → row max (<code>#f8fafc</code> → <code>#dc2626</code>)</span>
    ${rowLegends.join('\n    ')}
  </div>`;

  return { svg, legend };
}

function resolveRequestedRange(song) {
  const beatIds = Array.isArray(song.beatIds) ? song.beatIds : [];
  const idStart = beatIds.indexOf(REQUESTED_BEAT_IDS[0]);
  const idEnd = beatIds.indexOf(REQUESTED_BEAT_IDS[1]);
  if (idStart !== -1 && idEnd !== -1) {
    return {
      startIndex: Math.min(idStart, idEnd),
      endIndex: Math.max(idStart, idEnd),
      mode: 'beat IDs 223 and 271',
    };
  }
  const maxIndex = Math.max(...REQUESTED_BEAT_IDS);
  if (song.beatCount > maxIndex) {
    return {
      startIndex: REQUESTED_BEAT_IDS[0],
      endIndex: REQUESTED_BEAT_IDS[1],
      mode: 'fallback array indices 223 and 271',
    };
  }
  return null;
}

function renderRequestedBeatsCallout(song) {
  const range = resolveRequestedRange(song);
  if (!range) {
    return `    <div class="callout">
      <h4>Requested beats 223–271</h4>
      <p>The requested beat range is not present in this Song: neither beat IDs 223 and 271 nor fallback array indices 223–271 exist (beat count ${song.beatCount}).</p>
    </div>`;
  }
  const sumRange = (values) => {
    let sum = 0;
    for (let i = range.startIndex; i <= range.endIndex; i++) {
      sum += values[i] ?? 0;
    }
    return sum;
  };
  const currentShare = sumRange(song.arms.current.beatMeanTimeShare);
  const uniformShare = sumRange(song.arms.uniform_reference.beatMeanTimeShare);
  const topMatch = (song.arms.current.summary.topRepeatedStretches ?? []).find(
    (entry) =>
      entry.startIndex === range.startIndex && entry.endIndex === range.endIndex,
  );
  const topText = topMatch
    ? `It appears in the current arm's <code>topRepeatedStretches</code> as the exact stretch key beats ${topMatch.startIndex}–${topMatch.endIndex} (IDs ${escapeHtml(topMatch.startBeatId)}–${escapeHtml(topMatch.endBeatId)}): trial count ${topMatch.trialCount}, max consecutive plays ${topMatch.maxConsecutivePlays}, max ${fmt1(topMatch.maxSeconds)} s.`
    : `It does not appear as an exact stretch key in the current arm's top 5 repeated Played Stretches.`;
  return `    <div class="callout">
      <h4>Requested beats 223–271</h4>
      <p>Matched by ${escapeHtml(range.mode)} → inclusive beat indices ${range.startIndex}–${range.endIndex}. Mean audible time share inside this range: current <strong>${fmtPctFromFraction(currentShare)}</strong> vs uniform reference <strong>${fmtPctFromFraction(uniformShare)}</strong>.</p>
      <p>${topText}</p>
    </div>`;
}

function renderHtml(report) {
  const generated = escapeHtml(report.generatedAt);
  const arms = report.method.arms;
  const trials = report.method.trialsPerSongPerArm;
  const songCount = report.songs.length;
  const excludedCount = report.excluded.length;
  const currentAgg = report.aggregate.find((arm) => arm.id === 'current');
  const failSongs = report.songs.filter((song) => song.verdict.status === 'FAIL');
  const requestedSong = report.songs.find(
    (song) => song.song_id === report.method.requestedSongId,
  );
  const excludedRequested = report.excluded.find(
    (entry) => entry.song_id === report.method.requestedSongId,
  );

  const failListHtml =
    failSongs.length === 0
      ? '<p>No Songs failed the statistical verdict (none have q &lt; 0.05 with the current arm more concentrated than the uniform reference).</p>'
      : `<ul>
${failSongs
  .map(
    (song) =>
      `        <li><a href="#song-${escapeHtml(song.song_id)}">${escapeHtml(song.title)}</a> — current ${fmt3(song.verdict.meanCurrent)} vs uniform ${fmt3(song.verdict.meanUniform)}, difference ${fmtSigned3(song.verdict.meanDifference)}, q = ${fmtProb(song.verdict.qValue)}</li>`,
  )
  .join('\n')}
      </ul>`;

  let requestedHtml;
  if (requestedSong) {
    const v = requestedSong.verdict;
    const cur = requestedSong.arms.current.summary.halfPlaybackSpan;
    const uni = requestedSong.arms.uniform_reference.summary.halfPlaybackSpan;
    requestedHtml = `<p><strong>Requested Song ${escapeHtml(requestedSong.title)} (${escapeHtml(requestedSong.song_id)}):</strong> ${statusBadge(v.status)} · current mean half-span ${fmtCi(cur.mean, cur.ci95)} vs uniform reference ${fmtCi(uni.mean, uni.ci95)} · mean difference ${fmtSigned3(v.meanDifference)} · q = ${fmtProb(v.qValue)} · target-pass rate ${fmtPctFromFraction(cur.targetPassRate)} · hot-loop rate ${fmtPctFromFraction(cur.hotLoopRate)}.</p>`;
  } else {
    requestedHtml = `<p><strong>Requested Song ${escapeHtml(report.method.requestedSongTitle)} (${escapeHtml(report.method.requestedSongId)}):</strong> not among simulated Songs${excludedRequested ? ` (excluded: ${escapeHtml(excludedRequested.reason)})` : ''}.</p>`;
  }

  let bestMitigationHtml;
  const mitigationAgg = report.aggregate.filter((arm) =>
    MITIGATION_ARM_IDS.includes(arm.id),
  );
  if (mitigationAgg.length > 0 && currentAgg) {
    const ranked = [...mitigationAgg].sort((a, b) => {
      const gainA = a.halfPlaybackSpanMean - currentAgg.halfPlaybackSpanMean;
      const gainB = b.halfPlaybackSpanMean - currentAgg.halfPlaybackSpanMean;
      return (
        b.songsImproved - a.songsImproved ||
        gainB - gainA ||
        a.armIndex - b.armIndex
      );
    });
    const best = ranked[0];
    const gain = best.halfPlaybackSpanMean - currentAgg.halfPlaybackSpanMean;
    bestMitigationHtml = `<p><strong>Best mitigation arm</strong> (by Songs improved, then mean half-span gain vs current): <strong>${escapeHtml(best.label)}</strong> (<code>${escapeHtml(best.id)}</code>) — ${best.songsImproved} of ${best.songCount} Songs improved; mean half-span gain ${fmtSigned3(gain)} vs current (${fmt3(best.halfPlaybackSpanMean)} vs ${fmt3(currentAgg.halfPlaybackSpanMean)}).</p>`;
  } else {
    bestMitigationHtml = '<p><strong>Best mitigation arm:</strong> none.</p>';
  }

  let mostConcentratedSong = null;
  for (const song of report.songs) {
    const mean = song.arms.current.summary.halfPlaybackSpan.mean;
    if (!mostConcentratedSong || mean < mostConcentratedSong.mean) {
      mostConcentratedSong = { song, mean };
    }
  }
  let concentratedHtml;
  if (mostConcentratedSong) {
    const { song, mean } = mostConcentratedSong;
    const topStretch = (song.arms.current.summary.topRepeatedStretches ?? [])[0];
    const stretchText = topStretch
      ? `; its most repeated current-arm Played Stretch is beats ${topStretch.startIndex}–${topStretch.endIndex} (IDs ${escapeHtml(topStretch.startBeatId)}–${escapeHtml(topStretch.endBeatId)}), recorded in ${topStretch.trialCount} of ${trials} trials`
      : '';
    concentratedHtml = `<p><strong>Most concentrated current-arm Song by lowest mean half-span:</strong> <a href="#song-${escapeHtml(song.song_id)}">${escapeHtml(song.title)}</a> (${escapeHtml(song.song_id)}) — mean half-span ${fmt3(mean)} of beats${stretchText}.</p>`;
  } else {
    concentratedHtml = '<p><strong>Most concentrated current-arm Song:</strong> none.</p>';
  }

  const verdictRows = report.songs
    .map((song) => {
      const v = song.verdict;
      const cur = song.arms.current.summary.halfPlaybackSpan;
      const uni = song.arms.uniform_reference.summary.halfPlaybackSpan;
      return `        <tr>
          <td><a href="#song-${escapeHtml(song.song_id)}">${escapeHtml(song.title)}</a><div class="sub">${escapeHtml(song.song_id)}</div></td>
          <td class="num">${fmt1(song.duration)}</td>
          <td class="num">${song.beatCount}</td>
          <td class="num">${fmtCi(cur.mean, cur.ci95)}</td>
          <td class="num">${fmt3(uni.mean)}</td>
          <td class="num">${fmtSigned3(v.meanDifference)}</td>
          <td class="num">${fmtProb(v.pValue)}</td>
          <td class="num">${fmtProb(v.qValue)}</td>
          <td class="num">${fmtPctFromFraction(cur.targetPassRate)}</td>
          <td class="num">${fmtPctFromFraction(cur.hotLoopRate)}</td>
          <td>${statusBadge(v.status)}</td>
        </tr>`;
    })
    .join('\n');

  const aggregateRows = report.aggregate
    .map((arm) => {
      const improved =
        arm.id === 'current' ? '—' : `${arm.songsImproved} / ${arm.songCount}`;
      return `        <tr>
          <td>${escapeHtml(arm.label)} <span class="arm-id">${escapeHtml(arm.id)}</span></td>
          <td class="num">${fmt3(arm.halfPlaybackSpanMean)}</td>
          <td class="num">${fmt3(arm.balancedBeatFractionMean)}</td>
          <td class="num">${fmtPctFromFraction(arm.targetPassRateMean)}</td>
          <td class="num">${fmtPctFromFraction(arm.hotLoopRateMean)}</td>
          <td class="num">${improved}</td>
        </tr>`;
    })
    .join('\n');

  const armLabelById = new Map(arms.map((arm) => [arm.id, arm.label]));

  const songSectionsHtml = report.songs
    .map((song) => {
      const armRows = arms
        .map((armMeta) => {
          const armData = song.arms[armMeta.id];
          const hp = armData.summary.halfPlaybackSpan;
          let qCell = '—';
          if (armMeta.id === 'uniform_reference') {
            qCell = fmtProb(song.verdict.qValue);
          } else if (MITIGATION_ARM_IDS.includes(armMeta.id)) {
            const comparison = song.armComparisons
              ? song.armComparisons[armMeta.id]
              : null;
            if (comparison) {
              qCell = `${fmtProb(comparison.qValue)}${comparison.improves ? ' (improves)' : ''}`;
            }
          }
          return `            <tr>
              <td>${escapeHtml(armMeta.label)} <span class="arm-id">${escapeHtml(armMeta.id)}</span></td>
              <td class="num">${fmtCi(hp.mean, hp.ci95)}</td>
              <td class="num">${fmt3(hp.median)}</td>
              <td class="num">${fmtPctFromFraction(hp.targetPassRate)}</td>
              <td class="num">${fmtPctFromFraction(hp.hotLoopRate)}</td>
              <td class="num">${fmt3(armData.summary.balancedBeatFraction.mean)}</td>
              <td class="num">${fmtPctFromFraction(armData.summary.max25PercentWindowShare)}</td>
              <td class="num">${fmt1(armData.summary.maxConsecutiveIdenticalStretchPlays)}</td>
              <td class="num">${fmt1(armData.summary.jumpCount)}</td>
              <td class="num">${qCell}</td>
            </tr>`;
        })
        .join('\n');

      const stretchRows = (song.arms.current.summary.topRepeatedStretches ?? [])
        .map(
          (entry) => `            <tr>
              <td class="num">${entry.startIndex}–${entry.endIndex}</td>
              <td class="num">${escapeHtml(entry.startBeatId)}–${escapeHtml(entry.endBeatId)}</td>
              <td class="num">${entry.trialCount}</td>
              <td class="num">${entry.maxConsecutivePlays}</td>
              <td class="num">${fmt1(entry.maxSeconds)}</td>
            </tr>`,
        )
        .join('\n');
      const stretchTable =
        stretchRows.length > 0
          ? `          <div class="table-wrap">
            <table>
              <thead>
                <tr><th class="num">Beat index range</th><th class="num">Beat IDs</th><th class="num">Trial count</th><th class="num">Max consecutive plays</th><th class="num">Max seconds</th></tr>
              </thead>
              <tbody>
${stretchRows}
              </tbody>
            </table>
          </div>`
          : '          <p>None recorded.</p>';

      const heat = renderHeatStrip(song);
      const requestedCallout =
        song.song_id === report.method.requestedSongId
          ? `    ${renderRequestedBeatsCallout(song)}\n`
          : '';

      return `    <section id="song-${escapeHtml(song.song_id)}" class="song-detail">
      <h3>${escapeHtml(song.title)} <span class="song-id">${escapeHtml(song.song_id)}</span> ${statusBadge(song.verdict.status)}</h3>
      <p class="meta">Duration ${fmt1(song.duration)} s · ${song.beatCount} beats · ${song.sectionCount} sections · ${song.lyricLineCount === null || song.lyricLineCount === undefined ? 0 : song.lyricLineCount} lyric lines · leading-silence offset δ ${fmt3(song.leadingSilenceOffsetSec)} s · verdict: current vs uniform reference difference ${fmtSigned3(song.verdict.meanDifference)}, raw p ${fmtProb(song.verdict.pValue)}, BH q ${fmtProb(song.verdict.qValue)}.</p>
      <h4>${report.method.arms.length}-arm metrics</h4>
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>Arm</th>
              <th class="num">Half-span mean [95% CI]</th>
              <th class="num">Median</th>
              <th class="num">Target-pass %</th>
              <th class="num">Hot-loop %</th>
              <th class="num">Balanced-beat fraction</th>
              <th class="num">Max 25%-window share</th>
              <th class="num">Max consecutive identical Played Stretch plays</th>
              <th class="num">Mean jumps</th>
              <th class="num">Improvement q vs current</th>
            </tr>
          </thead>
          <tbody>
${armRows}
          </tbody>
        </table>
      </div>
      <h4>Source-position heat strip</h4>
      <div class="chart-wrap">
${heat.svg}
      </div>
${heat.legend}
      <h4>Top repeated Played Stretches — ${escapeHtml(armLabelById.get('current') ?? 'Current Player')}</h4>
${stretchTable}
${requestedCallout}    </section>`;
    })
    .join('\n');

  const excludedRows = report.excluded
    .map(
      (entry) => `        <tr>
          <td>${escapeHtml(entry.song_id)}</td>
          <td>${escapeHtml(entry.title)}</td>
          <td>${escapeHtml(entry.status)}</td>
          <td>${escapeHtml(entry.reason)}</td>
        </tr>`,
    )
    .join('\n');
  const excludedSection =
    report.excluded.length > 0
      ? `<div class="table-wrap">
        <table>
          <thead>
            <tr><th>Song id</th><th>Title</th><th>Status</th><th>Reason</th></tr>
          </thead>
          <tbody>
${excludedRows}
          </tbody>
        </table>
      </div>`
      : '<p>None.</p>';

  const policyRows = arms
    .map((armMeta) => {
      const p = armMeta.policy;
      const s = p.settings;
      const cap =
        p.maxConsecutiveStretchPlays === null || p.maxConsecutiveStretchPlays === undefined
          ? 'unbounded (Infinity)'
          : String(p.maxConsecutiveStretchPlays);
      const local = p.localExposure
        ? `radius ${escapeHtml(p.localExposure.radiusBeats)} beats, decay ${escapeHtml(p.localExposure.decay)}`
        : 'none';
      return `          <tr>
            <td>${escapeHtml(armMeta.label)} <span class="arm-id">${escapeHtml(armMeta.id)}</span></td>
            <td>${escapeHtml(p.remainingWeight)}</td>
            <td class="num">${escapeHtml(p.sameSectionWeight)}</td>
            <td class="num">${escapeHtml(p.sameTypeWeight)}</td>
            <td class="num">${escapeHtml(p.landingFatigueDecay)}</td>
            <td class="num">${escapeHtml(cap)}</td>
            <td>${local}</td>
            <td class="num">${escapeHtml(s.remixLevel)}</td>
            <td class="num">${escapeHtml(s.shortestJumpBars)}</td>
            <td class="num">${escapeHtml(s.crossfadeBars)}</td>
            <td class="num">${escapeHtml(s.jumpBackZoneBars)}</td>
            <td class="num">${escapeHtml(s.jumpBackZoneLevel)}</td>
            <td class="num">${escapeHtml(s.escapeHotLoopAfterMinutes)}</td>
          </tr>`;
    })
    .join('\n');

  const armLabels = arms.map((armMeta) => escapeHtml(armMeta.label)).join(', ');

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Playback Unevenness — Simulated Playback Report</title>
  <style>
    :root { color-scheme: light; }
    body {
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
      max-width: 1180px;
      margin: 0 auto;
      padding: 24px 16px 48px;
      line-height: 1.5;
      color: #1a1a1a;
    }
    h1 { font-size: 1.6rem; margin-bottom: 4px; }
    h2 { font-size: 1.2rem; margin-top: 32px; }
    h3 { font-size: 1.05rem; margin-top: 28px; margin-bottom: 4px; display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
    h4 { font-size: 0.98rem; margin-top: 18px; margin-bottom: 4px; }
    .meta { color: #555; font-size: 0.9rem; }
    .sub, .song-id, .arm-id { color: #64748b; font-size: 0.82rem; font-weight: 400; }
    .table-wrap, .chart-wrap { overflow-x: auto; margin-top: 10px; }
    .chart-wrap svg { display: block; max-width: 100%; height: auto; }
    table { border-collapse: collapse; width: 100%; margin-top: 8px; font-variant-numeric: tabular-nums; }
    th, td { border: 1px solid #cbd5e1; padding: 6px 8px; text-align: left; vertical-align: top; }
    th { background: #f1f5f9; font-weight: 600; }
    td.num, th.num { text-align: right; white-space: nowrap; }
    .summary p { margin: 8px 0; }
    .badge { display: inline-block; padding: 1px 7px; border-radius: 999px; font-size: 0.78rem; font-weight: 700; letter-spacing: 0.02em; }
    .badge-pass { background: #dcfce7; color: #166534; border: 1px solid #86efac; }
    .badge-fail { background: #fee2e2; color: #991b1b; border: 1px solid #fca5a5; }
    .callout { margin: 14px 0; padding: 10px 14px; border-left: 4px solid #2563eb; background: #eff6ff; }
    .callout h4 { margin-top: 0; }
    .song-detail { border-top: 1px solid #e2e8f0; padding-top: 4px; }
    .legend { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; margin-top: 8px; font-size: 0.85rem; color: #333; }
    .legend-item { display: inline-flex; align-items: center; gap: 6px; }
    .swatch { display: inline-block; width: 12px; height: 12px; border-radius: 2px; vertical-align: middle; border: 1px solid #cbd5e1; }
    .heat-gradient { display: inline-block; width: 64px; height: 12px; border: 1px solid #cbd5e1; vertical-align: middle; background: linear-gradient(to right, #f8fafc, #dc2626); }
    .method ol { padding-left: 20px; }
    code { background: #f1f5f9; padding: 1px 4px; border-radius: 3px; }
    pre { background: #0f172a; color: #e2e8f0; padding: 10px 12px; border-radius: 4px; overflow-x: auto; }
    pre code { background: transparent; padding: 0; }
    ul { margin-top: 6px; }
  </style>
</head>
<body>
  <h1>Playback Unevenness — Simulated Playback Report</h1>
  <p class="meta">Generated ${generated} · ${songCount} simulated Song${songCount === 1 ? '' : 's'} · ${excludedCount} excluded Imported Song${excludedCount === 1 ? '' : 's'} · ${trials} trials per Song per arm · ${report.method.playbackSeconds / 60}-minute window · Arms: ${armLabels}</p>

  <h2>Findings summary</h2>
  <div class="summary">
    <p><strong>FAIL Songs (statistical verdict, q &lt; 0.05 and current half-span smaller than uniform reference):</strong> ${failSongs.length}.</p>
    ${failListHtml}
    ${requestedHtml}
    ${bestMitigationHtml}
    ${concentratedHtml}
  </div>

  <h2>Verdict table — current vs uniform-eligible reference</h2>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Song</th>
          <th class="num">Duration (s)</th>
          <th class="num">Beat count</th>
          <th class="num">Current half-span mean [95% CI]</th>
          <th class="num">Uniform-reference mean</th>
          <th class="num">Difference</th>
          <th class="num">Raw p</th>
          <th class="num">BH q</th>
          <th class="num">Target-pass %</th>
          <th class="num">Hot-loop %</th>
          <th>Verdict</th>
        </tr>
      </thead>
      <tbody>
${verdictRows}
      </tbody>
    </table>
  </div>
  <p class="caption meta">Verdict is statistical only: one-sided permutation test on mean(uniform) − mean(current) per Song, Benjamini–Hochberg FDR across simulated Songs; FAIL iff q &lt; 0.05 and meanDifference &gt; 0. Target-pass and hot-loop rates are context and do not change the verdict.</p>

  <h2>Aggregate arm table</h2>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>Arm</th>
          <th class="num">Half-span mean</th>
          <th class="num">Balanced-beat fraction</th>
          <th class="num">Target-pass %</th>
          <th class="num">Hot-loop %</th>
          <th class="num">Songs improved vs current</th>
        </tr>
      </thead>
      <tbody>
${aggregateRows}
      </tbody>
    </table>
  </div>
  <p class="caption meta">Aggregate values are arithmetic means of per-Song arm means. The PASS/FAIL verdict applies only to the current-vs-uniform-reference comparison; mitigation-arm improvements are secondary tests with BH-FDR across simulated Songs within each arm.</p>

  <h2>Per-Song detail</h2>
${songSectionsHtml}

  <h2>Excluded Imported Songs</h2>
  ${excludedSection}

  <h2>Methodology</h2>
  <div class="method">
    <ol>
      <li><strong>Playback window:</strong> each trial simulates a fresh ${report.method.playbackSeconds}-second (${report.method.playbackSeconds / 60}-minute) session on the audio clock over the exact window <code>[0, ${report.method.playbackSeconds})</code>; timers at or after ${report.method.playbackSeconds} s never fire. Every trial starts at beat 0 with fresh engine state (no Landing Fatigue, no repeat history, no local-exposure counts), with no pause, seek, or manual jumps. Each Song × arm × trial uses a fresh <code>AudioEngine</code>; the Song's Analysis, audio, and measured leading-silence offset δ are reused across arms/trials.</li>
      <li><strong>${report.method.arms.length}-arm policy table:</strong>
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Arm</th>
                <th>remainingWeight</th>
                <th class="num">sameSectionWeight</th>
                <th class="num">sameTypeWeight</th>
                <th class="num">landingFatigueDecay</th>
                <th class="num">maxConsecutiveStretchPlays</th>
                <th>localExposure</th>
                <th class="num">remixLevel</th>
                <th class="num">shortestJumpBars</th>
                <th class="num">crossfadeBars</th>
                <th class="num">jumpBackZoneBars</th>
                <th class="num">jumpBackZoneLevel</th>
                <th class="num">escapeHotLoopAfterMinutes</th>
              </tr>
            </thead>
            <tbody>
${policyRows}
            </tbody>
          </table>
        </div>
        <p class="meta">All arms use the Song's Lyrics and Song Sections (when present), and a fresh <code>AudioEngine</code>. Default PlaybackSettings: Remix Level 0.45, Shortest Jump 2 bars (8 beats), Cross-fade region length 4 bars (16 beats), Jump-Back Zone 8 bars (32 beats), Jump-Back Zone Level 0.9, Escape Hot Loop After 3 minutes. The <code>end_window_08_crossfade_4</code> arm changes only <code>jumpBackZoneLevel</code> (0.8) and <code>crossfadeBars</code> (1 bar = 4 beats); it reduces both the Jump-Back Zone attempt probability and the nominal crossfade/landing-exclusion length. In the JSON report, <code>maxConsecutiveStretchPlays: null</code> represents <code>Infinity</code> (unbounded cap).</p>
      </li>
      <li><strong>Half-playback span:</strong> the smallest number of contiguous source-beat indices whose summed occupancy carries at least 50% of total audible time (leftmost tie-break); lower means more concentrated playback. Occupancy for a beat event is the overlap of <code>[timeSec, timeSec + beat.duration)</code> with <code>[0, ${report.method.playbackSeconds})</code>, counting only events with <code>0 &lt;= timeSec &lt; ${report.method.playbackSeconds}</code>. <strong>Target-pass</strong> = span fraction ≥ 50% of beats; <strong>hot loop</strong> = span fraction &lt; 25%.</li>
      <li><strong>Balanced-beat fraction:</strong> fraction of beats whose play count lies in <code>[0.5 × meanCount, 2 × meanCount]</code>; 0 when meanCount = 0. Other per-trial metrics: maximum share in any window of <code>max(1, ceil(0.25 × beatCount))</code> beats, maximum share in any window of <code>min(64, beatCount)</code> beats, distinct-beat fraction, normalized occupancy entropy, and jump count (onJump with count &gt; 0).</li>
      <li><strong>Played Stretch repetition:</strong> beat events in audible order are split into maximal source-order runs where each next beat index equals the previous index + 1. A stretch key is <code>(startIndex, endIndex)</code>; its time is the clipped overlap of its events. Reported are the largest total trial time share for any identical exact stretch key, the largest consecutive run of the same exact stretch key, per-arm top repeated stretches grouped by each trial's longest consecutive-identical-stretch record, and up to 5 top stretches per trial by total time.</li>
      <li><strong>Uniform-eligible reference:</strong> keeps every legal gate (lyric alignment, Shortest Jump Distance, effective-crossfade landing exclusion, Jump-Back Zone jump probability, 8-beat jump spacing) but selects uniformly among eligible candidates: no quadratic earlier-beat preference, no Song Section weighting, no Landing Fatigue decay, no repeat cap, and no local-exposure penalty. It is the statistical reference for extra concentration.</li>
      <li><strong>Trials and seeds:</strong> ${trials} seeded <code>mulberry32</code> trials per Song per arm. Trial seed = <code>(20261222 + songIndex * 1000000 + armIndex * 10000 + trial) &gt;&gt;&gt; 0</code>; armIndex fixes the arm order shown in the policy table.</li>
      <li><strong>Statistics:</strong> primary endpoint is <code>halfPlaybackSpan.fractionOfBeats</code>. Per Song, a one-sided permutation test compares mean(uniform reference) − mean(current) using 10,000 deterministic label permutations (<code>p = (1 + count of permutedDifference ≥ observed) / (10000 + 1)</code>, seed <code>seedBase + songIndex * 100 + 9</code>). Benjamini–Hochberg step-up FDR is applied across simulated Songs (<code>q_i = min_{j ≥ i}(p_j × m / j)</code>, capped at 1); verdict is FAIL iff <code>qValue &lt; 0.05</code> and <code>meanDifference &gt; 0</code>, otherwise PASS. Mitigation arms are tested the same way against current with BH-FDR across simulated Songs within each arm (<code>improves</code> iff q &lt; 0.05 and meanDifference &gt; 0). Mean 95% CIs use deterministic nonparametric bootstrap (10,000 resamples, percentile 2.5%/97.5%, seed <code>seedBase + songIndex * 100 + armIndex * 10 + 1</code>); primary difference 95% CIs use independent bootstrap (10,000 resamples, seed <code>seedBase + songIndex * 100 + 10</code>); rates use 95% Wilson intervals with z = ${WILSON_Z}. Sample standard deviation uses n − 1 (0 for n = 1).</li>
      <li><strong>Audible timing note:</strong> audible timing comes from <code>AudioEngine</code>'s <code>onBeatChange</code> timeline. Crossfade fade-out tails are not separately counted; fade-in beats are counted.</li>
      <li><strong>Source query:</strong> <code>${escapeHtml(report.method.sourceQuery)}</code>.</li>
      <li><strong>Reproduction</strong> (run from <code>application/frontend</code>, requires <code>DATABASE_URL</code> and <code>ffmpeg</code> on PATH):
        <pre><code>node scripts/simulate-playback-unevenness.mjs</code></pre>
      </li>
    </ol>
  </div>
</body>
</html>
`;
}

// Invoked last: the fake clock/window state must be initialized before main()
// touches the transpiled engine.
main().catch((err) => {
  console.error(err instanceof Error ? (err.stack ?? err.message) : err);
  process.exitCode = 1;
});
