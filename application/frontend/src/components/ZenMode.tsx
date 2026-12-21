/**
 * Zen Mode (issues #38–#42): fullscreen chromeless lean-back listening view.
 *
 * A thin host per the spec's Testing Decisions: all circle-drawing decisions
 * live in the pure `src/lib/zen/draw.ts` module; this component only
 *  - owns the canvas and replays the module's commands onto a real 2D
 *    context (beat-driven paints, ~1s bounded fade passes, no rAF loop),
 *  - resolves the active scheme's palette from CSS custom properties
 *    (canvas cannot consume utility classes; values differ per scheme),
 *  - enters OS fullscreen / requests the Screen Wake Lock (both
 *    progressive enhancements, silently skipped where unsupported), and
 *  - shows the auto-hiding exit ✕ (3s idle) + tap-to-begin gate fallback, and
 *  - shows a persistent footer brand mark (icon + "Infinite Worship") that is
 *    NOT auto-hidden — fullscreen sessions must still identify the player.
 *
 * The Player instance is NOT touched: zen is a view of the same playing
 * session; audio, jump counters and listening time continue on exit.
 */

'use client';

import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { Beat, JumpEvent } from '@/lib/types';
import { lyricAtBefore, type LyricLine } from '@/lib/lrc';
import {
  LAYOUT_RING,
  MOBILE_LYRIC_COLUMN_WIDTH,
  MOBILE_MIN_SIDE,
  PAINT_FRAME,
  FADE_SECONDS,
  GLOW_DOT_POSITION,
  HALO_RADIUS_FACTOR,
  JEWEL_COLOR_FOR_CLUSTER,
  PLAY_MAX_REPS,
  START_ANGLE,
  TILE_DIAMETER_FOR,
  type RingLayout,
  type ZenJump,
  type ZenPalette,
  type DrawTarget,
} from '@/lib/zen/draw';

interface ZenModeProps {
  beats: Beat[];
  /** Current beat per the Player's beat callback. */
  currentBeat: Beat | null;
  /** Jump events per the Player's widened jump callback (issue #39). */
  jumps: JumpEvent[];
  /** Bumped by the page whenever the engine resets its jump count (Restart, audio reload): stamps key on (epoch, count). */
  jumpEpoch: number;
  /** Per-beat playback tallies (beat.id → count); drives growth ribs + cap pulses. */
  beatPlayCounts?: Map<number, number>;
  /**
   * Timed lyric lines (issue #60), sorted, on the original recording's
   * timeline — or null when the Song has no usable LRC (no zen lyric line).
   * The active line follows the current beat's source position (`beat.start`),
   * so it stays correct across jumps; gap placeholders render blank.
   */
  lyrics: LyricLine[] | null;
  /**
   * Current Song Section label, or null when playback is in a gap / the Song
   * has no sections. Rendered verbatim, centered 100 px above the lyric line
   * (or top-centered when the Song has no lyrics).
   */
  currentSectionLabel?: string | null;
  /** True while audio is actually running. */
  isPlaying: boolean;
  /** Toggle play/pause (gate resume, paused-overlay tap, corner ⏸/▶). */
  onTogglePlayback: () => void;
  /** Jump playback to the beat the user double-tapped on the ring. */
  onJumpToBeat: (beat: Beat) => void;
  /** Exit back to the normal player (audio keeps playing). */
  onExit: () => void;
}

/** ✕ auto-hide delay (spec: 3s idle). */
const EXIT_IDLE_MS = 3000;

/** Conventional double-tap window (ms) for jump-on-tile. */
const DOUBLE_TAP_MS = 300;

/** Forgiving edge margin (px) for the ring band hit area (finger-scale accuracy). */
const BAND_FUDGE_PX = 4;

/**
 * Double-tap proximity slop (px). Real finger taps at the same spot jitter far
 * more than the 4px band fudge — native double-tap detectors use ~30px touch
 * slop — so the two taps of a pair may land this far apart and still count.
 */
const DOUBLE_TAP_SLOP_PX = 32;

/** Full turn, for angle normalization. */
const TAU = Math.PI * 2;

/**
 * Ring center height fraction while the lyric line is shown (issue #60): the
 * circle moves off-center (up) and the line sits centered at its center.y.
 * LAYOUT_RING clamps the desired center so the ring never leaks the viewport
 * (on wide-short windows the fit wins and the shift shrinks).
 */
const LYRIC_RING_CENTER_Y = 0.35;

/** Distance (px) the section label's center sits above the lyric line's center. */
const SECTION_LABEL_ABOVE_LYRIC_PX = 100;

