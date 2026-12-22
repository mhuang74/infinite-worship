# Neon Postgres vs Cloudflare D1 for Infinite Worship

Research date: 2026-12-22. Scope: whether Infinite Worship's metadata store should remain on Neon Postgres or move to Cloudflare D1, given the goal of minimizing hosting cost and staying within free-tier quotas, with potential use by hundreds of people across timezones.

**Terminology correction:** Cloudflare D1 is **SQLite**, not MySQL. Its engine, SQL dialect, transaction model, and operational behavior are SQLite's.

## Executive summary

- Infinite Worship's database holds only small metadata: `songs`, `users`, and `library_entries`. Audio and Analysis JSON live in R2. Playback after the initial metadata load does not query the database.
- The workload is low-write and read-mostly, with simple queries. Most of the schema and SQL are portable between Postgres and SQLite. The non-portable parts are timestamps/JSON types, Postgres `ILIKE` search, casts, the interactive first-user seeding transaction with an advisory lock, and the Python worker's `psycopg` access path.
- Neon Free's binding constraint is **100 CU-hours per project per month**, not rows or storage. Because a query keeps the compute active for 5 minutes, traffic spread across timezones can keep the compute active around the clock and exhaust the monthly allowance, suspending the project until the next billing period.
- D1 Free's quotas are much larger relative to this workload: **5M rows read/day**, **100k rows written/day**, **500 MB per database / 5 GB per account**, and 7-day Time Travel. There is no compute-hour allowance to exhaust while idle.
- The main architectural cost of D1 is access: Vercel Functions and AWS Lambda have no native D1 binding. Production access from them requires an authenticated Cloudflare Worker proxy; direct D1 REST API calls share Cloudflare's global **1,200 requests per 5 minutes per token/user** limit and are documented as best suited to administrative use.
- D1 does not remove Neon from the BFF while the SOW Song Catalog stays on its separate Neon Postgres project. Choosing D1 means maintaining two SQL dialects: Postgres for catalog reads and SQLite for IW metadata.
- **Recommendation:** if hundreds of users spread across timezones is a real target, D1 is the better free-tier fit and avoids Neon's compute-hour suspension cliff. If expected traffic stays clustered in short windows with a few users, remaining on Neon Free is $0 and avoids a schema/driver/proxy rewrite. In either case, R2, Lambda, and Vercel costs are unchanged.

## Current database usage in this repository

### Schema

From `infra/sql/song_schema.sql` and `infra/sql/migrations/`:

- `songs`: `song_id` text primary key, `title`, `duration` real, `status` check constraint, URLs, `created_at timestamptz`, `failure_reason`, `source`, `sow_recording_id`, `content_hash`, `lyrics_url`, `sections jsonb`.
- `users`: `user_id` text primary key, `created_at timestamptz`.
- `library_entries`: `(user_id, song_id)` primary key, foreign keys with `ON DELETE CASCADE`, `added_at timestamptz`, index on `song_id`.
- Partial unique index on `songs.sow_recording_id`; index on `songs.content_hash`.

### Access patterns

- `GET /api/songs`: joins `songs` to `library_entries` for one user, ordered by `added_at DESC`.
- `GET /api/songs/search`: `ILIKE` title filter, but the current UI does not call this route; Library filtering is client-side in `SongLibrary.tsx`.
- `POST /api/uploads`: inserts a pending Song and adds a Library entry.
- `POST /api/songs/[id]/finalize`: two lookups (Song status and Library ownership), then enqueues SQS.
- `POST /api/catalog/import`: several individual reads/writes and `ON CONFLICT DO NOTHING` inserts, using the separate SOW catalog connection for catalog reads.
- `DELETE /api/songs/[id]`: deletes a Library entry.
- `POST /api/songs/[id]/add-to-library`: status lookup plus `addLibraryEntry`.
- `GET /api/shared-songs/[id]`: single-row lookup.
- `worker/handler.py`: reads Song status, updates to `processing`, updates to `ready` or `failed`, and resets to `pending` on transient failure. Uses `psycopg` and explicit commits/rollbacks.
- `worker/reaper.py`: selects stale pending Songs and deletes their R2 objects. Uses `psycopg`.
- `src/lib/user.ts::addLibraryEntry`: opens a transaction, takes `pg_advisory_xact_lock`, inserts the user, counts users to detect the first user, seeds that user's Library from all ready Songs, inserts the requested Library entry, then commits.

