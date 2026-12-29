# Admin Runbook

Operational tasks that are run by hand (or on a schedule) outside the app's normal upload/import flow.

## Sync Lyrics and Song Sections from SOW

`ops/scripts/sync-sow-lyrics-sections.mjs` refreshes Lyrics and Song Sections for existing **Imported Songs** from the SOW Song Catalog.

### What it does

- Selects existing Imported Songs (`songs.source = 'sow'` and `sow_recording_id IS NOT NULL`).
- Ignores `recordings.lrc_status`: any existing, valid `${hash_prefix}/lyrics.lrc` from a published/review recording is copied/updated, even when `lrc_status` is not `completed`. (Catalog/import pickers are unchanged and still require `lrc_status = 'completed'`.)
- Validates SOW's `${hash_prefix}/lyrics.lrc` (at least two timestamped lines) and `recordings.sections`, then copies usable LRC bytes into IW R2 at `media/<song_id>.<sha12>.lrc` and updates `songs.lyrics_url` and `songs.sections` when they changed.
- Never touches Audio, Analysis, or Song status. Old LRC objects are never deleted.
- Idempotent: a Song with nothing to change is reported as `UNCHANGED`.
- Unusable or missing SOW sources (missing lyrics, fewer than two timestamped lines, invalid sections, no published/review non-deleted recording) are reported as `PROBLEM` and leave the Song untouched.

### Prerequisites

- **Node 22** (matching the workflow).
- Install dependencies once in `ops/scripts` so the script resolves `pg`, `@aws-sdk/client-s3`, and `typescript` from `ops/scripts/node_modules`:

```sh
cd ops/scripts
npm ci
```

### Environment variables

| Variable | Value |
| --- | --- |
| `DATABASE_URL` | Infinite Worship Neon URI |
| `R2_ENDPOINT` **or** `R2_ACCOUNT_ID` | IW R2 endpoint or account id — set exactly one |
| `R2_BUCKET` | IW media bucket (`infinite-worship-media`) |
| `R2_ACCESS_KEY_ID` | IW R2 access key with read/write access to the IW bucket |
| `R2_SECRET_ACCESS_KEY` | IW R2 secret with read/write access to the IW bucket |
| `R2_PUBLIC_BASE` | IW public media base URL |
| `SOW_CATALOG_DATABASE_URL` | SOW catalog read-only Neon role |
| `SOW_CATALOG_R2_ENDPOINT_URL` | SOW catalog read-only R2 endpoint |
| `SOW_CATALOG_R2_BUCKET` | SOW catalog bucket |
| `SOW_CATALOG_R2_ACCESS_KEY_ID` | SOW catalog read-only access key |
| `SOW_CATALOG_R2_SECRET_ACCESS_KEY` | SOW catalog read-only secret |

These are the same IW values used by the Vercel BFF plus the SOW catalog read-only values. `AWS_REGION` and SQS variables are not needed. Only the `SOW_CATALOG_*` SOW variables are sanctioned for this app — never use another app's `SOW_*` variables. See [`ops/infra/README.md`](ops/infra/README.md) (Phase 6, weekly lyrics/sections sync) for provisioning.

Supply credentials in the process environment. For repeatable local runs, create `delivery/webapp/.env.local` (it is gitignored — never commit it; `chmod 600` is recommended) with one `KEY=value` line per variable from the table above:

```sh
# delivery/webapp/.env.local (placeholders — fill with real values)
DATABASE_URL=postgresql://…
R2_ACCOUNT_ID=…
R2_BUCKET=infinite-worship-media
R2_ACCESS_KEY_ID=…
R2_SECRET_ACCESS_KEY=…
R2_PUBLIC_BASE=https://media.yourdomain.com
SOW_CATALOG_DATABASE_URL=postgresql://…
SOW_CATALOG_R2_ENDPOINT_URL=https://…
SOW_CATALOG_R2_BUCKET=…
SOW_CATALOG_R2_ACCESS_KEY_ID=…
SOW_CATALOG_R2_SECRET_ACCESS_KEY=…
```

Use the IW values from the main checkout's `delivery/webapp/.env.local` (or the Vercel BFF environment) and the SOW catalog read-only values from your shell profile (`~/.zshrc` exports) or the GitHub Actions secrets. Set `R2_ENDPOINT` instead of `R2_ACCOUNT_ID` if that is what your IW environment uses — never both.

On Node ≥ 20.6, load `.env.local` with `--env-file`:

