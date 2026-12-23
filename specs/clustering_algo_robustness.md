# Harden worker jump-candidate analysis

## Context

Review of `delivery/worker/jukebox/remixatron.py` and `delivery/worker/handler.py` found these correctness and operational defects:

- **Deterministic crashes become DLQ alarms.** Short songs (<~48 beats) make auto-clustering request `n_clusters=48` from fewer samples, and `silhouette_score` rejects `k == n_samples`; silent/constant audio makes `sigma = median(path_distance) == 0`, producing NaN affinities; songs with no matching segments hit `min([])` when rewriting the last beat's `next`. All raise generic exceptions, so `process_record` retries three times, pages the DLQ alarm, and leaves the Song `pending` instead of `failed`.
- **Ad-hoc linear-algebra repairs.** `R_smoothed` is asymmetric because `timelag_filter` zero-pads lag diagonals; `symmetrize_matrix` averages it back in an O(n²) Python loop. The normalized Laplacian is then checked with `np.allclose`, where NaN masquerades as "not Hermitian"; eigenvectors are median-filtered after `eigh`, which breaks orthonormality and is not required for solver stability.
- **Off-by-one and dead compute.** Default `start_beat=1` slices away the first beat but `loop_bounds_begin=1` is then used against reindexed 0-based ids, excluding beat 0 from candidates and giving an out-of-range fallback. Every run also allocates a 1,048,576-entry `play_vector`, full int16 audio copy, per-beat buffers, and a temporary `.npy` cache that the serverless Player never reads. `random.randrange(16, max_sequence_len, 4)` crashes for tempos below ~40 bpm.
- **Cluster-selection defects.** `__segment_stats_from_labels` drops the final segment when computing minimum run length; the score `n_clusters * (segments / n_clusters)` cancels `n_clusters` contrary to its stated objective; ties select lower `k` despite the comment preferring higher `k`.
- **Reported separately (not changed by this plan):** `beat.start` is on the trimmed analysis timeline, while the Player starts source audio at `beat.start` without the leading-silence offset (`delivery/webapp/src/lib/audio.ts:1032`); lyrics/sections compensate with `estimateLeadingSilenceOffset`, audio scheduling/seek/visualization do not. Fixing this requires a webapp timeline change.

End state: every worker `AnalysisInputError` becomes a deterministic Song `failed` status with a useful reason; valid songs never hit the clustering/candidate crashes; the spectral graph is symmetric and finite by construction; no million-entry legacy precompute runs in Lambda; jump candidates remain the same public JSON fields.

## Approach

### 1. Separate invalid audio from internal failures

- Add `class AnalysisInputError(Exception)` in `delivery/worker/jukebox/remixatron.py` and export it from `delivery/worker/jukebox/__init__.py`.
- In `InfiniteJukebox.__init__`, change `start_beat` default to `0`; add optional `max_duration_seconds=None`; remove the unused `use_v1` argument and `__compute_best_cluster` v1 path.
- Make `starting_beat_cache=None` mean "no cache". If a provided cache is non-empty, require a finite 2-D array of shape `(n, 2)` with nonnegative times; invalid shape raises `ValueError`. Delete the `.npy` write block at `remixatron.py:262-267` (the Lambda temp dir is discarded and nothing reads the file).
- In `__process_audio`, load the full audio in a `try/except`; convert decoder errors (everything except `MemoryError`) to `AnalysisInputError(f"could not decode audio: {exc}")`. Treat an empty array or an all-silent trimmed result as `AnalysisInputError`.
- Keep full original duration as `self.duration`; record `self.trimmed_duration` and `self.trim_offset_seconds = start_sample / sr` from `librosa.effects.trim`. If `max_duration_seconds` is set and `self.duration` exceeds it, raise `AnalysisInputError` before CQT/MADMOM.
- In `handler._analyze`, construct `InfiniteJukebox(..., starting_beat_cache=None, max_duration_seconds=MAX_SONG_SECONDS)`; remove the `numpy` import and the `np.array([])` workaround. Catch `AnalysisInputError` around construction and raise `AnalysisError(str(exc)) from exc` so the existing deterministic-failure path marks the Song `failed`. Keep unexpected exceptions on the existing retry/DLQ path. Retain the post-construction duration guard as a cheap assertion.

### 2. Build beats and jump candidates from explicit boundaries