### Workload characteristics

- Playback itself is R2-direct (`player.ts` fetches audio and Analysis JSON from public URLs). Only page loads, metadata edits, uploads/imports, status polling, and worker updates touch the database.
- After an upload or import, the client polls `GET /api/songs` every 3 seconds until the Song reaches `ready` or `failed`. Each poll fetches the entire Library, so polling cost scales with Library size.
- The Next.js BFF runs on Vercel. Hobby Functions run in one region (default `iad1`); multiple regions are a Pro feature. Therefore all DB queries originate from one Vercel region regardless of user timezone.
- The SOW Catalog uses a separate read-only Neon Postgres connection (`SOW_CATALOG_DATABASE_URL`) and Postgres-specific SQL (`DISTINCT ON`, `::timestamptz`). It is not the same database as IW metadata.

## Engine and architecture comparison

| Dimension | Neon Postgres | Cloudflare D1 |
|---|---|---|
| Engine | PostgreSQL | SQLite |
| Compute model | Postgres compute with scale-to-zero after 5 minutes idle; activation adds a few hundred milliseconds | No compute instance to wake; database backed by a Durable Object |
| Concurrency | MVCC; concurrent reads and writes; connection pooling via PgBouncer | One database processes queries one at a time; single-writer; excess concurrency queues, then can return overloaded |
| Transactions | Interactive `BEGIN`/`COMMIT`/`ROLLBACK`, savepoints, advisory locks | Transaction control statements rejected; `batch()` is atomic; conditional writes use guarded statements |
| Access | Postgres wire protocol (`pg`, `psycopg`); pooled and direct endpoints | Worker binding (`env.DB`); REST API for external callers |
| Replication | Primary plus optional read replicas | Async global read replicas via D1 Sessions API (Worker binding) |
| Backups | 6-hour restore window on Free (instant restore, 1 GB change history); branches | 7-day Time Travel on Free; restore is in-place, not a branch |
| Billing | Compute hours + storage + public egress | Rows read + rows written + storage |
| SQL ecosystem | Postgres types/operators, `ILIKE`, `timestamptz`, `jsonb`, `DISTINCT ON`, extensions | SQLite types/SQL, JSON1, FTS5; no Postgres-specific operators |

The important difference for this project is **transaction model**, not raw throughput. A few small writes per Song is well within D1's single-writer capacity. But D1 cannot run the current read-then-branch transaction used for first-user seeding.

## Cost and free-tier curves

### Neon

Official Free-plan allowances (Neon docs, December 2026):

| Resource | Neon Free |
|---|---|
| Price | $0/month |
| Compute | 100 CU-hours per project per month; autoscaling up to 2 CU |
| Scale to zero | After 5 minutes inactivity; cannot be disabled on Free |
| Storage | 1 GB per project, 20 GB account total |
| Public network transfer | 5 GB per project per month |
| Branches | 10 per project |
| Restore history | 6 hours, capped at 1 GB of change history |
| On exceeding compute/egress | Compute suspended until next billing period or upgrade |

Neon Launch is usage-based with no monthly minimum. Published rates are **$0.106/CU-hour** compute, **$0.35/GB-month** storage, and **500 GB/month** included egress, then $0.09/GB. No included compute allowance is listed for Launch, so moving off Free means paying for the month's compute usage, not only an overage.

At 0.25 CU, 100 CU-hours allows about 400 active hours per month. A query keeps the compute active for 5 minutes. If page opens are spread evenly across a day, the expected active fraction is approximately `1 - exp(-5λ)`, where `λ` is page opens per minute:

