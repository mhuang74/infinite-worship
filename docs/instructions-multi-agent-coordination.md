# Multi-agent coordination instructions (omp + tmux + worktrees)

Purpose: run a fleet of `omp` agents on ready-for-agent GitHub issues in parallel,
respecting issue dependencies, while keeping every agent observable in tmux and
serializing access to the shared Android device.

This document records the working setup and the pitfalls discovered while
coordinating issues #85–#91.

## 1. Roles and ground rules

- One **coordinator** session (this agent) manages the fleet: it selects issues,
  creates worktrees, launches `omp` in tmux, verifies/merges results, closes
  issues, and computes the next frontier.
- One **worker agent** (`omp`) per issue. Each worker owns exactly one worktree
  and one branch.
- Workers must **not** push, merge, close/edit GitHub issues, or touch other
  worktrees unless the human explicitly asks that specific worker to do so.
- Never use issue numbers below the requested range. For the Android series the
  scope is issues **#85 and above** labelled `ready-for-agent`.
- Keep tmux sessions and worktrees **around for the human to review** (unless
  they ask for cleanup). Do not kill a session the human is attached to.

## 2. Dependency frontier (what can start now?)

Issues use GitHub native dependencies. Check open blockers before launching:

```bash
cd /home/mhuang/Development/infinite-worship
gh issue list --state open --label ready-for-agent --limit 100 \
  --json number,title,assignees \
  --jq '.[] | [.number, .title, ([.assignees[].login]|join(","))] | @tsv' | sort -n

for n in <candidate-numbers>; do
  printf '#%s blocked_by=%s\n' "$n" \
    "$(gh api repos/mhuang74/infinite-worship/issues/$n \
        --jq '.issue_dependencies_summary.blocked_by')"
done
```

Rules:

- Only launch an issue when `blocked_by == 0` (all blockers are closed) and it
  has no assignee.
- If several issues are unblocked, run them in parallel up to the human's
  concurrency limit (3 simultaneous active `omp` agents was allowed).
- After merging/closing an issue, recompute the frontier and launch newly
  unblocked issues.
- If the frontier has fewer unblocked issues than the concurrency limit, do not
  start blocked issues. Wait or ask the human.
- Record dependency edges from the issue body (`Blocked by: #N`) as a fallback
  if the API's `issue_dependencies_summary` is unavailable.

For the Android series, the real start was **#85** (the only root). #85 unblocked
#86 and #88; #86 unblocked #87 and #91; #88 unblocked #89; #87 + #89 unblocked
#90. That is why a 2-task parallel proof first required landing #85, then running
#86 and #88 concurrently.

## 3. Worktree and integration branch layout

Use a dedicated integration worktree and one worktree per issue. Do not work
directly in the human's checkout.

Current convention:

- Integration branch: `android_fleet`
- Integration worktree: `/home/mhuang/.omp/wt/iw-fleet-integration`
- Issue branch: `issue-<n>-<slug>`
- Issue worktree: `/home/mhuang/.omp/wt/iw-issue-<n>`

Create the integration branch once from the current Android spec base (the
`android_app_fourier_visualization` branch contains `specs/android_app_fourier_visualization_v3.md`):

```bash
cd /home/mhuang/Development/infinite-worship
git worktree add /home/mhuang/.omp/wt/iw-fleet-integration \
  -b android_fleet android_app_fourier_visualization
```

For each issue, branch from the **current integration branch** so the worker sees
all already-merged prerequisites:

```bash
cd /home/mhuang/Development/infinite-worship
git worktree add -b issue-<n>-<slug> \
  /home/mhuang/.omp/wt/iw-issue-<n> android_fleet
```

Important:

- Never edit the other worktrees. Each worker is confined to its own path.
- The human's main checkout may have unrelated untracked files; leave them alone.
- Worktrees based on old commits will need a merge or rebase later; that is
  normal. Merge conflicts (e.g. two issues touching `MainActivity.kt` or
  `PlaybackService.kt`) are resolved by the coordinator in the integration
  worktree after verifying each branch.

