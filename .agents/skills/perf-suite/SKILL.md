---
name: perf-suite
description: >
  Runs the local performance tracking suite for the Webnovel Archiver Android debug app on the
  webnovel_api36 emulator via one command (scripts/perf/perf_runner.py), producing a JSON report,
  a Markdown summary, and raw per-iteration artifacts (sessions, frames, logcat, meminfo), plus
  optional advisory comparison against an explicitly saved baseline. USE THIS when the user asks
  to measure performance, check for perf regressions, benchmark the app locally, create a perf
  baseline, compare against a baseline, or "run the perf suite". Also use for the optional short
  perf pass inside emulator QA. Do NOT use for phone/release measurements, CI benchmarks, or live
  network work. Debug/emulator numbers are development regression signals only — never present
  them as release or device performance.
---

# Skill: perf-suite

Metric definitions and methodology: `docs/architecture/performance-tracking.md`.

## Rules

- Never clear, seed or replace the emulator library for a perf run. The runner only reports
  state changes; it does not prevent them.
- No phone, no release builds, no paid AI, no live scraping.
- Report numbers as advisory debug/emulator regression signals, never as release claims.

## Commands

```bash
python3 scripts/perf/perf_runner.py run --suite short                 # reinstalls current debug APK
python3 scripts/perf/perf_runner.py run --suite short --skip-install  # after QA already installed it
python3 scripts/perf/perf_runner.py run --suite full                  # tighter statistics
python3 scripts/perf/perf_runner.py run --suite custom --scenarios cold_reader,warmed_navigation --iterations 5
python3 scripts/perf/perf_runner.py selftest                          # pure logic, no device

# Baselines are explicit only; a run never creates or replaces one.
python3 scripts/perf/perf_runner.py baseline save perf-runs/<run-dir> --name <label>
python3 scripts/perf/perf_runner.py baseline list
python3 scripts/perf/perf_runner.py run --suite short --baseline <label>
python3 scripts/perf/perf_runner.py compare perf-runs/<run>/report.json --baseline <label>
```

Results land in `perf-runs/<runId>/` (`report.md`, `report.json`, raw `sessions/`).

## Reading report.md

1. All scenarios `ok`, or `skipped` for an expected reason such as no downloaded chapter.
2. `not_comparable` means the device, variant or dataset differs from the baseline. Fix the
   environment; do not read the numbers.
3. Compare `screen_build_ms`, `proc_start_to_ui_ready_ms` and reader present/paint times.
4. Trust jank % and p95 only where the frame sample count is adequate.
5. Memory trend in `warmed_navigation` is diagnostic only, never a verdict.
6. `incidentalStateChanges` should be empty or explainable (navigation-stack persistence).

## Traps

- After an intentional library change, save a new baseline; the old one is not comparable on
  purpose.
- `tap_to_*` metrics include adb input-injection latency (about 100-300 ms). Use the
  `build_*_ms` metrics for app-internal cost.
- If the emulator network wedges mid-run, force-stop the app and retry once before calling it
  a failure. If it wedges again, restart the emulator (see the `emulator-recovery` skill) and
  report it.