/** Jewel palette order — matches the waveform's jewel bar mapping (§2.4). */
const JEWEL_VARS = ['--jewel-ruby', '--jewel-gold', '--jewel-emerald', '--jewel-sapphire', '--jewel-amethyst', '--jewel-cyan'] as const;

/**
 * Resolve the ACTIVE scheme's colors at runtime (spec: dark and light both
 * verified). Mirrors Visualization's readVizColor pattern.
 */
export const readZenPalette = (win: Window): ZenPalette => {
  const styles = win.getComputedStyle(win.document.documentElement);
  const read = (name: string, fallback: string): string =>
    styles.getPropertyValue(name).trim() || fallback;
  return {
    // Canvas paint cannot use Tailwind classes: same jewels, resolved values.
    jewels: JEWEL_VARS.map((v) => read(v, '#fdb515')),
    background: read('--surface', '#0e141c'),
  };
};

/** #rrggbb | #rgb → "r, g, b" triplet, for building rgba() color stops. */
const toRgbTriplet = (hex: string): string => {
  const m = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i.exec(hex.trim());
  if (!m) return '253, 181, 21'; // brand gold fallback
  const h = m[1];
  const [r, g, b] = h.length === 3 ? [h[0], h[1], h[2]].map((c) => c + c) : [h.slice(0, 2), h.slice(2, 4), h.slice(4, 6)];
  return `${parseInt(r, 16)}, ${parseInt(g, 16)}, ${parseInt(b, 16)}`;
};

/** One repaint: clears, lays out, and replays the draw module's commands. */
const paintZenCanvas = (
  canvas: HTMLCanvasElement,
  layout: RingLayout,
  palette: ZenPalette,
  beats: Beat[],
  currentBeat: Beat | null,
  jumps: ZenJump[],
  reducedMotion: boolean,
  nowSec: number,
  glowTSec: number | null,
  viewExtras: {
    currentBeatIndex: number;
    beatCount: number;
    beatPlayCounts?: Map<number, number>;
    capPulseTSecByIndex?: Map<number, number>;
  },
): void => {
  const ctx2d = canvas.getContext('2d');
  if (!ctx2d) return;
  const target = ctx2d as unknown as DrawTarget;
  target.width = canvas.width;
  target.height = canvas.height;

  // The one opaque object draw.ts cannot create: the glow-dot halo's radial
  // gradient. Host-built each frame against the real 2D context; draw.ts
  // receives it opaquely (`unknown`) and falls back to stroke markers when
  // absent.
  const currentIndex = viewExtras.currentBeatIndex;
  let haloGradient: unknown;
  if (currentIndex >= 0) {
    const band = TILE_DIAMETER_FOR(beats.length, layout.radius);
    const beat = beats[currentIndex];
    const dot = GLOW_DOT_POSITION(layout, band, layout.tiles[currentIndex]);
    const r = band * HALO_RADIUS_FACTOR;
    const gradient = ctx2d.createRadialGradient(dot.x, dot.y, 0, dot.x, dot.y, r);
    const dotColor = beat ? JEWEL_COLOR_FOR_CLUSTER(beat.cluster, palette) : JEWEL_COLOR_FOR_CLUSTER(0, palette);
    gradient.addColorStop(0, `rgba(${toRgbTriplet(dotColor)}, 1)`);
    gradient.addColorStop(1, `rgba(${toRgbTriplet(dotColor)}, 0)`);
    haloGradient = gradient;
  }

  PAINT_FRAME(
    {
      beats,
      layout,
      palette,
      currentBeat,
      jumps,
      reducedMotion,
      nowSec,
      currentBeatGlowTSec: glowTSec,
      ...viewExtras,
      haloGradient,
    },
    target,
  );
};

