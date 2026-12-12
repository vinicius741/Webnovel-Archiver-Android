# Repository Instructions

- Work targets the Kotlin app in `android/`. Build, validation and package rules are in `android/AGENTS.md`; a package's own `AGENTS.md` wins for its files.
- Edit skills in `.agents/skills/` only (`.claude/skills` is a symlink to it).

## Dictated prompts

- The owner often dictates prompts. Treat odd words, casing or extra letters (e.g. "AIA" for "AI") as transcription noise and infer the intended term from context.

## Git

- Stay on the current branch (normally `main`). Do not branch, commit, push or open a PR unless the current message asks for it.
- When committing, stage only task changes. Never overwrite or drop unrelated worktree changes.
- The owner works on two computers, so `main` is often behind. Before building, QA or new work, run `git fetch origin`. If behind with a clean worktree, `git pull --ff-only`. If local changes or diverged commits are in the way, stop and report; do not merge, rebase or stash.

## Emulator and devices

- No phone is connected and none may be touched; the owner's phone updates only through GitHub releases.
- The `webnovel_api36` emulator is pre-approved: build, install and launch there without asking. Check any visible change on it before reporting done or releasing.
- Pass `adb -s <emulator-* serial>` on every device command. If no emulator runs, start it with `scripts/emulator/start_emulator.sh`. If several run and none was chosen, stop and report.
- Use the debug variant on the emulator: its sandbox holds the owner's test library. Never install release or beta there, and never uninstall or clear the debug app. Connected tests use the instrumentation variant for the same reason.
- Publish a beta (prerelease) only when the owner asks for one.
- T3 Device panel claims are exclusive across threads. Before the final reply of any turn that called `device_open`, release it as the `emulator-qa` skill describes.

## Builds

- Threads share this checkout and `android/gradlew` holds a build lock. If it says it is waiting, let it wait; never delete the app build directory while another build may run.
- On `Couldn't transform method node` for an untouched file, rerun once; if it repeats, `--stop` and rebuild with `--rerun-tasks`.
- Install APKs from the Gradle outputs under the app build directory, not the root apk-output mirrors, which can be stale.

## Docs and boundaries

- Put long-form docs in the matching subject folder under `docs/`; add a folder only when none fits.
- Keep the root `README.md` feature list in step with user-facing changes.
- Update the applicable `AGENTS.md` in the same change when build commands, architecture, validation or device workflows change.
- Never expose signing credentials, keystores, `local.properties` or other secrets.
