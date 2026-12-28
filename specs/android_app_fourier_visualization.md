# Android Infinite Worship Visualizer — Execution Plan

## Context

Build a new standalone Android app for the MatePad T 10 (AGRK-W09, Android 10 / API 29, arm64, 1280×800 landscape) that plays worship Songs with the full Infinite Worship web Player's remix behavior and renders a beat-synchronized Fourier clockwork visualization. The app owns an Android Library seeded with the bundled SOW Catalog Song **齊來讚美** (`content_hash` `3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`); Libraries start fresh per install, can import additional Songs from the SOW Catalog through the existing production BFF, and have no local uploads. Playback continues in the background with a live visualizer in Android Picture-in-Picture.

## Approach

### 1. Create the Android project and bundle the seed

Add `delivery/android/` as a new Gradle project. Use plain Android platform views and APIs (no Compose, no AndroidX runtime dependencies); only JUnit 4.13.2 for JVM tests.

- **Scaffold**
  - `settings.gradle.kts`: `rootProject.name = "InfiniteWorshipAndroid"`, `include(":app")`, repositories `google()` and `mavenCentral()`.
  - Root `build.gradle.kts`: AGP `8.7.3`, Kotlin Android `2.0.21`, both `apply false`.
  - `gradle.properties`: `android.useAndroidX=false`, `android.nonTransitiveRClass=true`, `kotlin.code.style=official`, JVM args `-Xmx2048m -Dfile.encoding=UTF-8`.
  - `gradlew`: copy the generic bootstrap script from `/home/mhuang/Development/stream_of_worship/delivery/android/gradlew` (downloads Gradle 8.10.2, JDK 17, and SDK 35 when absent; no project-specific logic). Make it executable.
  - `app/build.gradle.kts`: namespace/applicationId `org.infiniteworship.android`, `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, versionCode 1, versionName `"0.1.0"`, Java/Kotlin 17, `buildFeatures.buildConfig = true`. Add a string BuildConfig field `BFF_BASE_URL` from Gradle property `iw.bffBaseUrl` defaulting to `https://infinite-worship.michaelhuang.xyz`. Add only `testImplementation("junit:junit:4.13.2")`.
  - `delivery/android/.gitignore`: `.gradle/`, `.kotlin/`, `build/`, `app/build/`, `local.properties`, `*.iml`.
  - Root `.gitignore`: after the audio-file rule, add `!delivery/android/app/src/main/assets/seed/audio.mp3` so the bundled seed is committed despite `*.mp3`.
  - Manifest: `MainActivity` as launcher, `android:screenOrientation="sensorLandscape"`, `android:resizeableActivity="true"`, `android:supportsPictureInPicture="true"`, `android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden"`. Declare `PlaybackService` with `android:foregroundServiceType="mediaPlayback"` and `android:exported="false"`. Permissions: `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`, `WAKE_LOCK`.

- **Seed asset acquisition** (one-time; commit the resulting assets)
  - Run from `delivery/android` using production BFF `https://infinite-worship.michaelhuang.xyz`, content hash `3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`.
  - Create a temporary cookie jar, `GET /api/catalog` with it, then `POST /api/catalog/import` with body `{"content_hash":"3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364"}` and the same cookie jar. The song's media and Analysis already exist (`media/imp_<hash>` and `analysis/<hash>.json` both return 200); if the response is pending, poll `GET /api/songs` every 3 s until `ready`. `GET /api/songs` with that cookie jar to obtain the full row (`sections`, `lyrics_url`, URLs).
  - Write under `app/src/main/assets/seed/`:
    - `audio.mp3` ← row `audio_url` (expected 5,235,885 bytes, MP3 48 kHz stereo, 218.09 s; verify `sha256sum` equals the content hash).
    - `analysis.json` ← row `analysis_url` (expected 499 segments).
    - `lyrics.lrc` ← row `lyrics_url` (expected 1,112 bytes).
    - `song.json` = merged catalog record (title `齊來讚美`, composer `游智婷`, lyricist `鄭懋柔`, album `從心合一`, key `F`, content_hash) plus the library row's `song_id` (`imp_<hash>`), `duration`, `status`, `sections`, `source`, `sow_recording_id`, `created_at`, and local asset filenames instead of remote URLs. If the BFF import fails during implementation, fetch audio/analysis/LRC directly from `https://media.michaelhuang.xyz/...` and set `sections: null`.
  - Download the wordmark font into `app/src/main/assets/fonts/`:
    - `GreatVibes-Regular.ttf` from `https://raw.githubusercontent.com/google/fonts/main/ofl/greatvibes/GreatVibes-Regular.ttf`
    - `OFL.txt` from `https://raw.githubusercontent.com/google/fonts/main/ofl/greatvibes/OFL.txt`
    (Both URLs return 200; include the license file.)

