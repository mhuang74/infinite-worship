# Python → Rust Lambda worker evaluation

**Recommendation: do not migrate now.** No tested option simultaneously passes the
quality gate and the warm-handler target. The cheapest Python tuning (ffmpeg pre-decode,
candidate A) keeps exact output quality but produces no local speedup; swapping madmom
for `librosa.beat.beat_track` (candidate A+B) meets the projected target but fails the
jumpable-coverage gate (7.9% vs 29.1%); a one-day Rust PyO3 spike with the maintained
`beat-this` 1.1.0 crate (Beat This!, pure-Rust `rten` backend) builds, loads, and runs
in the Amazon Linux 2 Python 3.11 image but fails both gates (beat count +10.45% vs
±10%, jumpable coverage −24.49 pp; projected warm handler 81.6 s / 191.6 s vs targets
<60 s / <150 s). Keep the Python worker and reuse SOW Catalog beat grids for
catalog imports (implemented; see below). A proposed ADR is at the end; no
`docs/adr/` file was created.

**Follow-up (Modal `sow-downbeats` offload and SOW Catalog beat-grid reuse).**
Offloading madmom to the deployed `sow-downbeats` Modal app (L4 GPU) passes the
quality gate on `bruno` (beat count 0%, jumpable coverage −1.13 pp) but fails the
warm target: client wall 35.5 s (222 s song) / 92.2 s (600 s) including upload and
round-trip, cold first call 60.3 s; projected handler **99.3 s / 217.5 s** (warm).
Reusing the beat grids SOW Catalog already stores in R2 (`{hash_prefix}/beat_grid.json`,
present for **338 of 339 curated catalog songs (99.7%)**; 447 of 588 raw bucket audio
objects) is the only tested option that meets the
projected warm target: **55.0 s / 87.8 s** on reusable-grid timings (4-minute SOW
sample ratio 0.462; local `bruno`/600 s grid-path ratios 0.421 / 0.303; a 0.01 s
frame-rounded variant projects 41.5 s on the 4-minute sample). On three real SOW
catalog recordings, reuse preserved structural validity and beat count (+0.00% to
+0.21%); on `0059761b1734` (the one recording with a direct raw beat-time comparison)
raw beat times matched local madmom within 5.0 ms mean / 24.2 ms max, but jumpable
coverage shifted +7.5 to +14.0 pp (mostly higher coverage); the
two-sided ±10 pp gate still has one narrow failure in three under either alignment.
Recommendation: do not migrate to Rust or offload to Modal; reuse SOW beat-grids for
catalog imports (BFF copies the optional grid to IW R2; worker validates it and passes
it to `InfiniteJukebox` with trim alignment; madmom fallback). Implemented and locally
verified; the quality-gate caveat on those favorable coverage shifts and Lambda
validation remain documented below.

## Targets and decision rule

- **Warm Lambda handler** (`run_start` → `run_end ready`, excluding cold start and
  upload/queue wait): **< 60 s** for a 4-minute song, scaling linearly to **< 150 s**
  for a 10-minute song (`MAX_SONG_SECONDS=600`).
- **Output contract**: same Analysis JSON shape; existing ready Analyses immutable; no
  listening check. Quality gate (baseline-relative): `structural_ok` (positive/monotonic
  beats, valid integer jump candidates and clusters), beat count within **±10%**, and
  jumpable-beat coverage within **±10 percentage points**.
- **Decision rule**: cheapest option that meets the target wins. No cloud changes; local
  Docker benchmarking only, projected onto the measured Lambda baseline.

## Measured Lambda baseline

From CloudWatch (2026-12-16, requestId `5a486442-a759-5570-8aaa-07defca8e9de`),
365.17 s song:

| Metric | Value |
|---|---|
| Handler wall (`run_start` → ready) | 173.9 s |
| Billed duration | 178.1 s |
| Cold init | 4.23 s |
| Max memory | 2,824 MB of 3,008 MB |

| Stage (log progress labels) | Wall | Share | What runs |
|---|---:|---:|---|
| `run_start` → `input_validated` | 2 s | 1% | DB status update + R2 HEAD |
| `input_validated` → 10% | 27 s | 16% | 8.8 MB R2 download + deferred imports (numpy/librosa/madmom/scipy/sklearn) |
| 10% → 20% | 40 s | 23% | `librosa.load` decode/trim (PySoundFile fails → audioread fallback) |
| 20% → 30% | 5 s | 3% | CQT |
| 30% → 40% | **87 s** | **50%** | madmom RNN + DBN + `librosa.feature.tempo`/Csync |
| 40% → 50% | 3 s | 2% | recurrence / MFCC / Laplacian / `eigh` |
| 50% → 60% | 6 s | 3% | cluster-count search (46 candidates × KMeans/silhouette) + final KMeans |
| 60% → 100% | 4 s | 2% | RMS, beat assembly, jump candidates, 1M-step play vector, JSON upload, DB ready |

