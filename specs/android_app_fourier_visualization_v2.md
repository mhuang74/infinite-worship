# Android Infinite Worship Visualizer — Execution Plan v2 (OpenDesign Fourier Epicycle Studio)

Status: **proposed plan v2, 2026-12-27. Supersedes `specs/android_app_fourier_visualization.md` (v1, left unmodified). Not yet implemented.**

Version 2 of the Android plan, decided by structured interview on 2026-12-27. All v1 decisions carry forward except where explicitly replaced below.

Decisions locked in this version:

1. **OpenDesign is the visual contract.** `/home/mhuang/tmp/fourier-epicycles/index.html` (with `DESIGN-HANDOFF.md` and `DESIGN-MANIFEST.json`) is the source of truth for the visual system, layout, responsive behavior, and interactions. The export is one static HTML screen (`Fourier Epicycle Text Studio`), not Next.js/React; it has no landing page and no OS widget surfaces.
2. **Stack conflict resolved: Kotlin-only Android.** The OpenDesign handoff prompt says `Target: Android App / Rust` and asks to generate from Next.js/React, but the design source is a single static `index.html`, the existing plan uses Kotlin + platform views, and this environment has no Android NDK, no Android Rust targets, and no `cargo-ndk`. Keep the result runnable: build the app in Kotlin with platform views; no Rust, no Compose, no AndroidX runtime dependencies. Recorded in `docs/adr/0006-android-visual-contract-and-stack.md`.
3. **Whole-app visual shell, real Infinite Worship controls.** The stage, HUD, Control Surface, Worship mode, Library/Catalog/Settings sheets, and PiP adopt the OpenDesign visual language. HUD actions are Library, Catalog, Settings, PiP, Worship, and Controls. The Control Surface contains real visualizer/playback controls, not a lyrics editor. Remove studio-only file upload, PNG export, lyrics editing, and `.lrc`/`.txt` file loading.
4. **Chorus Trace comes from existing IW data — no backend change.** Use `songs.sections` where `sectionType(label) == "chorus"` (never `prechorus`), and take the Lyrics lines whose timestamps fall inside those chorus ranges from the already-loaded `lyrics_url` LRC. Deduplicate repeated identical chorus occurrences. Fallback: Song title → first traceable Lyrics line → `Worship`. No SOW credentials on Android, no copied Structured Lyrics JSON, no audio/repetition-based chorus detection.
5. **Trace cadence preserves OpenDesign timing.** One character every 10 s at 1.0×, 1.15 s completion hold, speed range 0.1–3.0× (hold is fixed wall time, not scaled by speed). Beat glow reacts to actual audible playback beats. Pause freezes the trace; remix jumps do not reset or teleport it.
6. **Docs updated with this plan.** `CONTEXT.md` gains glossary entries for Structured Lyrics, Chorus Trace, and Worship Mode; `docs/adr/0006-android-visual-contract-and-stack.md` records the visual/stack/data-source decisions.

Carried forward unchanged from v1: Android project scaffold, bundled seed Song, playback policy, native PCM decoder/mixer/AudioEngine/PlaybackService, BFF client and Library/Catalog repository, the six playback settings and their ranges, Picture-in-Picture, and the device verification environment.

Removed/replaced from v1: the bundled `GreatVibes-Regular.ttf` font, the clockwork cogs/hand/fireworks "Worship" visualizer, and the old top-bar/bottom-transport Activity chrome.

## Context

Build a standalone Android app for the MatePad T 10 (AGRK-W09, Android 10 / API 29, arm64, 1280×800 landscape, 213 dpi ≈ 962×601 dp) that plays worship Songs with the full Infinite Worship web Player's remix behavior and renders the OpenDesign Fourier Epicycle calligraphy visualizer. The app owns an Android Library seeded with the bundled SOW Catalog Song **齊來讚美** (`content_hash` `3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`); Libraries start fresh per install, can import additional Songs from the SOW Catalog through the existing production BFF, and have no local uploads. Playback continues in the background with a live visualizer in Android Picture-in-Picture.

The visualizer traces one character at a time from the Song's labelled Chorus Song Sections and timed Lyrics — or a documented fallback when the Song has none — using a variable-K Fourier epicycle chain over 1024 complex samples, pointed-pen ribbon ink, a live harmonic spectrum, and a typographic/telemetry HUD.

## Approach

### 1. Project scaffold, seed assets, and OpenDesign resources

Create `delivery/android/` as a new Gradle project. Retain the v1 scaffold exactly:

- `settings.gradle.kts` (`rootProject.name = "InfiniteWorshipAndroid"`, `include(":app")`, `google()` + `mavenCentral()`), root `build.gradle.kts` (AGP `8.7.3`, Kotlin Android `2.0.21`, both `apply false`), `gradle.properties` (`android.useAndroidX=false`, `android.nonTransitiveRClass=true`, `kotlin.code.style=official`, `-Xmx2048m -Dfile.encoding=UTF-8`), and executable `gradlew` copied from `/home/mhuang/Development/stream_of_worship/delivery/android/gradlew`.
- `app/build.gradle.kts`: namespace/applicationId `org.infiniteworship.android`; `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, versionCode 1, versionName `"0.2.0"`; Java/Kotlin 17; `buildFeatures.buildConfig = true`; string BuildConfig field `BFF_BASE_URL` from Gradle property `iw.bffBaseUrl`, default `https://infinite-worship.michaelhuang.xyz`; `testImplementation("junit:junit:4.13.2")` only.
- `delivery/android/.gitignore`: `.gradle/`, `.kotlin/`, `build/`, `app/build/`, `local.properties`, `*.iml`. Add `!delivery/android/app/src/main/assets/seed/audio.mp3` after the root audio-file ignore rule so the bundled seed is committed.
- Manifest: `MainActivity` launcher; `android:screenOrientation="sensorLandscape"`, `android:resizeableActivity="true"`, `android:supportsPictureInPicture="true"`, `android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden"`; `PlaybackService` with `android:foregroundServiceType="mediaPlayback"` and `android:exported="false"`; permissions `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`, `WAKE_LOCK`. Theme: platform `Theme.Material.NoActionBar` with window background `#05070b`, dark system bars, short-edge cutout mode, edge-to-edge layout with safe-area insets.