### 2. Port the Infinite Worship domain and playback policy

Create Kotlin model and pure policy classes under `org.infiniteworship.android.model` and `org.infiniteworship.android.policy`. They contain no Android UI or audio dependencies so JVM tests can exercise them.

- **Models**: `Beat(id, start, duration, cluster, segment, jumpCandidates, quartile)`, `Song(songId, title, duration, status, audioUrl, analysisUrl, lyricsUrl, failureReason, source, sowRecordingId, sections, createdAt, seedLocal)`, `CatalogSong`, `LyricLine(time, text)`, `SongSection(label, start, end)`, `JumpEvent(count, from, to)`, `PlaybackSettings`, `PlaybackState`.
- **JSON parsing** in `data/SongParser.kt`: parse `/api/catalog` (`enabled`, `songs`), `/api/songs` (`songs`), import responses (`song_id`, `status`), `/api/songs/{id}` deletion, and Analysis JSON (`segments`; ignore `filename`, `duration`, `tempo`, `sample_rate` except diagnostics). Reject Analysis with no segments or non-finite required beat values; treat missing `jump_candidates` as empty. Keep all fields from `Song` needed for playback and alignment.
- **Port these sources exactly** (same function names where practical, same comments where they explain invariants):
  - `PlaybackSettings` constants/defaults from `delivery/webapp/src/lib/audio.ts`: `remixLevel=0.45` clamped [0.15,0.85]; `shortestJumpBars=2` [1,4]; `crossfadeBars=5` [1,8]; `jumpBackZoneBars=8` [1,16]; `jumpBackZoneLevel=0.9` [0,1]; `escapeHotLoopAfterMinutes=3` [1,10]; `BEATS_PER_BAR=4`; `clampPlaybackSettings` exact.
  - `DEFAULT_JUMP_POLICY`: `remainingWeight=quadratic`, `sameSectionWeight=20`, `sameTypeWeight=5`, `landingFatigueDecay=0.5`, `maxConsecutiveStretchPlays=8`. Omit `localExposure` (dead runtime policy; no UI exposes it).
  - `sections.ts`: `parseSongSections` validation, `sectionAt` first-containing-in-array-order, `sectionType` lowercase + Unicode letter/number filtering + trailing digits, with fallback to the folded label when digits strip to empty.
  - `lrc.ts`: `parseLrc` exact rules (multi-timestamp expansion, metadata tags ignored, unknown brackets treated as text, ≥2 timestamped lines validity bar, stable sort).
  - `audio.ts` alignment: `estimateLeadingSilenceOffset` (1024-sample frames, 512 hop, peak −60 dB threshold, channel 0, first frame over threshold, 0 on silence), `buildLyricAlignment` (median LRC gap capped at 8 s, entry window `max(0.5s, median beat duration)`, exit window 0.5 s), `lineIndexAtOrBefore`, `isLyricCovered`, `isLyricEntryClean`, `isLyricExitClean`, and preparation of `beatSectionIndex` using `beat.start + delta`. When neither valid lyrics nor sections exist, short-circuit to null/empty exactly as web.
  - `audio.ts` structural scan: `computeEffectiveCrossfade`, `findEarliestLyricAlignedBeat`, and `hasJumpOpportunityAt` including the nominal suffix shortening to at least 1 bar, lyric-aligned start selection, and fallback to 1 bar. Port `completedStretchPlaysAt`, `recordStretchCompletion`, and `resetStretchRepeats` exactly.
  - `hotLoop.ts`: port `isHotLoopWindow` and `HotLoopTracker` exactly (rolling audible window, trim partial oldest slice, 1 s refresh threshold, contiguous span <25% of beats, half of window share).
- **Decision rules to preserve**: 8-beat minimum jump spacing outside Jump-Back Zone; jump-back targets earlier beats only; no automatic landings in final effective crossfade suffix; shortest-jump distance; lyric entry/exit gates bypassed in Jump-Back Zone; Stretch Repeat Cap after 8 consecutive plays; landing fatigue `0.5^landings`; weights `remainingBeats^2 * sectionFactor * fatigueFactor`; candidate order preserved and weighted selection using injected `Random` for tests; pending jump fires on the landing beat's audible time, after that beat's `onBeatChange`.
- **Tests** (`app/src/test/java/org/infiniteworship/android/policy/PlaybackPolicyTest.kt`): defaults/clamping; section type folding; LRC validity/expansion; lyric entry/exit windows; jump-back earlier-only and crossfade landing exclusion; shortest distance; stretch cap at 8; fatigue decay; section weights; quadratic remaining weighting with seeded RNG; effective crossfade with/without lyrics; hot-loop hot/not-hot/reset/trim. Construct beats/LRC in test code; no Android framework.

