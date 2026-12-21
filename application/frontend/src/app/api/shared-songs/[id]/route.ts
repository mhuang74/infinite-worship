import { NextResponse } from 'next/server';
import { getDb } from '@/lib/db';
import type { Song } from '@/lib/types';
import { parseSongSections } from '@/lib/sections';

export const dynamic = 'force-dynamic';

/**
 * GET /api/shared-songs/{id} — resolve a ready Song by Song ID for a Share
 * Link (ADR-0005). Public: no User identity, no Library membership, no
 * Catalog access. Audio and Analysis are already public in R2, so songs are
 * global infrastructure addressed by their content-derived Song ID.
 *
 * 200 { song }           — status is 'ready'
 * 404                    — no Song row with this id
 * 409                    — Song exists but is not ready yet
 * 503                    — database unavailable
 */
export async function GET(
  _request: Request,
  { params }: { params: Promise<{ id: string }> },
): Promise<NextResponse> {
  const { id } = await params;

  try {
    const result = await getDb().query(
      `SELECT song_id, title, duration, status, audio_url, analysis_url, lyrics_url,
              failure_reason, source, sow_recording_id, sections, created_at
       FROM songs
       WHERE song_id = $1`,
      [id],
    );

    if (result.rows.length === 0) {
      return NextResponse.json({ error: 'Shared song not found' }, { status: 404 });
    }

    const row = result.rows[0];
    if (row.status !== 'ready') {
      return NextResponse.json({ error: 'Shared song is not ready' }, { status: 409 });
    }

    const song: Song = {
      song_id: row.song_id,
      title: row.title,
      duration: row.duration === null ? null : Number(row.duration),
      status: row.status,
      audio_url: row.audio_url,
      analysis_url: row.analysis_url,
      lyrics_url: row.lyrics_url ?? null,
      failure_reason: row.failure_reason ?? null,
      source: row.source,
      sow_recording_id: row.sow_recording_id ?? null,
      sections: parseSongSections(row.sections),
      created_at: row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at),
    };
    return NextResponse.json({ song });
  } catch (err) {
    console.error(`GET /api/shared-songs/${id} failed:`, err);
    return NextResponse.json({ error: 'Database unavailable' }, { status: 503 });
  }
}