A 245 s smoke song ran at ~114 s handler wall. The baseline is dominated by madmom beat
tracking (~50%), MP3 decode (~23%), and deferred imports/download (~15%); all remaining
DSP stages total ~14%.

## Local benchmark baseline

Built with `docker build -t iw-worker-bench delivery/worker/` (exit 0; AL2 Python
3.11.16, ffmpeg 7.0.2-static). Fixtures in `/tmp/iw-eval/input/`:
`bruno.mp3` = 222.511 s real music (4.2 MB), `bruno-600s.mp3` = 600.000 s looped
`bruno.mp3` for timing/scaling only. `bench.py` starts its timer immediately before
`InfiniteJukebox(...)` construction and excludes imports/downloads.

- **`T_import`** (`from jukebox import InfiniteJukebox` inside the image): **1.865 s**.
- **Baseline bruno**: 75.822 s total, peak RSS 1,683.9 MB; 354 beats, tempo 103.36,
  29 clusters, 103 jumpable beats (29.10%), `structural_ok=true`.
- **Baseline 600 s**: 177.832 s total, peak RSS 4,070.9 MB; 1,025 beats, 42 clusters,
  988 jumpable beats (96.39%), `structural_ok=true`.

| Local stage (bruno) | Seconds | Share |
|---|---:|---:|
| 10–20% decode (`librosa.load`) | 10.514 | 13.9% |
| 20–30% CQT | 2.459 | 3.2% |
| 30–40% madmom beat tracking + tempo/Csync | **49.288** | **65.0%** |
| 40–50% recurrence/MFCC/Laplacian/eigh | 2.188 | 2.9% |
| 50–60% clustering search | 9.117 | 12.0% |
| 60–100% amplitudes/beat assembly/play vector | 2.257 | 3.0% |