- Validate beat output before feature sync: if `downbeats` is empty or not `(N, 2)`, raise `AnalysisInputError("beat tracking found no beats")`.
- Build one shared boundary array from integer frames:
  `boundaries = np.unique(np.clip(np.concatenate(([0], btz.astype(int), [C.shape[1]])), 0, C.shape[1]))`.
  Require `boundaries.size >= 3` (at least two beat intervals), otherwise raise `AnalysisInputError`. Sync CQT (`aggregate=np.median`), MFCC, and RMS against this array with `pad=False`, so all three have exactly `B = boundaries.size - 1` columns. Derive starts from `boundaries[:-1]`, intermediate durations from `np.diff(frames_to_time(boundaries))`, and set the last beat's duration to `self.trimmed_duration - starts[-1]`; this removes the old `zip(range(len(btz)), ...)` truncation/dropped-last-interval behavior, keeps every cluster label aligned to its beat, and ends the final beat at the exact trimmed-audio end.
- Guard `tempo`: if `librosa.feature.tempo` returns non-finite or nonpositive, store `0.0`; no downstream arithmetic may depend on tempo.
- After clustering, build beat dictionaries with `start`, `duration`, `cluster`, `amplitude`, `segment`, `is`, `id`, `quartile`. Slice `info[start_beat:fade + 1]`; validate `0 <= start_beat < len(info)` and `fade >= start_beat`. If the amplitude fade heuristic would leave fewer than two beats, retain all beats from `start_beat` (the Player needs two beats for crossfade). Recompute contiguous `segment` ids and `is` positions on the retained beats, assign ids with `enumerate`, and compute `quartile = min(3, (id * 4) // len(beats))`. Set `loop_bounds_begin = 0` after slicing.
- Add pure helper `_build_jump_candidates(beats)`:
  - for each beat, target is `i + 1`; for the last beat use the existing wrap target search (`same cluster`, `j % 4 == (last_id + 1) % 4`, `j <= len(beats) / 2`) with fallback `0`, never an out-of-range index;
  - group beat ids once by `(cluster, is, id % 4)`; for each beat select the target group, excluding `cid == target_id` and `beats[cid]["segment"] == beat["segment"]`, preserving ascending id order.
  - assign `jump_candidates=[]` when no matches exist.
- Delete `last_chance`, `outro`, `next`, all `play_vector` construction, random sequence selection, `raw_audio` int16 copy, per-beat `buffer`/`start_index`/`stop_index`, and the unused `random`/`collections`/`math` imports. Update the class docstring to remove the removed attributes. `self.segments` remains as `max(segment) + 1` for diagnostics only.

### 3. Replace spectral heuristics with guarded linear algebra

- Replace `symmetrize_matrix` and `timelag_filter` smoothing with a helper `_smooth_affinity(R, size=7)` that applies `scipy.ndimage.median_filter(..., mode="nearest")` independently to each diagonal and mirrors the upper diagonal to the lower. The result is exactly symmetric by construction; remove the Python double loop and the commented save/load contiguity hack.
- Before the path matrix: validate `np.isfinite(path_distance).all()`. Set `sigma = max(float(np.median(path_distance)), np.finfo(np.float64).eps)` and compute `path_sim = np.exp(-np.minimum(path_distance / sigma, 745.0))`. This makes silent/constant beats finite.
- Guard `mu`: compute its denominator first and use `mu = 0.0` when the denominator is zero. Validate the resulting affinity is finite.
- Add `_normalized_laplacian(A)`:
  - require square, finite `A`; symmetrize `A = 0.5 * (A + A.T)`;
  - compute `degree = A.sum(axis=1)`; for positive degrees use `1 / sqrt(degree)`, and for zero-degree vertices set the normalized Laplacian row and column to `0` (including diagonal) instead of dividing by zero;
  - return `np.ascontiguousarray(np.eye(n) - (inv_sqrt[:, None] * A) * inv_sqrt[None, :])` with isolated rows/columns zeroed.
- Replace `scipy.sparse.csgraph.laplacian`, `np.allclose`/`is_hermitian`, and the all-eigenvector `scipy.linalg.eigh` with:
  - `k_max` = `min(48, B - 1)` for auto-clustering (skip spectral work and use one cluster when `B < 3`), or the validated requested `k` for fixed clustering;
  - `_, evecs = scipy.linalg.eigh(L, subset_by_index=[0, k_max - 1], check_finite=True)`;
  - remove the post-`eigh` `median_filter(evecs)`.
- Replace `Cnorm` division with `_normalize_embedding(evecs, Cnorm, k)`: normalize each row by the `k`-th cumulative norm, setting zero-norm rows to zero instead of producing NaN. Import `scipy.ndimage` and `scipy.linalg` explicitly.

### 4. Repair automatic cluster selection

