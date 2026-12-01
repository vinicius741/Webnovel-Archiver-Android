---
name: emulator-qa
description: >
  Full emulator QA pass for the native Webnovel Archiver Android debug app on
  webnovel_api36: build/install, cold-start every major screen via dev_start_screen,
  wait until each screen is actually settled (not a spinner/loading title), capture
  screenshot + UI hierarchy, exercise key interactions, and report severity-ranked
  findings. USE THIS when the user asks to QA, do a QA pass, test the app on the
  emulator, walk through screens, find bugs, smoke-test, regression-test, or
  "go through the pages and see if anything is wrong". Also trigger after a broad
  rebuild when the user wants visual/manual verification across the product, not
  just one screen, and before any T3 `device_open` on the emulator. Do NOT use for
  a pure build with no device check or a single-screen feature check (use
  dev-launch-screen instead).
---

# Skill: emulator-qa

End-to-end **emulator** QA for the native Kotlin app. This is the skill that
prevents the common agent failure mode: screenshotting too early (spinner /
"Preparing chapter…") and filing false findings.

## Hard rules (same as AGENTS.md)

- Target **only** an `emulator-*` serial (default AVD `webnovel_api36`).
- Debug package only: `com.vinicius741.webnovelarchiver.nativeapp.debug`
- `webnovel_api36` uses the Galaxy Z Fold7 approximation documented in `android/AGENTS.md`. Check the major screens folded and unfolded, then live transitions on Library and Reader. Use explicit `adb -s "$SERIAL" emu fold` / `emu unfold` and wait for settled content after each switch. Leave Library unfolded at the end.
- Main activity: `com.vinicius741.webnovelarchiver.app.MainActivity`
  (note the `.app.` segment — wrong path launches nothing useful)
- Unqualified `adb devices -l` is discovery-only. Every device op uses
  `adb -s "$SERIAL" …`.
- If you use the T3 Device panel (`device_open`), follow "T3 Device panel
  sessions" below. It is mandatory.
- Prefer **local** flows. Do **not** run live Royal Road / Scribble Hub import,
  full followed-novel sync, or mass downloads unless the user asked — those
  mutate the emulator library and depend on third-party sites.
- Default remote-dependent checks to `scripts/simulate.py`, following
  `docs/qa/offline-simulation.md`. Simulation uses a disposable library, dummy credentials,
  scripted AI/source responses, and local Cloudflare verification. Live API/site checks
  require an explicit user request. Do not replace the normal emulator library or API key.

## T3 Device panel sessions: always release the emulator

Every thread shares one emulator. A `device_open` session holds an exclusive
claim on it. Ending the turn, settling the thread, or killing the emulator does
not release it; it stays until that thread calls `device_close` or the idle
timeout expires, and every other thread gets `DEVICE_IN_USE` meanwhile.

- Release it before your final reply in every turn that called `device_open`,
  whether the work succeeded, failed, or was aborted. Keep it only if the user
  asked to keep watching the device.
- To release it:
  1. Call `device_close` with the **exact `device.id` and `hostId` that
     `device_open` returned**, without `shutdown`. Once the emulator is booted,
     that id is the serial `emulator-5554`; `webnovel_api36` is the id only while
     the emulator is stopped.
  2. Call `device_list` and check that `open` is empty. `device_close` returns
     `{}` even when the id matched nothing and nothing was released. If `open`
     still lists a device, close it using the id shown there.
  3. Only after that, stop the emulator if needed (`adb -s emulator-5554 emu kill`).
- Never silence `agent-device` output (`>/dev/null 2>&1` and similar), especially
  for `open`. If `open` returns `DEVICE_IN_USE`, stop driving the device: your
  other commands still reach the emulator even though `open` failed, so two
  threads would end up driving the same device.
- When another thread holds an idle emulator session, release the stale claim
  without asking the user, when the runtime permits it. Do not interrupt an
  active session.
- On `DEVICE_IN_USE`, report the holding session named in the error. The user can
  free it from the owning thread's Device panel (`…` menu → Power off device;
  closing the panel alone does not free it). Then restart the emulator with
  `scripts/emulator/start_emulator.sh`. Upstream: pingdotgg/t3code#17470 and #31303.
- Backstop: on the Linux host, `~/.t3/service.env` sets
  `AGENT_DEVICE_SESSION_IDLE_TIMEOUT_MS=3600000`, so agent-device drops a claim
  after 1 hour with no device commands. A dropped session's next command fails
  with `SESSION_NOT_FOUND` (`SESSION_IDLE_EXPIRED`); call `device_open` again.
  This is a safety net, not a substitute for `device_close`. A change to the value
  takes effect only after `systemctl --user restart t3code.service`, which also
  stops running threads.

