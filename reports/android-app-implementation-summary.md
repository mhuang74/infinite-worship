# Android App — Implementation Summary

Date: 2026-12-28

## Scope

Implemented the standalone Infinite Worship Android app for the MatePad T 10 (AGRK-W09, Android 10 / API 29, arm64, 1280×800 landscape) in `delivery/android/`, covering issues **#85–#98** plus the Settings About section. The app owns a local Library seeded with the bundled Song **齊來讚美** (`content_hash` `3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`), imports additional Songs from the SOW Catalog through the production BFF, plays the Song as an endless probabilistic beat remix, and renders a beat-synchronized Fourier epicycle calligraphy visualizer.

All work was integrated on local branch `android_fleet` and published as PR **#99** (`android_fleet` → `main`).

## Architecture

- **Single Activity shell** (`MainActivity` + `ui/ActivityShell`) modeled on the OpenDesign handoff: custom-drawn Fourier stage, HUD/brand telemetry, footer/chorus strip/caption, Control Surface drawer panel, right-side sheets, and toasts.
- **Playback** (`audio/`): `PlaybackService` (foreground service, AudioTrack, notification, partial wake lock while playing) bound by `MainActivity`; `AudioEngine` schedules beats with lookahead and jumps probabilistically between acoustically similar beats (jump probability 0.45, minimum 8 beats, 16-beat crossfade).
- **Data** (`net/`, `library/`, `seed/`, `data/`): direct-R2 Song/Analysis/lyrics loading, BFF client for Library and Catalog, `LibraryRepository` / `CatalogRepository` state holders, bundled seed installer/parser, and JSON/LRC/section parsers.
- **Visuals** (`visual/`, `trace/`): Fourier math, contour tracing, Latin glyph table, CJK glyph rasterization, `CharacterRepository` background rasterization, `FourierTimeline` phase/character scheduler, `FourierVisualizerView` epicycle stage, `SpectrumView`, `ChorusStripView`, and `ChorusTraceResolver` (sections → LRC → fallbacks).
- **Policies** (`policy/`, `ui/WorshipPolicy`): web-parity clamping, lyric alignment, playback settings validation, shell/worship layout policy.
- **Persistence**: `VisualSettingsStore` and `PlaybackSettingsStore` (SharedPreferences).

## Implemented Tickets