| Page opens/day across users | Approximate active hours/month | CU-hours at 0.25 CU | Result on Neon Free |
|---:|---:|---:|---|
| 200 | ~372 | ~93 | Near the 100 CU-hour cap |
| 400 | ~558 | ~140 | Over cap; suspended until next billing period |
| 500 | ~613 | ~153 | Over cap |

These are sizing assumptions, not measurements: they assume uniformly spread page-open traffic with Poisson arrivals, a 5-minute active tail after each query, and 0.25 CU compute. Traffic concentrated in a few hours per day uses far fewer CU-hours. Upload polling extends active periods, and autoscaling above 0.25 CU burns CU-hours faster.

Estimated Neon Launch cost at 0.25 CU:

- 372 active hours/month: ~93 CU-hours × $0.106 ≈ **$9.86/month**
- 744 active hours/month: ~186 CU-hours × $0.106 ≈ **$19.72/month**
- Storage is additional at $0.35/GB-month; 500 GB egress is included.

### Cloudflare D1 and Workers

Official allowances (Cloudflare docs, December 2026):

| Resource | Workers/D1 Free | Workers Paid + D1 |
|---|---|---|
| Price | $0 | $5/month minimum (Workers Paid subscription) |
| Rows read | 5 million/day | 25 billion/month included, then $0.001/million |
| Rows written | 100,000/day | 50 million/month included, then $1.00/million |
| Storage | 5 GB total, 500 MB/database | First 5 GB included, then $0.75/GB-month |
| Databases | 10 | First 100,000 included, then $0.10/database/month |
| D1 egress | No charge | No charge |
| Time Travel | 7 days | 30 days |
| Proxy Worker requests | 100,000/day | 10 million/month included, then $0.30/million |
| Proxy Worker CPU | 10 ms/invocation | 30 million CPU-ms/month included, then $0.02/million |

Free daily quotas reset at 00:00 UTC. Exceeding a Free daily cap causes queries or Worker invocations to fail until reset; it does not automatically bill overage. Moving to Workers Paid removes the daily caps and applies the monthly included amounts above.

For this workload, using a 100-song Library as an example. These row and request figures are sizing assumptions, not measurements:

- A Library load reads roughly 200 rows (`songs` + `library_entries`). 500 page loads/day ≈ 100,000 rows read/day.
- 100 uploads/day, each polling 60 times during a 3-minute analysis, reads roughly 100 × 60 × 200 = 1.2M rows/day. A worst-case 10-minute analysis with 200 polls per upload is roughly 4M rows/day.
- Writes per upload/import are on the order of ~10 rows including indexes; 100 uploads/day is ~1k rows written/day, far below 100k/day.
- Metadata storage is small relative to 500 MB/database and 5 GB/account.
- Proxy Worker requests are roughly one per DB call: page loads, polling, and writes. A rough estimate is 10–15k requests/day for the scenarios above, within the 100k/day Free limit. Sustained 10 concurrent uploads polling every 3 seconds is ~3.3 requests/second, which would exceed 100k/day only if sustained for most of a day; upload/analysis bursts are shorter.

At this scale the D1 cost curve is:

1. **$0/month** while all daily Free caps hold.
2. **$5/month flat** if a Free cap is crossed and the account upgrades to Workers Paid. The included 25B reads/month, 50M writes/month, and 10M Worker requests/month are orders of magnitude above this workload.
3. Variable overage only beyond roughly 833M rows read/day (25B/month), 1.67M rows written/day (50M/month), or 333k proxy requests/day (10M/month).

The paid monthly formula, omitting the database-count overage term because this app uses one database, is:

```
$5
+ max(0, rows_read - 25e9) / 1e6 * $0.001
+ max(0, rows_written - 50e6) / 1e6 * $1.00
+ max(0, storage_gb - 5) * $0.75
+ max(0, worker_requests - 10e6) / 1e6 * $0.30
+ max(0, worker_cpu_ms - 30e6) / 1e6 * $0.02
```

