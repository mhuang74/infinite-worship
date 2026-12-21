# Song Section Mode — Implementation and Simulation Summary

Generated: 2026-12-20T23:36:24.649Z

## Implementation

- Added `application/frontend/scripts/simulate-song-section-mode.mjs` — a plain Node ESM simulation script.
  - Transpiles the real `src/lib/audio.ts`, `src/lib/lrc.ts`, `src/lib/sections.ts`, and `src/lib/types.ts` with the in-repo TypeScript compiler (same options as `zen-tests/engine-harness.mjs`: CommonJS, ES2021, `esModuleInterop`), then removes the temp directory in `finally`.
  - Requires `DATABASE_URL`; queries `songs WHERE source = 'sow' ORDER BY title` with a `pg` Pool (SSL disabled when `sslmode=disable`, otherwise `{ rejectUnauthorized: true }`).
  - Ready Songs missing media URLs or usable Song Sections go to `excluded`; non-ready Songs are listed with status and `failure_reason`.
  - Fetches each candidate's Analysis JSON (must have non-empty `segments`) and LRC (fetch/parse failure degrades to `null` with a warning, mirroring `player.ts`).
  - Measures the leading-silence offset δ from each Song's real audio via `ffmpeg` (`-ac 1 -ar 44100 -f f32le pipe:1`) using the real `estimateLeadingSilenceOffset`; builds an exact-δ synthetic buffer per Song and asserts the engine reproduces δ within `1e-9`.
  - Drives `AudioEngine` under a fake audio clock/timer pump and stub `AudioContext` (document left undefined, `NODE_ENV=production`), counting `onJump` events with `count > 0`.
  - Runs 25 paired trials per Song per arm with `mulberry32` seeds `20261221 + songIndex * 100 + trial`, 600 s playback window per trial.
  - Computes mean/median/min/max/sample stddev and 95% CI (`t_24 = 2.0639`), per-Song delta and percent change, and aggregate means across Songs; writes both report files only after all Songs complete.

## Simulation

- Scope: 12 ready Imported Songs simulated; 1 failed Imported Song excluded (`願天歡喜` — `status=failed: upload expired: analysis never completed (orphaned upload reaped after $1 h)`).
- Arms: Baseline = current Player default (lyric alignment, Song Section Mode off); Song Section Mode = same engine with sections passed and `setSectionMode(true)`.
- Playback window: 600 s (10 minutes) per trial; 25 trials per arm per Song.

### Aggregate (expected jumps per 10 minutes)

| Metric | Baseline | Song Section Mode | Change |
|---|---:|---:|---:|
| Mean jumps | 10.06 | 0.45 | −9.60 (−95.5%) |

### Per-Song results

| Song | Duration (s) | Sections | Lyric lines | Baseline mean (95% CI) | Section Mode mean (95% CI) | Change |
|---|---:|---:|---:|---:|---:|---:|
| Here I Bow | 252.4 | 8 | 37 | 4.16 [3.35, 4.97] | 0.88 [0.34, 1.42] | −3.28 (−78.8%) |
| I Will Sing Hallelujah [我要唱哈利路亞] | 311.6 | 7 | 35 | 5.76 [4.92, 6.60] | 0.00 [0.00, 0.00] | −5.76 (−100.0%) |
| 一切歌頌讚美 | 382.3 | 7 | 28 | 38.88 [36.91, 40.85] | 1.16 [0.81, 1.51] | −37.72 (−97.0%) |
| 何等恩典 | 283.2 | 7 | 34 | 1.72 [1.22, 2.22] | 0.00 [0.00, 0.00] | −1.72 (−100.0%) |
| 來歡呼來讚美 | 186.2 | 8 | 20 | 9.36 [8.28, 10.44] | 0.76 [0.44, 1.08] | −8.60 (−91.9%) |
| 唯有主耶穌的寶血 | 87.1 | 1 | 11 | 10.04 [9.00, 11.08] | 0.00 [0.00, 0.00] | −10.04 (−100.0%) |
| 喜樂泉源 | 225.4 | 8 | 32 | 12.88 [11.63, 14.13] | 1.12 [0.82, 1.42] | −11.76 (−91.3%) |
| 寧靜谷 | 379.6 | 3 | 17 | 4.88 [4.05, 5.71] | 0.00 [0.00, 0.00] | −4.88 (−100.0%) |
| 得勝的宣告 | 259.5 | 11 | 44 | 11.92 [10.87, 12.97] | 0.72 [0.42, 1.02] | −11.20 (−94.0%) |
| 得勝的歌 | 314.5 | 10 | 46 | 18.72 [16.29, 21.15] | 0.00 [0.00, 0.00] | −18.72 (−100.0%) |
| 讓讚美飛揚 [古典版] | 261.4 | 7 | 31 | 2.36 [1.74, 2.98] | 0.80 [0.44, 1.16] | −1.56 (−66.1%) |
| 阿爸天父 | 365.2 | 17 | 46 | 0.00 [0.00, 0.00] | 0.00 [0.00, 0.00] | 0.00 (n/a) |

### Key takeaways

- Restricting automatic jump points to Song Sections reduces expected jumps from ~10.1 to ~0.5 per 10 minutes (−95.5% aggregate).
- 5 of 12 Songs produce zero expected jumps in Song Section Mode.
- 阿爸天父 produces zero jumps in both arms (n/a percent change).
- Detailed machine-readable data: `docs/reports/song-section-mode-simulation.json`; self-contained HTML report: `docs/reports/song-section-mode-simulation.html`.
