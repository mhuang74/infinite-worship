# Vercel QA preview: point `qa-infinite-worship.michaelhuang.xyz` at a feature branch

Project: `infinite-worship` in scope `mhuang74s-projects` (project ID
`prj_nC79v8e5QJU5Yn2d9tNiyKnf5FKb`, root directory `application/frontend`).
The QA hostname is a project alias; its origin is already in the R2 CORS
allowlist (`infra/terraform.ci.tfvars`).

## Steps

1. Push the feature branch. Vercel's Git integration creates a Preview
   Deployment automatically on push (opening a PR is optional):

   ```bash
   git push -u origin <feature-branch>
   ```

2. Wait for the preview deployment to reach **Ready** and capture its URL:

   ```bash
   vercel ls infinite-worship          # latest Preview row first
   vercel inspect <preview-deployment-url>   # status Ready, target preview
   ```

   A branch alias also exists:
   `https://infinite-worship-git-<branch-slug>-<hash>-mhuang74s-projects.vercel.app`
   (`vercel inspect` resolves it to the same deployment).

   If a rebuild is needed (existing deployment, e.g. the push did not
   trigger one):

   ```bash
   vercel redeploy <preview-deployment-url> --target preview
   ```

   Use the new deployment URL printed by `redeploy`.

3. Point the QA hostname at that preview deployment:

   ```bash
   vercel alias set <preview-deployment-url> qa-infinite-worship.michaelhuang.xyz
   ```

4. Verify the assignment:

   ```bash
   vercel inspect qa-infinite-worship.michaelhuang.xyz
   ```

   It must show the intended deployment id/URL, `target preview`, status
   `Ready`.

## Notes

- `vercel alias set` pins the QA hostname to that exact deployment. Re-run
  step 3 after each new preview build of the branch; to switch branches point
  it at the new branch's preview deployment (or the previous deployment to
  restore).
- The Vercel CLI is already installed and logged in as `mhuang74`; use
  `--scope mhuang74s-projects` only if another scope is selected.
- Preview deployments have Vercel Deployment Protection (SSO redirect) —
  expected.