## D1 access from Vercel and AWS Lambda

### Why a proxy Worker is needed

D1 has two access surfaces:

1. **Workers binding** (`env.DB`): a data-plane binding available only inside Cloudflare Workers/Pages Functions.
2. **Cloudflare REST API** (`POST /accounts/{account_id}/d1/database/{database_id}/query`): usable from anywhere with an account API token, but subject to Cloudflare's global API limit of **1,200 requests per 5 minutes per user/account token**. Cloudflare's D1 docs describe this REST surface as best suited for administrative use and recommend a proxy Worker for application access from outside Workers.

Vercel Functions and the AWS Lambda analysis worker/reaper are outside the Workers runtime, so they cannot use a D1 binding. Calling the REST API directly is fragile for user traffic: 10 concurrent uploads polling every 3 seconds produce about 3.3 requests/second, or about 1,000 requests per 5 minutes, near the ceiling; 20 concurrent uploads exceed it and can block all API calls for the next 5 minutes. Upgrading to a paid Cloudflare plan does not remove that REST API limit.

A Cloudflare Worker with a D1 binding talks to D1 through the data-plane path and is governed instead by Worker request/CPU and D1 row limits. The Worker is a new deployable component, and requests from Vercel/Lambda to it are counted as Worker requests.

### Why the proxy needs authentication

The proxy is an internet-facing endpoint capable of reading and modifying all IW metadata. It needs its own authentication independent of D1's internal Worker binding. A dedicated random bearer secret stored in Vercel/Lambda environment variables is sufficient at this scale; the Worker rejects unauthenticated requests before touching D1. The Cloudflare account API token should stay in the Worker's secret store, not in Vercel or Lambda. Exposing typed operations, or at least an allowlisted query surface, reduces the blast radius compared with arbitrary SQL.

If the Next.js BFF were moved to Cloudflare Workers, the BFF would use the D1 binding directly and neither the proxy nor its bearer secret would be needed. That is a larger migration: Next.js on Workers, the SOW catalog's Neon access, and AWS SDK usage would all need to work in that runtime.

### Read replication and timezones

D1 read replication is asynchronous and requires the Sessions API from a Worker binding. Replicas only improve latency when query execution occurs near them. Because the Vercel BFF currently runs in one region, all D1 queries originate from that region; D1 replica placement gives no direct benefit for browser timezone distribution. The primary database (or Neon project) should be placed near the Vercel function region.

Users streaming audio in different timezones do not generate database queries during playback. Their impact on the database is limited to page loads, edits, uploads/imports, and status polling.

## Suitability and required changes

### What ports directly

- `songs`, `users`, and `library_entries` table shapes.
- Primary keys, foreign keys, `CHECK` constraints, unique and partial indexes.
- `INSERT ... ON CONFLICT DO NOTHING`, `RETURNING`, joins, and `ORDER BY`.
- Basic `SELECT`/`INSERT`/`UPDATE`/`DELETE` statements.
- Song `sections` JSON can be stored as SQLite `TEXT`; `parseSongSections()` already accepts a JSON string or decoded value.

### What needs rewriting

