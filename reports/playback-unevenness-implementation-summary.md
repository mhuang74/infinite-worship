# Playback Unevenness Experiment — Implementation Summary

Date: 2026-12-23

## Scope

Implemented a deterministic playback-unevenness simulation on top of the real `AudioEngine`, with a configurable automatic-jump policy hook, pure per-trial metrics, a 15-minute playback driver, statistical summaries, and JSON/HTML findings reports.

Default Player behavior is unchanged. The simulation explicitly runs the current policy as arm 0 and compares it against control and mitigation policies.

## Implementation

### Configurable engine policy

Updated `application/frontend/src/lib/audio.ts`:

- Added exported `JumpPolicy` and `DEFAULT_JUMP_POLICY`.
- Policy fields:
  - `remainingWeight`: `'quadratic' | 'uniform'`
  - `sameSectionWeight`
  - `sameTypeWeight`
  - `landingFatigueDecay`
  - `maxConsecutiveStretchPlays`
  - `localExposure`: `{ radiusBeats, decay } | null`
  - `endWindowProbability` (default `1`)
  - `crossfadeBeats` (default `16`)
- Added `AudioEngine.setJumpPolicy(policy)`.
- Wired policy values into candidate weighting, stretch-repeat cap, Landing Fatigue, local-exposure penalty, Song-End Window attempt probability, crossfade boundary detection, landing exclusion, crossfade scheduling, and fade-in ramp length.
- Added local-exposure beat play counts; reset on `stop()` alongside Landing Fatigue.
- Default decisions remain unchanged: quadratic weighting, section weights `20`/`5`, fatigue decay `0.5`, repeat cap `8`, no local exposure, end-window probability `1`, and a 16-beat crossfade.
- The fade-in gain ramp scales to half the configured crossfade window (`8` beats for the default 16-beat crossfade, `2` beats for the 4-beat arm).

### Simulation driver

Added `application/frontend/scripts/simulate-playback-unevenness.mjs`:

- Transpiles the real TypeScript engine and helpers with the repository TypeScript compiler.
- Uses fake timers/audio clock and deterministic seeded `mulberry32` randomness.
- Queries all live imported Songs (`songs.source = 'sow'`) from Neon.
- Fetches Analysis JSON, optional LRC lyrics, Song Sections, and measures leading-silence offset δ with `ffmpeg`.
- Runs every Song through every arm for 100 seeded trials per arm by default.
- Simulates exactly `[0, 900)` seconds per trial from beat 0 with fresh engine state.
- Produces per-song arm summaries, primary current-vs-uniform permutation tests with BH-FDR, secondary mitigation-arm comparisons, bootstrap confidence intervals, and aggregate results.
- Writes both JSON and self-contained HTML only after a successful full run.

Current arms, in seed-fixing order:

| armIndex | id | Purpose |
|---:|---|---|
| 0 | `current` | Current Player policy |
| 1 | `uniform_reference` | Uniform-eligible reference |
| 2 | `no_section_preference` | Disable Song Section preference |
| 3 | `fatigue_025` | Landing Fatigue decay `0.25` |
| 4 | `cap_2` | Stretch Repeat Cap `2` |
| 5 | `local_exposure_penalty` | Local Exposure Penalty radius `16`, decay `0.5` |
| 6 | `end_window_08_crossfade_4` | Song-End Window probability `0.8`, crossfade `4` beats |

Arm 6 was added after the initial six-arm plan. It keeps default settings except `endWindowProbability: 0.8` and `crossfadeBeats: 4`.

### Metrics

Added `application/frontend/scripts/lib/playback-metrics.mjs`:

- Computes per-beat occupancy, play counts, minimum half-playback span, target-pass/hot-loop flags, balanced-beat fraction, max 25%-window and 64-beat-window shares, exact Played Stretch repetitions and consecutive repeats, distinct-beat fraction, normalized entropy, and jump count.
- Throws `Trial has no audible time` when there is no audible occupancy.

### Tests

Added/updated:

- `application/frontend/zen-tests/engine-harness.mjs` — exports `DEFAULT_JUMP_POLICY`.
- `application/frontend/zen-tests/jump-policy.test.mjs` — default vs uniform weights, deterministic draw counts, configurable end-window probability, and 4-beat crossfade landing/timing behavior.
- `application/frontend/zen-tests/playback-metrics.test.mjs` — metric definitions and edge cases.

### Reports

Generated:

- `docs/reports/playback-unevenness-simulation.json`
- `docs/reports/playback-unevenness-simulation.html`

The HTML report includes findings summary, verdict table, aggregate arm table, per-song detail, source-position heat strips, requested beat-range callout for `何等恩典`, excluded-song table, policy table, and methodology.

## Full-run results

- Simulated Songs: `12`
- Excluded Songs: `2`
- Trials per Song per arm: `100`
- Arms: `7`
- Primary verdicts: `2 FAIL / 10 PASS`

Aggregate comparisons:

| Arm | Half-span mean | Hot-loop rate | Songs improved vs current |
|---|---:|---:|---:|
| Current Player | 0.2990 | 32.58% | — |
| Uniform-eligible reference | 0.2951 | 33.17% | 0 |
| No Song Section Preference | 0.2981 | 31.33% | 2 |
| Landing Fatigue decay 0.25 | 0.2993 | 28.83% | 1 |
| Stretch Repeat Cap 2 | 0.2976 | 32.50% | 0 |
| Local Exposure Penalty | 0.3056 | 24.67% | 6 |
| Song-End Window 0.8 / Crossfade 4 beats | 0.3278 | 22.83% | 2 |

Requested Song (`何等恩典`, one of the two statistically improved songs):

- Current half-span mean: `0.0998`, hot-loop rate `100%`
- New arm half-span mean: `0.4240`, hot-loop rate `0%`
- New arm improvement: `q = 0.0012`, `improves: true`
- Target-pass rate remains `0%` because `0.4240 < 0.50`.

## Verification

Executed after the final code edit:

- `npx tsc --noEmit` — passed
- `npm run lint` — passed with one pre-existing `src/app/page.tsx` `react-hooks/exhaustive-deps` warning
- `node zen-tests/run.mjs` — `15 passed, 0 failed`
- Smoke run with `--trials 2` — passed; 12 Songs × 7 arms × 2 trials
- Full run with 100 trials — passed; `12 simulated, 2 excluded, 2 FAIL / 10 PASS`
- Report invariant checks — confirmed 7 arms per Song, 100 trials per arm, all policy fields present, and arm 6 in aggregate/JSON/HTML
- Served report check on `0.0.0.0:8081` — `playback-unevenness-simulation.html` returns `200 OK` and contains the seventh-arm policy row

## Notes and limits

- The end-window attempt range remains based on `END_WINDOW_BEATS = 32`, so with `crossfadeBeats = 4` the end-window attempt range is `[L-32, L-4)` and the final 4 beats are excluded as landing targets.
- The new arm was appended at index 6 so existing arm indices and seeds for arms 0–5 remain unchanged.
- Full simulation execution required `DATABASE_URL` and `ffmpeg`; the worktree lacks `.env.local`, so the existing main-worktree `.env.local` was used via `node --env-file` without exposing secrets.