### 3. Build the native PCM audio engine and foreground playback service

Audio must reproduce full web Player scheduling and jump behavior without Web Audio. Do not use ExoPlayer or MediaPlayer for beat scheduling.

- **Decode** (`audio/PcmDecoder.kt`): on an IO executor, decode the selected local MP3/M4A via `MediaExtractor` + `MediaCodec` to interleaved stereo 16-bit PCM (`ShortArray`) at the file's source sample rate; accept decoder PCM 16-bit or float output, duplicate mono to stereo, and release codecs/extractor in `finally`. Decode the whole file before playback; cancellation must abandon the load. Timing is seconds-based (`beat.start * pcmSampleRate`), so analysis `sample_rate` does not govern playback; the seed decodes at 48 kHz. Clamp source slices to PCM bounds and emit silence for out-of-range slices.
- **Mixer** (`audio/PcmMixer.kt`, pure Kotlin): immutable PCM + sample rate; timeline in sample frames; voices with source start/length, absolute timeline start frame, PCM offset, epoch, and optional exponential gain envelope. Support:
  - normal voices at epoch gain 1;
  - fade-out voices with exponential 1.0 → 0.0001 ramp and fade-in voices with 0.0001 → 1.0 ramp over the exact beat spans from web `scheduleCrossfade`;
  - `newEpoch()` cancelling all previously queued voices instantaneously;
  - integer/float accumulation and clipping to 16-bit;
  - rendering arbitrary frame blocks and querying scheduled voices.
  Playback in web uses `beat.start` offsets into the full original audio buffer; keep that exact mapping.
- **AudioTrack renderer** (`audio/AudioTrackRenderer.kt`): streaming `AudioTrack` (`USAGE_MEDIA`, `CONTENT_TYPE_MUSIC`, PCM 16-bit stereo, decoded sample rate), buffer `4 × minBufferSize`, 512-frame render blocks on a dedicated thread. Track `framesWritten` and `AudioTrack.getPlaybackHeadPosition()` to expose both `renderSec()` (next frame to synthesize) and `audibleSec()` (frames actually heard), handling playback-head wrap. Pause flushes queued audio; stop releases the track. Handle `AudioTrack` write errors by failing the current playback with a visible error rather than silently continuing.
- **Engine** (`audio/AudioEngine.kt`, pure Kotlin except the production host adapter): port `delivery/webapp/src/lib/audio.ts` `AudioEngine` behavior through an injected `AudioHost` interface (render clock, audible clock, schedule/cancel/flush voices, start/pause renderer, dispatch events) and injected scheduler. Production uses `AudioTrackRenderer` + `Handler`; unit tests use a fake clock/host and deterministic RNG. Host-side mappings:
  - scheduler timer 25 ms; lookahead 2.0 s; `MAX_BEATS_PER_WAKE=64`; skip-forward walk for late wakes; 2 s watchdog/restart path only if falling off the beat array without crossfade;
  - use `renderSec()` as the scheduling clock (`AudioContext.currentTime` analogue) and `audibleSec()` as the clock for audible beat/jump callbacks and hot-loop interval recording; dispatch callbacks on the main thread only when `audibleSec()` reaches the event frame; play beat 0 immediately on play before starting the renderer so it is not skipped;
  - port crossfade scheduling, fade-in beat events, pending jump delivery, effective crossfade recomputation, stretch completion tracking, landing fatigue, hot-loop reset/refresh, pause/resume, stop, and restart semantics. On pause, record audible time, cut voices/flush audio, rewind to the start of the beat that was audible when paused, preserve landing fatigue/hot-loop window, reset stretch repeats for the resumed beat; do not add slices while paused. On resume, emit that beat again when audible and continue.
  - `restart`: stop state, clear hot loop, reset current beat to 0, emit a zero `JumpEvent` for counter reset, clear jumps/fatigue, play from beat 0. `stop`: clear all session state and release audio. `setPlaybackSettings` clamps and updates min jump, jump-back zone, hot-loop window, and effective crossfade live; persist settings separately.
  - Public binder calls: load song, play, pause, stop, restart, set settings; callbacks: state changed, beat audible, jump audible, error. Do not expose seek or manual jump UI; all automatic policies remain active.