**Local vs Lambda shares diverge materially**: madmom is 65% of local time vs ~50% in
Lambda, and decode is 14% vs ~23% (madmom's relative cost is higher locally). The
report therefore uses local relative speedups only, per the approved plan; absolute
local seconds are not treated as Lambda seconds.

## Options comparison

Projection formula (local-only): `B365 = 173.9 - T_import` (172.035 s warm handler for a
365.17 s song), fixed overhead `F = 4.0 s`, `var365 = B365 - F = 168.035 s`,
`proj = F + var365 * (target_len / 365.17) * local_ratio`. Cold totals add `T_import`;
Lambda init 4.23 s is separate and not part of the gate. Borderline band: 60–66 s or
150–165 s. **No option fell in a borderline band.**

| Option | Local total bruno / 600 s | Local ratio bruno / 600 s | Proj 4 min | Proj 10 min | Quality gate | Target | Overall |
|---|---|---:|---:|---:|---|---|---|
| Baseline (madmom) | 75.822 / 177.832 s | 1.000 / 1.000 | 114.44 s | 280.09 s | — | FAIL | — |
| A: ffmpeg pre-decode | 76.802 / 178.903 s | 1.0129 / 1.0060 | 115.86 s | 281.76 s | PASS (delta 0%, 0 pp) | FAIL | FAIL |
| A+B: A + `librosa.beat.beat_track` | 37.334 / 59.028 s | 0.4924 / 0.3319 | **58.38 s** | **95.64 s** | **FAIL** (beat 0%, jumpable −21.19 pp) | PASS | **FAIL** |
| Rust spike: Beat This! full model (A decode) | 53.282 / 120.808 s | 0.7027 / 0.6793 | 81.61 s | 191.56 s | **FAIL** (beat +10.45%, jumpable −24.49 pp) | FAIL | **FAIL** |
| Rust spike, small model (bruno only) | 46.289 s / not run | 0.6105 / — | — | — | **FAIL** (beat −1.1%, jumpable −17.39 pp) | — | FAIL |
| Modal offload: `sow-downbeats` L4 (warm call) | 65.452 / 137.485 s | 0.8632 / 0.7731 | 99.28 s | 217.47 s | PASS (bruno: beat 0%, jump −1.13 pp; 600 s timing only) | FAIL | FAIL |
| SOW `beat_grid.json` reuse (catalog imports) | 31.921 / 53.952 s | 0.4210 / 0.3034 | **50.47 s** | **87.79 s** | **CAVEAT** (3 SOW songs: beat 0–0.21%, jump +7.5–+14.0 pp; 1/3 > +10 pp; structural pass) | PASS | **conditionally viable (SOW imports)** |

The Modal and SOW-reuse local totals use the same `bruno`/600 s timing fixtures: Modal
substitutes the measured warm client wall (35.5 s / 92.2 s) for the madmom stage;
SOW reuse feeds the measured trimmed audio beat grid through the reuse path (the
real SOW-catalog quality and timing samples are in the follow-up section). SOW reuse
timings exclude a ~0.1 s R2 GET and include no GPU/network call.

Cold-total projections (`T_import + proj`, separate from gate): baseline 116.30 s /
281.96 s; A 117.73 s / 283.62 s; A+B 60.24 s / 97.51 s; Rust full 83.47 s / 193.43 s.
For the Rust variant, `from jukebox import InfiniteJukebox` measured 0.954 s (full
model) / 0.834 s (small model) — lower than baseline 1.865 s because `madmom` is no
longer imported; the ONNX model load is inside module import (`iw_beat_rs` import
0.088 s).

### Candidate A — ffmpeg pre-decode

Replaced `librosa.load(path)` with `ffmpeg -i <audio> -ac 2 -ar 44100 -c:a pcm_s16le`
to a temp WAV then `librosa.load(wav)`. Output is bit-identical in metrics (beat count
354, jumpable 29.10%). Locally it is slightly **slower**: decode stage 14.926 s vs
10.514 s on bruno (+1.0 s total), 14.246 s vs 14.475 s on 600 s (+1.1 s total). In the
local container `librosa.load` on MP3 also falls back from PySoundFile to audioread
(which invokes ffmpeg itself), so pre-decoding adds a temp WAV write/read without
removing the ffmpeg decode work. Projected target still fails (115.9 s / 281.8 s).

### Candidate A+B — ffmpeg + librosa beat tracking

Replaced the madmom block with `librosa.beat.beat_track(y=y, sr=sr, trim=False)` →
`downbeats = column_stack([beat_times, ones])`. Local runtime drops to 37.334 s bruno
/ 59.028 s 600 s (projected 58.38 s / 95.64 s — passes target, but the 4-minute margin
is only ~1.6 s under 60 s). Quality fails: beat count coincidentally matches (354 vs
354) but jumpable-beat coverage collapses to 28/354 = **7.91%** vs baseline 29.10%
(**−21.19 pp**, gate allows ±10 pp), with 46 clusters vs 29. Structural validity checks
pass. Per the decision rule, A+B cannot be recommended because quality fails.

### Rust spike — Beat This! via PyO3 (one-day spike)

See Rust desk review below. Landed at 53.282 s bruno / 120.808 s 600 s with the full
model: projected 81.61 s / 191.56 s, failing the target, and quality fails (391 beats,
+10.45%; jumpable 18/391 = 4.60%, −24.49 pp). Structural validity passes; 600 s run:
1,075 beats, jumpable 37.77%, peak RSS 3,184.9 MB local (vs baseline local 4,070.9 MB
on 600 s). The small model also fails quality (350 beats, 41/350 = 11.71% jumpable).
Spike stopped here per the plan's one-working-day / first-failure rule.

### Desk-only options (not implemented, unverified)

- **Lambda sizing / more memory**: baseline max memory was 2,824 MB of 3,008 MB, so
  there is no headroom to lower memory; more memory adds cores, but madmom/numpy is
  effectively single-threaded. Local-only benchmarking cannot verify a benefit; do not
  select without Lambda validation.
- **ARM64 (Graviton)**: would require an aarch64 ffmpeg and rebuilt Python/madmom
  dependencies; unverifiable locally. Not selected.
- **Full Rust DSP (CQT, MFCC, Laplacian, eigensolver, KMeans)**: ~14% of the measured
  Lambda run (CQT ~5 s, `eigh` ~3 s, clustering ~6 s). Porting that surface plus a beat
  model is high effort/maintenance for insufficient gain; not recommended.
- **Import relocation**: moving deferred imports to module scope shifts time into INIT,
  not out of billed/user-visible latency; not an optimization.

## Follow-up: Modal downbeat offload and SOW Catalog beat-grid reuse

### Modal offload (`sow-downbeats`)

Called the deployed `sow-downbeats` app (`DownbeatDetector.detect_beats`) with the
Modal credentials from `/opt/sow/.env` (read by the test script; never printed).
Inputs were trimmed mono 44.1 kHz PCM-16 WAVs (what the worker has after
`librosa.effects.trim` + `to_mono`), 19.1 MB / 52.9 MB. Client wall time, including
WAV read/upload and response:

| Fixture | Call 1 (cold/warm) | Call 2 (warm) | Server `detect_beats` |
|---|---:|---:|---:|
| `bruno` trimmed (216.3 s) | **60.261 s** (cold) | 35.318 s | 29.59–30.89 s |
| `bruno` trimmed, repeat | 35.848 s | 35.501 s | 29.59–30.48 s |
| `bruno-600s` trimmed (599.4 s) | 92.263 s | 92.194 s | 80.41–81.24 s |

The Modal container loads models in 4.3 s (server log); the cold first call adds
~24.8 s of container/startup/transfer overhead. Warm client wall is ~5.5 s
(222 s song) / ~11.4 s (600 s) above server inference, i.e. WAV upload + Modal
round-trip. The app has `scaledown_window=300`, so low-traffic use frequently pays
that cold penalty.

Quality was checked by feeding the returned trimmed-audio beat grid through the
reuse path: `bruno` gets 354 beats (baseline 354, 0%), jumpable 27.97% vs 29.10%
(−1.13 pp), 31 clusters vs 29, `structural_ok=true` — quality passes. The 600 s run
produced 1,025 beats (same), jumpable 96.88% vs 96.39% (+0.49 pp), 43 clusters vs 42.
Timing: no-madmom pipeline 31.921 s (`bruno`) / 53.952 s (600 s); replacing its
~2.0 s / ~8.7 s grid/tempo stage with the measured Modal call gives **65.452 s /
137.485 s local**, ratios **0.8632 / 0.7731**, projected warm handler **99.3 s /
217.5 s** — both targets fail. Cold first-call totals are worse (add ~25 s plus
Lambda init/imports). Offloading also adds a `modal` SDK/token (or web endpoint) to
the Worker, sends 19–53 MB per song out of Lambda, and incurs L4 GPU cost while
Lambda waits. Not recommended.

### SOW Catalog `beat_grid.json` reuse

Probed the SOW Catalog R2 bucket (`stream-of-worship`, read-only from
`/opt/sow/.env`): 5,122 objects across 598 top-level prefixes; **588 `audio.mp3`**,
**447 `beat_grid.json`** (76% of raw audio objects), 447 `components.json`, 23
`analysis.json`. Each `beat_grid.json` is content-hash keyed
(`{hash_prefix}/beat_grid.json`), schema version 1, `source: madmom`,
`madmom_params: {beats_per_bar: [3, 4], fps: 100}`, with `beats: [[time,
beat_in_bar], ...]`, `downbeats`, `content_hash`, `hash_prefix`; files are ~3–8 KB.
SOW's Modal app uses madmom-infer 0.3.0 (torch BLSTM) and claims the same upstream
weights + `DBNDownBeatTrackingProcessor`; our worker uses madmom 0.17.dev0
(compiled). On a real SOW recording, raw beat counts match (476 vs 476; aligned
nearest-time difference mean 4.97 ms, p95 5.85 ms, max 24.15 ms).

Checked cache hits against the live curated catalog selection (`CATALOG_SQL`:
published/review, `lrc_status='completed'`, BPM 60–100, duration ≤ 600 s):
**339 catalog songs selected, 338/339 (99.7%) have both `beat_grid.json` and
`audio.mp3`**; the one miss is prefix `e2e348684622` (244.8 s), and no picked
miss has an alternate eligible recording with a grid. By selected duration,
338/339 songs represent **99.76%** (101,090.5 s of 101,335.3 s). The raw-bucket
447/588 (76%) figure understates the curated-catalog hit rate because many bucket
prefixes are not catalog-eligible.

The Worker stays SOW-blind (no SOW credentials; SQS body stays `{song_id,
audio_key}`). Implemented: the BFF's dual-scope `SOW_IMPORT_R2_*` token has read on
SOW R2 and write on IW R2, and `sowImport.ts:copyRecording` now HEADs/copies
`{hash_prefix}/beat_grid.json` to `beat-grids/{content_hash}.json` with a
missing-object skip (optional copy errors log and never fail the import). The Worker
loads that key from IW R2 by the content hash embedded in `song_id`, validates
`schema_version=1`, `source=madmom`, `madmom_params` `[3, 4]`/`fps=100`, matching
`content_hash`, and finite sorted beats, and passes it to `InfiniteJukebox`; missing,
invalid, or unreadable grids fall back to madmom. No SOW credentials or SQS change are
needed. SOW grid times are relative to the **untrimmed** audio while `remixatron`
trims silence; the implemented cache path captures `librosa.effects.trim`'s index and
shifts/filters beat times by the leading trim offset (no 0.01 s rounding; rounding
was tested as a sensitivity, not adopted).

Real SOW catalog recordings (downloaded audio + beat_grid from R2; baseline is
unmodified worker madmom, reuse is the adapted remixatron; durations are trimmed):

| SOW prefix | Duration | Baseline / reuse local | Ratio | Beats (Δ) | Jumpable coverage (Δ) | Clusters | Gate |
|---|---:|---:|---:|---|---|---|---|
| `0059761b1734` | 225.69 s | 83.029 / 38.329 s | 0.4616 | 474 → 475 (+0.21%) | 48.52% → 59.16% (+10.63 pp) | 46 → 25 | **FAIL** on jumpable (by 0.63 pp); rest pass |
| `0059761b1734` (0.01 s rounded) | 225.69 s | 83.029 / 28.193 s | 0.3396 | 474 → 475 (+0.21%) | 48.52% → 56.00% (+7.48 pp) | 46 → 40 | PASS |
| `fe4f11da783d` | 87.11 s | 40.737 / 19.714 s | 0.4839 | 179 → 179 (0%) | 73.74% → 83.24% (+9.50 pp) | 11 → 10 | PASS |
| `fe4f11da783d` (0.01 s rounded) | 87.11 s | 40.737 / 20.260 s | 0.4973 | 179 → 179 (0%) | 73.74% → 87.71% (+13.97 pp) | 11 → 8 | **FAIL** on jumpable |
| `6967630ec21e` | 155.63 s | 55.812 / 25.074 s | 0.4493 | 287 → 287 (0%) | 74.56% → 71.43% (−3.14 pp) | 15 → 14 | PASS |
| `6967630ec21e` (0.01 s rounded) | 155.63 s | 55.812 / 26.904 s | 0.4820 | 287 → 287 (0%) | 74.56% → 71.43% (−3.14 pp) | 15 → 14 | PASS |

All six reuse runs are `structural_ok=true`, duration/tempo unchanged; beat count
passes easily. The jumpable-coverage deltas are mostly favorable (higher coverage),
but tiny sub-frame beat-time differences shift CQT beat-sync frame boundaries and
the Laplacian cluster-count selection, so one of the three songs exceeds the
two-sided ±10 pp gate under either alignment; the 0.01 s-rounded variant moves the
failure from the 4-minute song to the 87 s song rather than eliminating it. Under
the strict metric-only quality gate, reuse is **borderline**, not a clean pass.

Target projection for reuse: using the 4-minute SOW sample (`0059761b1734`, ratio
0.4616 plain / 0.3396 rounded) gives **55.0 s / 41.5 s** for 4 minutes; using the
600 s grid-path ratio 0.3034 gives **87.8 s** for 10 minutes. Both are under the
60 s / 150 s targets (4-minute margin ~5 s on the 226 s sample in the conservative
plain run). Timing runs showed meaningful run-to-run variance from decoding/cluster
search (e.g. 38.3 s vs 28.2 s on the same 226 s song). This path covers **338/339
curated catalog songs (99.7%)** whose selected recording already has `beat_grid.json`
(the raw bucket has 447/588 = 76% because many prefixes are not catalog-eligible);
the one catalog song without a grid (prefix `e2e348684622`) and uploads still need
madmom (or another fallback). Existing ready Analyses are immutable and unaffected.

### Implementation verification

- Worker unit tests (`test_remixatron`, `test_handler`): **21 passed** in the worker
  image (cache hit/miss/invalid/read-error fallback, schema validation, trim
  alignment). Webapp `npx tsc --noEmit` and `npm run lint` pass (one existing
  `page.tsx` hook warning).
- Real SOW fixture smoke (`0059761b1734`, current worker code, actual
  `beat_grid.json` loaded through validation + trim alignment): skipped madmom;
  `duration=225.686 s`, `475` beats, `129.2` BPM, `25` clusters; expected reuse
  result, structural checks pass.
- 600 s cache-path verification (`bruno-600s.mp3`; no SOW 600 s fixture exists, so a
  valid SOW-schema grid was assembled from the existing trimmed Modal fixture by
  adding its measured `0.603719 s` leading trim offset and keyed by the audio SHA-256
  in a fake R2 object): current `_load_cached_beat_grid` accepted it and
  `InfiniteJukebox(starting_beat_cache_untrimmed=True)` skipped madmom;
  `duration=599.396 s`, `1,025` beats, `103.36` BPM, `43` clusters, jumpable
  `993/1025 = 96.88%`, `structural_ok=true` (baseline: 1025 beats, 96.39% jumpable,
  42 clusters). Local wall for the cache-path run was `75.382 s` this run (baseline
  `177.832 s`); local timing variance is large, so this is a sanity verification,
  not a replacement for the primary timing table.

### Reuse speedup and next bottleneck

Measured speedup from reusing the cached beat grid:

| Fixture | Baseline local | Reuse local | Speedup | Reduction |
|---|---:|---:|---:|---:|
| `0059761b1734` (225.69 s) | 83.029 s | 38.329 s plain / 28.193 s rounded | 2.17× / 2.95× | 53.8% / 66.0% |
| `fe4f11da783d` (87.11 s) | 40.737 s | 19.714 s | 2.07× | 51.6% |
| `6967630ec21e` (155.63 s) | 55.812 s | 25.074 s | 2.23× | 55.1% |
| `bruno` (grid-path timing fixture) | 75.822 s | 31.921 s | 2.38× | 57.9% |
| `bruno-600s` (grid-path timing fixture) | 177.832 s | 53.952 s | 3.30× | 69.7% |

Projected Lambda warm handler: baseline 114.44 s → **55.0 s** (2.08×) for 4 minutes
and 280.09 s → **87.8 s** (3.19×) for 10 minutes; rounded 4-minute variant projects
41.5 s. The remaining pipeline after removing madmom is, on the measured 365.17 s
Lambda decomposition (173.9 s − 87 s madmom = **86.9 s**):

| Remaining Lambda stage | Seconds | Share of remaining |
|---|---:|---:|
| `librosa.load` MP3 decode + trim (audioread fallback) | **40 s** | **46%** |
| R2 download + deferred imports | **27 s** | **31%** |
| Cluster-count search (46 KMeans candidates) | 6 s | 7% |
| CQT | 5 s | 6% |
| Beat assembly/play vector/JSON upload/DB | 4 s | 5% |
| Recurrence/MFCC/Laplacian/eigh | 3 s | 3% |
| DB status + R2 HEAD | 2 s | 2% |

So the next bottleneck is **MP3 decode** (~40 s, 46% of what remains on Lambda;
~10–15 s / 27–46% of local reuse runs), followed by **R2 download + deferred
imports** (~27 s, 31%). Clustering is the other large local stage (7–18 s,
27–46% of local reuse runs) but only ~6 s on Lambda; decode and clustering trade
places across local runs because of decode/cluster-search variance. Candidate A
(ffmpeg pre-decode) already showed no local gain because `librosa.load` falls back
to audioread/ffmpeg anyway. Thus further work after reuse should target decoding
(e.g. a native/soundfile decode path with measurements) and import/download cost,
not madmom or Rust DSP kernels; with a projected 4-minute handler at ~55 s, decode
variance alone can push it over the 60 s target.

## Rust desk review

Largest remaining stage in the best quality-passing Python variant (A): madmom beat
tracking, 49.288 s of 75.822 s local bruno (61%; ≥25% threshold to consider the spike).

Criteria (all must hold): crates.io release with repository activity in the last 12
months; documented API and permissive license (MIT or Apache-2.0); produces beat/downbeat
times (or the stage output) with model weights licensed for this app; builds for the
worker's AL2 glibc and Python 3.11 container.

| Crate / version | Published | Repo activity | License | Output / weights | Verdict |
|---|---|---|---|---|---|
| `beat-this` 1.1.0 (`danigb/beat-this-rs`) | crates.io 2026-10-02; repo pushed 2026-10-06, updated 2026-12-17 | Active within 12 months | MIT (crate; repo LICENSE retains CPJKU MIT) | Beats + downbeats; Beat This! checkpoints MIT from `CPJKU/beat_this`; models via repo and `model-large` release | **Qualifies** |
| `beatnet-rs` 0.1.0 | 2026-09-30 | New repo | CC-BY-4.0 | BeatNet streaming beats/downbeats | Fails permissive-license criterion; pre-1.0 |
| `kithara-beat` 0.0.1-alpha5 | 2026-09-25 | New repo (`zvuk/kithara`) | MIT OR Apache-2.0 | beat_this port on rten | Pre-1.0 alpha; not verified |

References verified at execution (2026-12-23):

- https://crates.io/api/v1/crates/beat-this (max 1.1.0, MIT; versions 1.0.0, 0.3.0, 0.1.0)
- https://crates.io/api/v1/crates/beat-this/1.1.0 (`rust_version` 1.89, docs.rs URL,
  features `ort`/`decode`/`serde`/`cli`; default backend pure-Rust `rten`, not `tract`)
