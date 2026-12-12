# Native Android Instructions

Commands run from the repo root. Current rules only, never history. Subsystem detail goes in its package `AGENTS.md`.

## Package instructions

Read a package's `AGENTS.md` before editing it. Paths are under `app/src/main/java/com/vinicius741/webnovelarchiver/`.

| Package `AGENTS.md` | Covers |
|---|---|
| `source/` | Source providers, Cloudflare, `feature/browser/`, Patreon early access, Royal Road notices |
| `download/` | Download engine and service, the queue screen (`feature/downloads/`) |
| `domain/` | Models, story and metric rules, download job transitions |
| `data/` | JSON storage, restore recovery, backups, activity log |
| `tts/` | Speech engines, playback, player UI, the Reader |
| `narration/` | Pre-generated chapter audio, narration servers, the Listen screen |
| `ai/` | OpenRouter, covers, characters, descriptions, AI Controls |
| `appupdate/` | GitHub Releases update checks and the update UI |
| `feature/details/` | Story page tabs and Trends |
| `feature/library/` | The Library root, Add story and the author page |
| `feature/updates/` | Updates and the shared manual sync path |
| `feature/trending/` | The Trending screen and its ranking |
| `feature/settings/` | Settings pages, autosave, backup export |

- "The download screen" may mean `feature/downloads/QueueScreen.kt` (global queue) or `feature/details/DetailsScreenDownload.kt` (per-story banner). Confirm which.

## Screens

- A screen is a `ScreenModel` (a `StateFlow` of immutable state plus actions) and a View renderer that only builds Views and forwards events: no business work, repository or engine calls.
- New screens use this pattern. Migrate an old `ScreenHost.showXxx()` screen before changing its state.
- A model's scope is cancelled when its route leaves the history. Work several screens start or observe (sync, cleanup, EPUB, AI, imports) goes through `operations/`; screens observe its typed progress and never keep operation state on `ScreenHost` or `MainActivity`.
- Menu, sheet and dialog callbacks read the model at tap time and call model actions. Never act on story, state or views captured at render time: renderers patch without rebuilding.
- Fold and rotation never recreate `MainActivity`; it calls `ScreenHost.rerender`. Set `rerender` to rebuild from the model's state. State held only in views is lost on a fold.
- Library, Chapters and Queue lists diff synchronously (`DiffUtil.calculateDiff`, stable ids; Queue holds updates during a drag) so progress ticks never rebind rows mid-gesture. Do not convert them to `ListAdapter`.
- Put non-trivial deterministic decisions in pure planning functions with JUnit tests. Trivial decisions stay inline; no `*Planning` file for them.
- `perf/` hooks stay behind `BuildConfig.DEBUG`. Add timings through `PerfInstrumentation`.

## Data

- `AppRepository` owns library, queue and settings mutations. Never add another `AppStorage` owner: the activity and foreground services share one repository and storage lock.
- Do not read repository settings on the main thread before `awaitRepositoryReady`: a restarted service can run ahead of startup, and that read can deadlock.
- JSON storage must stay compatible with existing data. Migrations, backup formats, chapter paths and archive ids are compatibility-sensitive.
- Call `ActivityLog.record` with story ids, titles and counts at each new library-, sync-, download- or backup-changing decision (`docs/architecture/activity-log.md`). Never log chapter text, cookies or keys.
- Run user cleanup regexes only through `CleanupEngine` (download path) or `RegexRuleCleanup.regexRunner` (reader and TTS). Their `RegexCircuitBreaker` is the only ReDoS guard; rule validation can be bypassed.

## Navigation

- Restore by route identity (persisted ids), never by titles. A new full-screen destination needs an `AppRoute` with a `parent`.
- Back (app-bar arrow and system gesture) always pops the history. Screens declare no back target. Keep the history free of duplicates through `AppNavigator`:
  - Opening a route already in the stack returns to it. `Working` is replaced by the next screen.
  - A finished form and a story-page tab switch use `navigator.replace(...)`. Deep entry points use `navigator.resetTo(route)`.
  - State Back should clear first, such as a search, goes through `screen(backIntercept = ...)`. On a root screen, call `refreshBackCallback()` when it changes.
- Scroll positions and search text live in `RouteViewMemory` (`rememberListPosition`).

## UI

- Follow `docs/architecture/ui-v3-design.md`. No floating buttons for navigation. Menus and pickers are bottom sheets (`showBottomSheet`, `showStyledOptionsDialog`). Numeric settings use steppers (`makeStepper`, `stepperRow`); only seek bars stay sliders.
- Spacing comes from `Spacing` in `ui/Tokens.kt`: 8dp label to control, 16dp between related controls, 24dp between groups.
- `screen()` already applies the 16dp side padding; do not add it again. A body that must reach the display's sides passes `fullWidthBody = true`.
- Build forms with `FormLayout` and `addItem(control, label)`; in dialogs use `FormLayout(app, dialog = true)` then `applyFormStyle()`. Add buttons with the DSL builders (`button`, `fullButton`, `row`/`flow`), which own the gap above an action. No manual spacers on top.
- A body rebuilt outside `screen()` must call `dropUnusedBaselineAlignment()` itself. Keep destination builds free of main-thread planning.
- Keep titles and labels short. Add helper copy only for a necessary choice or consequence.
- For spacing changes, inspect settled screenshots on both displays and across a live fold (`docs/architecture/ui-spacing.md`).

## Build and validation

- Per-change gate: `android/gradlew -p android :app:lintKotlin :app:ci`. Release gate: `android/gradlew -p android :app:lintKotlin :app:releaseCheck`.
- Targeted test: `:app:testInstrumentationUnitTest --tests "*.TextCleanupTest"`. `:app:formatKotlin` does not fix kotlinter's comment-above-declaration or dangling-KDoc errors.
- Validate by change: planning logic, the narrowest tests; Kotlin code, relevant tests plus `lintKotlin` and `detekt`; broad changes, `:app:ci`; UI, navigation, lifecycle, fold or service changes, also the emulator; docs only, no build.
- No gate compiles `app/src/androidTest/`. After changing code or UI that device tests use, also run `:app:assembleInstrumentationAndroidTest`.
- Keep cohesive code in one file rather than splitting it to dodge the file-size cap.
- Report the validation commands run and the checks not run. Never claim emulator verification from a build alone.
- Build `:app:assembleRelease`/`:app:assembleBeta` only when asked. Release rules are in `docs/release/build-and-publish.md`; follow the preflight in the `build-and-install-apk` skill before publishing.
- After a sherpa-onnx upgrade, recheck `packaging.jniLibs`.
- QA AI, source import, download and Cloudflare flows on the offline simulator (`scripts/simulate.py`, `docs/qa/offline-simulation.md`). Live OpenRouter or site checks only on request, with at most 1-2 cheap paid calls.

## Emulator

- `webnovel_api36` approximates a Galaxy Z Fold7 (`docs/qa/dev-launch.md`). Fold QA checks `emu fold` (cover) and `emu unfold` (inner) plus a transition with the screen open. Screenshot only settled UI. Leave it unfolded on Library.
- Reuse a running emulator; stop it with `adb -s emulator-5554 emu kill`. If it won't boot, use the `emulator-recovery` skill.
- Iterate with `scripts/redeploy.sh` or `scripts/watch-redeploy.sh`. Reach a screen by cold-starting onto it (`dev-launch-screen` skill), never by tapping through; for remote-dependent flows start a simulator session first.
- Perf numbers (`perf-suite` skill) come from a debug emulator build and are advisory only.