## 4. Launching an omp agent in tmux

### Why interactive TUI, not `omp -p`

- `omp -p` (print mode) only emits `Working...` until it exits; it is poor for
  live observation.
- An interactive `omp` inside tmux shows tool calls, thinking, and device output
  live, and stays open after completion so the human can attach and read it.
- omp's config has `plan.defaultOnStartup: true`. A plain interactive `omp`
  enters **Plan mode** and will not modify files until a plan is approved. Use
  `--plan-yolo --plan-yolo-into <model> --auto-approve` for autonomous workers:
  omp starts in read-only plan mode, automatically approves the plan on the
  model's first resolve call, then switches to implementation. This is the
  required way to satisfy "plans must be approved before implementation starts"
  without blocking on manual input.
- If the human wants to approve plans manually, omit `--plan-yolo` and let them
  approve in the attached tmux pane.

Example launch (worker #90):

```bash
cat > /tmp/iw-fleet/prompt-90.md <<'EOF'
...issue-specific instructions + device-lock instructions...
EOF

cat > /tmp/iw-fleet/run-ticket-tui.sh <<'EOF'
#!/usr/bin/env bash
set -uo pipefail
n="$1"; wt="$2"
prompt="/tmp/iw-fleet/prompt-${n}.md"
cd "$wt" || exit 1
exec omp --auto-approve --plan-yolo \
  --plan-yolo-into ollama-cloud/deepseek-v4.1-flash:1214 \
  --cwd "$wt" "$(cat "$prompt")"
EOF
chmod +x /tmp/iw-fleet/run-ticket-tui.sh

tmux new-session -d -s 90 -n 90 -c /home/mhuang/.omp/wt/iw-issue-90
tmux pipe-pane -t 90 -o 'cat >> /tmp/iw-fleet/issue-90.tui.log'
tmux send-keys -t 90 \
  'bash /tmp/iw-fleet/run-ticket-tui.sh 90 /home/mhuang/.omp/wt/iw-issue-90' C-m
```

Key points:

- **Name the tmux session with the ticket number** (`86`, `87`, `88`, `89`,
  `90`, `91`, ...) so the human can attach with `tmux attach -t 86`.
- Use `pipe-pane` for logging to `/tmp/iw-fleet/issue-<n>.tui.log`. Do **not**
  pipe `omp` through `tee` in the command line if you want the TUI to render
  normally.
- Keep logs/prompts under `/tmp/iw-fleet/`, never in the repo worktree.
- The model in the example matches the local config. If `config.yml` changes,
  use the current default model or let omp use its configured default.
- Check the session after launch: `tmux ls | grep '^(86|90):'`,
  `tmux capture-pane -pt 90 | grep -v '^$' | tail -20`.

### Worker prompt checklist

Every worker prompt should tell the worker to:

1. Work only in its assigned worktree/branch; do not push, merge, close/edit
   issues, or modify other worktrees.
2. Read `gh issue view <n> --comments`, `AGENTS.md`, the relevant spec
   (`specs/android_app_fourier_visualization_v3.md`), and the authoritative web
   sources / read-only OpenDesign files (`/home/mhuang/tmp/fourier-epicycles/`).
3. Read already-merged prerequisite code in the worktree and reuse it.
4. Implement **only** this issue's acceptance criteria.
5. Run the verification commands (`cd delivery/android && ./gradlew
   testDebugUnitTest assembleDebug`) and the issue's device check if required.
6. Follow the shared device lock instructions below.
7. Commit implementation files on the branch with a message referencing `#<n>`,
   leave the worktree clean, and report a concise checklist in the final reply.

## 5. Shared Android device lock (critical)

The MatePad (`FWCYD21C09200145`) is a single shared device. All agents use the
same package `org.infiniteworship.android`, so concurrent installs overwrite each
other's APK, force-stop each other's app, and corrupt `dumpsys gfxinfo`/logcat
measurements. A lock is mandatory.

Lock file: `/tmp/iw-android-device.lock`

Create helper (or recreate after reboot):

```bash
cat > /tmp/iw-fleet/device-lock.sh <<'EOF'
#!/usr/bin/env bash
# Serialize access to the shared MatePad (FWCYD21C09200145).
# Usage: /tmp/iw-fleet/device-lock.sh bash -c '<entire adb test sequence>'
exec flock /tmp/iw-android-device.lock "$@"
EOF
chmod +x /tmp/iw-fleet/device-lock.sh
```

Rules for every worker:

- Wrap the **entire device test sequence** (install, launch, taps, dumpsys,
  screenshots, screenrecord, logcat) in one lock acquisition. This includes
  Gradle tasks that touch the device, such as `./gradlew installDebug` and
  `connectedAndroidTest`, not just direct `adb` calls. Do not lock each `adb`
  call separately, and never run adb or device-touching Gradle tasks outside
  the lock:

```bash
flock /tmp/iw-android-device.lock bash -c '
  adb -s FWCYD21C09200145 install -r app/build/outputs/apk/debug/app-debug.apk
  adb -s FWCYD21C09200145 shell am force-stop org.infiniteworship.android
  adb -s FWCYD21C09200145 shell am start -n org.infiniteworship.android/.MainActivity
  # ... taps, waits, dumpsys, screenshots, logcat ...
'
# OR
/tmp/iw-fleet/device-lock.sh bash -c '...same all-in-one script...'
```

- Hold the lock only for the duration of the device test, then release it so
  other agents can test.
- If another agent is suspected of using the device without the lock, message
  that worker via tmux (`tmux send-keys -t <n> ... C-m`) and tell them to stop
  and use the lock.
- Prefer `flock --timeout`/`-w` if you want to fail fast rather than wait.
- Do not use the device at all if your issue does not require a device check.
- Leave device state clean afterward (online, app installed/playable as the
  issue requires, temporary `/tmp` captures removed).

Put this lock instruction in every prompt that mentions the device. It was added
to the prompts for #90/#91 only after they collided; future prompts must include
it from the start.

## 6. Monitoring and nudging running workers

Useful commands:

```bash
tmux ls
tmux capture-pane -pt 90 | grep -v '^$' | tail -20
# Inspect worker files/commits:
cd /home/mhuang/.omp/wt/iw-issue-90 && git status --short && git log --oneline -2
# Inspect recent tool calls from the omp session JSONL:
ls -t ~/.omp/agent/sessions/-.omp-wt-iw-issue-90/*.jsonl | head -1
```

Session directory naming: `~/.omp/agent/sessions/-.omp-wt-iw-issue-<n>/` for
worktree `/home/mhuang/.omp/wt/iw-issue-<n>`. The newest `.jsonl` has messages
and tool calls; `__advisor.jsonl` is advisory commentary.

### Plan-mode over-exploration

Workers with `--plan-yolo` sometimes spend a long time in read-only plan mode or
keep re-reading specs/tests after implementation. Observed symptoms:

- pane stays in Plan mode / title about "Plan mode conflict";
- many minutes of `bash`/read commands with no new files;
- after committing, worker keeps doing parity review without finishing.

Nudge the worker deliberately:

```bash
# Stop the current turn (keeps session/files)
tmux send-keys -t <n> Escape
sleep 2
# Tell it to propose/implement or finalize
tmux send-keys -t <n> \
  "You have enough context. Submit your plan via propose now (plan-yolo auto-approves), then implement, test, commit, and finish." \
  C-m
```

For workers already implementing:

```bash
tmux send-keys -t <n> Escape
tmux send-keys -t <n> \
  "Stop further exploration. Run ./gradlew testDebugUnitTest assembleDebug, commit all changes with a message referencing #<n>, ensure the worktree is clean, and report your final summary." \
  C-m
```

Check that the session actually switched to implementation (files appear, pane
shows "Plan approved" / editing). Do not assume `--plan-yolo` has finished until
you see implementation activity or the plan approval message.

If the human is attached to a tmux session, avoid sending disruptive keys
(capture-pane is read-only and safe). Check `tmux ls` for `(attached)`.

## 7. Verifying, merging, and closing completed issues

When a worker reports completion:

1. Check worktree clean and commits exist:
   ```bash
   cd /home/mhuang/.omp/wt/iw-issue-<n>
   git status --short
   git log --oneline -3
   ```
2. Re-run the issue's verification in the issue worktree (or at least in the
   integration worktree after merge):
   ```bash
   cd delivery/android
   ./gradlew --offline testDebugUnitTest assembleDebug
   ```