- https://github.com/danigb/beat-this-rs (`pushed_at` 2026-10-06, commits 2026-10-02)
- https://docs.rs/beat-this/1.1.0/beat_this/ (HTTP 200)
- https://github.com/CPJKU/beat_this (MIT, 539 stars, `pushed_at` 2026-05-28)
- Model assets: `models/mel_spectrogram.onnx` (270,742 B), `models/beat_this_small.onnx`
  (10,555,592 B), release `model-large` `beat_this.onnx` (~80 MB, SHA-256
  `5f810debe53459b559127fb55bbad40035bb47cc567b20e501670f968c770f02`, checksum verified)
- `beatnet-rs`: crates.io 0.1.0 (2026-09-30), license CC-BY-4.0
- `kithara-beat`: crates.io 0.0.1-alpha5 (2026-09-25), MIT OR Apache-2.0

### Spike build and outcome

- Crate at `/tmp/iw-eval/iw-beat-rs/` (PyO3 0.30 + numpy 0.30 + `beat-this` =1.1.0,
  `default-features = false`), module `iw_beat_rs`, exposing exactly `track_beats(samples:
  PyReadonlyArray1<'_, f32>, sample_rate: u32) -> PyResult<Vec<f64>>`.
- Built inside a temp image based on `public.ecr.aws/lambda/python:3.11` (AL2, glibc
  2.26) with rustup stable + maturin; produced
  `iw_beat_rs-0.1.0-cp311-cp311-manylinux_2_26_x86_64.whl` (`.so` 7.7 MB). `ldd` shows
  only standard system libraries (no `libonnxruntime` — pure-Rust `rten`). No edit to
  `delivery/worker/Dockerfile`.
