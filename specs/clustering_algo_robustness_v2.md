# Harden worker jump-candidate analysis (v2)

## Context

Review of `delivery/worker/jukebox/remixatron.py` and `delivery/worker/handler.py` found correctness and operational defects: deterministic short-song and degenerate-feature crashes become SQS retries/DLQ alarms; ad-hoc linear-algebra repairs break symmetry or hide NaN; the legacy `play_vector` precompute dominates runtime; and automatic cluster selection uses an accidental `k * (segments / k)` cancellation. This plan supersedes `specs/clustering_algo_robustness.md`.

End state: every worker `AnalysisInputError` becomes a deterministic Song `failed` status with a useful reason; valid songs never hit the clustering/candidate crashes; the spectral graph is symmetric and finite by construction; no million-entry legacy precompute runs in Lambda; jump candidates keep the same public JSON fields.

## Approach

### 1. Separate invalid audio from internal failures

- Add `class AnalysisInputError(Exception)` in `delivery/worker/jukebox/remixatron.py` and export it from `delivery/worker/jukebox/__init__.py`.
- In `InfiniteJukebox.__init__`, change `start_beat` default to `0`; add optional `max_duration_seconds=None`; remove the unused `use_v1` argument and `__compute_best_cluster` v1 path.
- Make `starting_beat_cache=None` mean "no cache". For a provided non-empty cache, require a finite 2-D array of shape `(n, 2)` with nonnegative times sorted nondecreasing; invalid input raises `ValueError`. Delete the `.npy` write block at `remixatron.py:262-267`.
- Add helper `_load_audio(filename)` around `librosa.load`:
  - run a one-time process decoder preflight that decodes a valid in-memory tiny WAV; if that fails, raise `RuntimeError` (infrastructure) so handler retries instead of marking songs failed;
  - catch decoder input failures (`soundfile`/`audioread` decode errors, `EOFError`) and convert to `AnalysisInputError(f"could not decode audio: {exc}")`;
  - let `MemoryError`, `ImportError`, `OSError`, and backend/infrastructure `RuntimeError` propagate.
- After `librosa.effects.trim`, treat an empty result, a signal shorter than `MIN_ANALYSIS_SAMPLES = 2048` samples, or a signal whose maximum absolute sample is `<= 1e-6` (-120 dBFS) as `AnalysisInputError`. This is required because `librosa.effects.trim` with default `ref=np.max` leaves digital silence untrimmed.
- Record full original duration as `self.source_duration`; keep `self.duration` as the trimmed duration for public API/JSON compatibility. Record `self.trimmed_duration = self.duration` and `self.trim_offset_seconds = start_sample / sr` from `librosa.effects.trim`. If `max_duration_seconds` is set and `self.source_duration` exceeds it, raise `AnalysisInputError` before CQT/MADMOM.
- In `handler._analyze`, construct `InfiniteJukebox(..., starting_beat_cache=None, max_duration_seconds=MAX_SONG_SECONDS)`; remove the `numpy` import and `np.array([])` workaround. Catch `AnalysisInputError` around construction and raise `AnalysisError(str(exc)) from exc`. Keep unexpected exceptions on the existing retry/DLQ path. Retain a post-construction duration guard using `jukebox.source_duration`.

### 2. Build beats and jump candidates from explicit boundaries

- Validate beat output before feature sync: if `downbeats` is empty, non-finite, or not `(N, 2)`, raise `AnalysisInputError("beat tracking found no beats")`.
- Build one shared boundary array from integer frames:
  `boundaries = np.unique(np.clip(np.concatenate(([0], btz.astype(int), [C.shape[1]])), 0, C.shape[1]))`.
  Require `boundaries.size >= 3`, all derived starts strictly increasing and `< self.trimmed_duration`, and every beat duration `> 0`; otherwise raise `AnalysisInputError("audio has too few beats to analyze")`.
- Sync CQT (`aggregate=np.median`), MFCC, and RMS against `boundaries` with `pad=False`, so all three have exactly `B = boundaries.size - 1` columns. Derive starts from `boundaries[:-1]`, intermediate durations from `np.diff(frames_to_time(boundaries))`, and set the last beat duration to `self.trimmed_duration - starts[-1]`.
- Guard `tempo`: if `librosa.feature.tempo` returns non-finite or nonpositive, store `0.0`.
- Recurrence construction must not assume `width=3` is valid:
  - if `B < 5`, use zero affinity `Rf = np.zeros((B, B))` (the path matrix still supplies local similarity);
  - if `Csync` is non-finite or has fewer than two distinct columns, use zero affinity;
  - otherwise use `width = min(3, max(1, (B - 1) // 2 - 1))` and call `librosa.segment.recurrence_matrix(Csync, width=width, mode="affinity", sym=True)`;
  - if librosa raises `ParameterError` containing `"Cannot estimate bandwidth from an empty graph"`, fall back to zero affinity.