| Area | Postgres/Neon today | D1/SQLite impact |
|---|---|---|
| Placeholders | `$1`, `$2` | `?` positional parameters |
| Timestamps | `timestamptz`, `now()`, `added_at` ordering | Store ISO-8601 UTC `TEXT` or epoch integers; no native timezone type; consistent formatting required for ordering |
| JSON | `jsonb`, `$9::jsonb` | No `jsonb` column type; store JSON `TEXT`, pass string directly, use SQLite JSON functions if querying later |
| Casts/counts | `count(*)::int`, other `::` casts | Remove Postgres cast syntax |
| Search | `ILIKE`, locale-aware matching | `ILIKE` unsupported; SQLite `LIKE` is ASCII case-insensitive only and D1 caps `LIKE`/`GLOB` patterns at 50 bytes. The route is currently unused by the UI. |
| Advisory locks | `pg_advisory_xact_lock` | No equivalent; redesign needed |
| Interactive transaction | `BEGIN`/`COMMIT`/`ROLLBACK` in `addLibraryEntry` | D1 rejects transaction control; use atomic `batch()` with precomputed statements, a guarded write, or a Durable Object for read-then-branch logic |
| First-user seeding | Count users inside transaction then seed | Needs a marker/flag inside an atomic batch or a redesigned one-time migration rule; must be tested under concurrent first writes |
| Worker DB access | Python `psycopg` connection, commits/rollbacks | AWS Lambda has no D1 binding; call the authenticated Worker proxy over HTTP; add timeouts/retries. The Cloudflare REST API remains admin-only and should not carry production worker traffic. |
| Migrations | `psql` SQL files | Existing `psql` migrations are not replayable as-is: `ADD COLUMN IF NOT EXISTS`, `ALTER TABLE ... DROP/ADD CONSTRAINT`, and `COMMENT ON` are unsupported in SQLite/D1. Write fresh SQLite DDL or table-rebuild migrations and apply them through D1 migration tooling. |
| SOW Catalog | Separate Neon Postgres with `DISTINCT ON`/casts | Remains on Neon; BFF keeps `pg` and two SQL dialects |

### Transaction-specific note

The current seeding transaction's goal is to let the first post-migration User see all pre-existing ready Songs exactly once, without two concurrent first requests both seeding. In D1, an atomic batch executing statements in order, with a "seeded" marker and a seed statement guarded by the marker's absence, can enforce the same one-time property because SQLite/D1 serializes write transactions per database. It cannot reproduce the current `SELECT count(*)` branching inside an interactive transaction without choosing a different SQL shape. The worker's status transitions are simpler: mark `processing`, perform analysis, then update to `ready`/`failed`; these are separate single-statement writes and do not require an open transaction across the analysis.

## Operational gotchas

### D1/SQLite

- **Single database, single writer.** Queries on one D1 database are processed one at a time through its Durable Object. Fine for this write rate; long queries or heavy write bursts queue and can return overloaded errors.
- **No explicit transactions.** `batch()` is atomic and runs statements in order; transaction control statements are rejected. Conditional read-then-write flows must be collapsed into guarded SQL or redesigned.
- **Dialect differences.** No `ILIKE`, `timestamptz`, `jsonb` type, `DISTINCT ON`, `::` casts, or advisory locks. `LIKE` pattern limit is 50 bytes in D1; Unicode case folding is not Postgres `ILIKE`.
- **REST API rate limit.** 1,200 requests/5 minutes per token/user; proxy Worker needed for production BFF/Lambda traffic.
- **Proxy Worker limits.** Free: 100k requests/day, 10 ms CPU/invocation. Every BFF/Lambda database call that goes through the proxy counts; batching statements into one proxy request reduces request count but still bills all rows read/written.
- **Hard daily caps.** Exceeding D1 Free daily reads/writes or Worker Free daily requests causes errors until 00:00 UTC; no automatic paid overage.
- **Read replicas.** Async; Sessions API required; use `first-primary` or a bookmark when a read must observe a recent write. No benefit to centralized Vercel latency today.
- **Backups.** Time Travel 7 days on Free, 30 days paid; restore is destructive/in-place, not a branch. Export before risky migrations.
- **Worker Python path.** No native D1 binding in AWS Lambda; HTTP proxy adds a network dependency, secret, retry/timeout behavior, and a second runtime to the worker code.
- **Mixed SQL dialects.** If SOW catalog stays on Neon, the BFF maintains both Postgres and SQLite query paths and dependencies (`pg` remains).

### Neon/Postgres