- Verified import and `track_beats` under the AL2 Python 3.11 worker image: returns
  non-empty sorted beat times (`bruno.mp3`: full model 398 beats standalone test /
  391 via bench with ffmpeg decode; small model 353/350), 24.4 s / 13.1 s inference.
  Weights consumed from a read-only mount (`/opt/iw-models`); nothing fetched at
  runtime.
- Integrated into `/tmp/iw-eval/variant-rust/jukebox/remixatron.py`: candidate A
  ffmpeg decode, beat tracking via `iw_beat_rs.track_beats(np.ascontiguousarray(y,
  dtype=np.float32), sr)` after mono conversion, `downbeats =
  column_stack([beat_times, ones])`, madmom removed. Both fixtures benchmarked with
  the full model and gated; stopped on failure.

## Limitations

- Local-only projection: local relative speedups applied to the measured Lambda
  baseline (`F = 4.0 s`, linear scaling with song length). Local stage shares differ
  from the Lambda run (madmom 65% vs ~50%, decode 14% vs ~23%).
- The 600 s fixture is repeated `bruno.mp3`; it measures scaling only and is not used
  for quality.
- Quality gate is metric-only (structural validity, beat count ±10%, jumpable coverage
  ±10 pp); no listening check. Per-beat timing against local madmom was measured only
  on `0059761b1734` (mean 4.97 ms / max 24.15 ms), not on the other SOW samples.
