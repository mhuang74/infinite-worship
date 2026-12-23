# Clustering Algorithm Robustness v2 — Implementation Summary

Date: 2026-12-23

Spec: `specs/clustering_algo_robustness_v2.md`
Worker commit: `c6a5745` (`Harden worker jump-candidate analysis`)

## Scope

Hardened the worker's audio-analysis pipeline so bad or pathological input fails deterministically as an input error instead of crashing the Lambda, while infrastructure failures continue to retry. Replaced fragile spectral heuristics and the legacy `play_vector` precompute with guarded linear algebra, explicit beat boundaries, and pure jump-candidate construction. Added a 12-song before/after comparison report and a browser review demo that plays both clusterings through the real `AudioEngine`.

## Implementation

### Input validation and error separation (`delivery/worker/jukebox/remixatron.py`)

- Added and exported `AnalysisInputError` (`jukebox/__init__.py`).
- Added a one-time decoder preflight using a valid in-memory tiny WAV; decoder backend failure raises `RuntimeError` (infrastructure, retried by SQS redrive).
- `_load_audio` translates soundfile/audioread decode failures and `EOFError` into `AnalysisInputError`; lets `MemoryError`, `ImportError`, `OSError`, and backend/infrastructure `RuntimeError` propagate.
- `InfiniteJukebox.__init__` now accepts `starting_beat_cache=None` and `max_duration_seconds=None`; removed the `use_v1` path.
- `starting_beat_cache=None` means no cache and writes no `.npy` file. Non-empty caches must be finite, 2-D `(n, 2)`, nonnegative, and nondecreasing in time; invalid caches raise `ValueError`.
- Records `source_duration`, `trimmed_duration`, and `trim_offset_seconds`; rejects empty/too-short (`< 2048` samples)/silent audio and source duration over the configured ceiling before feature extraction.
- Validates downbeat output (`(N, 2)`, nonempty, finite) and builds explicit unique clipped beat boundaries from `[0, beat frames, C.shape[1]]`.
- Syncs CQT, MFCC, and RMS against the same boundaries with `pad=False`; validates aligned feature columns and strictly increasing starts/durations.
- Handles tempo non-finite/nonpositive values by reporting `0.0`.

### Guarded spectral clustering (`delivery/worker/jukebox/remixatron.py`)

- Added pure helpers exposed at module level and as class static methods:
  - `_smooth_affinity(R, size=7)` — median-smooths upper diagonals, mirrors lower diagonals, preserves the main diagonal, exact symmetry.
  - `_normalized_laplacian(A)` — handles isolated vertices and zero affinity; rejects non-finite input.
  - `_normalize_embedding(evecs, Cnorm, k)` — normalizes embeddings with zero-norm rows left zero.
  - `_segment_stats_from_labels(labels)` — computes segment/cluster ratio and minimum segment length from contiguous runs, including trailing runs.
  - `_build_jump_candidates(beats)` — groups beat ids once by `(cluster, is, id % 4)`, selects the target group for `i + 1` (last beat uses the wrap search), excludes the target ordinal and same-segment beats, preserves ascending arrival order, and assigns `[]` when no candidate exists.
- Recurrence affinity short-circuits to zero for fewer than 5 beats, non-finite features, or fewer than two distinct synced feature columns. Uses `width = min(3, max(1, (B - 1) // 2 - 1))` for `B >= 5`; catches only the empty-graph `ParameterError`.
- Path affinity uses guarded sigma (epsilon floor) and bounded exponent; combination affinity guards zero denominator and no-recurrence cases.
- Clustering returns one zero-label cluster when the graph has fewer than two positively connected vertices or no positive edges; supports fixed `clusters` validation.
- Automatic cluster selection loops `n_clusters` from `min(48, B - 1)` down to `2`, skips duplicate-label KMeans results and invalid silhouettes, and scores candidates by:
  `silhouette_avg * min(segment_ratio, 4.0) * orphan_scaler`, where `orphan_scaler = 0.8` for a candidate containing a one-beat segment, else `1.0`.
- Beat construction, fade truncation, segment compaction, and `jump_candidates` now use the shared explicit intervals and pure helper.
- Removed the legacy `play_vector` precompute, raw-audio int16 copies, `outro`, `next`, `last_chance`, and per-beat raw buffer fields; retains playback-facing `beats` (`start`, `duration`, `cluster`, `segment`, `jump_candidates`, `id`, `quartile`).

### Handler integration (`delivery/worker/handler.py`)

- Calls `InfiniteJukebox(..., starting_beat_cache=None, max_duration_seconds=MAX_SONG_SECONDS)`.
- Catches `AnalysisInputError` and converts it to `AnalysisError` so invalid input marks the Song `failed` with `failure_reason` and does not redrive.
- Retains the post-construction source-duration guard using `jukebox.source_duration`.
- Removed the handler's numpy-backed empty beat-cache construction.