| Ticket | Delivered |
|---|---|
| **#85** | Android Gradle scaffold, OpenDesign color/typography tokens and resources, bundled seed assets (`assets/seed/`), button/drawable variants. |
| **#86** | Playback domain models (`Beat`, `JumpEvent`, `Song`, `PlaybackSettings`, `PlaybackState`), Analysis JSON / LRC / Song Sections / Catalog parsers, and web-parity playback policies (Hot Loop cadence, JS rounding parity, settings clamping). |
| **#87** | `ChorusTrace` model and `ChorusTraceResolver` selecting the chorus character sequence from Song Sections, timed LRC lyrics, then fallback text. |
| **#88** | Fourier math (DFT/coeff sorting, trace contour points), Latin calligraphy glyph table, timeline/stage math foundations. |
| **#89** | CJK glyph rasterization from the bundled font and background `CharacterRepository` with generation/token cancellation. |
| **#90** | `FourierTimeline`, `FourierVisualizerView` epicycle stage, `SpectrumView` harmonic bars, visible settings, stage active/inactive loop pausing. |
| **#91** | PCM decoder/cache (`cache/pcm`), `PcmMixer` crossfade mixing, AudioTrack output, foreground `PlaybackService`, media notification controls, audio-focus handling, wake policy. |
| **#92** | Remix `AudioEngine` and event-driven scheduler: beat lookahead, weighted-random jump candidates, minimum jump spacing, 16-beat exponential crossfade, jump events for the visualizer/lyrics. |
| **#93** | OpenDesign Activity shell and Control Surface: HUD buttons, brand/telemetry, footer and chorus strip/caption, Control Surface panel (chorus lyrics, motion sliders, layers, playback controls, beat glow, spectrum, telemetry), sheet host, toasts, focus/keyboard shortcuts. |
| **#94** | `BffClient` (`GET /api/songs`, `DELETE /api/songs/{id}`), `LibraryRepository`, `LibrarySheetView` with loading/empty/error/Retry states, refresh, play selection, remove-confirm, and per-user cookie identity. |
| **#95** | `CatalogRepository` and `CatalogSheetView`: lazy `GET /api/catalog` on open, `enabled=false` hides the Catalog entry, error/Retry states, client-side search across title/pinyin/composer/album, row state mapping (`Add to Library` / `Importing…` / `Analyzing…` / `Play` / `Playing` / failure reason), `POST /api/catalog/import`, 3-second pending poll only while sheet open + foreground + pending, stop on close/`onStop`/ready/failed/3 missing polls, Play reuses the Library decode/switch path, and imports never interrupt current playback. |
| **#96** | `SettingsSheetView` with six persisted playback sliders (Remix Level, Shortest jump, Cross-fade region length, Jump-Back Zone, Jump-Back Zone Level, Escape Hot Loop After), load/save failure toasts, and clamping. |
| **#97** | `WorshipPolicy` and Worship Mode: fullscreen chrome, auto-hide after 3200 ms, tappable dimmed exit, touch reveal/reset, API-29/API-30+ immersive handling, Studio restore on exit/Back. Lifecycle/power policy: `FLAG_KEEP_SCREEN_ON` only when playing + started/resumed + not Power Save, single `PARTIAL_WAKE_LOCK iw:playback` while PLAYING in the foreground service, no Picture-in-Picture, background audio with Activity stopped, rebind restores Song/playback and resets timeline to char 0/θ=0, error surfaces across BFF/network/decode/audio, malformed visual data shows `AWAITING PATH` / disabled, and unsupported glyphs never fail playback. |
| **#98** | Performance/memory/QA fixes: 30 fps steady / 60 fps gesture gating (tokenized transitions, `LiveDotView` pulse on the 30 fps draw tick), superseded PCM `.part` cleanup, lazy/bounded Catalog row views, caption centering, 44 dp touch targets and focus rings, and uncompressed APK packaging for the bundled CJK TTC (`noCompress += "ttc"`) to keep it mmap-backed and cut seed playback PSS below 120 MB. |
| **About** | Settings sheet **About** section with the app description condensed from `README.md` and the credit “Made by Michael S. Huang”. |
| **Docs** | `docs/instructions-multi-agent-coordination.md` (fleet workflow, tmux sessions, shared-device lock) and `specs/android_app_fourier_visualization{,_v2,_v3}.md`. |

## Key Files

- `delivery/android/app/src/main/java/org/infiniteworship/android/MainActivity.kt` — Activity host, Song switch/decoding orchestration, Library/Catalog wiring, Worship/lifecycle/power handling.
- `delivery/android/app/src/main/java/org/infiniteworship/android/audio/{PlaybackService,AudioEngine,PcmMixer,PcmDecoder,PlaybackSettingsStore}.kt` — playback pipeline and service.
- `delivery/android/app/src/main/java/org/infiniteworship/android/ui/{ActivityShell,SheetHostView,LibrarySheetView,CatalogSheetView,SettingsSheetView,ControlSurfaceView,WorshipPolicy}.kt` — shell, sheets, and policy.
- `delivery/android/app/src/main/java/org/infiniteworship/android/visual/` — Fourier timeline, stage view, spectrum, glyph table/rasterizer, `CharacterRepository`, `ChorusStripView`.
- `delivery/android/app/src/main/java/org/infiniteworship/android/{net/BffClient,library/LibraryRepository,library/CatalogRepository,trace/ChorusTraceResolver,seed/SeedInstaller,seed/SeedSongParser}.kt` — data/BFF/seed/trace layer.
- `delivery/android/app/src/main/res/values/strings.xml` — UI strings including Library, Catalog, Settings, Worship, and About copy.
- `delivery/android/app/src/test/java/org/infiniteworship/android/**` — 15 unit test classes (AudioEngineTest, BffClientTest, CatalogRepositoryTest, CharacterRepositoryTest, ChorusTraceTest, FourierMathTest, FourierTimelineTest, LibraryRepositoryTest, PcmMixerTest, PlaybackPolicyTest, PlaybackSettingsStoreTest, SeedSongParserTest, ShellPolicyTest, SongParserTest, WorshipPolicyTest).

