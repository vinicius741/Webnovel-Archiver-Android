---
name: build-and-install-apk
description: Builds the native Android debug, release or beta APK for Webnovel-Archiver-Android and optionally installs the debug APK onto the webnovel_api36 emulator; also holds the GitHub release preflight. Use whenever the user asks to build, compile, assemble, package, or make the APK, sign the release build, install/push/replace/deploy the app onto the emulator, rebuild and reinstall, or publish a release or beta. Trigger phrases include "build the APK", "build release APK", "rebuild and replace the app", "deploy to the emulator", "publish a release". The owner's phone updates from GitHub releases, not adb.
---

# build-and-install-apk

## Build

Build only the variant asked for. A local rebuild needs no version bump.

```bash
android/gradlew -p android :app:assembleDebug -x copyDebugApkToProjectRoot --console=plain
android/gradlew -p android :app:assembleRelease -x copyReleaseApkToProjectRoot --console=plain
android/gradlew -p android :app:assembleBeta --console=plain
```

- The `-x copy…` flags skip the copy into `apk-output/`. That copy runs after the APK is built and fails with `Could not set file mode 644` when another user owns files there. The "BUILD FAILED" is then misleading: the APK is fine.
- `Could not set file mode 755` inside `android/app/build/` means intermediates owned by another user. Other threads share this checkout, so first confirm no build is running (`pgrep -af gradle`). Only then `rm -rf android/app/build android/build` and rebuild.
- If the output APK is older than your last assemble run, a later task failed and left the old APK. Do not trust it.

## Install on the emulator

```bash
adb -s "$EMULATOR_SERIAL" install -r android/app/build/outputs/apk/debug/app-debug.apk
adb -s "$EMULATOR_SERIAL" shell dumpsys package com.vinicius741.webnovelarchiver.nativeapp.debug | grep lastUpdateTime
```

- Do not use Gradle `installDebug`: it ignores the chosen serial.
- On `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, stop and tell the user. Uninstalling deletes the debug library.
- `scripts/redeploy.sh [token]` builds, installs and cold-starts in one step.
- Then check the screen with the `dev-launch-screen` skill, or the `emulator-qa` skill for a full pass.

## Beta publish

- `.github/workflows/android-beta.yml` runs from any pushed branch (GitHub lists it only once it is on `main`). It numbers betas by run number, so skip the version steps below. Still check recent runs.
- Never install the beta in place of the stable app.

## GitHub release preflight

Commit, push and workflow dispatch each need the user's explicit OK. Rules: `docs/release/build-and-publish.md`.

1. Read `versionName` and `versionCode` from `android/app/build.gradle`. Do not trust versions from memory or earlier chats.
2. Check remote state first:

   ```bash
   gh run list --workflow android-release.yml --limit 10
   gh release list --limit 10
   git ls-remote --tags origin "refs/tags/v$VERSION_NAME"
   ```

   Read a failed run with `gh run view <id> --log-failed`. Do not launch a duplicate of a running run. If `gh` or git fails on auth or network, report it. Do not treat the tag or release as absent.
3. A new release needs an unused `versionName` and a higher `versionCode`. Any existing `v<versionName>` tag blocks it, even with no release listed. Never delete or move a tag, overwrite assets, or make a new signing key to get past this.
4. Before dispatch, confirm remote `main` has the changes and the bump. Dispatch fresh on `main`. A re-run reuses the old commit and misses a later bump. If that version already has a release, inspect its assets and the last run before retrying.
5. Report the run ID and status. Call it published only when the run succeeded and the release has `WebnovelArchiver-v<versionName>.apk` and `SHA256SUMS.txt`.