### Tests (`delivery/worker/test_remixatron.py`, `delivery/worker/test_handler.py`)

Added deterministic stdlib `unittest` coverage for:

- Exact symmetric affinity smoothing, diagonal preservation, non-square rejection.
- Normalized Laplacian isolated vertices / zero affinity / non-finite rejection.
- Zero-norm embedding normalization.
- Path-affinity edge cases and non-finite rejection.
- Trailing segment counting and contiguous segment stats.
- Jump-candidate exclusion, ascending arrival order, and single-segment empty lists.
- Short/constant-feature spectral robustness, zero-affinity single-cluster fallback, fixed-cluster validation.
- Silent/too-short/over-limit inputs and malformed cache validation.
- Handler `AnalysisInputError` → terminal `failed` behavior, duration ceiling/no-cache arguments, hash-keyed analysis writes, connect seam, and reaper isolation.

## Clustering comparison report

Generated from the 12 ready Imported Songs (`source = 'sow'`, `status = 'ready'`), comparing existing production Analysis JSONs from R2 (before) with locally rerun new `InfiniteJukebox` output on the same source MP3s (after):

- `docs/reports/clustering-algorithm-comparison.md`
- `docs/reports/clustering-algorithm-comparison.json`

Key results:

| Metric | Before | After |
|---|---:|---:|
| Songs analyzed | 12/12 | 12/12 |
| Distinct clusters total | 440 | 59 (-86.6%) |
| Mean / median clusters per song | 36.7 / 42.5 | 4.9 / 3.5 |
| Aligned segments total | 951 | 232 (-75.6%) |
| Orphan segments total | 21 | 11 |
| Jumpable beats | 39.5% | 35.2% |
| Total jump candidates | 6,211 | 3,817 (-38.5%) |
| Mean cluster ARI (aligned) | — | 0.174 |

Method/caveats recorded in the report:

- New default `start_beat=0` emits one additional lead-in beat versus the old `start_beat=1` output; new beat count is old + 1 for all 12 songs. Old beat `i` aligns to new beat `i + 1`; 5,654/5,667 starts match within 1 ms, max difference 58 ms.
- Aligned metrics compare old beats with new beats `[1:]`; ARI is label-permutation invariant.
- Trimmed durations and tempos matched exactly across all 12 songs.

## Browser review demo

Added `delivery/webapp/demo/clustering/`:

- `index.html`, `style.css`, `app.js` — review UI with all 12 songs, before/after mode toggle, dual cluster timelines, cluster legends with hover highlighting, click-to-seek, linked before/after beat highlight, live current-beat details, actual engine jump log, jump opportunity/force-jump controls, and playback settings.
- `lib/audio.js`, `lib/sections.js`, `lib/hotLoop.js` — browser ESM compilations of the existing frontend `AudioEngine` and helpers. `index.html` defines `window.process = { env: { NODE_ENV: 'production' } }` before module loading to satisfy `audio.ts` dev-log guards.
- `server.py` — stdlib HTTP server bound to `0.0.0.0:8081`, serving the page plus `/data/` and `/audio/` from `IW_DEMO_DATA` (default `/tmp/iw-demo`).
- Demo data under `/tmp/iw-demo`: 12 audio files, 12 old Analysis JSONs fetched from R2, 12 regenerated new Analysis JSONs, and `meta.json` built from the comparison report.

Run command:

```bash
IW_DEMO_DATA=/tmp/iw-demo python delivery/webapp/demo/clustering/server.py
```

Demo verification: all 12 songs loaded in Chromium with expected old/new beat counts and cluster counts; playback, mode switching, pause/resume, seeking, song switching, and actual engine jump logging were exercised.

## Verification

Executed after the final worker changes:

- `cd delivery/worker && python -m unittest test_remixatron test_handler` — **36 tests, OK** (5.2s; expected librosa n_fft warnings on short test signals).
- Comparison run: **12/12 songs succeeded**, all before/after JSONs validated against report beat/cluster counts.
- Browser demo check: **12/12 songs loaded**, old/new tracks and legends present, playback/jumps/mode switching verified.
- Demo server check: `http://127.0.0.1:8081/` and `/data/meta.json` return **200**; server listens on `0.0.0.0:8081`.

## Notes and limits

- The new automatic cluster scoring strongly favors coarser partitions (`min(ratio, 4.0)` cap); the comparison report surfaces the resulting cluster/segment reduction and lower aggregate jump-candidate coverage as an explicit review finding rather than hiding it.
- Demo audio and analysis data live under `/tmp/iw-demo` for local review; the static demo source is in the worktree, while the data directory is ephemeral. Regenerate or point `IW_DEMO_DATA` elsewhere if `/tmp` is cleared.
- The demo's new analyses were rerun with the current worker code and local dependencies; elapsed times differed from the earlier report run due local CPU contention, but beat/cluster outputs match the report counts.