- **Service** (`audio/PlaybackService.kt`): started foreground service that owns engine/mixer/song decoding and survives Activity backgrounding/PiP. `MainActivity` binds it at launch; when Play is requested from an unstarted service, call `Context.startForegroundService`, and in `onStartCommand` call `startForeground` immediately (before starting the engine) with a `MediaStyle` notification using a framework `android.media.session.MediaSession` (play/pause/stop actions, content intent opens `MainActivity`, channel `iw_playback` importance LOW); set the session active, handle its callbacks, and call `setPlaybackState` PLAYING/PAUSED with actions; update notification title/song and play state. Hold a partial wake lock while playing, release on pause/stop. Request audio focus `AUDIOFOCUS_GAIN`; pause on focus loss/transient loss or `ACTION_AUDIO_BECOMING_NOISY`; request notification permission on API 33+ before foreground playback. On pause, release wake lock and stop foreground if unbound; stop service when paused and no Activity is bound. Bound local binder exposes state and control methods; all callbacks are posted to the main thread.
- **Tests**:
  - `app/src/test/java/org/infiniteworship/android/audio/PcmMixerTest.kt`: synthetic 1 kHz stereo PCM; verify normal voice offset/length, epoch cut, fade-out/fade-in exponential shapes, overlapping crossfade sum and clipping, pause flush and resume position.
  - `app/src/test/java/org/infiniteworship/android/audio/AudioEngineTest.kt`: fake clock/host and seeded RNG + small beat fixture; verify 2 s lookahead stays within the 64-beat wake cap, late-wake skip-forward without duplicates, crossfade fade-out/fade-in voice and fade-in beat-event scheduling at exact times, pending-jump fires on landing beat after that beat's event, hot-loop records only audible intervals, pause cuts/flushes and resume rewinds to the audible beat start, restart emits zero `JumpEvent`, effective-crossfade landing exclusion, and live settings updates. No `AudioTrack`/`MediaCodec` in the unit test.

### 4. Connect Library and SOW Catalog through the production BFF

Add `net/BffClient.kt` and `library/LibraryRepository.kt`. Only `Catalog` imports and per-install Library membership use the BFF; audio, Analysis, and LRC are fetched directly from the public R2 URLs and never proxied through the BFF.

- **BffClient**: `HttpURLConnection` against `BuildConfig.BFF_BASE_URL`; JSON via `org.json`. On every response, capture any `Set-Cookie: iw_uid=...` matching `^u_[0-9a-f]{32}$` and persist it in `SharedPreferences("iw_user")`; send `Cookie: iw_uid=...` on all later requests. Do not create a local cookie independently. Methods:
  - `GET /api/catalog` → `CatalogResponse(enabled, songs)`; `enabled=false` hides Catalog entry; non-2xx or malformed JSON raises a user-visible error with server `{error}` when present.
  - `POST /api/catalog/import` body `{"content_hash":"<64-hex>"}`; accept 200/202 and parse `{song_id,status}`; surface non-2xx `{error}`.
  - `GET /api/songs` → `{songs}` with the full `Song` fields.
  - `DELETE /api/songs/{urlencoded song_id}`; 200 confirms membership removed, 404 is "not in library".
  - Timeouts: 15 s metadata connect/read; media downloads 60 s read with streaming file copy. Never send SOW credentials from Android.
- **LibraryRepository**:
  - On first launch copy `assets/seed/*` to `filesDir/seed/` once (atomic temp directory then rename), parse `song.json`, and expose the bundled Song with canonical id `imp_3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`, `status=ready`, `seedLocal=true`. Persist `seed_removed` only when the User removes it from the Library; seed row is visible by default even completely offline and appears first in the Library.
  - `refreshLibrary()`: load local seed (unless removed) and `GET /api/songs`; merge by `song_id`, with a server row superseding seed metadata/URLs for the same id but retaining bundled asset paths for playback. Order: visible seed first, then server rows in API order. On network failure keep showing seed and cached/current library rows with an error banner and Retry.
  - On selecting a ready server Song: fetch `audio_url`, `analysis_url`, and `lyrics_url` directly via `HttpURLConnection`; download to `filesDir/songs/<song_id>/` using `.part` files + atomic rename, keyed by URLs recorded in a small `cache.json` so URL changes redownload. Lyrics/analysis failures follow web rules: Analysis/audio failures fail the load; missing/failed lyrics gracefully degrade to null; sections from metadata parse with `parseSongSections`. Seed playback uses filesDir seed assets and never network.
  - Catalog cards map catalog songs to library membership by `imp_<content_hash>`, plus the local seed's content hash. States: not imported → `Add to Library`; POST accepted pending → `Analyzing…`; ready → `Play`; failed → failure chip + `failure_reason`. After a pending import poll `GET /api/songs` every 3 s until the target reaches `ready`/`failed`; stop after 3 consecutive missing polls; refresh Catalog/Library on every outcome. Import the same song twice is a no-op server-side.
  - Removing a Library row calls `DELETE /api/songs/<id>` when the row exists server-side; if it is the playing Song, stop/unload playback first. For the local seed, mark `seed_removed=true`; assets remain for a later catalog re-import. Do not add upload, finalize, share-link, or search endpoints/UI.
  - Expose immutable snapshots to UI via listener callbacks on the main thread; serialize BFF operations so concurrent taps cannot race.

