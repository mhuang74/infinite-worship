# Move Infinite Worship to streamofworship.com

## Context

The app is served from `https://infinite-worship.michaelhuang.xyz` and its public R2 media from `https://media.michaelhuang.xyz`. Move both to `https://infinite-worship.streamofworship.com` and `https://media.streamofworship.com`, remove the old app and media hostnames after cutover, and accept fresh per-user Libraries on the new app host (no `iw_uid` cookie migration). Existing Songs must keep playing: their stored media URLs are rewritten to the new media host, and the old media custom domain stays attached until that rewrite and verification finish.

## Approach

Order matters: attach the new media host and allow the new app origin in R2 CORS first; then switch app/env configuration; rewrite DB URLs; verify; then detach the old app/media hosts.

### 1. Preflight: Cloudflare zone and CI inputs

The R2 custom domain must be in the same Cloudflare account as the `infinite-worship-media` bucket. Confirm `streamofworship.com` is available in that account; both zones currently use the same Cloudflare nameservers.

Capture the two zone IDs and confirm the Cloudflare API token has R2 Edit, Zone Read, and DNS Edit for both zones (the transition still manages the old custom domain):

```sh
curl -fsS -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" \
  'https://api.cloudflare.com/client/v4/zones?name=streamofworship.com' | jq -r '.result[0].id'
curl -fsS -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" \
  'https://api.cloudflare.com/client/v4/zones?name=michaelhuang.xyz' | jq -r '.result[0].id'
```

