import crypto from 'node:crypto';
import { getDb } from '@/lib/db';

/**
 * User identity for per-user Libraries (issue #63; CONTEXT.md "User").
 *
 * A User is distinguished without accounts: the BFF mints an opaque
 * `u_<32-hex>` ID on first request and returns it in an httpOnly cookie
 * (`iw_uid`). Every BFF route calls resolveUser() with the incoming Request
 * to read or mint that cookie value — purely cookie identity, never a
 * database write. `users` rows are created lazily on membership writes:
 * addLibraryEntry() inserts the row (and the Library entry) atomically.
 * When the FIRST `users` row in the whole table is created by that write,
 * the user's Library is seeded with every existing `ready` Song — the
 * pre-#63 app had one shared Library, and seeding keeps those Songs
 * reachable (migration 0003 header).
 *
 * Minting is normally done by src/middleware.ts (edge, cookie only — no DB
 * there). It still works without the cookie: resolveUser mints and reports
 * `minted` so the route sets the cookie. No other auth exists by design.
 */

export const USER_COOKIE = 'iw_uid';

/** Shape resolveUser hands back so the route can set the cookie when minted. */
export interface UserIdentity {
  userId: string;
  /** True when this call minted the ID and the route must Set-Cookie. */
  minted: boolean;
}

function mintUserId(): string {
  return `u_${crypto.randomBytes(16).toString('hex')}`;
}

/**
 * Resolve the calling User's identity from the request cookie — or mint a
 * new ID and report `minted` so the route sets the cookie. Cookie-only: no
 * database access, so reads and deletes never materialize a `users` row.
 */
export function resolveUser(request: Request): UserIdentity {
  const existing = request.headers
    .get('cookie')
    ?.split(/;\s*/)
    .map((pair) => pair.split('='))
    .find(([name]) => name === USER_COOKIE)?.[1];

  if (existing && /^u_[0-9a-f]{32}$/.test(existing)) {
    return { userId: existing, minted: false };
  }

  return { userId: mintUserId(), minted: true };
}

/**
 * Add a Song to the caller's Library, creating the `users` row lazily in
 * the same transaction. When this insert lands the FIRST row ever in
 * `users`, seed that user's Library with every existing `ready` Song — the
 * pre-#63 shared Library's songs stay reachable for exactly one User
 * (migration 0003 header). Serialized by a transaction-scoped advisory
 * lock: concurrent first-write requests cannot both observe an empty table
 * and both seed. On any failure the new user row and entry roll back.
 */
export async function addLibraryEntry(userId: string, songId: string): Promise<void> {
  const client = await getDb().connect();
  try {
    await client.query('BEGIN');
    await client.query(`SELECT pg_advisory_xact_lock(hashtext('iw_user_seed')::bigint)`);
    const inserted = await client.query(
      `INSERT INTO users (user_id) VALUES ($1) ON CONFLICT (user_id) DO NOTHING RETURNING user_id`,
      [userId],
    );
    if (inserted.rowCount === 1) {
      const count = await client.query('SELECT count(*)::int AS n FROM users');
      if (count.rows[0].n === 1) {
        await client.query(
          `INSERT INTO library_entries (user_id, song_id)
           SELECT $1, song_id FROM songs WHERE status = 'ready'
           ON CONFLICT (user_id, song_id) DO NOTHING`,
          [userId],
        );
      }
    }
    await client.query(
      `INSERT INTO library_entries (user_id, song_id) VALUES ($1, $2)
       ON CONFLICT (user_id, song_id) DO NOTHING`,
      [userId, songId],
    );
    await client.query('COMMIT');
  } catch (err) {
    await client.query('ROLLBACK');
    throw err;
  } finally {
    client.release();
  }
}

/** Set-Cookie header value for a freshly minted User ID (1-year max-age). */
export function userCookieHeader(userId: string): string {
  return `${USER_COOKIE}=${userId}; Path=/; HttpOnly; SameSite=Lax; Max-Age=31536000`;
}