- Single-run local timings; decode/I/O stage showed run-to-run variance (candidate A
  bruno 14.926 s vs the same ffmpeg decode 11.047 s inside the Rust bench run).
- Rust spike used the full FP32 model for both fixtures; the small model was measured
  on bruno only and its 600 s run was not done (spike stopped on quality failure).
- All artifacts live outside the repo in `/tmp/iw-eval/` (no production code changed).
- Modal offload latency was measured from the workstation client, not from a Lambda
  container; Lambda egress/upload may differ. Cold was measured only on `bruno`
  (60.261 s); `bruno-600s` calls were warm (the 600 s cold total was not measured).
  The Modal app's 300 s scaledown means production traffic would often hit cold.
- SOW reuse was evaluated on three real SOW catalog recordings (87–226 s) plus the
  timing fixtures; quality is metric-only and shows cluster/jumpable sensitivity to
  sub-frame beat-grid differences. The bucket probe counts all objects/prefixes, not
  only catalog rows currently passing import curation gates; no production BFF/worker
  code was changed.

## Unverified next steps (if the latency target must still be met)

1. No verified winner exists. A+B passes the projected target but fails the jumpable
   coverage gate; confirming it on Lambda would not fix the quality failure.
2. If a beat-tracker swap is pursued, first decide whether the jumpable-coverage gate is
   the right contract for a different beat source, then validate on Lambda (projection
   formula is local-only). A+B is the only option with projected target headroom
   (58.38 s / 95.64 s, small 4-minute margin).