- After clustering, build beat dictionaries with `start`, `duration`, `cluster`, `amplitude`, `segment`, `is`, `id`, `quartile`. Validate `0 <= start_beat < len(info)` and `len(info) - start_beat >= 2`; otherwise raise `AnalysisInputError`. Compute `fade` as the last beat index meeting the amplitude threshold; if `fade < start_beat + 1`, set `fade = min(len(info) - 1, start_beat + 1)`. Slice `info[start_beat:fade + 1]`.
- Recompute contiguous `segment` ids and `is` positions on retained beats, assign ids with `enumerate`, and compute `quartile = min(3, (id * 4) // len(beats))`. Set `loop_bounds_begin = 0` after slicing.
- Add pure helper `_build_jump_candidates(beats)`:
  - for each beat, target is `i + 1`; for the last beat use the wrap search (`same cluster`, `j % 4 == (last_id + 1) % 4`, `j <= len(beats) / 2`) with fallback `0`;
  - group beat ids once by `(cluster, is, id % 4)`; for each beat select the target group, excluding `cid == target_id` and `beats[cid]["segment"] == beat["segment"]`, preserving ascending id order;
  - assign `jump_candidates=[]` when no matches exist.
- Delete `last_chance`, `outro`, `next`, all `play_vector` construction, random sequence selection, `raw_audio` int16 copy, per-beat `buffer`/`start_index`/`stop_index`, and unused `random`/`collections`/`math` imports. Update the class docstring. `self.segments` remains `max(segment) + 1` for diagnostics only.

### 3. Replace spectral heuristics with guarded linear algebra

- Replace `symmetrize_matrix` and `timelag_filter` smoothing with `_smooth_affinity(R, size=7)`: for each upper diagonal `offset >= 1`, apply `scipy.ndimage.median_filter(..., mode="nearest")` and mirror to the lower diagonal; copy the main diagonal unchanged. Return an exactly symmetric array.
- Validate `np.isfinite(path_distance).all()`. Set `sigma = max(float(np.median(path_distance)), np.finfo(np.float64).eps)` and compute `path_sim = np.exp(-np.minimum(path_distance / sigma, 745.0))`.
- Guard `mu`: compute its denominator first and use `mu = 0.0` when the denominator is zero. Validate `A = mu * Rf + (1 - mu) * R_path` is finite.
- Add `_normalized_laplacian(A)`:
  - require square and finite `A`; symmetrize `A = 0.5 * (A + A.T)`;
  - compute `degree = A.sum(axis=1)`; for positive degrees use `1 / sqrt(degree)`; for zero-degree vertices set the normalized Laplacian row and column to `0`;
  - compute `L = np.eye(n) - (inv_sqrt[:, None] * A) * inv_sqrt[None, :]`, then `L = 0.5 * (L + L.T)` and `np.ascontiguousarray(L)` with isolated rows/columns zeroed.
- Before spectral work, if `B < 3` in auto mode, assign one cluster/all-zero labels. Before `eigh`, if fewer than two vertices have positive degree or `not np.any(A > 0)`, return one cluster/all-zero labels instead of requesting arbitrary eigenvectors.
- Replace all-eigenvector `eigh` with:
  - `k_max = min(48, B - 1)` for auto clustering, or the validated requested `k` for fixed clustering;
  - `_, evecs = scipy.linalg.eigh(L, subset_by_index=[0, k_max - 1], check_finite=True)`;
  - remove the post-`eigh` `median_filter(evecs)`.
- Replace `Cnorm` division with `_normalize_embedding(evecs, Cnorm, k)`: normalize each row by the `k`-th cumulative norm, setting zero-norm rows to zero. Import `scipy.ndimage` and `scipy.linalg` explicitly.

### 4. Repair automatic cluster selection

