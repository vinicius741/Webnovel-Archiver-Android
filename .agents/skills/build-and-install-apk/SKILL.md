---
name: build-and-install-apk
description: Builds the native Android debug, release or beta APK for Webnovel-Archiver-Android and optionally installs the debug APK onto the webnovel_api36 emulator; also holds the GitHub release preflight. Use whenever the user asks to build, compile, assemble, package, or make the APK, sign the release build, install/push/replace/deploy the app onto the emulator, rebuild and reinstall, or publish a release or beta. Trigger phrases include "build the APK", "build release APK", "rebuild and replace the app", "deploy to the emulator", "publish a release". The owner's phone updates from GitHub releases, not adb.
---

# Skill: build-and-install-apk

Produce a fresh APK for the native Kotlin app under `android/`, and optionally install the debug one on the emulator. The build is a normal Gradle invocation; the value of this skill is the traps below and the release preflight.

## The build

Build only the requested variant. A local rebuild needs no version bump or GitHub release. For GitHub publication or a failed publication retry, use the release preflight below first.

From the repo root (the wrapper lives under `android/`; there is no root wrapper):

```bash
# Debug (the emulator variant)
android/gradlew -p android :app:assembleDebug -x copyDebugApkToProjectRoot --console=plain

# Release (only when the user asks for a release artifact)
android/gradlew -p android :app:assembleRelease -x copyReleaseApkToProjectRoot --console=plain

# Beta (only when the user asks for the beta)
android/gradlew -p android :app:assembleBeta --console=plain
```

The `-x copy…ApkToProjectRoot` flags skip the convenience copy into `apk-output/` (see Trap 1). `android/gradlew` serializes builds per checkout with `flock`; if it prints that it is waiting for another build, let it wait.

Output APKs (the source of truth — always install from here, not from `apk-output/`):

- Debug:   `android/app/build/outputs/apk/debug/app-debug.apk`
- Release: `android/app/build/outputs/apk/release/app-release.apk`
- Beta:    `android/app/build/outputs/apk/beta/app-beta.apk`

The beta (`com.vinicius741.webnovelarchiver.nativeapp.beta`, "Webnovel Archiver Beta") is a separate app with its own library. Never install it in place of the stable release. Beta publishing uses `.github/workflows/android-beta.yml` from any branch that contains it (GitHub only lists it once it is on `main`); it numbers betas by run number, so it needs no version bump and skips the version steps of the preflight below (still check recent runs and that the branch is pushed). See `docs/release/build-and-publish.md#beta-track`.

Release signing reads `WEBNOVEL_RELEASE_*` keys from `android/local.properties` (or the environment). Never print, cat, or expose those values; `build.gradle` reads them and you never need to handle them directly.

An incremental build takes ~15–30 s, longer from clean.

## GitHub release preflight

The manual workflow is `.github/workflows/android-release.yml`; signing setup is in the root `README.md`. Publishing is separate from a local build or device installation. Do not commit, push, or dispatch a workflow without user authorization for that action. Release rules: `docs/release/build-and-publish.md`.

1. Read `versionName` and `versionCode` from `android/app/build.gradle`. Do not rely on version examples in this skill or an earlier conversation. Keep the literal `versionCode N` / `versionName '…'` lines; the workflows parse them.
2. Inspect remote state before choosing a version or retrying. From the repo root:

   ```bash
   gh run list --workflow android-release.yml --limit 10
   gh release list --limit 10
   git ls-remote --tags origin
   ```

   Inspect a failed run with `gh run view <run-id> --log-failed`. Check an in-progress run with `gh run view <run-id>` rather than launching a duplicate. If remote inspection fails because of authentication or connectivity, report the failure rather than treating the release/tag as absent.
3. For a new published release, choose an unused `versionName` and increase `versionCode` above previous published releases. Each tag is exactly `v<versionName>`. Check the proposed tag explicitly with `git ls-remote --tags origin "refs/tags/$RELEASE_TAG"`. Any matching tag blocks publication, even if no release appears in `gh release list` (a retry of an already-released version fails in seconds with `Release tag already exists`). Do not delete or move an existing tag, overwrite published assets, or generate a replacement signing key to bypass this check.
4. Before an authorized dispatch, verify remote `main` contains the intended changes and version bump. Use a fresh workflow dispatch on `main` for a new commit. GitHub's re-run action uses the old run's commit, so re-running a failed old version will not pick up a later bump. If the same version already has a release, inspect its assets and the previous run before deciding whether anything remains to do. Do not blindly retry a run that may already have published.
5. After an authorized dispatch, report the run ID and status. Claim publication succeeded only after the workflow succeeds and the expected release has `WebnovelArchiver.apk` and `SHA256SUMS.txt`. If it is still running, say so; passing preflight is not proof that the APK was published.

