import { NextResponse } from 'next/server';
import { getDb } from '@/lib/db';
import { ensureUser, userCookieHeader, type UserIdentity } from '@/lib/user';

export const dynamic = 'force-dynamic';

/**
 * POST /api/songs/{id}/add-to-library — explicitly add an existing ready Song
 * (e.g. one opened from a Share Link) to the caller's Library (ADR-0005).
 * The Song row already exists: no Song copy, no Analysis work, no Catalog
 * lookup. Idempotent via ON CONFLICT DO NOTHING.
 *
 * 200 { song_id, added: true } — added (or already present)
 * 404 — Song row missing
 * 409 — Song exists but is not ready
 * 503 — user resolution or lookup database error
 * 500 — insert failed
 */
export async function POST(
  request: Request,
  { params }: { params: Promise<{ id: string }> },
): Promise<NextResponse> {
  const { id } = await params;

  let userIdentity: UserIdentity;
  try {
    userIdentity = await ensureUser(request);
  } catch (err) {
    console.error(`POST songs/${id}/add-to-library: user resolution failed:`, err);
    return NextResponse.json({ error: 'Database unavailable' }, { status: 503 });
  }

  try {
    const db = getDb();
    let lookup: { rows: Array<{ status: string }> };
    try {
      lookup = await db.query(`SELECT status FROM songs WHERE song_id = $1`, [id]);
    } catch (err) {
      console.error(`POST songs/${id}/add-to-library: song lookup failed:`, err);
      return NextResponse.json({ error: 'Database unavailable' }, { status: 503 });
    }

    if (lookup.rows.length === 0) {
      return NextResponse.json({ error: 'Song not found' }, { status: 404 });
    }
    if (lookup.rows[0].status !== 'ready') {
      return NextResponse.json({ error: 'Song is not ready' }, { status: 409 });
    }

    try {
      await db.query(
        `INSERT INTO library_entries (user_id, song_id) VALUES ($1, $2)
         ON CONFLICT (user_id, song_id) DO NOTHING`,
        [userIdentity.userId, id],
      );
    } catch (err) {
      console.error(`POST songs/${id}/add-to-library: insert failed:`, err);
      return NextResponse.json({ error: 'Failed to add song to library' }, { status: 500 });
    }

    const response = NextResponse.json({ song_id: id, added: true });
    if (userIdentity.minted) {
      response.headers.set('Set-Cookie', userCookieHeader(userIdentity.userId));
    }
    return response;
  } catch (err) {
    console.error(`POST songs/${id}/add-to-library failed:`, err);
    return NextResponse.json({ error: 'Database unavailable' }, { status: 503 });
  }
}
