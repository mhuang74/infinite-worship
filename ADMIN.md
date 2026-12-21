# Admin Runbook

Operational tasks that are run by hand (or on a schedule) outside the app's normal upload/import flow.

## Sync Lyrics and Song Sections from SOW

`application/frontend/scripts/sync-sow-lyrics-sections.mjs` refreshes Lyrics and Song Sections for existing **Imported Songs** from the SOW Song Catalog.

### What it does

- Selects existing Imported Songs (`songs.source = 'sow'` and `sow_recording_id IS NOT NULL`).
- Validates SOW's curated `${hash_prefix}/lyrics.lrc` (at least two timestamped lines) and `recordings.sections`, then copies usable LRC bytes into IW R2 at `media/<song_id>.<sha12>.lrc` and updates `songs.lyrics_url` and `songs.sections` when they changed.
- Never touches Audio, Analysis, or Song status. Old LRC objects are never deleted.
- Idempotent: a Song with nothing to change is reported as `UNCHANGED`.
- Unusable or missing SOW sources (missing lyrics, fewer than two timestamped lines, invalid sections, missing/uncurated recording) are reported as `PROBLEM` and leave the Song untouched.

### Prerequisites

- **Node 22** (matching the workflow).
- Install dependencies once in `application/frontend` so the script resolves `pg` and `@aws-sdk/client-s3` from `application/frontend/node_modules`:

```sh
cd application/frontend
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

These are the same IW values used by the Vercel BFF plus the SOW catalog read-only values. `AWS_REGION` and SQS variables are not needed. Only the `SOW_CATALOG_*` SOW variables are sanctioned for this app — never use another app's `SOW_*` variables. See [`infra/README.md`](infra/README.md) (Phase 6, weekly lyrics/sections sync) for provisioning.

Supply credentials in the process environment. `.env.local` is gitignored and must never be committed. On Node ≥ 20.6, load it with:

```sh
node --env-file=.env.local scripts/sync-sow-lyrics-sections.mjs
```

Otherwise export the variables in the shell first.

### Running from `application/frontend`

Dry run all Songs (default, no writes):

```sh
node scripts/sync-sow-lyrics-sections.mjs
```

Apply all Songs:

```sh
node scripts/sync-sow-lyrics-sections.mjs --apply
```

Target one or more Songs with repeatable `--song <song_id>`:

```sh
node scripts/sync-sow-lyrics-sections.mjs --song <song_id>
node scripts/sync-sow-lyrics-sections.mjs --song <song_id> --song <another_song_id> --apply
```

`--song` accepts only Imported SOW Songs; any unrecognized id aborts with exit code 1 before any updates.

Add `--json` to any invocation (e.g. `--apply --json`): stdout becomes one JSON object `{ apply, songs, summary }` and diagnostics go to stderr.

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

`.github/workflows/sync-sow-lyrics-sections.yml` runs `node scripts/sync-sow-lyrics-sections.mjs --apply --json` weekly on Monday at `04:17 UTC` and on `workflow_dispatch`.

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
