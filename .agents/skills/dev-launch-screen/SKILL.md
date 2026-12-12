---
name: dev-launch-screen
description: >
  Cold-starts the Webnovel-Archiver-Android debug app on the webnovel_api36 emulator
  directly onto a chosen screen (reader, details, library, updates, queue, settings,
  trends, AI tab, add story and more) with the debug-only `dev_start_screen` intent
  extra, and lists/filters the installed novels to open a specific novel or chapter
  (`scripts/dev_library.sh`). This is the canonical way to reach a screen for agent QA:
  use it at the launch step after any build/install instead of a bare `am start` and
  tapping through the UI. Trigger phrases: "build and check the reader", "verify on the
  emulator", "launch into settings", "open chapter N of <novel>", "which novels are
  installed", "test <feature> on the emulator". Do NOT use for a pure build with no
  emulator check, release/phone builds (the extra is debug-only), or a full multi-screen
  QA pass (use emulator-qa).
---

# dev-launch-screen

- Reach a screen by cold-starting onto it, not by `am start` plus tapping. Tap only after you land.
- Tokens and their routes: `DevLaunchPlanning.DevStartScreen` in `app/DevLaunchPlanning.kt`. Story screens open the first story (and first chapter) unless `dev_start_story` / `dev_start_chapter` are set.
- A token or id that does not resolve silently falls back to the Library. Landing on Library means the launch missed, not that the screen is broken.
- Remote-dependent checks (AI, sources, downloads, Cloudflare): start an offline session first with `python3 scripts/simulate.py run SCENARIO --manual --screen TOKEN` (see `docs/qa/offline-simulation.md`). Cold starts stay in that session until `scripts/simulate.py stop`.
- Never clear app data or change the normal library's OpenRouter key for QA.
- For a multi-screen pass, use the `emulator-qa` skill.

## Launch

- Rebuild and land: `scripts/redeploy.sh <token>`.
- Specific novel or chapter: `scripts/dev_library.sh help`, then `list`, `chapters` and `open <ref> [--chapter <ref>] [--rebuild] [--dry-run]`.
  - A number ref is the row in the filtered list. Repeat the same filter flags on `open`.
  - On an ambiguous title (an archived copy shares it), pass the exact id.
- By hand: always force-stop first. A bare `am start` on a running app keeps the current screen, because only `onCreate` reads the extras.

```bash
PKG=com.vinicius741.webnovelarchiver.nativeapp.debug
adb -s "$EMULATOR_SERIAL" shell am force-stop "$PKG"
adb -s "$EMULATOR_SERIAL" shell am start -n "$PKG/com.vinicius741.webnovelarchiver.app.MainActivity" \
  --es dev_start_screen reader --es dev_start_story <storyId> --es dev_start_chapter <chapterId>
```

## Settle before any screenshot

- Do not capture on a short fixed sleep; that is how agents file spinners as bugs.
- Most screens: 1.5-2s, until the right app-bar title and content show. Details: 2-3s.
- Reader: poll at least 4-5s. It is still loading while the title is `Reader` with "Preparing chapter...". Ready means a "Chapter N" title and body text or TTS controls.
- Look at every screenshot. A tiny all-black PNG (about 40KB) is a loading frame; wait and recapture once.

```bash
for i in 1 2 3 4 5 6 7 8; do
  sleep 1
  adb -s "$EMULATOR_SERIAL" shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb -s "$EMULATOR_SERIAL" exec-out cat /sdcard/ui.xml > /tmp/reader_probe.xml
  if ! grep -q 'Preparing chapter' /tmp/reader_probe.xml \
     && grep -qE 'Chapter [0-9]|Read aloud|Next chapter' /tmp/reader_probe.xml; then break; fi
done
adb -s "$EMULATOR_SERIAL" exec-out screencap -p > /tmp/reader.png
```