**Seed assets** (one-time acquisition, commit results under `app/src/main/assets/seed/`): use the v1 procedure against the production BFF with a temporary cookie jar — `GET /api/catalog`, `POST /api/catalog/import` with `{"content_hash":"3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364"}`, poll `GET /api/songs` every 3 s until `ready`, then `GET /api/songs` for the full row.

- `audio.mp3` ← row `audio_url` (expected 5,235,885 bytes, MP3 48 kHz stereo, 218.09 s; `sha256sum` must equal the content hash).
- `analysis.json` ← row `analysis_url` (expected 499 segments).
- `lyrics.lrc` ← row `lyrics_url` (expected 1,112 bytes).
- `song.json` = merged catalog record (title `齊來讚美`, composer `游智婷`, lyricist `鄭懋柔`, album `從心合一`, key `F`, content_hash) plus `song_id` (`imp_<hash>`), `duration`, `status`, `sections`, `source`, `sow_recording_id`, `created_at`, and local asset filenames instead of remote URLs. `sections` is required for Chorus Trace; if the BFF row has no usable sections, record `sections: null` and the trace falls back (see §3).
- **No font download and no `assets/fonts/`.** Latin calligraphy glyphs are hand-defined in Kotlin (§4); CJK characters are rasterized from the device's system CJK typeface. If `/api/catalog/import` fails during implementation, fetch audio/analysis/LRC directly from `https://media.michaelhuang.xyz/...` and set `sections: null`; record the fallback.

**Freeze OpenDesign tokens before building UI** in `res/values/colors.xml`, `dimens.xml`, and `styles.xml`:

| Token | Value |
|---|---|
| background | `#05070b` |
| background-deep | `#030509` |
| panel | `#090e16` |
| panel-raised | `#0c131d` |
| ink | `#e4f0f6` |
| ink-dim | `#b4c7d3` |
| muted | `#7f97a6` |
| muted-2 | `#718896` |
| line | `rgba(118, 179, 201, 0.16)` |
| line-strong | `rgba(118, 179, 201, 0.32)` |
| cyan | `#45e6ff` |
| cyan-soft | `#9af5ff` |
| cyan-deep | `#0f7d92` |
| amber | `#ffb84d` |
| amber-soft | `#ffd79a` |
| danger | `#ff8b8b` |

- **Type:** `--mono` → `Typeface.MONOSPACE`; `--sans` → `Typeface.SANS_SERIF`; `--cjk` → resolve the device's CJK typeface in order (`Typeface.create("serif", NORMAL)`, then `Typeface.create("sans-serif", NORMAL)`, checking `Paint.hasGlyph`), never silently substitute a Latin-only face for CJK. CSS px map to dp for spacing/sizes and sp for text (use `setLetterSpacing` for the wide uppercase tracking).
- **Surfaces/geometry:** panels/inputs/buttons radius 2 dp, borders 1 dp, no rounded-card restyling; panel side shadow `-20dp 0 44dp rgba(0,0,0,0.28)`, drawer shadow `-24dp 0 60dp rgba(0,0,0,0.50)`; scrim `rgba(2,4,7,0.62)`; toast raised panel with 2 dp radius, 10 dp/13 dp padding, `rgba(9,14,22,0.45)` ghost buttons, cyan primary buttons with `#031017` text; focus outline 1 dp cyan, offset 2 dp; active press translates 1 dp.
- **Motion:** drawer transform 280 ms `cubic-bezier(0.22, 1, 0.36, 1)` with scrim; button/border transitions 160 ms; switch knob 190 ms; caption opacity 450 ms; Worship chrome fade 600 ms/450 ms; toast 180 ms. Honor system animation scale/reduced motion by collapsing transitions and the live-dot pulse.
- **Copy:** keep OpenDesign labels verbatim (`INFINITE WORSHIP`, `FOURIER EPICYCLE` / `TEXT STUDIO`, `PHASE θ`, `ACTIVE K / N`, `FPS`, `LIVE SYNTHESIS`, `TRACE 0000 PTS`, `NOW TRACING · 01 / 01`, `Control Surface`, `LIVE TWEAKS`, `SYNCED`, `Motion`, `Layers`, `Playback`, `Beat Glow`, `Harmonic Spectrum`, `DOMINANT k=+1`, `|R| 0.000`, `INFINITE WORSHIP / FOURIER PLAYBACK`, `Exit Worship`, etc.) except where a control is replaced by real IW data/controls below.

### 2. Playback, audio engine, BFF, and seed — carried forward from v1

Implement v1 sections 2, 3, and 4 unchanged; they remain authoritative. Do not re-derive policy or scheduling:

- **Policy/model** (`org.infiniteworship.android.model`, `.policy`, `.data`): v1's `PlaybackSettings` defaults/clamps, `DEFAULT_JUMP_POLICY`, exact `sections.ts` / `lrc.ts` / `hotLoop.ts` / `audio.ts` ports, lyric alignment, effective crossfade, jump weights, landing fatigue, stretch cap, Hot Loop. Keep `Song.sections` and `lyricsUrl` in the model — the trace resolver in §3 consumes both.
- **Audio** (`audio/PcmDecoder.kt`, `PcmMixer.kt`, `AudioTrackRenderer.kt`, `AudioEngine.kt`, `PlaybackService.kt`): native decode + interleaved stereo PCM, exponential fades and epoch cancellation, `AudioTrack` streaming with `renderedSec()` scheduling clock and `audibleSec()` event clock, 2 s lookahead/25 ms wake/64-beat cap, foreground service with `MediaStyle` notification + framework `MediaSession`, wake lock, audio-focus/headset loss handling, no ExoPlayer/MediaPlayer for beat scheduling. Keep v1 binder/callback contract: `load`, `play`, `pause`, `stop`, `restart`, `setSettings`; callbacks `onState`, `onBeat` (audible, after beat's event), `onJump` (audible), `onError`.
- **BFF/Library** (`net/BffClient.kt`, `library/LibraryRepository.kt`): v1's `iw_uid` cookie persistence, `/api/catalog`, `/api/catalog/import`, `/api/songs`, `DELETE /api/songs/{id}`; direct R2 download of audio/analysis/LRC; seed copy/merge/offline play; catalog polling every 3 s; error/retry states; no upload, finalize, share-link, search endpoint, or SOW credentials on Android.
- **No backend, database, or worker changes.** The Android app uses only existing production BFF/R2 data.

**New visualizer integration contract:** `MainActivity` forwards `PlaybackService` state to the stage; audible `onBeat` increments `arrivalCount` and pulses beat glow; audible `onJump` does **not** alter the trace angle, current character, or trace points; pause freezes the Fourier timeline and lets glow decay; `restart` and Song switches reset the Fourier timeline/trace (see §5, §7).

### 3. Chorus Trace resolver (`trace/ChorusTrace.kt`)

Pure Kotlin (no Android imports), consuming `title: String`, `sections: List<SongSection>?`, and parsed LRC lines (`time`, `text`, including empty gap placeholders). Reuse v1's `parseSongSections`, `parseLrc`, and `sectionType` (exact Unicode fold + trailing-digit strip; `prechorus` stays distinct from `chorus`).

Algorithm:

1. **Select labelled chorus Song Sections:** keep sections in array order where `sectionType(label) == "chorus"` (`Chorus`, `Chorus 1`, `chorus (2)` match; `Pre-Chorus`/`prechorus`, `refrain`, `hook`, or non-English labels do not).
2. **Collect each chorus occurrence's timed Lyrics lines:** for each chorus section `[start, end)`, take LRC lines in timestamp order with non-blank `text` whose timestamp is in `[max(0, start - 0.5s), end)`. The 0.5 s leading tolerance covers SOW's beat-snapped section starts (original section start = first lyric line timestamp, snapped to a beat); `end` is exclusive. Skip empty Gap Placeholder lines and lines whose normalized text is empty.
3. **Deduplicate repeated chorus occurrences:** key each occurrence by the ordered list of its normalized non-empty line texts (`normalize = remove whitespace/punctuation, lowercase`). Keep the first occurrence for each distinct sequence; concatenate the kept occurrences' original lines in timeline order with `\n`. Identical repeated choruses therefore trace once, while a distinct chorus 2 is included.
4. **Tokenize** the resulting text by Unicode code point (not UTF-16 char):
   - whitespace → `SPACE` token (separator only, not traceable);
   - CJK (`\u3400-\u4DBF`, `\u4E00-\u9FFF`, `\uF900-\uFAFF`) → `CHAR` token;
   - ASCII `[A-Za-z0-9]` whose uppercase/alias exists in the ported Latin glyph table → `CHAR` token;
   - other punctuation/symbols → `PUNCT` token (kept in the strip as a muted separator, not traced).
   Alias map matches the design: newline/tab → space; curly quotes → straight; en/em dash → `-`.
5. **Fallback chain** when no `CHAR` token resulted:
   1. Song `title` tokenized the same way (`source = TITLE`);
   2. first LRC line in timestamp order containing a traceable character (`source = LYRIC_LINE`);
   3. literal `"Worship"` (`source = FALLBACK_WORSHIP`).
6. Return `ChorusTrace(source, text, tokens, chars)` where `chars` is the ordered list of `CHAR` token code points and `tokens` preserves spaces/punctuation for the strip. Never invoke audio analysis, repetition detection, or SOW access.

UI source labels use the resolver result: e.g. `CHORUS SECTIONS · 14`, `TITLE FALLBACK · 4`, `LYRIC FALLBACK · N`, `WORSHIP FALLBACK · 7`.

Tests (`app/src/test/java/org/infiniteworship/android/trace/ChorusTraceTest.kt`): chorus-only selection; `pre-chorus`/`prechorus` exclusion; `Chorus 2` inclusion; boundary tolerance inclusion at `start - 0.4s` / exclusion at `start - 0.6s`; repeated identical chorus dedupe vs distinct chorus 2 retention; fallbacks title → first LRC line → `"Worship"`; CJK/ASCII/punctuation/space tokenization; no chorus labels (`refrain` only) → fallback.

### 4. Fourier math, glyph extraction, and character cache

Create pure-Kotlin visual logic under `visual/` plus the Android rasterizer. Port the OpenDesign functions from `/home/mhuang/tmp/fourier-epicycles/index.html` (lines ~1602–2755) exactly — constants, coordinates, ordering, and tolerances:

- **`visual/LatinGlyphs.kt`:** port all `defineGlyph(...)` entries (A–Z, 0–9, and the punctuation set), `arcPoints`, `bezierPoints`, `chain`, `CHAR_ALIASES`, `SLANT = 0.22`, `GLYPH_GAP = 0.24`. For a single non-CJK character, `buildPath(char)` uppercases, applies alias, translates by `cursorX + SLANT*y`, resamples to `N=1024` with pen-lift bridges, and normalizes. Keep the authored stroke directions.
- **`visual/GlyphRasterizer.kt`:** Android-only. Rasterize a CJK char into a reusable 384×384 ARGB bitmap: clear, `#ffffff`, centered text, `textSize = round(384 * 0.8) = 307px`, `textBaseline = middle`, y offset `384 * 0.02`, typeface per §1's CJK resolution; alpha threshold `> 96` into a Boolean mask; fewer than 40 ink pixels → return null.
- **`visual/FourierMath.kt`:** pure Kotlin ports:
  - `traceMaskContours(mask, width, height)`: exact marching-squares 16-case table, segment key `round(x*2),round(y*2)`, adjacency loop tracing, keep loops ≥8 points.
  - `smoothClosed(points, passes=2)` (0.25/0.5/0.25), `orderContours` (largest span first, then nearest endpoint scan at even indices), `resampleStrokes` (per-stroke quota proportional to length, bridges `BRIDGE_POINTS = 6`, jump-flagged samples, pad/truncate to exactly `N=1024`), `normalisePoints` (center bounding box; scale `2 / max(spanX, spanY)`), `samplePolyline`, `buildJumpMap` (mark previous/self/next of jump-flagged indices).
  - `computeCoefficients(points)`: signed DFT for `k = -N/2 .. N/2-1`, `real = avg(x cos + y sin)`, `imaginary = avg(y cos - x sin)` over precomputed angle tables, `radius = hypot`, `phase = atan2`; sort by `radius` descending (stable ties). Tip evaluation: for active coefficient `(k, real, imaginary)`, `dx = real*cos(k*theta) - imaginary*sin(k*theta)`, `dy = real*sin(k*theta) + imaginary*cos(k*theta)`, accumulated tip chain.
  - `FourierCharacter(path: List<PointF-like>, jumpMap, coefficients, style: OUTLINE|CALLIGRAPHY)`; constants `N=1024`, default `K=360` (range 1–512), `CJK_PEN_MIN=0.011`, `CJK_PEN_MAX=0.026`, `PEN_MIN=0.0085`, `PEN_MAX=0.044`, `PEN_HORIZONTAL=0.25`, `BASE_SCALE_FRACTION=0.36`, `ZOOM_MIN=0.35`, `ZOOM_MAX=8`, `LOOP_SECONDS=10.0`, `HOLD_SECONDS=1.15`, `MAX_POINTS=20000`, `CJK_RASTER=384`.
- **`visual/CharacterRepository.kt`:** cache per character (`FourierCharacter?`, including null for unsupported) on main access; build the current character synchronously on switch to avoid a blank frame; prefetch the next character asynchronously on a single-thread executor about 160 ms after selection; never let a stale prefetch overwrite the current character; bound cache eviction (e.g. 64 entries, keep current/next).

Tests (`app/src/test/java/org/infiniteworship/android/visual/FourierMathTest.kt`): synthetic closed square/circle resampled to 1024; full-harmonic reconstruction equals input within 1e-6; top-K error decreases monotonically; finite values for all θ; normalization max span = 2 and centered; jump-map flags bridge neighbors; Latin glyph build returns 1024 finite points for sample chars; marching-squares contour trace on a synthetic mask yields closed loops; CJK/empty-mask null path.

### 5. Fourier visualizer, timeline, and harmonic spectrum

**Pure timeline (`visual/FourierTimeline.kt`):** state `(charIndex, theta, holdRemaining, playing, speed, traceVersion)`. Behavior matching `index.html` `tick`/`advanceChorus`:

- defaults: `speed = 1.0` clamped `[0.1, 3.0]`; `theta = 0`; `hold = 0`; `charIndex = 0`;
- while playing and not holding: `theta += dt * (TAU / 10.0) * speed`; on `theta >= TAU`, clamp `theta = TAU - 0.0001` and set `hold = 1.15` (seconds; **not** multiplied by speed);
- while holding: decrement `hold` by wall `dt`; when it reaches 0, advance to `(charIndex + 1) % chars.size`, reset `theta = 0`, `hold = 0`, clear trace; a single-character trace instead resets `theta = 0`, `hold = 0`, clears trace;
- pausing freezes both theta and hold; resuming continues; `restart`/song change resets char index, theta, hold, trace; `applyChorusCharacter(index)` (strip click) resets theta/hold/trace for that char; `speed` changes do not reset theta/trace;
- `onBeat`/`onJump` do not mutate the timeline. Clamp frame `dt` to `[0, 0.05]` s.

**`visual/FourierVisualizerView.kt`** (custom `View`, `Choreographer` driven; surface scaled directly to view bounds, including PiP):

- **Geometry/draw order** (exact design): fill `#05070b`; `baseScale = min(w,h) * 0.36 * zoom`; center `(w/2 + panX, h/2 + panY)`; screen `(cx + x*scale, cy - y*scale)`. Draw grid (minor `clamp(38*zoom, 16, 96)px` at `rgba(96,166,190,0.07)`, major ×4 at `0.13`, center axes at `0.25`, amber crosshair ±6 px at `0.38`), beat radial glow when `beat > 0.01` (`rgba(69,230,255, 0.045*beat)` → `0.016*beat` → transparent out to `0.68*max(w,h)`), optional glyph bridges (dashed `[3,5]`, amber alpha `0.24`), epicycle circles, linkage arms, trace ribbon, focal point.
- **Epicycles/arms:** active chain = first `activeK` coefficients by radius (`1..512`, default 360) from the 1024 sorted coefficients; tip `0 = (0,0)`, accumulate each coefficient's rotating vector. Circles: `r = coefficient.radius*scale`, skip `< 0.5px`; draw all active at `rgba(69,230,255,0.13)` width `0.7`, then top 6 active at `rgba(154,245,255,0.30)` width `0.8`. Arms: polyline center → tip chain at `rgba(164,226,240,0.38)` width `0.8`; last arm (tip[n−1] → tip[n]) amber `rgba(255,184,77,0.70)` width `1.15`.
- **Trace:** while playing and active non-empty, append tip to a ring buffer (cap `MAX_POINTS=20000`) at `pathIndex = min(path.size-1, floor(theta/TAU * path.size))`. `jump = jumpMap[pathIndex] == 1 || distance > 0.12`. Non-jump pen width: tangent smoothing `0.72/0.28`, `thick = max(0, -uy)`, `flat = sqrt(max(0, 1-uy^2))`, target `penMin + (penMax-penMin) * (0.82*thick^0.85 + 0.25*flat^2)`, width smoothing `0.72/0.28`; jump width `penMin*1.1`, reset tangent. Split runs at jump flags. Draw a tapered variable-width ribbon: cyan glow pass alpha `0.14 + beat*0.20` + ink fill vertical gradient `rgba(255,245,222,0.98)` → `rgba(242,251,255,0.98)` → `rgba(222,244,255,0.96)`; taper `max(4, scale*0.05)`, ramp `(edge/taper)^0.65`, min half-width `0.55px`. Implement glow with translucent ribbon passes (no `BlurMaskFilter`, no `saveLayer`, no `BlendMode.PLUS`).
- **Focal point:** radial glow at tip, radius `(14 + beat*18)*scale`-equivalent design px, stops white `#fff6d8` → amber `rgba(255,184,77,0.76)` → transparent; white core radius `2.2 + beat*0.8`.
- **Beat glow (actual audible beats):** `onAudibleBeat(arrivalCount)` sets `beatTarget = max(beatTarget, arrivalCount % 4 == 0 ? 1.0 : 0.65)`, then decays smoothly with design factor `1 - exp(-delta*7)`; switch off decays to 0. Use `beatLevel` in glow alpha/radius/beat meter `scaleX` (`clamp(0.07 + beatLevel*0.93, 0.07, 1)`). No synthetic sin pulse; paused/idle state is 0. `arrivalCount` resets on restart/song change.
- **Pan/zoom:** drag pans freely; pinch zooms around midpoint with `zoom` clamped `[0.35, 8]` using the design's world-point formula; reset view restores zoom 1, pan 0. Support mouse wheel zoom (`factor = exp(-deltaY * 0.0014)`) when a generic-motion scroll arrives. Touch targets must not conflict with canvas gestures on controls.
- **Rendering loop:** preallocate Paints, Paths, trace buffers, tip arrays; no per-frame object allocation; clamp `dt` to 0.05 s; smooth FPS `fps = fps*0.92 + (1/dt)*0.08`. Schedule `Choreographer` while attached and `(playing || beatLevel > epsilon || dirty)`; draw once on pause/resume/detach; stop callbacks in `onDetachedFromWindow`/background and resume on visible. Telemetry callback at most every 100 ms: `theta`, `activeK / 1024`, FPS (rounded/clamped 1..240), trace point count, `omega = (TAU/10)*speed`, mode.
- **Compact PiP mode:** canvas fills PiP bounds with no HUD/panel/footer/caption; keep grid, epicycles, arms, trace, focal point, and beat glow; scale stroke widths with `scale` as design; keep user layer settings.

**`visual/SpectrumView.kt`:** custom view, 104 dp tall, border `line`, background `#05090f`; draw top 20 coefficients by radius with 8 px padding, 17 px label space, 3 px gap, bar width `max(2, (w - 16 - 3*19)/20)`, bar height `max(1.5, radius/maxRadius*chartHeight)`, alpha `max(0.42, 0.9 - i*0.024)`, first bar amber `#ffb84d`, rest cyan `#45e6ff`; label every 5th bar `k<k>`; empty state `AWAITING PATH`; readout `DOMINANT k=±N` from first nonzero-k coefficient (else first) and `|R| 0.000`. Redraw only on character change.

**Visual settings persistence:** `SharedPreferences("iw_visual_settings")` stores `activeK` (default 360), `speed` (1.0), `showCircles` (true), `showArms` (true), `showGlyphBridges` (false, UI label "Jump bridges"), `beatGlow` (true). Restore on launch; clamp/validate; changes take effect live and survive relaunch; do not reset on Song switch/restart. The "Jump bridges" setting is the OpenDesign pen-lift bridge layer, **not** remix jump events; keep internal name `showGlyphBridges`.

Tests (`app/src/test/java/org/infiniteworship/android/visual/FourierTimelineTest.kt`): 10 s completion at 1×; `1.15` s hold unaffected by speed; speed 3× completion at 10/3 s + hold; pause freezes theta and hold; resume; single-char reset; strip jump resets theta/hold/trace; restart/song change resets; beat/jump callbacks do not mutate timeline; speed clamp; active K clamp; trace cap math.

### 6. OpenDesign Activity shell and panels

Replace v1's Activity layout with the OpenDesign adaptive shell (platform Views, programmatic/XML without AndroidX):

- **Root:** `FrameLayout` with full-screen `FourierVisualizerView` stage; overlays: HUD top, stage footer bottom, stage caption (chorus strip + label + current character), Worship chrome, panel/scrim, sheets, toast.
- **HUD (`hud`):**
  - brand: eyebrow `INFINITE WORSHIP` (amber mono 9sp, tracking 0.22em), title `FOURIER EPICYCLE` + muted `TEXT STUDIO` em (13sp mono, tracking 0.13em; em hidden ≤1280 dp, whole title hidden ≤380 dp);
  - telemetry: `PHASE θ` (`0.000`), `ACTIVE K / N` (`360 / 1024`), `FPS` (`—`; hidden ≤1280 dp), cyan mono tabular values;
  - actions: `Library`, `Catalog`, `Settings`, `PiP`, `Worship` (primary cyan), `Controls` (drawer toggle; hidden when >1024 dp side panel is visible). Keep design button styling; compact sizes at ≤1280 dp; wrap/flow without horizontal overflow at narrow widths; 44 dp min touch target on coarse/≤1024 dp.
- **Stage footer/caption:** footer left `live-dot` + `LIVE SYNTHESIS` / `SYNTHESIS PAUSED`, divider, `TRACE 0000 PTS` (hidden ≤600 dp with divider); right hint `PINCH TO ZOOM / DRAG TO PAN` (mouse-supported devices may show `SCROLL TO ZOOM / DRAG TO PAN`; hidden ≤1280 dp). Caption above footer: horizontal `chorusStrip` of character buttons (30×32 dp, 44×44 dp coarse/≤1024 dp; active cyan border/background, passed cyan-deep, punctuation muted, spaces 8 dp; horizontal scroll, content description, click jumps trace to that char and prefetches), label `NOW TRACING · 01 / NN`, current character strong text (`18sp` CJK / `13sp` fallback, 0.22em tracking, ellipsis). Empty strip shows `NO CHORUS LOADED`. An empty trace shows `STILL COLLECTING…`; no current character shows `AWAITING PATH`.
- **Control Surface panel (`panel`):**
  - **Layout:** width `clamp(340dp, 25vw, 400dp)` side panel when window width >1024 dp; at ≤1024 dp it is a right-side overlay drawer `min(390dp, 92vw)` with `scrim`, 280 ms transform, `Controls` toggle + `Close` button, Back/scrim closes; `SYNCED` live-dot status; header eyebrow `LIVE TWEAKS`, title `Control Surface`.
  - **Section 1 — `Chorus Lyrics` (adapted, read-only):** meta source label (e.g. `CHORUS SECTIONS · 14`); label `Chorus text`; non-editable styled text box (same `.lyrics-input` surface/border, `#060a10`, CJK/sans font) showing resolved chorus lines; help text explaining it comes from the Song's labelled Chorus Song Sections and timed Lyrics, with the fallback chain; no textarea editing, no apply button, no file/`.lrc` picker.
  - **Section 2 — `Motion` (`DFT / N = 1024`):** `Epicycles` slider 1..512 default 360, output value cyan mono, scale `1 / 360 / 512`; `Drawing speed` slider 0.1..3.0 step 0.1 default 1.0, output `1.0×`, scale `0.1× / 1.5× / 3.0×`; custom thin 2 dp track with cyan progress and 16 dp thumb on touch (44 dp touch row height).
  - **Section 3 — `Layers` (`VISIBLE SURFACE`):** switches `Epicycle circles` (on), `Linkage arms` (on), `Jump bridges` (off). Switch 14 dp knob, 3 dp inset, cyan track/glow when on.
  - **Section 4 — `Playback` (state meta `RUNNING`/`PAUSED`/`LOADING`):** 2-column action grid (`action-grid`, buttons 38 dp / 44 dp touch): `Play`/`Pause` (toggles audio; label `Pause` when playing), `Restart`, `Worship Mode`, `PiP`, `Clear Trace` (clears trace points only, not character/theta), `Reset View` (zoom/pan reset). No `Export PNG`.
  - **Section 5 — `Beat Glow` (state meta `BEAT SYNC`/`IDLE`/`OFF`):** switch `Audio-reactive glow` default on; beat meter bar (`cyan-deep → cyan → amber`, transform scale); help text `Pulses with audible playback beats.`; no load-song/stop-song file controls.
  - **Section 6 — `Harmonic Spectrum` (`TOP 20 / |Rk|`):** `SpectrumView` + readouts.
  - **Section 7 — Telemetry:** 2×2 grid `TRACE PTS`, `θ`, `ω`, `MODE` (`STUDIO`/`WORSHIP`); footnote `N = 1024 complex samples. Coefficients sorted by radius; K selects the active chain.`
  - **Sheet behavior / states:** `Library`, `Catalog`, `Settings` reuse the same panel shell styling (headers/eyebrows/buttons/inputs/switch/slider/chips) as right-side sheets over the stage, with their own title + close + scrim; opening one closes panel/others; Back closes the topmost sheet first.
- **Adaptive breakpoints (dp):** `>1024` side panel visible + scrim hidden + Controls/Close hidden; `≤1024` drawer + scrim + Controls/Close; `≤1280` compact HUD grid (brand/actions row, telemetry row; hide brand em and FPS; smaller fonts/paddings); `≤600` hide trace status/divider, panel full width, caption/strip max 86%; `≤380` hide brand title and shrink HUD action text. Coarse pointer or `≤1024`: 44 dp min buttons/chips/switch rows/slider/chorus-char/worship exit. On the MatePad (≈962×601 dp) expect drawer mode + compact HUD; at 1280×800 dp expect side panel.
- **Library / Catalog / Settings sheets (retain v1 behavior and data):**
  - Library: seed row plus server Library rows; title, composer/source, duration, status chip (`ready`/`pending`/`processing`/`failed` + reason); remove with confirmation; Refresh; error banner + Retry; tapping ready row pauses current playback, decodes/switches/autoplays on success or restores previous Song paused on failure; non-ready rows show status text. Offline shows seed + cached rows + Retry; no upload.
  - Catalog: load `/api/catalog` on open; hidden/disabled when `enabled=false`; client-side search/filter by title/pinyin/composer/album; rows show title, composer, album, key, BPM, duration, `lyrics_preview`, and Add/Playing/Analyzing/Play/failed state; import POST + 3 s poll until `ready`/`failed`; in-flight disabled `Importing…`; error Retry; import never interrupts current playback; no duplicate on re-import.
  - Settings: exactly the web's six controls with v1 labels/defaults/ranges (Remix Level 15–85% step 10; Shortest jump 1–4 bars; Cross-fade region length 1–8 bars; Jump-Back Zone 1–16 bars; Jump-Back Zone Level 0–100% step 10; Escape Hot Loop After 1–10 min), numeric values shown, live engine updates, persisted in `SharedPreferences("playback_settings")`, restored on launch.
  - Empty/loading/error/success states use OpenDesign's live-dot/status/meta copy and toast styling; avoid generic card grids/spinners that break the visual contract.
- **Accessibility/keyboard:** visible cyan focus outlines; content descriptions on every button/switch/slider/chorus char (`Trace character N of M: X`); switch state exposed (`android:accessibilityStateDescription` / `role` equivalent); slider values announced; don't announce every frame — announce character changes only; Back closes sheet/panel then exits Worship; support hardware keyboard shortcuts from design: Space toggles playback, `R` resets view, `F` toggles Worship, `Escape` closes panel/sheet or exits Worship; respect system font scale without clipping critical controls.

### 7. Integration, Worship Mode, Picture-in-Picture, lifecycle, and persistence

- **Launch/load:** ensure seed assets installed; parse seed Song (`ready`, `seedLocal=true`) and resolve its Chorus Trace; show stage paused with first character at θ=0, strip active, footer `SYNTHESIS PAUSED`, HUD `ACTIVE K / N`. Do not decode audio or autoplay on launch. Refresh `GET /api/songs` in background; network errors keep seed playable.
- **Play/transport:** resolving assets/decoding on IO shows `LOADING` state and disables transport; on success call `PlaybackService.play()` and start Fourier timeline; on decode failure show error and preserve previous Song where possible. `Pause` freezes timeline and audio; `Restart` restarts at beat 0 and resets timeline/trace/arrival count; selecting a ready Library/Catalog row pauses, decodes, switches, resolves new Chorus Trace, resets timeline, auto-plays on success; on failure restore previous Song paused. Settings global, never reset on song switch/restart.
- **Worship Mode:** entering (HUD `Worship` or panel `Worship Mode`, or `F`) closes panel/sheets, starts playback if paused (as design `setWorship`), hides HUD/panel/footer/scrim, shows amber `INFINITE WORSHIP / FOURIER PLAYBACK`, `Exit Worship` button, and the large caption (`NOW TRACING · nn / NN` amber label; current char huge: CJK `clamp(64sp, 12vw, 168sp)` / non-CJK `clamp(26sp, 4.8vw, 68sp)`, near-white `#eaffff`, cyan text-shadow approximated with soft glow layer if hardware-safe; chorus strip hidden). Auto-hide brand/caption/exit after 3200 ms (`chrome-hidden`: brand/caption opacity 0, exit opacity 0.28 still visible/tappable); any touch resets timer and reveals. Enter immersive fullscreen (hide status/nav bars) and keep screen on; exit via Exit Worship, Back, or system bars returning restores Studio chrome, exits immersive mode, focuses Worship button, keeps playing. Mode readout updates `WORSHIP`/`STUDIO`.
- **Picture-in-Picture:** `enterPictureInPictureMode` with 16:9 `PictureInPictureParams` from `PiP` button and from `onUserLeaveHint()` when playing and supported (confirmed on MatePad). In PiP, show only compact `FourierVisualizerView` (no HUD/panel/footer/caption/Worship chrome); audio/beat events continue from `PlaybackService`; dismiss restores previous mode and chrome. If app backgrounds without PiP, stop visualizer frame loop while foreground audio continues; resume draw on return. Keep v1 notification MediaSession actions/audio focus/headset behavior.
- **Persistence keys:** `playback_settings` (v1 six settings), `iw_visual_settings` (K, speed, layers, beat glow), `iw_user` (`iw_uid` cookie, v1), seed removal flag (v1); restore all on launch. No server storage of Android preferences.
- **Reset rules:** stopping/switching Song clears cache? Keep character cache across songs (bounded) but clear trace, theta, hold, char index, arrival count; beat glow resets; `Restart` clears hot loop/fatigue in engine (v1) and visual trace/timeline; `Clear Trace` clears only trace points; `Reset View` clears only zoom/pan.
- **Error handling:** BFF/network/decode/audio errors surface via v1 error states + OpenDesign toast/status; never silently continue on `AudioTrack` write failure; missing Chorus Trace data falls back per §3 without failing playback; malformed spectrum/character data shows disabled/`AWAITING PATH` state.

## Critical files & anchors

- `/home/mhuang/tmp/fourier-epicycles/index.html` — visual contract: tokens (lines 11–60), HUD/stage markup (1408–1602), chorus/character sequencing (2754–3380), Fourier math/rasterization (2203–2755), rendering/spectrum (3380–3840), gestures/tick/boot (4210–4466), Worship/responsive CSS (1150–1406).
- `/home/mhuang/tmp/fourier-epicycles/DESIGN-HANDOFF.md` and `DESIGN-MANIFEST.json` — fidelity/responsive contract; single product screen, no landing page, no OS widgets.
- `specs/android_app_fourier_visualization.md` — v1 authoritative sections 2–4 (policy, PCM audio engine/service, BFF/Library) and environment facts; do not edit.
- `delivery/webapp/src/lib/sections.ts` — `parseSongSections`, `sectionAt`, `sectionType` semantics to port/reuse in Chorus Trace.
- `delivery/webapp/src/lib/lrc.ts`, `delivery/webapp/src/lib/audio.ts`, `delivery/webapp/src/lib/hotLoop.ts` — exact lyric/alignment/playback ports (v1).
- `delivery/webapp/src/components/ZenMode.tsx`, `src/app/page.tsx` — current web section-label display (`sectionAt` verbatim label), confirming IW's labelled section datasource.
- Existing IW data: `GET /api/songs` rows contain `sections` (`[{label,start,end}]`) and `lyrics_url`; SOW derives those sections from Structured Lyrics (`ops/admin-cli/src/stream_of_worship/admin/services/lyrics_sections.py` in the SOW repo); IW copies no Structured Lyrics JSON.
- New Android anchors: `delivery/android/app/src/main/java/org/infiniteworship/android/trace/ChorusTrace.kt`, `visual/LatinGlyphs.kt`, `visual/GlyphRasterizer.kt`, `visual/FourierMath.kt`, `visual/CharacterRepository.kt`, `visual/FourierTimeline.kt`, `visual/FourierVisualizerView.kt`, `visual/SpectrumView.kt`, `MainActivity.kt`, `audio/PlaybackService.kt`, `net/BffClient.kt`, `library/LibraryRepository.kt`.

## Verification

Prerequisites: work from the repo root's `delivery/android` (`cd "$(git rev-parse --show-toplevel)/delivery/android"`); `ANDROID_HOME=/home/mhuang/bin/android-sdk`; attached device serial `FWCYD21C09200145`; network available for Gradle/catalog checks. Seed assets are committed; no font asset is required. Preview the visual reference with `xdg-open /home/mhuang/tmp/fourier-epicycles/index.html` (or serve with `python3 -m http.server 8000 --directory /home/mhuang/tmp/fourier-epicycles`) at matching widths.

1. **Unit tests and build:**
   ```sh
   cd "$(git rev-parse --show-toplevel)/delivery/android"
   ./gradlew testDebugUnitTest assembleDebug
   ```
   Expected: all tests pass — v1 `PlaybackPolicyTest`, `PcmMixerTest`, `AudioEngineTest`, plus v2 `ChorusTraceTest`, `FourierMathTest`, `FourierTimelineTest` — and `app/build/outputs/apk/debug/app-debug.apk` exists. Run once after the last edit; report exact results. If Gradle bootstraps tooling, allow network.

2. **Seed asset integrity** (before device test):
   ```sh
   sha256sum app/src/main/assets/seed/audio.mp3
   jq '.segments | length' app/src/main/assets/seed/analysis.json
   head -1 app/src/main/assets/seed/lyrics.lrc
   jq '{title, song_id, sections, source}' app/src/main/assets/seed/song.json
   ```
   Expected: hash equals `3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`; 499 segments; first lyric timestamped `大山小山...`; title `齊來讚美`, `song_id` `imp_<hash>`, `sections` present from the BFF row (or `null` only if the one-time import row lacked it); `assets/fonts/` absent.

3. **Install, launch, and OpenDesign fidelity:**
   ```sh
   adb -s FWCYD21C09200145 install -r app/build/outputs/apk/debug/app-debug.apk
   adb -s FWCYD21C09200145 shell am start -n org.infiniteworship.android/.MainActivity
   adb -s FWCYD21C09200145 exec-out screencap -p > /tmp/iw_v2_launch.png
   ```
   Expected on the MatePad (≈962×601 dp, drawer mode + compact HUD): dark `#05070b` stage with grid/axes; HUD `INFINITE WORSHIP`, `FOURIER EPICYCLE` (em hidden at ≤1280, `TEXT STUDIO` hidden), telemetry `PHASE θ 0.000`, `ACTIVE K / N 360 / 1024`, actions Library/Catalog/Settings/PiP/Worship/Controls; footer `SYNTHESIS PAUSED` + `TRACE 0000 PTS`; caption `NOW TRACING · 01 / NN`, active chorus character in strip, read-only chorus text visible after opening Controls; no file upload/PNG export/lyrics editor. Compare side-by-side with OpenDesign `index.html` at the same viewport for tokens, typography, spacing, and composition.

4. **Control Surface interactions and gesture checks:** open `Controls`; verify sections/readouts and exact copy; move `Epicycles` slider (readout K/N, chain/circle change), `Drawing speed` (ω readout), toggle all three layers (glyph bridges dashed amber, circles, arms), toggle `Audio-reactive glow`, tap chorus characters to jump trace, `Clear Trace` leaves character/θ intact, `Reset View` restores zoom/pan; pinch zoom (clamp 0.35–8), drag pan, scroll-wheel zoom if mouse attached; keyboard `Space`, `R`, `F`, `Escape` and Back precedence. Verify no studio-only controls exist.

5. **Seed offline playback, cadence, and beat glow:**
   - Disable network (`adb shell cmd connectivity airplane-mode enable` or `adb shell svc wifi disable && adb shell svc data disable`), clear logcat, launch, open Controls → Playback → Play (or tap HUD Worship which starts playback). Expected within 3 s: decode completes, foreground service, logcat `IW state=PLAYING`, increasing `IW beat ...` ids, `AudioTrack`/media session PLAYING; trace starts from θ=0; beat glow pulses on audible beats; `LIVE SYNTHESIS`. Capture at ~1 s and ~12 s at 1×; verify character completes at ~10 s, holds ~1.15 s, advances to next character at ~11.15 s (speed 3.0×: completes ~3.33 s + 1.15 s hold); pause freezes θ/hold and glow decays; resume continues without resetting; `Restart` resets to char 0/θ=0/trace/arrival; no crash when Chorus Trace falls back to title if seed sections lack chorus labels.
   - Tap HUD Worship; verify full-screen Worship Mode (see step 6). Re-enable network after offline checks.

6. **Worship Mode:** enter via HUD `Worship`/panel button/`F`; expected: panel/HUD/footer/scrim hidden, brand `INFINITE WORSHIP / FOURIER PLAYBACK` amber, large current character, `NOW TRACING` amber label, Exit Worship visible; after 3.2 s brand/caption hidden and Exit opacity 0.28; any touch reveals; immersive system bars hidden; screen kept on; Exit/Back restores Studio chrome, system bars, and playback continues. Screenshot `/tmp/iw_v2_worship.png` and compare typography/layout with OpenDesign `.app.worship` states.

7. **Picture-in-Picture:** while playing press Home → PiP 16:9 shows live compact visualizer with no chrome; logcat beat ids continue; audio session PLAYING; restore returns previous mode/chrome. Repeat via `PiP` button. While paused, Home does not enter PiP. Verify notification media controls and headset/focus loss work with Activity gone.

8. **Library, Catalog, Settings, persistence:** open each sheet (styled like panel); Library shows seed + imported rows, remove confirmation, Refresh, offline error + Retry; Catalog loads production (`enabled=true`), search `高舉雙手敬拜`, Import → flips to In Library/Play, Library row appears, Play loads new Song and resolves Chorus Trace from its sections/LRC; no duplicate on second import; Settings six controls match web labels/ranges/defaults, persist across relaunch and apply live; visual settings (K, speed, layers, beat glow) persist across relaunch; `iw_uid` persists and Library remains.

9. **Responsive smoke checks on device** (restore after):
   ```sh
   adb -s FWCYD21C09200145 shell wm density 160   # 1280×800 dp → >1024 side panel mode
   adb -s FWCYD21C09200145 shell wm size 800x480  # ≈600×360 dp → ≤600 rules
   adb -s FWCYD21C09200145 shell wm size reset
   adb -s FWCYD21C09200145 shell wm density reset
   ```
   Expected: side panel appears and Controls/Close hide at 1280×800 dp; no clipping/horizontal overflow; at ≈600 dp footer hides trace status/divider, panel full width, caption/strip fit; restore native 962×601 dp and re-capture. Check touch targets ≥44 dp, focus outlines, and no overlap.

10. **Performance on the MatePad:**
    ```sh
    adb -s FWCYD21C09200145 shell dumpsys gfxinfo org.infiniteworship.android reset
    # play seed for 10 seconds
    adb -s FWCYD21C09200145 shell dumpsys gfxinfo org.infiniteworship.android framestats
    ```
    Expected: average ≥30 fps, no sustained stall >100 ms, no per-frame GC churn in logcat. If below target, remove allocations first (trace buffers, Paths, Paints, telemetry strings), then apply and report a measured reduction (e.g. default active K 180 / trace cap 8000) while keeping the K slider range; do not silently ship below target.

11. **Cleanup:** leave MatePad online, PiP dismissed, `wm size/density` reset, app installed with seed playable; remove `/tmp` captures and any temporary scripts; working tree contains only implementation files, committed seed assets, and docs.

## Assumptions & contingencies

- **Chorus labels:** only `sectionType(label) == "chorus"` matches (including `Chorus 1`, `chorus (2)`); `prechorus` is excluded. Songs whose sections are absent, have no chorus label, or come from uploads fall back to Song title → first traceable Lyrics line → `"Worship"`. No audio/repetition detection and no Structured Lyrics copy/backend change.
- **Boundary tolerance:** `0.5 s` leading tolerance on chorus ranges covers SOW beat-snapping of section starts; if a Song's timing shows missed first lines in verification, adjust to half the median beat interval (document measured change) rather than adding chorus detection.
- **Seed sections:** the one-time production BFF import may return `sections: null`; the seed still plays offline and traces title fallback `齊來讚美`. Do not hardcode chorus text into the app.
- **Fonts:** no bundled font. Latin glyphs are pure Kotlin copies of OpenDesign's calligraphy table. CJK uses the device's resolved system CJK typeface (serif/sans fallback); characters the typeface cannot render are skipped; if all chorus chars fail, fallback chain applies. Record the resolved typeface family during implementation verification.
- **Stack conflict:** OpenDesign's "Android App / Rust" and "Next.js/React" target prompts do not match this repo; Kotlin + platform views is the runnable stack (ADR-0006). No Android NDK/Rust targets are installed.
- **PiP contingency:** if `enterPictureInPictureMode` is rejected on the Huawei build, retain the PiP button/notification path, verify background audio via Home + notification, and report the limitation rather than adding overlay permission.
- **Performance fallback / audio:** if an imported track decodes at an unsupported sample rate, resample linearly to 48 kHz before `AudioTrack`; do not alter beat timing. If MattePad frame time misses 30 fps after allocation removal, report measured K/trace-cap adjustment as in Verification step 10.
- **Naming:** “Jump bridges” in the UI is the OpenDesign glyph pen-lift bridge layer; remix jumps stay domain `JumpEvent` and never use that label internally.
- **No implementation in this deliverable:** this plan plus the CONTEXT glossary and ADR-0006 are documentation only; v1 remains untouched.