3. Merge into the integration branch:
   ```bash
   cd /home/mhuang/.omp/wt/iw-fleet-integration
   git status --short   # must be clean
   # fast-forward when the issue branch is a linear descendant:
   git merge --ff-only issue-<n>-<slug>
   # otherwise use a merge commit (parallel branches have diverged):
   git merge --no-ff issue-<n>-<slug> -m "Merge #<n>: <title>"
   ```
   Resolve any conflicts in the integration worktree; re-run the full Android
   test/build suite after merging.
4. Comment on the GitHub issue with the branch, commit SHA(s), verification
   results, and that it was merged into `android_fleet`; then close it so
   dependents unblock:
   ```bash
   gh issue comment <n> --body "Implemented in ... Closing to unblock #..."
   gh issue close <n>
   ```
   (Only do this after the merge/test verification. Workers were told not to
   close issues themselves.)
5. Recompute the frontier and launch newly unblocked issues (section 2).
6. Keep the issue worktree/branch and tmux session around for review; clean up
   only when the human asks or via the repo's cleanup-worktrees script.

## 8. Android-specific notes

- Android project root: `delivery/android/`; env `ANDROID_HOME=/home/mhuang/bin/android-sdk`;
  JDK 17; Gradle wrapper 8.10.2 is committed by #85. If bootstrapping from a bare
  checkout, the v3 plan documents downloading Gradle 8.10.2 and generating the
  wrapper; `gradlew` from `/home/mhuang/Development/stream_of_worship/delivery/android/`
  was the bootstrap source.
