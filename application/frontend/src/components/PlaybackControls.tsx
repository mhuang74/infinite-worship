'use client';

import React, { useEffect, useRef, useState } from 'react';
import {
  MAX_CROSSFADE_BARS,
  MAX_ESCAPE_HOT_LOOP_MINUTES,
  MAX_JUMP_BACK_ZONE_BARS,
  MAX_JUMP_BACK_ZONE_LEVEL,
  MAX_REMIX_LEVEL,
  MAX_SHORTEST_JUMP_BARS,
  MIN_CROSSFADE_BARS,
  MIN_ESCAPE_HOT_LOOP_MINUTES,
  MIN_JUMP_BACK_ZONE_BARS,
  MIN_JUMP_BACK_ZONE_LEVEL,
  MIN_REMIX_LEVEL,
  MIN_SHORTEST_JUMP_BARS,
  clampPlaybackSettings,
  type PlaybackSettings,
} from '@/lib/audio';

interface PlaybackControlsProps {
  isPlaying: boolean;
  /** True only while the engine is starting (play clicked / autoplay); page-level song loading is shown elsewhere. */
  isPlaybackPending?: boolean;
  settings: PlaybackSettings;
  /** Current beat id — drives the FAB's beat-synced glow (spec §4). */
  currentBeatId?: number | null;
  onPlayPause: () => void;
  onRestart: () => void;
  onSettingsChange: (settings: PlaybackSettings) => void;
  /** Enter zen mode (disabled unless a Song is loaded and playing, #40). */
  onEnterZen?: () => void;
  /** True only when playback is actually running. */
  zenAvailable?: boolean;
}

interface SliderRowProps {
  id: string;
  label: string;
  ariaLabel: string;
  title?: string;
  min: number;
  max: number;
  step: number;
  value: number;
  fillPercent: number;
  display: string;
  onChange: (value: number) => void;
}

const IconPlay = () => (
  <svg width="30" height="30" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
    <path fill="currentColor" d="M8 5v14l11-7z" />
  </svg>
);

const IconPause = () => (
  <svg width="30" height="30" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
    <path fill="currentColor" d="M6 5h4v14H6zm8 0h4v14h-4z" />
  </svg>
);

const IconRestart = () => (
  <svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
    <path fill="currentColor" d="M12 5V1L7 6l5 5V7c3.31 0 6 2.69 6 6s-2.69 6-6 6-6-2.69-6-6H4c0 4.42 3.58 8 8 8s8-3.58 8-8-3.58-8-8-8z" />
  </svg>
);

const IconMicVocal = () => (
  <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" focusable="false">
    <path d="m11 7.601-5.994 8.19a1 1 0 0 0 .1 1.298l.817.818a1 1 0 0 0 1.314.087L15.09 12" />
    <path d="M16.5 21.174C15.5 20.5 14.372 20 13 20c-2.058 0-3.928 2.356-6 2s-2.775-3.369-1.5-4.5" />
    <circle cx="16" cy="7" r="5" />
  </svg>
);

const REMIX_STEPS = Math.round((MAX_REMIX_LEVEL - MIN_REMIX_LEVEL) / 0.1);
const REMIX_VALUES = Array.from(
  { length: REMIX_STEPS + 1 },
  (_, i) => Math.round((MIN_REMIX_LEVEL + i * 0.1) * 100) / 100
);

function snapRemixLevel(value: number): number {
  const clamped = Math.min(MAX_REMIX_LEVEL, Math.max(MIN_REMIX_LEVEL, value));
  let closest = REMIX_VALUES[0];
  let minDiff = Math.abs(clamped - closest);
  for (const allowed of REMIX_VALUES) {
    const diff = Math.abs(clamped - allowed);
    if (diff < minDiff) {
      minDiff = diff;
      closest = allowed;
    }
  }
  return closest;
}

function snapPercent(value: number): number {
  const clamped = Math.min(MAX_JUMP_BACK_ZONE_LEVEL, Math.max(MIN_JUMP_BACK_ZONE_LEVEL, value));
  return Math.round(clamped * 10) / 10;
}

function rangeFill(value: number, min: number, max: number): number {
  return ((value - min) / (max - min)) * 100;
}