### 5. Build the Activity UI, settings, and Picture-in-Picture

Keep the UI small and platform-native; the visualization is the primary surface.

- **`MainActivity` layout** (programmatic views over a full-screen `VisualizerView`): on launch ensure seed assets, load the seed as current Song paused, and display the visualization immediately with a launcher-style top bar and bottom transport overlay. Do not autoplay. Top bar actions (with content descriptions and stable view IDs): `Library`, `Catalog`, `Settings`, `PiP`. Transport: Restart, Play/Pause (large gold button), current song title, and status/loading/error text. While loading media, show a blocking progress indicator and disable transport. Keep screen on in fullscreen while playing.
- **Library panel**: full-screen sheet over the visualizer; seed row plus server Library rows; title, composer/source label, duration, status chip (`ready`, `pending`, `processing`, `failed` + reason); remove button with confirmation; Refresh; error banner + Retry; tapping a ready row pauses current playback, decodes the target, switches and auto-plays on success, or restores the previous Song paused with an error on decode failure; tapping non-ready rows shows status text. No upload control.
- **Catalog panel**: loaded on open from `/api/catalog`; hidden/disabled when `enabled=false`; search field filters client-side by title, pinyin, composer, album; rows show title, composer, album, key, BPM, duration, lyrics preview, and the import/play state button described above. In-flight import disables the button and shows `Importing…`; errors stay visible with Retry. Importing does not interrupt current playback.
- **Settings panel**: exactly the web's six controls with the same labels, defaults, and ranges: Remix Level 15–85% snapped to 10% steps; Shortest jump 1–4 bars; Cross-fade region length 1–8 bars; Jump-Back Zone 1–16 bars; Jump-Back Zone Level 0–100% snapped to 10% steps; Escape Hot Loop After 1–10 min. Changes clamp live and call engine `setPlaybackSettings`; persist in `SharedPreferences("playback_settings")` and restore on launch. Include current numeric value next to each slider.
- **Picture-in-Picture**: call `enterPictureInPictureMode` with 16:9 `PictureInPictureParams` from the PiP button and from `onUserLeaveHint()` when playing and the device supports `android.software.picture_in_picture` (confirmed on this MatePad). In PiP `VisualizerView` switches to compact mode (hides all UI chrome, keeps the live word/cogs/fireworks, scales the 1280×800 design into the PiP bounds); audio/beat events continue from `PlaybackService`. When PiP is dismissed, restore chrome and bind state. If app is backgrounded without PiP, pause the visualizer frame loop but keep foreground audio; on resume redraw from current state. Notification/media-session controls and headset/focus loss work with the Activity gone.

### 6. Build the Fourier clockwork "Worship" visualizer

Implement pure `visual/FourierMath.kt`, Android wrapper `visual/FourierGlyph.kt`, `visual/Fireworks.kt`, and `visual/WorshipVisualizer.kt` as a single custom `View` driven by `Choreographer`. All drawing uses a normalized 1280×800 design space scaled uniformly (`min(w/1280, h/800)`) and centered; this keeps the composition identical in fullscreen and PiP.

- **Glyph and Fourier transform** (`FourierGlyph`):
  - Extract the outline of `"Worship"` from bundled `GreatVibes-Regular.ttf` with `Paint.getTextPath` into a `Path`; enumerate contours via `PathMeasure`, sample each contour by arc length, order contours by bounding-box left/top, insert 8 straight bridge samples between contours, then uniformly resample the closed sequence to exactly `N=1024` points.
  - `FourierMath.kt` holds pure Kotlin geometry: `resampleClosed(points, n)`, `dft(samples)`, `topHarmonics(coeffs, k)`, `evaluate(harmonics, theta)`, and `reconstruct(harmonics, n)`. Apply a display transform fitting the glyph bounds to ~68% of design width and ≤52% of design height, centered at `(640, 360)` in design pixels (y down). Compute full signed DFT `c_k = (1/N) Σ z_n e^{-i 2π k n/N}`; keep DC plus the `K=72` non-zero harmonics with largest magnitude, sorted by magnitude descending. Store `Harmonic(k, radius, phase)`; runtime tip `z(θ) = p0 + Σ radius_j * (cos(k_j θ + phase_j), sin(k_j θ + phase_j))`. Precompute reconstructed guide samples `(2πn/N)` for the drawn trail. Deterministic and computed once per font load, not per frame. Also draw the font glyph itself as a faint 7% gold guide so the word reads before the trace completes.
  - Trace cadence: while playing, advance `θ` continuously at `2π / (16 * medianBeatDurationSec)` where `medianBeatDurationSec` is the median duration of the loaded Analysis beats clamped to [0.25, 1.2] s; one full "Worship" trace takes 16 beats. At `θ ≥ 2π`, subtract `2π` and trigger a completion bloom/fireworks finale. Pausing freezes `θ` and cog rotation immediately; active particles finish and glow decays over ~0.6 s before the idle frame loop stops. A jump or crossfade does not reset or teleport `θ`. Restart/new Song resets `θ=0`, clears particles, and resets arrival count.
