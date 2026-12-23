import type { Song } from './types';

/**
 * Client helpers for Share Links (ADR-0005): a Share Link is
 * `/?song=<song_id>` and resolves any ready Song publicly by Song ID.
 */

/** Resolve a shared Song by ID through the public BFF route. */
export async function resolveSharedSong(songId: string): Promise<Song> {
  const response = await fetch(`/api/shared-songs/${encodeURIComponent(songId)}`, {
    cache: 'no-store',
  });
  const detail = await response.json().catch(() => null);
  if (!response.ok) {
    throw new Error(detail?.error || 'Shared song not found');
  }
  return detail.song;
}

/** Explicitly add an existing ready Song to the caller's Library. */
export async function addSongToLibrary(songId: string): Promise<void> {
  const response = await fetch(`/api/songs/${encodeURIComponent(songId)}/add-to-library`, {
    method: 'POST',
  });
  if (!response.ok) {
    const detail = await response.json().catch(() => null);
    throw new Error(detail?.error || 'Failed to add song to your library');
  }
}

/** Build the absolute Share Link URL for a Song (client-only). */
export function shareUrlForSong(songId: string): string {
  return `${window.location.origin}/?song=${encodeURIComponent(songId)}`;
}