## Trap 1 — the copy tasks can fail after a good build

`build.gradle` registers `copyDebugApkToProjectRoot` and `copyReleaseApkToProjectRoot`, finalized by `assembleDebug`/`assembleRelease`. They copy the APK into `apk-output/` at the repo root. When `apk-output/` holds files owned by another user (it has happened on the shared Linux machine), the copy fails with:

```
Could not set file mode 644 on '.../apk-output/WebnovelArchiver-Test-debug.apk'
```

This fires *after* the APK is built and valid, so the "BUILD FAILED" line is misleading. Skip the copy tasks with `-x` as above; the APKs in `build/outputs/` are usable either way.

## Trap 2 — mixed-ownership build intermediates

If the failure moves *inside* the build, e.g.:

```
Could not set file mode 755 on '.../app/build/intermediates/java_res/release/processReleaseJavaRes/out/META-INF'
```

then `android/app/build/` or `android/build/` contain files owned by another user (check with `find android/app/build -not -user "$(whoami)" | head`). These are disposable intermediates, but other threads share this checkout: first make sure no other build is running (`pgrep -af gradle`; the `flock` wrapper prints a waiting line when one is). Only then:

```bash
rm -rf android/app/build android/build
android/gradlew -p android :app:assembleDebug -x copyDebugApkToProjectRoot --console=plain
```

For the Kotlin `Back-end (JVM) Internal error: Couldn't transform method node` error, follow root `AGENTS.md` (rerun once, then `--stop` and rebuild with `--rerun-tasks`) instead of deleting the build directory.

## Trap 3 — stale APK in the build dir

Check the output APK timestamp before trusting it:

```bash
ls -l android/app/build/outputs/apk/debug/app-debug.apk
```

If it is older than your latest assemble run, a failed downstream task left an old APK in place. A successful assemble always rewrites it.

## Installing onto the emulator

The target is the `webnovel_api36` emulator; no phone is connected (the owner's phone updates from GitHub releases through the in-app updater). Installing on the emulator needs no permission. Resolve the serial and pass it to every device-targeting command:

```bash
adb devices -l   # discovery only — the one unqualified adb call allowed
EMULATOR_SERIAL=emulator-5554   # the row starting with emulator- in state "device"
```

If no emulator is listed, run `scripts/emulator/start_emulator.sh`; if it won't start, use the `emulator-recovery` skill rather than substituting another device. Do not use Gradle's `installDebug` task: it does not carry the selected serial.

### Replace install (preserve app data)

Application IDs:
- Debug:   `com.vinicius741.webnovelarchiver.nativeapp.debug` — the one to install on the emulator; the owner's test library lives in it.
- Release: `com.vinicius741.webnovelarchiver.nativeapp` — published through GitHub releases; starts empty on the emulator.
- Legacy RN app: `com.vinicius741.webnovelarchiver` (reference-only; don't install)

```bash
adb -s "$EMULATOR_SERIAL" install -r android/app/build/outputs/apk/debug/app-debug.apk
```

`-r` = reinstall, keep data. On `INSTALL_FAILED_UPDATE_INCOMPATIBLE` / signature mismatch, do not uninstall without telling the user: uninstalling deletes the debug library.

### Verify the install

```bash
adb -s "$EMULATOR_SERIAL" shell dumpsys package com.vinicius741.webnovelarchiver.nativeapp.debug | grep -E 'versionName|versionCode|lastUpdateTime'
```

Confirm `lastUpdateTime` is the current session's time.

## Quick reference — the whole flow

```bash
android/gradlew -p android :app:assembleDebug -x copyDebugApkToProjectRoot --console=plain
adb devices -l
adb -s "$EMULATOR_SERIAL" install -r android/app/build/outputs/apk/debug/app-debug.apk
```

`scripts/redeploy.sh [token]` does build → install → cold start in one step and fails closed on a non-emulator serial.

### After install — verification / QA

- **One feature / one screen:** use the `dev-launch-screen` skill (`am start --es dev_start_screen <token>`). Force-stop first, then **settle** before screenshotting — the reader especially needs a poll until `Preparing chapter…` is gone.
- **Full walkthrough / product QA:** use the `emulator-qa` skill.