const SliderRow: React.FC<SliderRowProps> = ({
  id,
  label,
  ariaLabel,
  title,
  min,
  max,
  step,
  value,
  fillPercent,
  display,
  onChange,
}) => (
  <>
    <label htmlFor={id} className="whitespace-nowrap text-[13px] text-on-surface-variant">
      {label}
    </label>
    <input
      type="range"
      id={id}
      min={min}
      max={max}
      step={step}
      value={value}
      onChange={(e) => onChange(parseFloat(e.target.value))}
      className="md3-slider w-full min-w-0"
      style={{ '--fill': `${fillPercent}%` } as React.CSSProperties}
      aria-valuemin={min}
      aria-valuemax={max}
      aria-valuenow={value}
      aria-label={ariaLabel}
      title={title ?? ariaLabel}
    />
    <span className="min-w-[4.5rem] text-right text-sm font-semibold tabular-nums text-gold-foreground">
      {display}
    </span>
  </>
);

const PlaybackControls: React.FC<PlaybackControlsProps> = ({
  isPlaying,
  isPlaybackPending = false,
  settings,
  currentBeatId = null,
  onPlayPause,
  onRestart,
  onSettingsChange,
  onEnterZen,
  zenAvailable = false,
}) => {
  const current = clampPlaybackSettings(settings);
  const remixLevel = snapRemixLevel(current.remixLevel);
  const zoneLevel = snapPercent(current.jumpBackZoneLevel);
  const commit = (patch: Partial<PlaybackSettings>) => {
    onSettingsChange(clampPlaybackSettings({ ...current, ...patch }));
  };

  // Beat-synced glow (spec §4): pulse the FAB halo on each beat while playing.
  // Transform/box-shadow only (see .fab-gold in globals.css) so the 100ms
  // lookahead scheduler is never contended; reduced-motion neutralizes it
  // entirely in CSS.
  const [pulse, setPulse] = useState(false);
  const pulseTimeout = useRef<number | undefined>(undefined);
  useEffect(() => {
    if (!isPlaying || currentBeatId === null) {
      // Pause mid-pulse must not leave the FAB stuck in the beating state.
      setPulse(false);
      return;
    }
    setPulse(true);
    clearTimeout(pulseTimeout.current);
    pulseTimeout.current = window.setTimeout(() => setPulse(false), 140);
    return () => clearTimeout(pulseTimeout.current);
  }, [currentBeatId, isPlaying]);

  const remixTooltip = "How likely to jump. Usually lower value works better for fast songs with high number of jump points, and vice versa.";

  return (
    <div
      className="mt-6 flex flex-wrap items-center justify-center gap-x-5 gap-y-4 hero:justify-start"
      role="group"
      aria-label="Playback controls"
    >
      <button
        type="button"
        onClick={onRestart}
        disabled={isPlaybackPending}
        className="grid h-11 w-11 flex-none place-items-center rounded-full border border-outline text-on-surface-variant transition-colors duration-200 hover:bg-on-surface/10 disabled:cursor-not-allowed disabled:opacity-40"
        aria-label={isPlaybackPending ? 'Loading...' : 'Restart'}
        title={isPlaybackPending ? 'Loading...' : 'Restart'}
      >
        <span className="sr-only">Restart</span>
        <IconRestart />
      </button>

      <button
        type="button"
        onClick={onPlayPause}
        disabled={isPlaybackPending}
        className={`fab-gold grid h-[72px] w-[72px] flex-none place-items-center rounded-[22px] ${pulse ? 'fab-beating' : ''} ${isPlaybackPending ? 'cursor-not-allowed' : ''}`}
        aria-label={isPlaying ? 'Pause' : isPlaybackPending ? 'Loading...' : 'Play'}
        title={isPlaying ? 'Pause' : isPlaybackPending ? 'Loading...' : 'Play'}
      >
        <span className="sr-only">{isPlaying ? 'Pause' : isPlaybackPending ? 'Loading...' : 'Play'}</span>
        {isPlaybackPending ? (
          <div className="h-6 w-6 animate-spin rounded-full border-2 border-on-gold/40 border-t-on-gold"></div>
        ) : isPlaying ? (
          <IconPause />
        ) : (
          <IconPlay />
        )}
      </button>

      {/* Zen mode entry (spec #38 beside play/pause; enabled only while a
          Song is loaded AND actually playing). */}
      <button
        type="button"
        onClick={() => onEnterZen?.()}
        disabled={!zenAvailable}
        className="grid h-11 w-11 flex-none place-items-center rounded-full border border-outline text-on-surface-variant transition-colors duration-200 hover:bg-on-surface/10 disabled:cursor-not-allowed disabled:opacity-40"
        aria-label={zenAvailable ? 'Enter fullscreen lyrics & visualization' : 'Play a song to enter fullscreen lyrics'}
        title={zenAvailable ? 'Fullscreen Lyrics & Visualization' : 'Play a song first'}
      >
        <span className="sr-only">Fullscreen Lyrics</span>
        <IconMicVocal />
      </button>

      {/* Unified tuning sliders on all viewports (spec §5.2); Remix Level is
          always visible, the other five controls live under Advanced. */}
      <div className="order-3 w-full hero:order-none hero:min-w-0 hero:flex-1">
        <div className="grid grid-cols-[auto_1fr_auto] items-center gap-x-3.5 gap-y-3">
          <SliderRow
            id="remix-level-range"
            label="Remix Level"
            ariaLabel="Remix Level in percent"
            title={remixTooltip}
            min={MIN_REMIX_LEVEL}
            max={MAX_REMIX_LEVEL}
            step={0.1}
            value={remixLevel}
            fillPercent={rangeFill(remixLevel, MIN_REMIX_LEVEL, MAX_REMIX_LEVEL)}
            display={`${Math.round(remixLevel * 100)}%`}
            onChange={(value) => commit({ remixLevel: snapRemixLevel(value) })}
          />
        </div>

        <details className="mt-3">
          <summary className="cursor-pointer text-[13px] text-on-surface-variant">Advanced</summary>
          <div className="mt-3 grid grid-cols-[auto_1fr_auto] items-center gap-x-3.5 gap-y-3">
            <SliderRow
              id="shortest-jump-range"
              label="Shortest jump"
              ariaLabel="Shortest jump in bars"
              min={MIN_SHORTEST_JUMP_BARS}
              max={MAX_SHORTEST_JUMP_BARS}
              step={1}
              value={current.shortestJumpBars}
              fillPercent={rangeFill(
                current.shortestJumpBars,
                MIN_SHORTEST_JUMP_BARS,
                MAX_SHORTEST_JUMP_BARS
              )}
              display={`${current.shortestJumpBars} bars`}
              onChange={(value) => commit({ shortestJumpBars: value })}
            />
            <SliderRow
              id="crossfade-bars-range"
              label="Cross-fade region length"
              ariaLabel="Cross-fade region length in bars"
              min={MIN_CROSSFADE_BARS}
              max={MAX_CROSSFADE_BARS}
              step={1}
              value={current.crossfadeBars}
              fillPercent={rangeFill(
                current.crossfadeBars,
                MIN_CROSSFADE_BARS,
                MAX_CROSSFADE_BARS
              )}
              display={`${current.crossfadeBars} bars`}
              onChange={(value) => commit({ crossfadeBars: value })}
            />
            <SliderRow
              id="jump-back-zone-range"
              label="Jump-Back Zone"
              ariaLabel="Jump-Back Zone in bars"
              min={MIN_JUMP_BACK_ZONE_BARS}
              max={MAX_JUMP_BACK_ZONE_BARS}
              step={1}
              value={current.jumpBackZoneBars}
              fillPercent={rangeFill(
                current.jumpBackZoneBars,
                MIN_JUMP_BACK_ZONE_BARS,
                MAX_JUMP_BACK_ZONE_BARS
              )}
              display={`${current.jumpBackZoneBars} bars`}
              onChange={(value) => commit({ jumpBackZoneBars: value })}
            />
            <SliderRow
              id="jump-back-zone-level-range"
              label="Jump-Back Zone Level"
              ariaLabel="Jump-Back Zone Level in percent"
              min={MIN_JUMP_BACK_ZONE_LEVEL}
              max={MAX_JUMP_BACK_ZONE_LEVEL}
              step={0.1}
              value={zoneLevel}
              fillPercent={rangeFill(
                zoneLevel,
                MIN_JUMP_BACK_ZONE_LEVEL,
                MAX_JUMP_BACK_ZONE_LEVEL
              )}
              display={`${Math.round(zoneLevel * 100)}%`}
              onChange={(value) => commit({ jumpBackZoneLevel: snapPercent(value) })}
            />
            <SliderRow
              id="escape-hot-loop-range"
              label="Escape Hot Loop After"
              ariaLabel="Escape Hot Loop After in minutes"
              min={MIN_ESCAPE_HOT_LOOP_MINUTES}
              max={MAX_ESCAPE_HOT_LOOP_MINUTES}
              step={1}
              value={current.escapeHotLoopAfterMinutes}
              fillPercent={rangeFill(
                current.escapeHotLoopAfterMinutes,
                MIN_ESCAPE_HOT_LOOP_MINUTES,
                MAX_ESCAPE_HOT_LOOP_MINUTES
              )}
              display={`${current.escapeHotLoopAfterMinutes} min`}
              onChange={(value) => commit({ escapeHotLoopAfterMinutes: value })}
            />
          </div>
        </details>
      </div>
    </div>
  );
};

export default PlaybackControls;