- **Clockwork cogs and hand**:
  - Draw all 72 epicycle arms as thin gold translucent segments from center pivot to tip; draw thin luminous circles at pivots only for the top 12 arms to suggest harmonic machinery.
  - Top 7 arms get brass cogs: prebuild each cog's toothed outer path, spoke/hole cutouts, hub, and rim once per Song; size in design px = clamp(arm radius × 0.9, 10, 44), tooth count 10–18 from size; draw rotated at the pivot with static gear phase plus `k_j * θ` and a decaying beat surge offset. Paint brass gradient solid colors (no layer effects): dark brass base, gold rim, bright spoke highlights, dark inner hub. Draw a faint circular clock dial with tick marks behind the chain at the word centroid.
  - At the chain tip draw a stylized hand (prebuilt Path: cuff, palm, curled fingers, extended index fingertip touching the tip, thumb) rotated to the local tangent, filled warm ivory with gold outline and subtle shadow; it visually holds the glowing drawing tip. Draw the hand after the trail so it stays legible.
  - Draw the traced word as a preallocated `Path` built each frame from reconstructed guide points `[0..floor(θ/2π·N)]` (plus a fading faded copy of the just-completed word for 0.8 s after loop reset): three strokes—wide translucent gold glow, medium amber, thin ivory core—with bright tip dot. No `BlurMaskFilter` or offscreen `saveLayer`.
- **Beat-synchronized effects** (`WorshipVisualizer` + `Fireworks`):
  - Every audible `onBeatChange`: increment `arrivalCount`; `accent = arrivalCount % 4 == 0`; set `pulse = max(pulse, accent ? 1.0 : 0.55)` and `cogKick = max(cogKick, accent ? 0.55 : 0.3)`; spawn one mini-firework burst (accent: 2 bursts, 16 particles total; normal: 8 particles) at alternating upper-left/upper-right origins around the word (e.g. `(300,220)` / `(980,220)` in design space with deterministic small jitter) so particles do not obscure the glyph. On each audible `onJump`: set `jumpFlash=1`, add `pulse=0.9`, `cogKick=0.7`, spawn 28 particles around the hand/center, and draw an expanding gold ring from the hand for 0.6 s. On trace completion: `pulse=1.0`, spawn 36 particles across the word top, spin cogs once. `pulse` decays `exp(-6·dt)`, `cogKick` decays `exp(-4·dt)`, `jumpFlash` decays over 0.6 s.
  - Glow mapping: background radial gradient alpha and a large halo behind the word scale with `0.25 + 0.55·pulse`; cog rim brightness and word glow scale with beat pulse; no full-screen flashes above ~2 Hz. Use colors: background `#070B1C`→`#121A3A`; gold `#F6C453`, ivory `#FFF4D6`, amber `#FF9D3C`, teal `#56E0D2`, rose `#FF5C9A`, violet `#9B7BFF`, cyan `#67D7FF`.
  - Particle pool is fixed capacity 128 with ring-buffer reuse (no per-beat allocation); particle lifetime 0.7–1.2 s, gravity ~140 design px/s², drag 0.985, short streak from previous position, drawn as bright small circles with one translucent halo pass. Use alpha compositing only; never use `BlendMode.PLUS`, `saveLayer`, or `BlurMaskFilter` (guarantees direct hardware drawing on the MatePad).
  - Rendering loop: preallocate Paints, Paths, rectangular buffers, particle arrays, gear paths/matrices; clamp `dt` to 1/15 s; use `Choreographer` while attached and (playing or effects active / dirty); stop scheduling in background when hidden and draw once on resume. `onDetachedFromWindow` removes callbacks. Compact PiP mode hides guide labels/chrome but preserves the glyph, cogs, hand, beat glow, and fireworks; scale brush widths with canvas scale so the composition fits.
- **Tests** (`app/src/test/java/org/infiniteworship/android/visual/FourierMathTest.kt`): synthetic closed circle/polyline input; assert DC and harmonic reconstruction with all harmonics equals the input within 1e-6, top-K reconstruction error decreases monotonically with K, finite values for all θ, and cadence math hits one cycle in 16 median beats. Device screenshots prove the actual glyph and effects.

### 7. Integrate launch, loading, playback, and visualization

