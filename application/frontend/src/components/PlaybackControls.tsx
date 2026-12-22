'use client';

import React, { useEffect, useRef, useState } from 'react';
import { MAX_JUMP_BEATS, MIN_JUMP_BEATS } from '@/lib/audio';

interface PlaybackControlsProps {
  isPlaying: boolean;
  /** True only while the engine is starting (play clicked / autoplay); page-level song loading is shown elsewhere. */
  isPlaybackPending?: boolean;
  jumpProbability: number;
  minJumpBeats: number;
  /** Current beat id — drives the FAB's beat-synced glow (spec §4). */
  currentBeatId?: number | null;
  onPlayPause: () => void;
  onRestart: () => void;
  onJumpProbabilityChange: (value: number) => void;
  onMinJumpBeatsChange: (value: number) => void;
  /** Enter zen mode (disabled unless a Song is loaded and playing, #40). */
  onEnterZen?: () => void;
  /** True only when playback is actually running. */
  zenAvailable?: boolean;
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

const PlaybackControls: React.FC<PlaybackControlsProps> = ({
  isPlaying,
  isPlaybackPending = false,
  jumpProbability,
  minJumpBeats,
  currentBeatId = null,
  onPlayPause,
  onRestart,
  onJumpProbabilityChange,
  onMinJumpBeatsChange,
  onEnterZen,
  zenAvailable = false,
}) => {
  const allowedValues = React.useMemo(
    () => Array.from({ length: 8 }, (_, i) => Math.round((0.15 + i * 0.10) * 100) / 100),
    []
  );
  const snapToAllowed = React.useCallback((v: number) => {
    const clamped = Math.min(0.85, Math.max(0.15, v));
    let closest = allowedValues[0];
    let minDiff = Math.abs(clamped - closest);
    for (const val of allowedValues) {
      const d = Math.abs(clamped - val);
      if (d < minDiff) {
        minDiff = d;
        closest = val;
      }
    }
    return closest;
  }, [allowedValues]);
  const snappedProbability = snapToAllowed(jumpProbability);
  const handleRangeChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    onJumpProbabilityChange(snapToAllowed(parseFloat(e.target.value)));
  };
  const clampMinJump = (v: number) =>
    Math.min(MAX_JUMP_BEATS, Math.max(MIN_JUMP_BEATS, Math.round(v)));
  const clampedMinJump = clampMinJump(minJumpBeats);
  const handleMinJumpChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    onMinJumpBeatsChange(clampMinJump(parseFloat(e.target.value)));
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
  const fillPercent = ((snappedProbability - 0.15) / (0.85 - 0.15)) * 100;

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

      {/* Unified tuning sliders on all viewports (spec §5.2); the mobile
          <select> is gone. Row 1: remix probability. Row 2: shortest jump. */}
      <div className="order-3 grid w-full grid-cols-[auto_1fr_auto] items-center gap-x-3.5 gap-y-3 hero:order-none hero:min-w-0 hero:flex-1">
        <label htmlFor="jump-prob-range" className="whitespace-nowrap text-[13px] text-on-surface-variant">
          Remix probability
        </label>
        <input
          type="range"
          id="jump-prob-range"
          min={0.15}
          max={0.85}
          step={0.1}
          value={snappedProbability}
          onChange={handleRangeChange}
          className="md3-slider w-full min-w-0"
          style={{ '--fill': `${fillPercent}%` } as React.CSSProperties}
          aria-valuemin={0.15}
          aria-valuemax={0.85}
          aria-valuenow={snappedProbability}
          aria-label={remixTooltip}
          title={remixTooltip}
        />
        <span className="min-w-[4.5rem] text-right text-sm font-semibold tabular-nums text-gold-foreground">
          {Math.round(snappedProbability * 100)}%
        </span>

        <label htmlFor="jump-distance-range" className="whitespace-nowrap text-[13px] text-on-surface-variant">
          Shortest jump
        </label>
        <input
          type="range"
          id="jump-distance-range"
          min={MIN_JUMP_BEATS}
          max={MAX_JUMP_BEATS}
          step={1}
          value={clampedMinJump}
          onChange={handleMinJumpChange}
          className="md3-slider w-full min-w-0"
          style={
            {
              '--fill': `${((clampedMinJump - MIN_JUMP_BEATS) / (MAX_JUMP_BEATS - MIN_JUMP_BEATS)) * 100}%`,
            } as React.CSSProperties
          }
          aria-valuemin={MIN_JUMP_BEATS}
          aria-valuemax={MAX_JUMP_BEATS}
          aria-valuenow={clampedMinJump}
          aria-label="Shortest allowed jump distance in beats"
          title="Shortest allowed jump distance in beats"
        />
        <span className="min-w-[4.5rem] text-right text-sm font-semibold tabular-nums text-gold-foreground">
          {clampedMinJump} beats
        </span>
      </div>
    </div>
  );
};

export default PlaybackControls;