- Rewrite `__segment_stats_from_labels` (or replace with a module helper) using contiguous runs: include the final run when computing `min_segment_len`; compute the ratio against the number of distinct labels actually present.
- Rewrite auto selection as descending `k` in `range(min(48, B - 1), 1, -1)`:
  - fit `KMeans(n_clusters=k, max_iter=300, random_state=0, n_init=20)`;
  - skip a candidate if `len(unique labels) != k` (degenerate duplicates/empty clusters) or silhouette is undefined;
  - compute `silhouette_avg = sklearn.metrics.silhouette_score(X, labels)`;
  - score `silhouette_avg * min(ratio, 4.0) * orphan_scaler` (`0.8` when `min_segment_len == 1`, else `1.0`), replacing the accidental `k * (segments/k)` cancellation;
  - initialize `best_score = -inf`; use strict `>` so equal scores keep the higher `k`;
  - if no candidate is valid, return `(1, np.zeros(B, dtype=int))`.
- For the fixed-clusters path, require `clusters` to be an integer `1 <= k <= B`, use the same KMeans settings, and set `self.clusters` to the number of unique labels returned. If `B < 3` and auto mode is requested, assign cluster `0` to every beat without calling `eigh`/KMeans.
- `self.clusters` is always an integer; `seg_ids` always has length `B`.

## Critical files & anchors

- `delivery/worker/jukebox/remixatron.py:168-198` — remove loop symmetrizer; add `_smooth_affinity`, `_normalized_laplacian`, `_normalize_embedding`.
- `delivery/worker/jukebox/remixatron.py:220-308` — decode/trim/duration/error handling, boundary construction, affinity guards.
- `delivery/worker/jukebox/remixatron.py:320-335,341-378` — sigma/mu/Laplacian/eigh/Cnorm changes.
- `delivery/worker/jukebox/remixatron.py:485-562,565-721` — beat slicing, candidate helper, remove dead `next`/play-vector/outro.
- `delivery/worker/jukebox/remixatron.py:736-1006` — replace auto-cluster stats/selection and remove v1/dead helpers.
- `delivery/worker/handler.py:288-311` — pass `max_duration_seconds`, drop `starting_beat_cache=np.array([])`, translate `AnalysisInputError`.

## Verification

Run from `delivery/worker` (dependencies installed per `pip install -e .`):

```bash
python -m unittest test_remixatron test_handler
```

Add/update deterministic tests in `delivery/worker/test_remixatron.py`:

1. `_smooth_affinity` on a nonsymmetric smoothed matrix returns exact symmetry and preserves the diagonal; `_normalized_laplacian` returns a finite symmetric matrix for an affinity with an isolated vertex (zero row/column, no NaN).
2. Sigma edge case: all-equal MFCC path distances produce finite `path_sim` and a finite affinity; `mu` denominator zero leaves finite `A`.
3. `_segment_stats_from_labels([0, 0, 1, 1, 2])` reports `min_segment_len == 1` (trailing run counted).
4. `_build_jump_candidates` on handcrafted beats: a matching target in another segment appears once in ascending order; the target ordinal beat is excluded; a single-segment song gets `jump_candidates == []` with no exception.
5. Auto clustering with `B <= 2` returns one cluster/all-zero labels; with `B < 48`, no KMeans call requests more clusters than `B - 1`; degenerate duplicate embeddings fall back to one cluster instead of raising.
6. `starting_beat_cache=None` runs the no-cache path without `.npy` output; a malformed non-empty cache raises `ValueError`.
7. Handler: patching `jukebox.InfiniteJukebox` to raise `AnalysisInputError("no beats detected")` makes `process_record` mark the row `failed` with that reason and return `"failed"` (no re-raise); mocking the constructor asserts `max_duration_seconds=MAX_SONG_SECONDS` and `starting_beat_cache=None`.

Also run one scaled-down end-to-end check with a temporary silent WAV under `/tmp` (no working-tree file): `InfiniteJukebox` raises `AnalysisInputError` with a silent/empty-audio message rather than entering CQT/KMeans. Do not validate clustering with pure sine tones (documented KMeans degenerate-input gotcha); use the helper tests above.

## Assumptions & contingencies

- Analysis JSON keeps the existing public fields (`filename, segments, duration, tempo, sample_rate`; per-beat `id, start, duration, cluster, segment, jump_candidates, quartile`), and beat timestamps stay on the trimmed analysis timeline. The Player leading-silence playback mismatch is a separate webapp fix recorded above.
- Songs with no detected beats fail deterministically with `AnalysisInputError`; songs with 2 beats bypass clustering and return empty candidate lists, so modal/ambient audio without beats is rejected rather than played sequentially.
- If a chosen candidate cluster count yields fewer unique labels than requested (duplicate embeddings), skip that `k` rather than forcing `KMeans` to report a misleading cluster count.