- Rewrite `__segment_stats_from_labels` using contiguous runs: include the final run, and compute the ratio against the number of distinct labels actually present.
- Auto selection is descending `k` in `range(min(48, B - 1), 1, -1)`:
  - fit `KMeans(n_clusters=k, max_iter=300, random_state=0, n_init=20)`;
  - skip when `len(unique labels) != k` or silhouette is undefined;
  - compute `silhouette_avg = sklearn.metrics.silhouette_score(X, labels)`;
  - score `silhouette_avg * min(ratio, 4.0) * orphan_scaler`, where `orphan_scaler = 0.8` when `min_segment_len == 1`, else `1.0`;
  - initialize `best_score = -inf`; use strict `>` so exact score ties keep the higher `k`; update the docstring to state higher `k` is only an exact-tie preference.
  - if no candidate is valid, return `(1, np.zeros(B, dtype=int))`.
- Fixed clusters: require integer `1 <= k <= B`; use the same KMeans settings; if `k == 1`, labels are all zero; set `self.clusters` to the number of unique labels returned.
- `self.clusters` is always an integer; `seg_ids` always has length `B`.

## Critical files & anchors

- `delivery/worker/jukebox/remixatron.py:168-198` — replace symmetrizer; add `_smooth_affinity`, `_normalized_laplacian`, `_normalize_embedding`.
- `delivery/worker/jukebox/remixatron.py:220-308` — decode/silence/length/duration handling, cache validation, boundary construction.
- `delivery/worker/jukebox/remixatron.py:300-378` — guarded recurrence, sigma/mu/Laplacian/eigh/Cnorm.
- `delivery/worker/jukebox/remixatron.py:430-721` — beat slicing, candidate helper, remove dead `next`/play-vector/outro.
- `delivery/worker/jukebox/remixatron.py:736-1006` — replace auto-cluster stats/selection and remove v1/dead helpers.
- `delivery/worker/handler.py:288-311` — pass `max_duration_seconds`, drop `starting_beat_cache=np.array([])`, translate `AnalysisInputError`.

## Verification

Run from `delivery/worker` (dependencies installed per `pip install -e .`):

```bash
python -m unittest test_remixatron test_handler
```

Add/update deterministic tests in `delivery/worker/test_remixatron.py`:

1. `_smooth_affinity` returns exact symmetry and leaves the main diagonal unchanged; `_normalized_laplacian` returns a finite, exactly symmetric matrix for an affinity with an isolated vertex.
2. Sigma edge case: all-equal MFCC path distances produce finite `path_sim` and affinity; zero `mu` denominator leaves finite `A`.
3. `_segment_stats_from_labels([0, 0, 1, 1, 2])` reports `min_segment_len == 1`.
4. `_build_jump_candidates` excludes the target ordinal beat and same-segment beats; one segment yields `[]` without raising.
5. Short-song recurrence: `B` from 2 through 8 and identical/constant `Csync` for `B >= 9` do not raise; auto clustering returns valid labels.
6. Zero-affinity/zero-Laplacian graph returns one cluster/all-zero labels, not arbitrary KMeans labels.
7. Silent/too-short input raises `AnalysisInputError` before CQT/KMeans; `librosa.effects.trim` leaving all-zero audio is covered.
8. `starting_beat_cache=None` runs without `.npy` output; malformed non-empty cache raises `ValueError`.
9. Handler: patching `jukebox.InfiniteJukebox` to raise `AnalysisInputError` marks the row `failed` and returns `"failed"`; mocking the constructor asserts `max_duration_seconds=MAX_SONG_SECONDS` and `starting_beat_cache=None`.
10. Delete the existing `TestMatrixSymmetrization` test class in `delivery/worker/test_remixatron.py` when `symmetrize_matrix` is removed.

Also run one scaled-down end-to-end check with a temporary silent WAV under `/tmp`: `InfiniteJukebox` raises `AnalysisInputError` with a silent/empty-audio message rather than entering CQT/KMeans. Do not validate clustering with pure sine tones; use helper tests.

## Assumptions & contingencies

- Analysis JSON keeps existing public fields and beat timestamps stay on the trimmed analysis timeline. `duration` remains the trimmed duration for backward compatibility; `source_duration` is internal and used only for the duration ceiling.
- Songs with no beats or fewer than two retained beats fail deterministically with `AnalysisInputError`; short 2-beat songs can still return empty candidate lists.
- If a candidate cluster count yields fewer unique labels than requested, skip that `k` rather than forcing misleading `self.clusters`.
