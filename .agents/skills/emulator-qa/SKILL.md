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

# emulator-qa

## Scope

- No live Royal Road / Scribble Hub import, followed-novel sync or mass downloads unless the user asks. They mutate the emulator library and depend on third-party sites.
- Remote-dependent checks (downloads, AI, Cloudflare verification) go through `scripts/simulate.py` per `docs/qa/offline-simulation.md`. Live site or API checks need an explicit request.
- Never replace the normal library or API key, and never clear app data to leave simulation; use `scripts/simulate.py stop`.

## T3 Device panel sessions

A `device_open` claim is exclusive across threads and survives turn end, thread settle and emulator kill until `device_close` or the idle timeout.

- Release it before the final reply of every turn that called `device_open`, even on failure. Keep it only if the user asked to keep watching.
- Release steps:
  1. `device_close` with the exact `device.id` and `hostId` that `device_open` returned, without `shutdown`. Once booted the id is `emulator-5554`; `webnovel_api36` is the id only while stopped.
  2. `device_list` must show `open` empty. `device_close` returns `{}` even when nothing matched; if a device is still listed, close it by the id shown.
  3. Only then stop the emulator, if needed.
- Never silence `agent-device` output, especially `open`. If `open` returns `DEVICE_IN_USE`, stop driving the device: later commands still reach it, so two threads would drive one emulator.
- Release another thread's idle stale claim without asking when the runtime permits. Never interrupt an active session.
- On `DEVICE_IN_USE`, report the holding session. The user frees it from that thread's Device panel (`…` menu, Power off device; closing the panel is not enough), then restart with `scripts/emulator/start_emulator.sh`.
- Backstop: `~/.t3/service.env` sets a 1 h idle timeout. An expired session fails with `SESSION_NOT_FOUND`; call `device_open` again. Changing it needs `systemctl --user restart t3code.service`, which stops running threads.

## Pass

1. Build and install with `build-and-install-apk`; check `lastUpdateTime` is from this session.
2. Seed disposable local data: `python3 scripts/simulate.py run ai-cover --manual --screen library`. Other scenarios (downloads, AI, failures) are in the simulation doc. Attach `simulate.py report SESSION_ID` output to the findings.
3. Cold-start each screen with `dev-launch-screen` (force-stop, then `am start --es dev_start_screen <token>`). Do not tap-navigate to arrive. Core pass: `library`, `updates`, `queue`, `settings`, `addstory`, `details`, `reader`, `trends`; add other tokens a change touches.
4. Settle, then capture (below). Read every screenshot. If it shows a spinner, loading title or wrong screen, wait and recapture once.
5. Run the interactive checks, then the log sweep.
6. Optional: a short `perf-suite` pass.
7. End on Library, unfolded, simulation stopped, any `device_open` claim released.

Set `QA_DIR` to a folder in your scratchpad, not the repo.

## Settle before every screenshot

A fixed short sleep is not readiness. `sleep 1.5` routinely catches the reader at "Preparing chapter…" and produces false findings.

| Screen | Ready when | Still loading if |
|---|---|---|
| `library` | title `Library` and cards or count | blank body |
| `details` | story title in app bar, cover or actions | generic "Details", blank |
| `reader` | app bar `Chapter …`, body text, bottom `N / M` nav | title `Reader` + `Preparing chapter…`, spinner, tiny PNG |

Reader: wait ~4 s, then poll the hierarchy dump about once a second for 8 s until `Preparing chapter` is gone and `Chapter N` or `Next chapter` shows. If it never settles, that is a finding.

## Capture

```bash
capture() {
  adb -s "$SERIAL" exec-out screencap -p > "$QA_DIR/$1.png"
  adb -s "$SERIAL" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb -s "$SERIAL" exec-out cat /sdcard/ui.xml > "$QA_DIR/$1.xml"
}
```

- Tap at centers from dump bounds, not guessed coordinates.
- Folded, `screencap` can grab the inactive display. Pick the active one (`dumpsys display`, then `screencap -d <id> -p`).

## Interactive checks

| Area | Exercise |
|---|---|
| Library | Sort & filter sheet; Select mode; All and custom tabs |
| Updates | Forecast card; a row's sync (simulation only); Trending from the app bar |
| Details | Overview / Chapters / AI / Trends tabs; overflow menu; open a chapter |
| Reader | Next chapter; listen, docked player shows, stop; settings sheet text size and "Pure black"; last line clears the chapter nav and docked player |
| Settings | Listening; Reading & display; Text cleanup; Manage tabs; Downloads; Data & backup |
| Add story | Empty URL then `Fetch story` stays on the form (the toast may vanish fast; staying = pass) |
| Queue | Ordering, pause/resume/cancel, failures and verification on simulation data |

- In Select mode, scroll past the sticky action bar before calling an item missing.

## Logs

- `logcat -c` before the interactive section; at the end check `logcat -b crash -d` and `FATAL EXCEPTION` lines.
- A crash counts only with a `Process: com.vinicius741…` line. A shell-process FATAL EXCEPTION saying UiAutomationShellWrapper is already registered comes from `uiautomator dump` clashing with agent-device, not the app.
- Ignore `Shutting down VM` from intentional force-stops, and `Toast already killed` when the empty-URL form stayed put.

## Report

- Validation run: build, install serial, screens visited.
- Table: area, what was exercised, Pass / Issue / Not run.
- Findings ranked P1 (crash, data loss), P2 (broken primary path), P3 (polish), each with repro and evidence (screenshot path or dump text).
- What was not run (live network, phone, landscape, …).