- **Compute-hour cliff.** Queries keep compute active for 5 minutes; traffic spread across timezones can keep it active nearly 24/7. At 100 CU-hours/month on Free, the project suspends until the next billing period; there is no overage billing to keep it serving.
- **Cold starts.** First query after scale-to-zero adds a few hundred milliseconds.
- **Connection limits.** At 0.25 CU, a direct connection endpoint allows roughly 105 application connections. Serverless scale-out can open many pools; use the pooled `-pooler` endpoint. PgBouncer transaction mode does not support session-level state (`SET`, `LISTEN`, session advisory locks); migrations and `pg_dump` should use direct connections.
- **Egress limit.** 5 GB/project/month on Free; exceeding suspends compute until the next billing period.
- **Storage/branching.** 1 GB/project on Free; branches are useful for previews; restore window is 6 hours with 1 GB of change history.
- **Postgres-specific catalog SQL.** `DISTINCT ON` and `::timestamptz` keep Neon in the BFF while the catalog remains on its current database.

### Cross-cutting

- **Playback is database-independent after load.** Do not size either database for audio streaming concurrency.
- **Centralized BFF.** Vercel Hobby runs Functions in a single region; place the database near that region. User timezone does not make queries geographically local.
- **D1 does not remove Neon entirely.** Only IW metadata would move; SOW catalog stays on Neon.
- **Rollback is cheap only if Neon is retained.** Keep the Neon project/data until D1 verification completes; otherwise returning to Postgres means another migration.

## Decision criteria

Choose **Neon Free** when:

- Expected traffic is low or clustered in short time windows, so 100 CU-hours/month is comfortably enough.
- Avoiding a new Worker proxy, new secret/deploy path, and SQLite query rewrites is more valuable than the larger free-tier headroom.
- Postgres transaction semantics and the existing Python `psycopg` worker path are preferred.
- Maintaining one SQL dialect in the BFF is important while the SOW catalog remains on Neon.

Choose **D1 + authenticated Worker proxy** when:

- Hundreds of users spread across timezones are expected, making Neon's 24/7 compute-hour burn and mid-month suspension a realistic risk.
- A predictable **$0 → $5/month** cost ceiling is preferable to Neon's **$0 → ~$10–20/month** usage-based step.
- The one-time work is acceptable: SQLite schema/query translation, redesigning first-user seeding, an HTTP client in the Python worker/reaper, migration tooling, and deploying/authenticating the proxy Worker.
- Accepting a mixed-dialect BFF (SQLite for IW metadata, Postgres for SOW catalog) is acceptable.

## Sources

- Cloudflare D1 limits: https://developers.cloudflare.com/d1/platform/limits/
- Cloudflare D1 pricing: https://developers.cloudflare.com/d1/platform/pricing/
- Cloudflare D1 SQL statements and transactions: https://developers.cloudflare.com/d1/sql-api/sql-statements/
- Cloudflare D1 query best practices and conditional updates: https://developers.cloudflare.com/d1/best-practices/query-d1/
- Cloudflare D1 proxy Worker tutorial: https://developers.cloudflare.com/d1/tutorials/build-an-api-to-access-d1/
- Cloudflare API rate limits: https://developers.cloudflare.com/fundamentals/api/reference/limits/
- Cloudflare Workers pricing and limits: https://developers.cloudflare.com/workers/platform/pricing/
- D1 global read replication: https://developers.cloudflare.com/d1/best-practices/read-replication/
- D1 Time Travel: https://developers.cloudflare.com/d1/reference/time-travel/
- Neon Free plan limits: https://neon.com/faqs/free-plan-limits-and-quotas
- Neon plans and pricing: https://neon.com/docs/introduction/plans
- Neon scale to zero: https://neon.com/docs/introduction/scale-to-zero
- Neon connection latency/cold starts: https://neon.com/docs/connect/connection-latency
- Neon connection pooling: https://neon.com/docs/connect/connection-pooling
- Vercel Function regions: https://vercel.com/docs/functions/configuring-functions/region