## Verification

- **Build/tests:** `cd delivery/android && ./gradlew --offline testDebugUnitTest assembleDebug` — passes the unit test suite (15 classes / 184 tests); debug APK builds (23.8 MB, enlarged by the uncompressed 17 MB TTC).
- **Device:** MatePad `FWCYD21C09200145`, serialized with `flock /tmp/iw-android-device.lock`.
  - Production Catalog load (`enabled=true`), pinyin search “shuang” finds 高舉雙手敬拜, Import → Pending → Play, Library gains the row, and playing resolves Chorus Trace from sections/LRC.
  - Background audio continues with Activity stopped; notification play/pause/stop works; relaunch rebind returns to Studio at character 01 with the trace reset.
  - Worship Mode auto-hide/reveal/exit; Studio chrome and playback restored on exit.
  - Settings sliders persist; About section renders the description and “Made by Michael S. Huang”.
  - **Frame pacing (`dumpsys gfxinfo`):** steady playback **304 frames in 10 s = 30.4 fps** (50th 21 ms, 90th 24 ms, 99th 28 ms, no frames >100 ms). Active swipe gesture (host-side background `input swipe` while resetting/dumping under the lock): **428 frames in 7 s ≈ 61 fps** (50th 21 ms, 90th 25 ms, 99th 30 ms, no frames >100 ms). No GC, `OutOfMemoryError`, or `FATAL EXCEPTION` lines appeared in either measured logcat window.
  - **Memory (`dumpsys meminfo`):** before the TTC packaging fix, seed playback `TOTAL` was **120,104 kB** (with 28,334 kB `SwapPss`). With `noCompress += "ttc"`, seed playback measured **95,014 kB** at ~10 s and **102,960 kB** sustained; after seed → imported Song → seed: **110,709 kB** (imported) and **106,283 kB** (seed return). All `TOTAL` values include `SwapPss` and stay below 120 MB.
  - **PCM cache:** after seed → imported → seed, `cache/pcm` held only the current Song's file — 41,873,408 bytes for seed, 70,513,616 bytes for the imported Song (both ≤115 MB) — with no `.part` leftovers and no OOM across the cycle.
  - **Responsive/touch/focus:** at **1280×800 dp** (`wm size 800x1280`, density 160) side-panel mode hides the HUD Controls button and Control Surface Close, with caption/strip centered in the stage; at **≈600×360 dp** (`wm size 800x480`, density reset to 213) trace status/divider are hidden and the Control Surface is full-width with strip/caption fitting; native **800×1280 @ 213 dpi** landscape (**962×601 dp** effective, `app=1280x800`) restored after reset. Touch controls measured ≥44 dp (e.g. KIOSK 59×59 px; chorus cells 59×59 px, edge-clipped only by strip scroll); keyboard focus shows the cyan outline on strip characters and Settings controls; no overlap/overflow observed.
  - **Cleanup:** app installed with seed ready/playable, `cache/pcm` contains only the seed file, `wm size/density` reset to native, temporary captures/scripts removed.
- **Demo captures:** seven 60-second screen recordings and a demo HTML page were produced locally at `/home/mhuang/iw-demo/` (not committed to the repo).

## Caveats

- **Battery drain (#98) removed from scope at user request:** the USB-attached MatePad cannot provide a meaningful battery-drain measurement; no battery numbers are reported.
- **TTC packaging trade-off:** shipping `ARPLUKaiTW.ttc` uncompressed increased the debug APK from ~17.5 MB to ~23.8 MB in exchange for the measured PSS reduction.
- Per-agent tmux sessions and worktrees from the fleet run remain locally for reference; issue branches were not pushed individually.
- PR #71 (`rename-iw-env-vars`) is unrelated and untouched.