- On `MainActivity.onCreate`: bind `PlaybackService` (start binding; start service on first Play) and initialize `LibraryRepository`. Once seed assets are installed, load the local seed Song metadata as the current Song paused; set visualizer song state; do not decode audio until Play/selection. Refresh `GET /api/songs` in the background; keep seed visible on errors.
- Play button: if no decoded song loaded, resolve local/remote assets and decode on IO, show loading, then call service play; decode failure shows an error, leaves any previous Song untouched where possible, and re-enables controls. Pause/resume calls service; Restart calls service restart and resets visualizer. Tapping a ready Library row or Catalog `Play` button pauses current playback, decodes the target, and on success switches to the new Song and auto-plays (matching web `shouldAutoplay`); on decode failure it restores the previous Song paused and shows an error. The initial launch seed stays loaded/paused until Play is tapped.
- Service callbacks: `onState` updates play/pause/loading/title/error and PiP eligibility; `onBeat` forwards to visualizer; `onJump` forwards; `onSongFinished` is not needed because playback loops/crossfades forever. When switching Song, clear visualizer particles/θ; `PlaybackSettings` are global and persisted, never reset on song switch or restart, and are applied unchanged to the new Song. PiP state controls whether Activity chrome is visible; service keeps running when Activity is backgrounded.
- Only the seed is local/offline. Network/catalog errors never prevent seed playback. Catalog imports never touch the bundled seed assets.

## Critical files & anchors

- `delivery/webapp/src/lib/audio.ts` — authoritative semantics for the full engine port: constants/defaults, `clampPlaybackSettings`, `estimateLeadingSilenceOffset`, `buildLyricAlignment`, lyric entry/exit predicates, effective-crossfade scan, jump candidate filtering/weights, hot-loop recording, scheduling and crossfade.
- `delivery/webapp/src/lib/hotLoop.ts`, `delivery/webapp/src/lib/lrc.ts`, `delivery/webapp/src/lib/sections.ts` — exact helper algorithms to port; do not improvise alternative behavior.
- `delivery/webapp/src/lib/player.ts` and `delivery/webapp/src/app/api/catalog/import/route.ts` + `delivery/webapp/src/lib/user.ts` — R2-direct playback loading, lyric degradation, BFF `iw_uid` cookie and import status contract.
- `delivery/android/app/src/main/java/org/infiniteworship/android/audio/PcmMixer.kt` — frame-based voice mixing/gain envelopes; the parity of every crossfade, jump, and pause depends on its timeline mapping.
- `delivery/android/app/src/main/java/org/infiniteworship/android/visual/WorshipVisualizer.kt` — custom Canvas glyph/epicycles/cogs/hand/particles and allocation-free frame loop; verify on the MatePad's 1280×800 display.

## Verification

Prerequisites: work from `/home/mhuang/Development/infinite-worship/delivery/android`; `ANDROID_HOME=/home/mhuang/bin/android-sdk`; attached device serial `FWCYD21C09200145`; network available for Gradle/catalog checks. Seed assets and font are committed.

1. **Unit tests and build**:
   ```sh
   cd /home/mhuang/Development/infinite-worship/delivery/android
   ./gradlew testDebugUnitTest assembleDebug
   ```
   Expected: all tests pass (`PlaybackPolicyTest`, `PcmMixerTest`, `AudioEngineTest`, `FourierMathTest`) and `app/build/outputs/apk/debug/app-debug.apk` exists. Run once after the last edit. If `gradlew` bootstraps tooling, allow network; report exact test results.

2. **Seed asset integrity** (before device test):
   - `sha256sum app/src/main/assets/seed/audio.mp3` equals `3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364`.
   - `jq '.segments|length' app/src/main/assets/seed/analysis.json` is 499; `head -1 app/src/main/assets/seed/lyrics.lrc` is the timestamped `大山小山...` line; `song.json` title is `齊來讚美`; `fonts/GreatVibes-Regular.ttf` and `OFL.txt` exist.

3. **Install and launch**:
   ```sh
   adb -s FWCYD21C09200145 install -r app/build/outputs/apk/debug/app-debug.apk
   adb -s FWCYD21C09200145 shell am start -n org.infiniteworship.android/.MainActivity
   ```
   Expected observable: visualizer opens with seed `齊來讚美` paused, `Worship` guide visible, cogs/hand composed, Library shows the seed row, no crash. Screenshot `/tmp/iw_launch.png` via `adb exec-out screencap -p`.

4. **Seed offline playback + beat visualization**:
   - Disable network on the device (`adb shell cmd connectivity airplane-mode enable`, or if unsupported `adb shell svc wifi disable && adb shell svc data disable`), clear logcat, launch/tap Play (Button content description `Play`; use `uiautomator dump` to locate it). Expected within 3 s: decode completes, service foreground, logcat (debug) emits `IW state=PLAYING`, `IW beat ...` with increasing ids, `AudioTrack`/media session state is PLAYING; screenshot immediately after first beat shows gold glow/firework particles; capture frames at ~1 s and ~10 s and a 12 s `screenrecord` video. Visually confirm: cogs rotate, hand at pen tip, `Worship` trace grows toward the full word, mini fireworks/glow pulse with beats; `dumpsys activity services org.infiniteworship.android` shows `PlaybackService` foreground. Expected audit values: no skipped first beat (first logged beat is id 0), beat log interval matches beat durations; no media decode/service errors in logcat.
   - Re-enable network after the offline check and verify playback continues.