const ZenMode: React.FC<ZenModeProps> = ({ beats, currentBeat, jumps, jumpEpoch, beatPlayCounts, lyrics, currentSectionLabel = null, isPlaying, onTogglePlayback, onJumpToBeat, onExit }) => {
  const overlayRef = useRef<HTMLDivElement>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [showExit, setShowExit] = useState(true);
  const [needsTap, setNeedsTap] = useState(false);
  const idleTimer = useRef<number | undefined>(undefined);
  const fadeTimer = useRef<number | undefined>(undefined);
  // "Once playing the gate never returns for that session" (spec).
  const gateSeenRef = useRef(false);
  // Jump + glow timestamps: set on the corresponding callbacks, read by paint.
  const jumpStamps = useRef(new Map<number, { tSec: number; beatCount: number }>());
  const glowTSecRef = useRef<number | null>(null);
  const jumpsRef = useRef<JumpEvent[]>(jumps);
  const currentBeatRef = useRef<Beat | null>(currentBeat);
  const epochRef = useRef(jumpEpoch);
  // Monotonic beat-tick counter: incremented once per distinct beat-change
  // effect run; jump-arc memory decay anchors to this (beats elapsed since
  // the jump fired), not to the playhead's wrapped position on the ring.
  const beatCountRef = useRef(0);
  // Cap-pulse state: previous play counts (to detect a count crossing past
  // PLAY_MAX_REPS) + ring-index → stamp-second map (deleted on expiry).
  const prevPlayCountsRef = useRef(new Map<number, number>());
  const capPulseTSecRef = useRef(new Map<number, number>());
  // Ref mirror of the beatPlayCounts prop: repaint reads refs (it runs at
  // beat frequency from effects keyed by coarse deps), never props directly.
  const beatPlayCountsRef = useRef(beatPlayCounts);
  beatPlayCountsRef.current = beatPlayCounts;
  // Ref mirror of lyrics: the relayout callback (resize effect) reads it
  // without re-subscribing the resize listener per lyric update.
  const lyricsRef = useRef(lyrics);
  lyricsRef.current = lyrics;

  // The active lyric line (issue #60): keyed off the CURRENT BEAT's source
  // interval (`start` on the original recording's timeline), not wall-clock —
  // so a jump instantly shows the line the landed beat sounds under. The
  // lookup cutoff is the beat's exclusive end, so a line whose timestamp falls
  // inside this beat is snapped to this beat's start (shown up to one beat
  // early) instead of waiting for the next beat; a line exactly at the next
  // beat's start belongs to that next beat. Empty text (Gap Placeholder)
  // renders as a blank line: the space stays reserved, stale lyrics never
  // linger through instrumental passages. When the Song has no usable LRC the
  // whole surface is absent (no reserved space).
  const activeLyric =
    lyrics && currentBeat ? lyricAtBefore(lyrics, currentBeat.start + currentBeat.duration) : null;

  const clearJumpStamps = () => {
    jumpStamps.current.clear();
    jumpsRef.current = [];
    glowTSecRef.current = null;
    // A new jump-list generation means a fresh playback session: jump stamps
    // and cap pulses restart from an empty slate with it. prevPlayCountsRef
    // is deliberately KEPT: beatPlayCounts is kept across Restart (that was
    // the point — growth history persists), so wiping it here would make the
    // next tally read prev = 0 and spuriously re-stamp every capped band.
    // It's a brand-new Map only on song switch (page resets counts there).
    capPulseTSecRef.current.clear();
  };

  // Song switch: jump counts restart from 1 — drop the previous song's
  // stamps or new jumps would inherit stale arrival times (instant decay).
  const beatsKeyRef = useRef(beats);
  if (beatsKeyRef.current !== beats) {
    beatsKeyRef.current = beats;
    clearJumpStamps();
  }
  // Engine Restart / in-place audio reload: the count re-uses old values, so
  // re-key stamps by (epoch, count) — the page bumps jumpEpoch on reset (review).
  if (epochRef.current !== jumpEpoch) {
    epochRef.current = jumpEpoch;
    clearJumpStamps();
  }

  const [reducedMotion, setReducedMotion] = useState(false);
  // Lyric overlay placement, set by relayout from the layout result:
  // - 'legacy': centered at the ring circle's (clamped) center.y fraction —
  //   ≥ MOBILE_MIN_SIDE viewports or the pre-relayout mount (0.35 matches
  //   LYRIC_RING_CENTER_Y so a lyrics-present mount paints at the right spot).
  // - 'stacked': portrait phone — px y of the lyric band's center (above the circle).
  // - 'side': landscape phone — px x of the fixed-width lyric column's center.
  type LyricPlacement =
    | { kind: 'legacy'; frac: number }
    | { kind: 'stacked'; bandCenterY: number }
    | { kind: 'side'; columnCenterX: number };
  const [lyricPlacement, setLyricPlacement] = useState<LyricPlacement>({ kind: 'legacy', frac: 0.35 });

  // beat id → ring index, shared by the arc resolution and the playhead's
  // currentBeatIndex (one build per repaint instead of two).
  const indexById = useMemo(() => {
    const map = new Map<number, number>();
    beats.forEach((beat, i) => map.set(beat.id, i));
    return map;
  }, [beats]);

  // Map jump events to ring indices + arrival timestamps once per jump list.
  const buildZenJumps = useCallback(
    (nowSec: number): ZenJump[] => {
      // The page keeps a small bounded tail (arcs live ≤ FADE_SECONDS), so
      // this stays O(tail); stamps are (epoch, count)-keyed (review). The
      // beat-tick stamp is cached alongside the time stamp so a later repaint
      // burst doesn't rebadge an old jump with the current beat count.
      return jumpsRef.current.flatMap((jump) => {
        const stampKey = epochRef.current * 1_000_000 + jump.count;
        let stamp = jumpStamps.current.get(stampKey);
        if (stamp === undefined) {
          stamp = { tSec: nowSec, beatCount: beatCountRef.current };
          jumpStamps.current.set(stampKey, stamp);
        }
        const fromIndex = indexById.get(jump.from.id);
        const toIndex = indexById.get(jump.to.id);
        if (fromIndex === undefined || toIndex === undefined) return [];
        return [{ ...jump, fromIndex, toIndex, eventTSec: stamp.tSec, eventBeatCount: stamp.beatCount }];
      });
    },
    [indexById],
  );

  const repaint = useCallback(
    (layout: RingLayout, palette: ZenPalette, nowSec: number) => {
      const canvas = canvasRef.current;
      if (!canvas) return;
      const currentBeat = currentBeatRef.current;
      paintZenCanvas(
        canvas,
        layout,
        palette,
        beats,
        currentBeat,
        buildZenJumps(nowSec),
        reducedMotion,
        nowSec,
        reducedMotion ? null : glowTSecRef.current,
        {
          currentBeatIndex: currentBeat ? (indexById.get(currentBeat.id) ?? -1) : -1,
          beatCount: beatCountRef.current,
          beatPlayCounts: beatPlayCountsRef.current,
          capPulseTSecByIndex:
            reducedMotion || capPulseTSecRef.current.size === 0
              ? undefined
              : capPulseTSecRef.current,
        },
      );
    },
    [beats, buildZenJumps, indexById, reducedMotion],
  );

  // Cap pulse: on each beatPlayCounts change, stamp ring indexes whose beat
  // increased past PLAY_MAX_REPS (the 16th play and EVERY further repeat —
  // spec 4c: each repeat re-pulses); stamps expire naturally (paint reads the
  // decay, ≤1s each) and are deleted when spent so the map stays bounded.
  // Reduced motion ⇒ no stamp (suppressed like the glow).
  useEffect(() => {
    if (!beatPlayCounts) return;
    // Always advance prevPlayCountsRef, even under reduced motion — otherwise
    // a reduced-motion stretch freezes it and turning reduced motion off
    // bulk-stamps pulses for every beat that capped in the meantime.
    beatPlayCounts.forEach((count, id) => {
      const prev = prevPlayCountsRef.current.get(id);
      if (
        !reducedMotion &&
        count > PLAY_MAX_REPS &&
        prev !== undefined &&
        count > prev
      ) {
        const ringIndex = indexById.get(id);
        if (ringIndex !== undefined) capPulseTSecRef.current.set(ringIndex, performance.now() / 1000);
      }
      prevPlayCountsRef.current.set(id, count);
    });
    if (reducedMotion) return;
    // Expire spent stamps and repaint so the pulse ramp is visible.
    const now = performance.now() / 1000;
    capPulseTSecRef.current.forEach((stamp, idx) => {
      if (now - stamp >= FADE_SECONDS) capPulseTSecRef.current.delete(idx);
    });
    if (capPulseTSecRef.current.size > 0 && layoutRef.current) {
      repaint(layoutRef.current, readZenPalette(window), now);
      fadePassRef.current?.();
    }
  }, [beatPlayCounts, indexById, reducedMotion, repaint]);

  // Entry: request OS fullscreen (layer 2, bonus) + Wake Lock (screen on).
  // Both are progressive enhancements — unsupported/rejected is silent
  // (iPhone Safari: no Fullscreen API on arbitrary elements; layer 1 still
  // delivers the chromeless view, per spec).
  useEffect(() => {
    const overlay = overlayRef.current;
    if (!overlay) return;
    let wakeLock: { release: () => Promise<void> } | null = null;
    let cancelled = false;

    const setup = async () => {
      const doc = document as Document & {
        fullscreenElement: Element | null;
        exitFullscreen: () => Promise<void>;
      };
      if (!doc.fullscreenElement && overlay.requestFullscreen) {
        try {
          await overlay.requestFullscreen();
        } catch {
          // Silent: chromeless overlay still covers the viewport.
        }
      }
      const nav = navigator as Navigator & {
        wakeLock?: { request: (type: 'screen') => Promise<{ release: () => Promise<void> }> };
      };
      if (nav.wakeLock && !cancelled) {
        try {
          wakeLock = await nav.wakeLock.request('screen');
        } catch {
          // Silent: unsupported/denied — music keeps playing either way.
        }
      }
    };
    void setup();

    return () => {
      cancelled = true;
      if (wakeLock) {
        wakeLock.release().catch(() => {
          // Already released or unsupported — nothing to recover.
        });
      }
      // Exit layer 2 as part of the same path IF it is still ours; a manual
      // Esc full-screen exit keeps the overlay component alive harmlessly.
      const doc = document as Document & { fullscreenElement: Element | null };
      if (doc.fullscreenElement === overlay) {
        document.exitFullscreen().catch(() => {
          // Ignore: already exiting.
        });
      }
    };
  }, []);

  // prefers-reduced-motion: suppress glow pulse + arcs (one read per mount is
  // enough; the OS setting mid-session is an acceptable refresh boundary).
  useEffect(() => {
    const mq = window.matchMedia('(prefers-reduced-motion: reduce)');
    setReducedMotion(mq.matches);
    const onChange = (e: MediaQueryListEvent) => setReducedMotion(e.matches);
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, []);

  // Painting: burst on each beat change + a bounded fade pass, then static.
  // No continuous rAF loop (spec: battery).
  const layoutRef = useRef<RingLayout | null>(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;

    const palette = readZenPalette(window);

    const relayout = () => {
      const vw = window.innerWidth;
      const vh = window.innerHeight;
      // Re-read per resize: browser zoom / monitor moves change the ratio
      // without remounting (review finding).
      const dpr = window.devicePixelRatio || 1;
      canvas.width = Math.round(vw * dpr);
      canvas.height = Math.round(vh * dpr);
      canvas.style.width = `${vw}px`;
      canvas.style.height = `${vh}px`;
      // With lyrics (issue #60) the circle shifts up and the lyric line is
      // centered at its center.y; without them it stays dead-center. On
      // phones (min side < MOBILE_MIN_SIDE) with lyrics the layout instead
      // goes stacked (portrait: lyric band above) or side (landscape: column
      // beside the circle) — songs without lyrics keep the ring centered.
      const mobile = Math.min(vw, vh) < MOBILE_MIN_SIDE;
      const portrait = vh >= vw;
      const mode =
        lyricsRef.current && mobile ? (portrait ? ('stacked' as const) : ('side' as const)) : undefined;
      layoutRef.current = LAYOUT_RING(beats, {
        width: vw,
        height: vh,
        margin: 32,
        centerY: lyricsRef.current ? LYRIC_RING_CENTER_Y : 0.5,
        mode,
      });
      // The lyric overlay follows the layout result: on mobile the layout's
      // `lyric` anchor places the band/column; otherwise the ring's real
      // center.y (LAYOUT_RING clamps when the requested shift would leak the
      // ring, so the constant guess is wrong on wide-short viewports).
      const placed = layoutRef.current.lyric;
      if (placed?.bandCenterY !== undefined) {
        setLyricPlacement({ kind: 'stacked', bandCenterY: placed.bandCenterY });
      } else if (placed?.columnCenterX !== undefined) {
        setLyricPlacement({ kind: 'side', columnCenterX: placed.columnCenterX });
      } else {
        setLyricPlacement({ kind: 'legacy', frac: layoutRef.current.center.y / vh });
      }
      canvas.getContext('2d')?.setTransform(dpr, 0, 0, dpr, 0, 0);
      repaint(layoutRef.current, palette, performance.now() / 1000);
    };
    relayout();
    window.addEventListener('resize', relayout);

    // Bounded fade pass: repaint until glow/arcs settle, then stop. Under
    // reduced motion nothing decays (static highlight, no arcs), so the pass
    // is skipped entirely — no 20fps busy-loop for an effect that can't change.
    const stopAtRef = { current: 0 };
    const ensureFadePass = () => {
      if (reducedMotion) return;
      stopAtRef.current = performance.now() + FADE_SECONDS * 1000;
      if (fadeTimer.current !== undefined) return;
      fadeTimer.current = window.setInterval(() => {
        if (performance.now() >= stopAtRef.current) {
          window.clearInterval(fadeTimer.current);
          fadeTimer.current = undefined;
          return;
        }
        if (layoutRef.current) repaint(layoutRef.current, palette, performance.now() / 1000);
      }, 50);
    };
    fadePassRef.current = ensureFadePass;

    return () => {
      window.removeEventListener('resize', relayout);
      if (fadeTimer.current !== undefined) window.clearInterval(fadeTimer.current);
      fadeTimer.current = undefined;
    };
    // Lyric presence flips the ring's vertical position; the boolean (not the
    // array identity) keeps line-to-line changes from re-running relayout.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [beats, repaint, reducedMotion, lyrics !== null]);

  const fadePassRef = useRef<(() => void) | null>(null);

  // Beat change: advance the beat-tick counter + aim glow + repaint
  // (one burst, no loop).
  useEffect(() => {
    currentBeatRef.current = currentBeat;
    if (!currentBeat) return;
    beatCountRef.current += 1;
    glowTSecRef.current = performance.now() / 1000;
    if (layoutRef.current) {
      const palette = readZenPalette(window);
      repaint(layoutRef.current, palette, performance.now() / 1000);
      fadePassRef.current?.();
    }
  }, [currentBeat, repaint]);

  // Jump events: stamps handled by buildZenJumps; repaint burst mirrors beats.
  useEffect(() => {
    jumpsRef.current = jumps;
    if (jumps.length === 0 || reducedMotion) return;
    if (layoutRef.current) {
      const palette = readZenPalette(window);
      repaint(layoutRef.current, palette, performance.now() / 1000);
      fadePassRef.current?.();
    }
  }, [jumps, reducedMotion, repaint]);

  // Tap-to-begin gate: ENTRY-TIME ONLY (spec: "if playback is not actually
  // running when the mode is entered"; once playing it never returns that
  // session). A mid-session pause is not a gate condition — the ✕ remains
  // the way back to the player; the page's global spacebar still toggles
  // play/pause underneath (review note).
  useEffect(() => {
    if (gateSeenRef.current) return;
    gateSeenRef.current = true;
    if (!isPlaying) setNeedsTap(true);
  }, [isPlaying]);

  const armExitTimer = useCallback(() => {
    setShowExit(true);
    window.clearTimeout(idleTimer.current);
    // While paused, ✕/⏸/▶ stay visible (no auto-hide) — paused users need
    // the controls to resume; read the live ref, not a stale closure.
    idleTimer.current = window.setTimeout(() => {
      if (isPlayingRef.current) setShowExit(false);
    }, EXIT_IDLE_MS);
  }, []);

  // ✕ visible on entry; reappears on pointer interaction; hides after 3s.
  useEffect(() => {
    armExitTimer();
    return () => window.clearTimeout(idleTimer.current);
  }, [armExitTimer]);

  // Live isPlaying mirror: timers/click paths must not act on stale closures
  // (same pattern as onExitRef below).
  const isPlayingRef = useRef(isPlaying);
  isPlayingRef.current = isPlaying;

  // Double-tap detection state: the window + finger-scale distance the second
  // tap must land within to count as a double-tap.
  const lastTapAtRef = useRef(0);
  const lastTapXYRef = useRef<{ x: number; y: number } | null>(null);

  // Jump to the angular tile the tap landed on — user intent wins, no
  // cluster snapping. Screen coords (y grows downward) → the 12-o'clock-
  // clockwise angle form LAYOUT_RING's TilePosition.angle uses
  // (START_ANGLE = -π/2); verified round-trip by pause-jump.test.mjs.
  const handleJumpAtClientPoint = useCallback((clientX: number, clientY: number) => {
    const layout = layoutRef.current;
    if (!layout || !isPlayingRef.current) return; // no engine call while paused
    const dx = clientX - layout.center.x;
    const dy = clientY - layout.center.y;
    const dist = Math.hypot(dx, dy);
    const band = TILE_DIAMETER_FOR(beats.length, layout.radius);
    const bandHalf = band / 2 + BAND_FUDGE_PX;
    const inner = Math.max(0, layout.radius - bandHalf);
    const outer = layout.radius + bandHalf;
    if (dist < inner || dist > outer) return; // outside the ring band → no jump
    const angle = Math.atan2(dy, dx) - START_ANGLE; // normalize below
    const norm = ((angle % TAU) + TAU) % TAU;
    const slot = TAU / layout.tiles.length;
    const index = Math.round(norm / slot) % layout.tiles.length;
    const beat = beats[index];
    if (beat) onJumpToBeat(beat);
  }, [beats, onJumpToBeat]);

  // Click (synthesized after pointerup for touch and mouse alike) is the one
  // tap path: re-arms the ✕ timer, detects double-tap jumps, resumes when
  // paused. touchAction: 'none' on the overlay suppresses the browser's
  // double-tap zoom so this window is the only interpretation of the second tap.
  const handleOverlayClick = useCallback((e: React.MouseEvent<HTMLDivElement>) => {
    armExitTimer();
    const now = Date.now();
    const last = lastTapAtRef.current;
    const lastXY = lastTapXYRef.current;
    lastTapAtRef.current = now;
    lastTapXYRef.current = { x: e.clientX, y: e.clientY };
    const isDoubleTap =
      lastXY !== null && now - last < DOUBLE_TAP_MS &&
      Math.hypot(e.clientX - lastXY.x, e.clientY - lastXY.y) <= DOUBLE_TAP_SLOP_PX;
    if (isDoubleTap) {
      // Reset so a triple-tap doesn't fire two jumps.
      lastTapAtRef.current = 0;
      lastTapXYRef.current = null;
      handleJumpAtClientPoint(e.clientX, e.clientY);
      return;
    }
    // Single tap: outside the entry gate, tap anywhere resumes when paused.
    if (!needsTap && !isPlaying) onTogglePlayback();
  }, [armExitTimer, handleJumpAtClientPoint, isPlaying, needsTap, onTogglePlayback]);

  const handleGateTap = useCallback(() => {
    onTogglePlayback();
  }, [onTogglePlayback]);

  // Live onExit without re-subscribing: page.tsx passes a new inline callback
  // per render (which fires at beat frequency), and an effect dep on it would
  // push a history entry on every beat — flooding the stack (reviewed).
  const onExitRef = useRef(onExit);
  onExitRef.current = onExit;

  // Esc shares the ✕'s exit path: both must consume the pushed {zen:true}
  // entry so a later browser Back isn't silently eaten (review finding).
  const handleExitRef = useRef<() => void>(() => {});

  // Esc exits (keyboard user story); history back closes the overlay. Both
  // set up exactly once per mount. Dev StrictMode double-runs this effect
  // (Next 15 app router: reactStrictMode null → StrictMode in dev); the guard
  // keeps one push + one listener regardless.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        handleExitRef.current();
      }
    };
    const onPop = () => onExitRef.current();
    window.addEventListener('keydown', onKey);
    window.addEventListener('popstate', onPop);
    // One history entry per zen session: browser Back pops out of the mode.
    // Guarded: an unfinished sibling strict-run's entry is reused, not doubled.
    if (!window.history.state?.zen) window.history.pushState({ zen: true }, '');
    return () => {
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('popstate', onPop);
    };
  }, []);

  const handleExit = useCallback(() => {
    // Consume the history entry we pushed on entry (back = popstate = exit);
    // if it is already gone, exit directly.
    if (window.history.state?.zen) window.history.back();
    else onExitRef.current();
  }, []);
  handleExitRef.current = handleExit;

  // Section label: centered 100 px above the lyric container's center, sharing
  // its horizontal center (stacked/side/legacy anchors match the lyric overlay);
  // top-centered fallback when the Song has no lyric line to anchor against.
  const sectionLabelStyle: React.CSSProperties | null = lyrics
    ? lyricPlacement.kind === 'stacked'
      ? { left: 0, right: 0, top: lyricPlacement.bandCenterY - SECTION_LABEL_ABOVE_LYRIC_PX, transform: 'translateY(-50%)' }
      : lyricPlacement.kind === 'side'
        ? {
            left: lyricPlacement.columnCenterX,
            top: `calc(50% - ${SECTION_LABEL_ABOVE_LYRIC_PX}px)`,
            width: MOBILE_LYRIC_COLUMN_WIDTH,
            transform: 'translate(-50%, -50%)',
          }
        : {
            left: 0,
            right: 0,
            top: `calc(${lyricPlacement.frac * 100}% - ${SECTION_LABEL_ABOVE_LYRIC_PX}px)`,
            transform: 'translateY(-50%)',
          }
    : null;

  return (
    <div
      ref={overlayRef}
      className="fixed inset-0 z-50 bg-surface"
      onClick={handleOverlayClick}
      style={{ touchAction: 'none' }}
      role="dialog"
      aria-label="Fullscreen Lyrics & Visualization"
    >
      <canvas ref={canvasRef} className="absolute inset-0" />

      {/* Current Song Section label: verbatim, small and muted, centered 100 px
          above the lyric line (top-centered fallback without lyrics); does not
          shift the ring or alter lyric layout. */}
      {currentSectionLabel !== null && (
        <div
          className={
            sectionLabelStyle
              ? 'pointer-events-none absolute z-10 px-6 text-center'
              : 'pointer-events-none absolute inset-x-0 top-6 z-10 px-6 text-center'
          }
          style={sectionLabelStyle ?? undefined}
        >
          <span className="text-[13px] font-semibold tracking-[0.04em] text-on-surface-variant">
            {currentSectionLabel}
          </span>
        </div>
      )}

      {/* Single centered lyric line (issue #60, map decision): one line at a
          time, blank (space reserved) on gap placeholders and before the
          first line; aria-live keeps it announced without spamming. pointer
          events pass through — the overlay's tap/double-tap handling owns
          them. Absent entirely when the Song has no usable LRC. */}
      {lyrics && (
        <div
          className="pointer-events-none absolute z-10 px-6 text-center"
          style={
            lyricPlacement.kind === 'stacked'
              ? { left: 0, right: 0, top: lyricPlacement.bandCenterY, transform: 'translateY(-50%)' }
              : lyricPlacement.kind === 'side'
                ? {
                    left: lyricPlacement.columnCenterX,
                    top: '50%',
                    width: MOBILE_LYRIC_COLUMN_WIDTH,
                    transform: 'translate(-50%, -50%)',
                  }
                : { left: 0, right: 0, top: `${lyricPlacement.frac * 100}%`, transform: 'translateY(-50%)' }
          }
          aria-live="polite"
        >
          <span className="type-headline text-on-surface">
            {activeLyric?.text ?? ''}
          </span>
        </div>
      )}

      {needsTap && (
        <button
          type="button"
          onClick={handleGateTap}
          className="absolute inset-0 grid place-items-center bg-surface/80"
          aria-label="Tap to begin playback"
        >
          <span className="type-headline text-on-surface-variant">Tap to begin</span>
        </button>
      )}

      {/* Paused state: dim + hint; pointer-events-none so the tap that
          resumes reaches the overlay div itself. ✕/⏸/▶ render after, on top. */}
      {!needsTap && !isPlaying && (
        <div className="pointer-events-none absolute inset-0 grid place-items-center bg-surface/60 transition-opacity duration-200">
          <span className="type-headline text-on-surface-variant">Paused — tap to resume</span>
        </div>
      )}

      {showExit && !needsTap && (
        <div className="absolute right-4 top-4 flex gap-2">
          <button
            type="button"
            onClick={(e) => { e.stopPropagation(); onTogglePlayback(); }}
            className="grid h-11 w-11 place-items-center rounded-full border border-outline-variant bg-surface-container-high/80 text-on-surface-variant transition-opacity duration-200 hover:bg-on-surface/10"
            aria-label={isPlaying ? 'Pause playback' : 'Resume playback'}
          >
            {isPlaying ? (
              <svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                <path fill="currentColor" d="M8 5h3v14H8zM13 5h3v14h-3z" />
              </svg>
            ) : (
              <svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                <path fill="currentColor" d="M8 5v14l11-7z" />
              </svg>
            )}
          </button>
          <button
            type="button"
            onClick={(e) => { e.stopPropagation(); handleExit(); }}
            className="grid h-11 w-11 place-items-center rounded-full border border-outline-variant bg-surface-container-high/80 text-on-surface-variant transition-opacity duration-200 hover:bg-on-surface/10"
            aria-label="Exit fullscreen lyrics & visualization"
          >
          <svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
              <path fill="currentColor" d="M19 6.41 17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 19 17.59 13.41 12z" />
            </svg>
          </button>
        </div>
      )}

      {/* Footer brand mark (variant B, PR #68): persistent, always visible —
          deliberately NOT tied to the ✕ auto-hide cycle, since identifying
          the player is the point of fullscreen branding. pointer-events-none
          so the overlay's tap/double-tap handling owns the surface. */}
      <div className="pointer-events-none absolute inset-x-0 bottom-3 z-10 flex select-none items-center justify-center gap-1.5 text-on-surface-variant">
        {/* eslint-disable-next-line @next/next/no-img-element -- static local icon, no optimization needed */}
        <img src="/icon.svg" width={20} height={20} alt="" aria-hidden="true" style={{ opacity: 0.55 }} />
        <span className="type-card-title" style={{ fontSize: 15, opacity: 0.6 }}>
          Infinite Worship
        </span>
      </div>
    </div>
  );
};

export default ZenMode;