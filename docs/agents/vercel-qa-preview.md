# Vercel QA preview: branch-linked `qa-infinite-worship.michaelhuang.xyz`

Project: `infinite-worship` in scope `mhuang74s-projects` (project ID
`prj_nC79v8e5QJU5Yn2d9tNiyKnf5FKb`, root directory `application/frontend`).
The QA hostname is a project domain whose `gitBranch` is set to
`lazy_user_creation_and_ui_fixes`; Vercel automatically assigns it to the
latest Preview Deployment created from that branch. Its origin is already in
the R2 CORS allowlist (`infra/terraform.ci.tfvars`).

## Steps

1. Push the linked branch. Vercel's Git integration creates a Preview
   Deployment automatically on push (opening a PR is optional):

   ```bash
   git push -u origin lazy_user_creation_and_ui_fixes
   ```

2. Wait for the preview deployment to reach **Ready** and capture its URL:

   ```bash
   vercel ls infinite-worship          # latest Preview row first
   vercel inspect <preview-deployment-url>   # status Ready, target preview
   ```

   If a rebuild is needed (existing deployment, e.g. the push did not
   trigger one):

   ```bash
   vercel redeploy <preview-deployment-url> --target preview
   ```

3. Verify QA follows that deployment automatically:

   ```bash
   vercel inspect qa-infinite-worship.michaelhuang.xyz
   ```

   It must show the same deployment id/URL as step 2, `target preview`,
   status `Ready`.

## Changing the linked branch

Update the QA project domain's `gitBranch` in the Vercel dashboard
(**Settings → Domains → Edit → Preview → Git Branch**) or via the REST API:

```bash
TOKEN=$(jq -r .token "$HOME/.local/share/com.vercel.cli/auth.json")
curl -sS -X PATCH \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  'https://api.vercel.com/v9/projects/infinite-worship/domains/qa-infinite-worship.michaelhuang.xyz?slug=mhuang74s-projects' \
  --data '{"gitBranch":"<branch-name>"}'
```

## Notes

- Do **not** run `vercel alias set` for routine branch previews. It pins the
  QA hostname to one deployment; branch tracking is configured by the project
  domain's `gitBranch` field.
- Changing `gitBranch` may leave the existing manual alias active until the
  next branch deployment; use `vercel alias set` once only to sync the
  current target if needed.
- The Vercel CLI is already installed and logged in as `mhuang74`; use
  `--scope mhuang74s-projects` only if another scope is selected.
- Preview deployments have Vercel Deployment Protection (SSO redirect) —
  expected.