## Companion skills (invoke, don't re-invent)

| Need | Skill |
|------|--------|
| Build + install debug APK | `build-and-install-apk` (install from `android/app/build/outputs/apk/debug/app-debug.apk`) |
| Land on a specific screen | `dev-launch-screen` (`--es dev_start_screen <token>`; full token table there) |
| Emulator missing / cold boot | `scripts/emulator/start_emulator.sh` (host GPU, DNS servers, waits for boot) |
| Emulator will not boot / crashes | `emulator-recovery` |
| Performance numbers | `perf-suite` |

## Constants

```bash
PKG=com.vinicius741.webnovelarchiver.nativeapp.debug
ACT=com.vinicius741.webnovelarchiver.app.MainActivity
# SERIAL=emulator-5554   # resolve from adb devices -l; must start with emulator-
QA_DIR=/tmp/webnovel-qa-$(date +%Y-%m-%d)
mkdir -p "$QA_DIR"
```

## Pipeline

### 1. Emulator ready

```bash
adb devices -l
# if no emulator-*: scripts/emulator/start_emulator.sh (waits for boot)
```

### 2. Fresh debug build + install

```bash
android/gradlew -p android :app:assembleDebug -x copyDebugApkToProjectRoot --console=plain
adb -s "$SERIAL" install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Confirm install time is this session (`dumpsys package … | grep lastUpdateTime`).

### 3. Select offline data, then cold-start screens

For routine full QA, seed local chapters without starting a job:

```bash
python3 scripts/simulate.py run ai-cover --manual --screen library
```

The cold-start commands below then address that disposable session. For downloads,
use `run downloads --manual --screen queue` and enqueue through the UI, or use automated
`run downloads-verification --until completed --auto-verify`. For AI use `ai-cover-slow`,
`ai-description`, and the catalog's failure cases. Held requests make background navigation
and cancellation repeatable. Collect `report SESSION_ID` with the screenshots. Use
`scripts/simulate.py stop` at the end and leave the normal Library unfolded. Never clear
app data to exit simulation.

### Cold-start screens (do not tap-navigate to arrive)

Core pass: `library` · `updates` · `queue` · `settings` · `addstory` · `details` · `reader` · `trends`.
The other tokens (`trending`, `aicontrols`, `local`, `aisettings`, `cleanup`,
`patreon`, `appupdate`) are listed in `dev-launch-screen`; include the ones a
change touches.

Always:

```bash
adb -s "$SERIAL" shell am force-stop "$PKG"
adb -s "$SERIAL" shell am start -n "$PKG/$ACT" --es dev_start_screen <token>
```

Then **settle** (next section) before any screenshot.

### 4. Settle before screenshot — the load-bearing rule

**Never** use a fixed short sleep as "ready". First-pass captures with
`sleep 1.5` routinely catch loading states and waste the whole QA loop.

| Screen | Min wait after launch | Ready when UI / dump shows… | Still loading if… |
|--------|----------------------|-----------------------------|-------------------|
| `library` | ~2s | Title `Library`, novel count or cards | blank body, no title |
| `queue` | ~1.5s | `Downloads` + `Nothing downloading` or queue rows | — |
| `settings` | ~1.5s | `Settings` + `Listening` / `Reading & display` rows | — |
| `addstory` | ~1.5s | `Add story` + `Fetch story` | — |
| `details` | ~2–3s | Story title in app bar + cover or action buttons | generic "Details" only, blank |
| **`reader`** | **~4–5s, then poll** | App bar `Chapter …` **and** body text (or WebView text nodes); bottom `N / M` nav | Title `Reader` + `Preparing chapter…`, spinner only, tiny PNG (~40KB) |

**Reader settle loop (required):**

```bash
# after am start … reader
for i in 1 2 3 4 5 6 7 8; do
  sleep 1
  adb -s "$SERIAL" shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb -s "$SERIAL" exec-out cat /sdcard/ui.xml > "$QA_DIR/_reader_probe.xml"
  if ! grep -q 'Preparing chapter' "$QA_DIR/_reader_probe.xml" \
     && grep -qE 'Chapter [0-9]|Next chapter' "$QA_DIR/_reader_probe.xml"; then
    break
  fi