5. **Background Picture-in-Picture**:
   - While seed is playing, press Home (`adb shell input keyevent KEYCODE_HOME`). Expected: `dumpsys activity activities`/`dumpsys window` shows the Activity pinned in PiP; screenshot shows the live visualizer in a PiP window over the launcher; logcat continues emitting increasing `IW beat` lines and audio session remains PLAYING. Restore via tapping PiP or starting the Activity; full chrome returns. Repeat using the in-app `PiP` button. Confirm no `SYSTEM_ALERT_WINDOW` permission is requested.

6. **Catalog import against production BFF**:
   - Network enabled; open Catalog (content description `Catalog`); expect a populated catalog from production (`enabled=true`; 339 entries at plan time). Search `高舉雙手敬拜` (`song_id gao_ju_shuang_shou_jing_bai_ec623a6e`, content hash `51208e342a41a31eef291cec76208856c3cab2df3959a2f76db1de9025254bc4`; its media/analysis are already live in production). Tap Import. Expected: API returns `{song_id:"imp_51208e...", status:"ready"}`; card flips to Play/In Library; Library shows the new row; tapping Play loads audio/analysis and emits beats with the visualizer; take screenshot/video showing a non-seed song playing. Verify app cookie `iw_uid` persists across relaunch and Library still lists the imported song. Verify no upload controls exist; a second Import tap is a no-op.
   - Network failure check: disable network, open Catalog; expect an error with Retry, seed remains playable from Library. Restore network afterward.

7. **Settings/transport and persistence**:
   - Open Settings; change Remix Level and Shortest jump; pause/restart; kill and relaunch app; expected sliders restore saved values and playback restarts at beat 0 with visualizer trace reset. Verify Restart clears fireworks/completion and starts word over; Pause freezes trace/cogs and resumes from the audible beat (beat log increases).

8. **Performance on the MatePad**:
   ```sh
   adb -s FWCYD21C09200145 shell dumpsys gfxinfo org.infiniteworship.android reset
   # play seed for 10 seconds
   adb -s FWCYD21C09200145 shell dumpsys gfxinfo org.infiniteworship.android framestats
   ```
   Expected: UI frames average at least 30 fps (no sustained stall > 100 ms) while playing; if below target, reduce `K` to 64 and particle capacity to 96 (and per-beat spawn counts proportionally), re-run the test, and keep the change. Confirm no per-frame GC churn in logcat.

9. **Cleanup**: leave the MatePad online, PiP dismissed, app installed with seed playable; remove temporary `/tmp` captures; no temporary scripts/files left in the working tree beyond the implementation and committed seed/font assets.

## Assumptions & contingencies

- **Backend**: Android uses the production BFF `https://infinite-worship.michaelhuang.xyz` by default; no accounts or web Library sync; each install gets its own BFF-minted `iw_uid`. There are no uploads, Share Links, upload finalization, or server changes required.
- **Seed**: `齊來讚美` is bundled from its existing production R2 objects; its SHA-256 equals the SOW content hash. If the one-time BFF import cannot return `sections`, bundle with `sections=null` and continue (the engine remains a full port; section weighting is simply inactive for the seed). The seed's canonical id is `imp_<content_hash>` so a later Catalog import dedupes rather than duplicating it.
- **Playback scope**: "full port" means all automatic jump policies and all six settings from the web Player. Manual seek/Zen-ring jumps and the web-only diagnostic `localExposure` policy are not exposed and are not implemented; no UI test will expect them.
- **Font fallback**: if the Google Fonts TTF download is unavailable during implementation, fall back to `Typeface.create("cursive", Typeface.NORMAL)` for glyph extraction and record the substitution; the verified URL is expected to work.
- **Device/API contingency**: MatePad reports Picture-in-Picture support and 48 kHz audio output; if `enterPictureInPictureMode` is rejected on the Huawei build, keep the PiP button/notification path and verify background audio via Home + notification, then report the PiP limitation rather than silently changing to an overlay permission. If an imported track decodes at an unsupported sample rate, resample the PCM to 48 kHz with a linear resampler before creating `AudioTrack`; do not alter beat timing.
- **Performance fallback**: if `dumpsys gfxinfo` misses the 30 fps target, apply the K/particle reduction in Verification step 8 before claiming success.