Set GitHub secrets (the workflow's existing `TF_VAR_cloudflare_zone_id` uses `CLOUDFLARE_ZONE_ID`; a new legacy secret keeps the old custom domain managed during cutover):

```sh
gh secret set CLOUDFLARE_ZONE_ID --body "$STREAMOFWORSHIP_ZONE_ID"
gh secret set LEGACY_CLOUDFLARE_ZONE_ID --body "$MICHAELHUANG_ZONE_ID"
```

If the token is zone-scoped, replace `CLOUDFLARE_API_TOKEN` with a token covering both zones. Update any local git-ignored Terraform inputs (`infra/terraform.tfvars` / `infra/secrets.env`) to the same two zone IDs.

Confirm `infinite-worship.streamofworship.com` and `media.streamofworship.com` have no existing DNS records (`dig +short <host>`). If either exists, stop and resolve the collision before applying.

### 2. Transition deploy: add new media host and app CORS while keeping old media live

Apply these edits together:

- `infra/variables.tf`: add optional cutover variables with empty defaults:
  - `legacy_media_domain` (`string`, default `""`)
  - `legacy_cloudflare_zone_id` (`string`, default `""`)
  Keep `media_domain` and `cloudflare_zone_id` as the canonical/new values.
- `infra/r2.tf`: keep the existing `cloudflare_r2_custom_domain.media_custom_domain` resource for the new `var.media_domain`; add a second resource:
  ```hcl
  resource "cloudflare_r2_custom_domain" "legacy_media_custom_domain" {
    count       = var.legacy_media_domain == "" ? 0 : 1
    account_id  = var.cloudflare_account_id
    bucket_name = cloudflare_r2_bucket.media.name
    domain      = var.legacy_media_domain
    zone_id     = var.legacy_cloudflare_zone_id
    enabled     = true
    min_tls     = "1.2"
  }

  moved {
    from = cloudflare_r2_custom_domain.media_custom_domain
    to   = cloudflare_r2_custom_domain.legacy_media_custom_domain[0]
  }
  ```
  The `moved` block claims the existing old-domain resource as `legacy_media_custom_domain[0]`, so the transition plan creates the new custom domain without destroying the old one.
- `infra/terraform.ci.tfvars`:
  - `media_domain = "media.streamofworship.com"`
  - add `legacy_media_domain = "media.michaelhuang.xyz"`
  - add `"https://infinite-worship.streamofworship.com"` to `cors_allowed_origins`, retaining the old production origin, QA origin, Vercel origin, and localhost origins during cutover.
- `.github/workflows/deploy.yml`: add
  `TF_VAR_legacy_cloudflare_zone_id: ${{ secrets.LEGACY_CLOUDFLARE_ZONE_ID }}`
  beside `TF_VAR_cloudflare_zone_id`.
- Add `infra/sql/migrations/0005_rebase_media_urls.sql` (manual, idempotent, applied in step 4):
  ```sql
  -- Rebase stored R2 public URLs from the old media host to the new one.
  -- Apply after media.streamofworship.com serves the bucket and before
  -- detaching media.michaelhuang.xyz. Additive/idempotent: safe to re-run.
  UPDATE songs
  SET audio_url    = replace(audio_url,    'https://media.michaelhuang.xyz/', 'https://media.streamofworship.com/'),
      analysis_url = replace(analysis_url, 'https://media.michaelhuang.xyz/', 'https://media.streamofworship.com/'),
      lyrics_url   = replace(lyrics_url,   'https://media.michaelhuang.xyz/', 'https://media.streamofworship.com/')
  WHERE audio_url    LIKE 'https://media.michaelhuang.xyz/%'
     OR analysis_url LIKE 'https://media.michaelhuang.xyz/%'
     OR lyrics_url   LIKE 'https://media.michaelhuang.xyz/%';
  ```

Before pushing, run `cd infra && terraform validate`. With credentials available, run `terraform plan` and confirm it moves the old domain to the legacy resource and creates the new domain; if it plans to destroy/replace the old custom domain, stop before applying. Pushing to `main` triggers `.github/workflows/deploy.yml`, which applies the transition config and updates the Lambda `MEDIA_BASE_URL` to `https://media.streamofworship.com`. Wait for the workflow to succeed and for the new media host to become live.

### 3. Switch app media base and attach the new app domain

After `media.streamofworship.com` serves the bucket:

- Update Vercel project `infinite-worship` environment `R2_PUBLIC_BASE` for both Production and Preview to `https://media.streamofworship.com`:
  ```sh
  vercel env update R2_PUBLIC_BASE production --project infinite-worship --value 'https://media.streamofworship.com' --yes
  vercel env update R2_PUBLIC_BASE preview --project infinite-worship --value 'https://media.streamofworship.com' --yes
  ```
  Redeploy production so the BFF/import paths pick up the new value, e.g. `vercel redeploy infinite-worship.vercel.app --target production`.
- Update the weekly sync's GitHub secret:
  `gh secret set R2_PUBLIC_BASE --body 'https://media.streamofworship.com'`.
- In Vercel project `infinite-worship` → Settings → Domains, add `infinite-worship.streamofworship.com` and assign it to Production.
- In Cloudflare zone `streamofworship.com`, add a **DNS-only** CNAME for `infinite-worship` pointing to the target Vercel displays for this domain (the existing project target is `c62f2f37142fa90f.vercel-dns-017.com`; use the value shown by Vercel if it differs). Do not proxy through Cloudflare.
- Wait until Vercel reports the domain valid and `https://infinite-worship.streamofworship.com` serves the app with a valid certificate. Do not remove the old app domain yet.

### 4. Rewrite stored URLs and verify the new host end to end

With the database connection from the IW environment:

```sh
psql "$DATABASE_URL" -f infra/sql/migrations/0005_rebase_media_urls.sql
```

Verify every stored URL moved and the new media host serves with the new app origin allowed by CORS:

- Query `SELECT count(*) FROM songs WHERE audio_url LIKE 'https://media.michaelhuang.xyz/%' OR analysis_url LIKE 'https://media.michaelhuang.xyz/%' OR lyrics_url LIKE 'https://media.michaelhuang.xyz/%'` → `0`.
- Pick a ready Song's `audio_url` and `analysis_url`, request both from `https://media.streamofworship.com` with `Origin: https://infinite-worship.streamofworship.com`, and confirm HTTP 200 plus `access-control-allow-origin: https://infinite-worship.streamofworship.com`.
- Confirm the deployed Lambda env with `aws lambda get-function-configuration --function-name infinite-worship-worker --query 'Environment.Variables.MEDIA_BASE_URL' --output text` → `https://media.streamofworship.com`.
- Open the new app domain in a browser: upload a distinct real-music clip (e.g. a 90-second cut of `music/bruno.mp3`), wait for analysis to reach `ready`, confirm its `audio_url`/`analysis_url` use `https://media.streamofworship.com`, and play it. Use the new app origin for this test; a fresh `iw_uid` cookie is expected.

### 5. Final cutover: remove old app domain and detach old media host

After step 4 passes:

- In Vercel project `infinite-worship` → Settings → Domains, remove `infinite-worship.michaelhuang.xyz`.
- Delete the `infinite-worship` DNS record from the `michaelhuang.xyz` Cloudflare zone.
- Remove the cutover-only Terraform wiring:
  - `infra/r2.tf`: delete `legacy_media_custom_domain` and the `moved` block.
  - `infra/variables.tf`: delete `legacy_media_domain` and `legacy_cloudflare_zone_id`.
  - `infra/terraform.ci.tfvars`: delete `legacy_media_domain`; remove `"https://infinite-worship.michaelhuang.xyz"` from `cors_allowed_origins` (keep `https://infinite-worship.streamofworship.com`, `https://infinite-worship.vercel.app`, QA, and localhost).
  - `.github/workflows/deploy.yml`: delete `TF_VAR_legacy_cloudflare_zone_id`.
  - `AGENTS.md` SOW gotcha: note the explicit exception that the IW app host and R2 media custom domain live in the `streamofworship.com` Cloudflare zone by owner decision; SOW credentials, buckets, and databases remain forbidden.
- Run `cd infra && terraform validate`, push to `main`, and wait for the deploy workflow to detach `media.michaelhuang.xyz` and update CORS.
- Delete the now-unused GitHub secret: `gh secret delete LEGACY_CLOUDFLARE_ZONE_ID`. Keep `CLOUDFLARE_ZONE_ID` pointing at the `streamofworship.com` zone.

## Critical files & anchors

- `infra/r2.tf` — `cloudflare_r2_custom_domain.media_custom_domain`; add/remove the legacy custom domain and `moved` block here.
- `infra/terraform.ci.tfvars` — `media_domain` and `cors_allowed_origins`; the only non-secret production routing config changed in git.
- `infra/variables.tf` — `media_domain`, `cloudflare_zone_id`, and cutover-only legacy variables.
- `.github/workflows/deploy.yml` — Terraform apply env wiring for both zone IDs during transition.
- `infra/sql/migrations/0005_rebase_media_urls.sql` — rewrites historical `songs.audio_url` / `analysis_url` / `lyrics_url` values; required because playback reads stored URLs, not `R2_PUBLIC_BASE`.

## Verification

1. Transition workflow succeeds and Terraform does not destroy the old R2 custom domain.
2. `curl -fsSI https://media.streamofworship.com/<existing-analysis-key>` returns 200 before DB migration.
3. DB old-host counts are zero after migration; new-host URLs return 200 with exact CORS header for `https://infinite-worship.streamofworship.com`.
4. Lambda `MEDIA_BASE_URL` equals `https://media.streamofworship.com`.
5. New app domain: page loads, a fresh user gets a new `iw_uid`, an upload completes through presign/PUT/analysis and plays with new-host media URLs.
6. After final apply: old app host is removed from Vercel/DNS, old media host no longer serves, new app and media still work, and `rg -n "infinite-worship\\.michaelhuang\\.xyz|media\\.michaelhuang\\.xyz" infra .github AGENTS.md` shows only the migration script's intentional replacement literals/historical docs.

## Assumptions & contingencies

- `streamofworship.com` is in the same Cloudflare account as the `infinite-worship-media` bucket. If it is not, stop: R2 custom domains cannot attach a zone from another Cloudflare account; do not attach `media.streamofworship.com` and report the account mismatch.
- If Vercel shows a different DNS target for `infinite-worship.streamofworship.com`, use that target; do not hardcode the existing project target.
- If a new upload cannot be run against production during cutover, the minimum acceptance evidence is the CORS/media checks plus the deployed Lambda env check; all other steps are still required.
