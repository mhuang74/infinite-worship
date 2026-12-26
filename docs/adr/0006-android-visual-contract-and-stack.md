# Android visual contract and stack: OpenDesign tokens in Kotlin-only platform views

The Android app lives in `delivery/android/` as a standalone Gradle project (`org.infiniteworship.android`, minSdk 26, compileSdk/targetSdk 35). Its visual system is the OpenDesign Fourier Epicycle Studio export (`/home/mhuang/tmp/fourier-epicycles/index.html`, with `DESIGN-HANDOFF.md` and `DESIGN-MANIFEST.json`): tokens, copy, motion timings, breakpoints, and component states are frozen once in Android resources (`res/values/colors.xml`, `dimens.xml`, `strings.xml`, `styles.xml`, `interpolator/iw_enter.xml`) so every later ticket consumes the same definitions.

The stack is **Kotlin with platform Views** (no Compose, no AndroidX runtime dependencies, no Rust/NDK, no ExoPlayer/MediaPlayer for beat scheduling). The OpenDesign handoff prompt names "Android App / Rust" and "Next.js/React", but the design source is a single static `index.html` (no React components), and this workstation has no Android NDK, no Rust Android targets, and no `cargo-ndk`; the web Player's remix scheduler is ported directly to Kotlin over a file-backed PCM mixer and `AudioTrack`.

## Considered Options

- **Rust core + platform views**: rejected — no NDK/Rust Android toolchain here, and the design has no Rust-specific need; a pure-Kotlin port keeps tests on the JVM.
- **Jetpack Compose**: rejected — the spec forbids AndroidX runtime dependencies, and the design's pixel-exact canvas/custom-view stage maps directly onto platform `View`s.
- **WebView shell hosting `index.html`**: rejected — playback must be a native foreground media service with real IW data and controls, not the studio-only HTML demo.

## Consequences

- No bundled fonts. Latin calligraphy glyphs are hand-defined in Kotlin (`visual/LatinGlyphs.kt`); CJK characters rasterize from the device's system CJK typeface, resolved serif → sans with `Paint.hasGlyph` so a Latin-only face is never substituted.
- All design tokens and copy strings live once in resources; later features (#86–#98) read them rather than re-declaring colors or labels.
- No Picture-in-Picture surface; background audio uses a foreground `PlaybackService` with a media notification while the visualizer renders only while the Activity is visible.
- Android has no backend changes: Chorus Trace derives from the existing `songs.sections` / LRC data already served by the BFF and public R2 URLs.