done
# then screenshot — if still Preparing, report "reader never left loading" as a finding
```

After **every** screenshot, **read the image** (or at least re-check the dump).
If it is a spinner / wrong screen / loading title, wait and recapture once before
continuing. Do not QA from a loading frame.

### 5. Capture pair (screenshot + hierarchy)

```bash
capture() {
  local name="$1"
  adb -s "$SERIAL" exec-out screencap -p > "$QA_DIR/${name}.png"
  adb -s "$SERIAL" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb -s "$SERIAL" exec-out cat /sdcard/ui.xml > "$QA_DIR/${name}.xml"
}
```

- Prefer **dump-derived** tap centers over guessed coordinates.
- PNG size is a cheap signal: pure black spinner frames are often ≪ settled UI.
- On the foldable, a capture can show the inactive display. Select the active one
  explicitly (`dumpsys display`, then `screencap -d <id> -p`) when folded.

### 6. Interactive checks (after settle)

Do these on top of static screenshots. Use dump bounds for taps.

| Area | Exercise |
|------|----------|
| Library | `Sort & filter` sheet; `Select` mode; switch All / custom tabs |
| Updates | Forecast card; a row's sync (simulation only); open Trending from the app bar |
| Details | Tabs (Overview / Chapters / AI / Trends); overflow menu; open a chapter into reader |
| Reader | Next chapter; listen → docked player visible → stop; open the reader settings sheet, change text size, toggle "Pure black" |
| Settings | Listening; Reading & display; Text cleanup; Manage tabs; Downloads; Data & backup |
| Add story | Empty URL → `Fetch story` stays on form (toast may die fast; form stay = pass) |
| Queue | Use disposable simulation data to exercise ordering, pause/resume/cancel, failures, and verification; keep live downloads explicitly separate |

After sticky bottom bars (Select actions), **scroll the list** before
concluding an item is missing.

### 7. Data on device (when needed)

Library is **not** `files/library_index.json`. Story files live at:

```bash
adb -s "$SERIAL" shell run-as "$PKG" ls files/webnovel_archiver/stories/
# each file: schema wrapper { schemaVersion, appVersion, payload }, compact JSON
# (files not saved since the compact switch are still pretty, with schemaVersion last)
# payload keys: id, title, author, chapters, …
```

### 8. Logs

```bash
adb -s "$SERIAL" logcat -c   # at start of interactive section
# at end:
adb -s "$SERIAL" logcat -d | grep -Ei 'FATAL EXCEPTION|AndroidRuntime' | grep -i webnovel || true
adb -s "$SERIAL" logcat -b crash -d
```

Ignore force-stop noise (`Shutting down VM` during intentional restarts).
`Toast already killed` on empty-URL validation is usually OK if the form stayed put.

### 9. Report format

- Validation actually run (build, install serial, screens visited)
- Table: Area / exercised / Pass · Issue · Not run
- Findings ranked **P1** (crash/data loss) · **P2** (broken primary path) · **P3** (polish/UX)
- Repro + evidence (screenshot path or dump text) for each issue
- Explicitly list what was **not** run (live network, phone, landscape, …)
- Leave the app on `library`, unfolded, when finished; release any `device_open` claim

## 10. Optional short perf pass

After the interactive section, a ~5–8 min performance pass catches startup/render/jank
regressions (build+install already done, so `--skip-install`):

```bash
python3 scripts/perf/perf_runner.py run --suite short --skip-install
```

Read `perf-runs/<runId>/report.md`: every scenario should be `ok` or an expected `skipped`;
compare against a saved baseline with `--baseline <label>` when one exists (see the
`perf-suite` skill and `docs/architecture/performance-tracking.md`). Numbers are advisory
debug/emulator signals — never report them as release or device performance. A longer
`--suite full` pass is the pre-merge ritual for startup/reader/navigation-affecting changes.

## Regression checks

Confirm these stay fixed; re-open if regressed.

1. Settings must **not** show a dead "EPUB Volume Folding" Cover/Inner control
   (`foldLayoutMode` is legacy storage only).
2. Reader HTML has extra bottom padding so the last line clears the chapter nav bar
   and the docked player.

## Anti-patterns (from past failed QA)

- `sleep 1.5` then screenshot the reader → "Preparing chapter…" false negative.
- Launching without `force-stop` → old screen stays; `dev_start_screen` ignored.
- Wrong activity (`…webnovelarchiver.MainActivity` without `.app.`).
- Tap-navigating from library to reach a screen instead of cold-start tokens.
- Running `installDebug` without `-s` serial / targeting a phone by accident.
- Treating `apk-output/` as the install source (use `app/build/outputs/apk/…`).
- Declaring "missing novel" in Select mode without scrolling past sticky actions.
- Filing a full network import as QA without user consent to mutate the library.
- Ending the turn with a `device_open` claim still held.