- Seed assets are committed under `delivery/android/app/src/main/assets/seed/`
  (`audio.mp3`, `analysis.json`, `lyrics.lrc`, `song.json`); the root `.gitignore`
  unignores `audio.mp3` there. The audio SHA-256 equals the content hash
  `3e495368...`; `analysis.json` has 499 segments; no `assets/fonts/` (v3 has no
  bundled fonts).
- `specs/android_app_fourier_visualization_v3.md` is the authoritative
  implementation plan; `specs/android_app_fourier_visualization.md` / v2 are
  older plans and should not override v3.
- Web anchors: `delivery/webapp/src/lib/{audio,hotLoop,lrc,sections,player}.ts`
  for playback parity; OpenDesign source is read-only at
  `/home/mhuang/tmp/fourier-epicycles/` (`index.html`, `DESIGN-HANDOFF.md`,
  `DESIGN-MANIFEST.json`).
- Build APK: `delivery/android/app/build/outputs/apk/debug/app-debug.apk`.
- Device serial: `FWCYD21C09200145` (MatePad AGRK-W09, API 29). Always use the
  shared device lock in section 5.

## 9. Quick checklist per task

- [ ] Confirm issue is in scope, `ready-for-agent`, no assignee, `blocked_by=0`.
- [ ] Create worktree/branch from latest `android_fleet`.
- [ ] Write prompt with acceptance criteria, worktree scoping, verification,
      commit rules, and device-lock instructions.
- [ ] Launch interactive `omp` in tmux session named `<issue-number>` with
      `--plan-yolo --auto-approve`; verify session starts.
- [ ] Monitor; nudge if stuck in plan mode/over-review; ensure plan approval
      happened before implementation and files are changing.
- [ ] Verify worker clean commit and tests; merge into `android_fleet`; re-run
      full tests after merge.
- [ ] Comment/close issue; recompute frontier; launch next unblocked agents up
      to concurrency limit.
- [ ] Keep tmux sessions/logs/worktrees for human review; respect user-directed
      pushes/PRs if the human asks a worker directly.