```sh
node --env-file=delivery/webapp/.env.local ops/scripts/sync-sow-lyrics-sections.mjs
```

Otherwise export the same variables in the shell first.

### Running from the repository root

Every command below can be prefixed with `node --env-file=delivery/webapp/.env.local` to use `delivery/webapp/.env.local` (e.g. `node --env-file=delivery/webapp/.env.local ops/scripts/sync-sow-lyrics-sections.mjs --apply`).

Dry run all Songs (default, no writes):

```sh
node ops/scripts/sync-sow-lyrics-sections.mjs
```

Apply all Songs:

```sh
node ops/scripts/sync-sow-lyrics-sections.mjs --apply
```

Target one or more Songs with repeatable `--song <song_id>`:

```sh
node ops/scripts/sync-sow-lyrics-sections.mjs --song <song_id>
node ops/scripts/sync-sow-lyrics-sections.mjs --song <song_id> --song <another_song_id> --apply
```

`--song` accepts only Imported SOW Songs; any unrecognized id aborts with exit code 1 before any updates.

Add `--json` to any invocation (e.g. `--apply --json`): stdout becomes one JSON object `{ apply, songs, summary }` and diagnostics go to stderr.

Each entry in `songs` has the shape `{ song_id, action, lyrics_changed, lyrics_content_changed, sections_changed, lyrics_diff, message }`:

- `lyrics_changed` is URL-based: the desired bytes-derived `lyrics_url` differs from the stored one.
- `lyrics_content_changed` is content-based: `true`/`false` from comparing the previous IW LRC content with the new SOW LRC content (whitespace-insensitive), or `null` when the previous LRC could not be read. It is `false` for `unchanged`/`problem`/`error` entries.
- `lyrics_diff` is a unified diff of the LRC content when `lyrics_content_changed` is `true` (or `(previous LRC unavailable: …)` when the old object read failed), and `null` otherwise. The comparison is whitespace-insensitive: per line, timestamp tags (`[mm:ss.xx]`) are kept verbatim and the remaining text has whitespace runs collapsed to one space and trimmed, so URL-only migrations and whitespace-only edits produce `lyrics_content_changed: false` and `lyrics_diff: null`.
- Whenever `lyrics_diff` is non-null, the CLI also prints a trace block to stderr (both `--json` and human modes, dry-run and apply):

```text
LRC DIFF <song_id>
<unified diff>
```

This keeps the `--json` stdout contract (one JSON object) while surfacing the diff in the GitHub Actions step trace.

Run the dry run first and review `STALE` / `PROBLEM` output before using `--apply`.

### Output and exit codes

Dry-run lines:

```text
STALE <song_id> lyrics=changed|same sections=changed|same
UNCHANGED <song_id>
PROBLEM <song_id> <message>
Summary: stale=… unchanged=… problems=…
```

Apply lines:

```text
UPDATED <song_id> lyrics=changed|same sections=changed|same
UNCHANGED <song_id>
PROBLEM <song_id> <message>
ERROR <song_id> <message>
Summary: updated=… unchanged=… problems=… errors=…
```

Exit code is 1 only for an unrecognized `--song` id or when `--apply` records per-Song errors; exit code 0 otherwise (dry-run problems do not fail the command). Missing required environment variables fail before connecting.

### Scheduled and manual GitHub Actions

`.github/workflows/sync-sow-lyrics-sections.yml` runs `node ops/scripts/sync-sow-lyrics-sections.mjs --apply --json` weekly on Monday at `04:17 UTC` and on `workflow_dispatch`.

Repository secrets required (Settings → Secrets and variables → Actions):

- `DATABASE_URL`
- `R2_ENDPOINT` or `R2_ACCOUNT_ID` (set one)
- `R2_BUCKET`
- `R2_ACCESS_KEY_ID`
- `R2_SECRET_ACCESS_KEY`
- `R2_PUBLIC_BASE`
- `SOW_CATALOG_DATABASE_URL`
- `SOW_CATALOG_R2_ENDPOINT_URL`
- `SOW_CATALOG_R2_BUCKET`
- `SOW_CATALOG_R2_ACCESS_KEY_ID`
- `SOW_CATALOG_R2_SECRET_ACCESS_KEY`

To run it immediately: GitHub Actions → `sync-sow-lyrics-sections` → **Run workflow**.

The workflow always processes all Songs and has no `--song` input; use the local CLI for a single-Song run or a dry run.
