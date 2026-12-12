# Building and publishing releases

- Build `:app:assembleRelease` or `:app:assembleBeta` only when the user asks for that artifact. Commit, push and workflow dispatch each need the user's explicit OK.
- Before publishing, follow the preflight in `.agents/skills/build-and-install-apk/SKILL.md`.
- Phones get the release or beta APK from GitHub Releases, never the debug APK.
- `App not installed` on a phone means a different signing key or a lower `versionCode`. Never uninstall to get past it: that deletes the library.
- Play Protect may warn about an unknown developer on a sideloaded release APK. That is expected, not a build fault.

## Signing

- Signing values live in `android/local.properties` on the owner's Mac, or in the environment. The build error names the keys.
- Updates need the original keystore. A new key can never update the installed app, so do not generate one for an app already on a phone. To sign elsewhere, copy the original keystore over securely. Keep a backup outside the repo.
- The publish workflows read the same values from Actions secrets. `WEBNOVEL_RELEASE_KEYSTORE_BASE64` holds the base64 `.jks` (on macOS: `base64 -i <file> | tr -d '\n' | pbcopy`).
- Never commit or paste into chat the keystore, its base64, or the passwords.

## Stable release

- Run **Actions → Publish Android APK** on `main`. Bump `versionCode` and `versionName` in `android/app/build.gradle` first; an existing `v<versionName>` tag blocks the run.
- The workflow does not run the Quality Gate. It only warns when the gate for that commit failed, is pending, or never ran. Check open `quality-gate` issues before releasing.
- If a failed run already created a release, inspect it before retrying.
- On the phone, install `WebnovelArchiver-v<version>.apk` from the Releases page over the existing app.
- When editing release notes, keep the hidden `<!-- app-update ... -->` marker (see `docs/release/in-app-updates.md`).

## Beta track

- The beta is a separate app with its own ID, name, icon and library. It is published as a GitHub prerelease, never *latest*, and its update check sees only betas.
- To try the real library in the beta: **Create backup** in the stable app (**Settings → Data & backup**), then **Restore backup** in the beta. Nothing flows back.
- No version bump is needed: the beta `versionCode` comes from the beta workflow's run number. That number resets only if `.github/workflows/android-beta.yml` is renamed, so keep its name.
- **Actions → Publish Android Beta APK** runs on any pushed branch, but GitHub lists it only once it is on `main`. A branch cut before the workflow and the `beta` build type reached `main` must merge `main` first.
- A beta from a branch other than `main` has no Quality Gate run unless you dispatch **Quality Gate** on that branch first.
- Install a beta only from the workflow or a build signed with the original key. A beta signed with another key blocks later beta updates until it is uninstalled, which deletes its library.
- When the stable launcher mark changes, update the beta copies in `android/app/src/beta/res/drawable/`.
