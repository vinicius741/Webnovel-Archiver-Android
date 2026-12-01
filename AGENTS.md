# Repository Instructions

## Scope

- Active development targets the native Kotlin app under `android/`.
- Follow any more-specific `AGENTS.md` found below this directory. Instructions closest to the files being changed take precedence.
- Product architecture, package map, build/validation commands, and emulator workflows live in `android/AGENTS.md`.
- Repo agent skills live under `.agents/skills/` (`build-and-install-apk`, `dev-launch-screen`, `emulator-qa`, `emulator-recovery`, `multi-model-review`, `perf-suite`, `restore-library-backup`, `typesafe-ai`). `.claude/skills` is a symlink to the same folder, so Claude Code and Codex load the same skills. Prefer those skills over re-deriving build/install/QA/review steps. Edit skills in `.agents/skills/` only.

## Dictated Prompts

- The user frequently dictates prompts through a speech-to-text model, so messages may contain transcription artifacts — misrecognized words, odd casing, or extra letters (e.g. "AI" transcribed as "AIA").
- Treat such glitches as transcription noise, not intentional. When a word, identifier, or name in a prompt doesn't quite parse, infer the most likely intended term from context before acting or asking.

## Git Workflow

- Work in the current branch, normally `main`.
- Do not create or switch branches, commit, push, or open a pull request unless the user explicitly requests that action in the current message.
- When committing, stage only task-related changes. Preserve unrelated worktree changes.
- The owner develops this project on two different computers, so the local checkout is often behind `origin`. Before building, installing, QA, or starting new work, run `git fetch origin` and compare `main` with `origin/main`. If the local branch is behind and the worktree is clean, fast-forward with `git pull --ff-only`. If local changes or diverged commits are in the way, stop and report instead of merging, rebasing, or stashing. A build that Gradle reports as up to date can still be stale relative to `origin`.

## Emulator

- Development and QA run on the `webnovel_api36` Android emulator. No phone is connected; the owner's phone gets new versions through the in-app updater from GitHub releases.
- Using the emulator is pre-approved: build, install, launch, and check changes there without asking. A change that shows on screen should be seen on the emulator before you report it done or release it.
- Use unqualified `adb devices -l` only to discover targets. For every device-targeting ADB operation, resolve a healthy serial whose name starts with `emulator-` and pass it with `adb -s "$EMULATOR_SERIAL" ...`.
- Never run an unqualified device-targeting `adb` command. If no emulator is available, start it with `scripts/emulator/start_emulator.sh` (see the `emulator-recovery` skill). If multiple emulators are running and no serial was explicitly selected, stop and report.

### T3 Device panel sessions

- Every thread shares one emulator, and a `device_open` claim is exclusive until released. Before your final reply in any turn that called `device_open`, release it with `device_close` using the exact `device.id` and `hostId` it returned (`emulator-5554` once booted), then confirm `device_list` shows `open` empty. Never silence `agent-device` output, and stop driving the device on `DEVICE_IN_USE`.
- The full procedure, including stale claims and the idle-timeout backstop, is in the `emulator-qa` skill ("T3 Device panel sessions"). Read it before calling `device_open`.

### Build variant per target

The native app ships as distinct application IDs — each is a separate app with its own isolated data sandbox. Always use the variant that matches the target so you don't install the empty sibling over the user's working app:

- **Simulator / emulator:** always the **debug** variant — `com.vinicius741.webnovelarchiver.nativeapp.debug` (APK: `android/app/build/outputs/apk/debug/app-debug.apk`). This is where the user's in-progress library and test data live; the release variant on the emulator starts empty.
- **Release:** the **release** variant — `com.vinicius741.webnovelarchiver.nativeapp` (APK: `android/app/build/outputs/apk/release/app-release.apk`) — is what GitHub releases publish for the owner's phone.
- **Beta:** the **beta** variant — `com.vinicius741.webnovelarchiver.nativeapp.beta` (APK: `android/app/build/outputs/apk/beta/app-beta.apk`) — is a separate app beside the stable one, with its own name, icon, and library, published as a GitHub prerelease only when the user asks for a beta. Its track is described in `docs/release/build-and-publish.md#beta-track`.
- **Instrumentation tests:** use the **instrumentation** variant — `com.vinicius741.webnovelarchiver.nativeapp.instrumentation` — so connected tests do not read, clear, or overwrite the debug library sandbox.

## Build and Validation

- The Gradle wrapper lives under `android/` (no root wrapper). Run builds from the repo root as `android/gradlew -p android :app:...`.
- `android/gradlew` serializes builds per checkout with `flock` (a project edit in the wrapper script; keep it when regenerating the wrapper). Threads share this checkout, and two concurrent compiles into `android/app/build` corrupt Kotlin's outputs (`Back-end (JVM) Internal error: Couldn't transform method node` on an untouched file). If it prints that it is waiting, let it wait. Do not delete `android/app/build` while another build may be running; to recover from that error, rerun once and only then `--stop` and rebuild with `--rerun-tasks`.
- Install APKs from the raw Gradle outputs under `android/app/build/outputs/apk/`, not the repo-root `apk-output/` mirrors (convenience copies from post-build tasks, potentially stale).
- `.github/workflows/android-release.yml` is a manually triggered release workflow for `main`. It runs the quality gate, signs using Actions secrets, and publishes the APK to GitHub Releases. See `README.md` for signing setup. Local validation remains required; see `android/AGENTS.md` for per-change command selection, the per-change gate (`:app:lintKotlin :app:ci`), and the release gate (`:app:lintKotlin :app:releaseCheck`).

## Documentation

- Long-form documentation lives under `docs/`, grouped by subject — one folder per topic (e.g. `docs/cloudflare/`, `docs/tts/`, `docs/architecture/`).
- When adding a document, place it in the folder for its subject. Create a new subject folder only if no existing folder covers the topic; otherwise reuse the existing one.
- Keep `docs/README.md` current: it is the index of subjects and the documents each folder contains. Update it in the same change whenever documents are added, moved, or removed.
- Keep the root `README.md` product overview and package map aligned with user-facing features and the modular layout under `android/app/src/main/java/`. Update it in the same change when those shift.

## Repository Boundaries

- Do not expose signing credentials, keystores, `local.properties`, or other secrets.
- Do not overwrite or remove unrelated user changes.
- Keep instructions current: update the applicable `AGENTS.md` in the same change when build commands, architecture, validation requirements, or device workflows change.