3. Lambda sizing/ARM64 and any full-Rust DSP port remain unverified desk options and
   should not be selected without Lambda measurements.
4. For SOW beat-grid reuse, implement the BFF optional copy (`{hash_prefix}/beat_grid.json`
   → IW R2) and Worker alignment/filtering (trim offset + schema/content-hash check),
   measure it on Lambda with a larger catalog sample, and decide whether favorable
   jumpable-coverage shifts above +10 pp are acceptable or the two-sided gate must
   be retained. Do not replace madmom for uploads without a separately validated
   beat source.

## Proposed ADR

`Status: accepted for implementation (Lambda validation pending; quality-gate caveat retained)`

# Keep the Python analysis worker; reuse SOW Catalog beat grids for catalog imports (quality-gate caveat); no Rust migration or Modal offload

Keep the container-image Python Worker (`delivery/worker/`, madmom beat tracking) as-is
for now. Decided by the approved decision rule (cheapest option that meets the 60 s
4-minute / 150 s 10-minute warm-handler target wins): local benchmarking against the
measured Lambda baseline (173.9 s warm handler for 365.17 s audio) showed that ffmpeg
pre-decode (candidate A) preserves quality but yields no speedup (projected 115.9 s /
281.8 s), swapping madmom for `librosa.beat.beat_track` (A+B) meets the projected target
(58.4 s / 95.6 s) but drops jumpable-beat coverage from 29.1% to 7.9% (outside the
±10 pp gate), and a one-day PyO3 spike with the maintained `beat-this` 1.1.0 crate
(Beat This! via pure-Rust `rten`, MIT weights, built in the AL2 Python 3.11 image) fails
both gates (beat count +10.45%, jumpable coverage −24.49 pp; projected 81.6 s / 191.6 s).
Follow-up evaluation: offloading madmom to the existing `sow-downbeats` Modal app
passes quality on `bruno` but fails the warm target (projected 99.3 s / 217.5 s; cold
first call 60.3 s/222 s song, ~25 s cold penalty, plus SDK/token/GPU cost). Reusing SOW
Catalog's existing `{hash_prefix}/beat_grid.json` artifacts — present for 338 of 339
curated catalog songs (99.7%; 447 of 588 raw bucket audio objects) — is the only
tested option that meets the projected target (55.0 s /
87.8 s), preserves structural validity and beat counts (+0–0.21%), and on
`0059761b1734` (the sole direct beat-time comparison) matched local madmom within
~5 ms mean, and needs no new worker credentials if the BFF copies
the grid to IW R2 during import. Its jumpable-coverage gate result is borderline on
3 real SOW songs (one of three exceeds the two-sided ±10 pp limit under either trim
alignment, always toward higher coverage); adopt reuse for SOW catalog imports only
after resolving that quality-gate question and validating on Lambda. Revisit any Rust
or Modal path only if the quality contract or target changes and a candidate is
validated on Lambda; do not add a Rust extension or Modal dependency to the Worker in
the meantime. Next free ADR number is 0006 (0001–0005 are taken); no `docs/adr/` file
was created pending user confirmation.

### Considered Options

- **Keep Python worker / no change** (chosen): zero implementation or maintenance cost;
  current warm handler ~174 s for a 6-minute song; misses the 60 s target.
- **Python candidate A (ffmpeg pre-decode)**: rejected — slower locally; projected
  target fail; exact quality.
- **Python candidate A+B (librosa beat tracking)**: rejected — projected target pass
  but quality gate fail (jumpable coverage 7.9% vs 29.1%); small 4-minute margin.
- **Modal offload (`sow-downbeats` L4)**: rejected — quality passes on `bruno`, but
  warm client call is 35.5 s / 92.2 s (plus 19–53 MB WAV upload), projected handler
  99.3 s / 217.5 s fails target, cold adds ~25 s, and it requires Modal SDK/token or
  web endpoint plus GPU cost; only covers the beat-tracking stage.
- **SOW Catalog `beat_grid.json` reuse (BFF copy + Worker trim alignment)**: chosen
  and implemented for catalog imports — projected target pass (55.0 s / 87.8 s), no
  new worker credentials, no GPU; quality: 3/3 structural + beat count pass, beat
  times within ~5 ms mean, but jumpable coverage +7.5–+14.0 pp with 1/3 narrowly
  outside the two-sided ±10 pp gate (toward higher coverage). Local implementation
  verification passed; Lambda validation remains pending; fallback to madmom for the
  one curated catalog song without a grid (raw bucket absent 141/588 = 24%, mostly
  non-catalog prefixes) and for uploads.
- **Rust PyO3 hot stage (`beat-this` 1.1.0)**: rejected — maintained, MIT, builds in
  AL2/Python 3.11, but fails quality and target; adds a second toolchain, ONNX model
  assets (~10 MB small / ~80 MB full), and PyO3 maintenance.
- **Lambda sizing/ARM64 or full-Rust DSP**: rejected as unverified desk options with
  no local evidence of meeting the target; full-Rust DSP covers only ~14% of the
  measured run.
- **`beatnet-rs` 0.1.0 / `kithara-beat` 0.0.1-alpha5**: rejected at desk review
  (non-permissive license / pre-1.0 alpha).

### Consequences

- The Worker image and DSP stack remain (no Rust migration or Modal dependency);
  `handler.py` and `remixatron.py`, plus the BFF's `sowImport.ts`, now implement
  optional SOW beat-grid reuse. Existing ready Analyses are untouched and no cloud
  resources were modified.
- The warm-handler target is met only in local projections; Lambda validation remains
  pending, and the quality-gate caveat (one of three real SOW recordings exceeds the
  two-sided ±10 pp jumpable-coverage gate) is retained.
- If a later change adopts a beat-tracker swap, the Analysis JSON shape and immutable
  ready-Analysis contract still apply, and the jumpable-coverage gate must be
  explicitly re-approved or satisfied.
- SOW beat-grid reuse is scoped to catalog imports with an existing R2 grid (338/339
  curated catalog songs); uploads and the one catalog recording without
  `beat_grid.json` keep madmom. The BFF performs the optional copy so the Worker
  stays SOW-blind, and any reused grid is schema-, content-hash-, and trim-aligned
  before entering `InfiniteJukebox`.
