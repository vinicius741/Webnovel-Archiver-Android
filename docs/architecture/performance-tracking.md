# Performance tracking

How to run it: the `perf-suite` skill (`.agents/skills/perf-suite/SKILL.md`).

## Scope

- Numbers are regression signals against a baseline on the same machine, variant and dataset.
  Debug builds and the emulator differ from release on a phone, so never quote them as real
  performance.
- Run `--suite full` before merging changes that touch startup, the reader or navigation.
- Macrobenchmark is not used because its startup model clears or seeds the target app's data, and
  the debug emulator holds the owner's working library. A release-like measurement would need a
  separate module on the `instrumentation` app id with its own baselines.
- JankStats is not used: it is still beta and would add a locked dependency for debug-only value.
  `FrameMetrics` gives the same total-duration signal.

## Recorder rules (`perf/`)

- Keep hooks cheap and safe: monotonic clocks only, bounded buffers that count drops instead of
  blocking, all file I/O off the main thread, no new dependencies.
- Never put chapter text or reader titles in events; perf artifacts leave the device.
- The host must not take uiautomator dumps or screenshots inside a timing window. Only scroll
  scenarios measure their own swipes.

## Reading the metrics

- Reader load and presentation are separate. `reader_prepare_done` (chapter prepared) can be fast
  while `reader_content_presented` (WebView handed the document) lags, and the reverse.
  `reader_content_painted` is `onPageFinished`, not a pixel readback.
- `am_total_ms` is the activity manager's view, including process start and first draw. It is
  noisier than the in-app events.
- The `warmed_navigation` memory slope is diagnostic, never proof of a leak.
- `warmed_navigation` frame samples include the dumps and swipes that reveal the chapter row.
- Emulator frame p95/p99 are coarse. Trust them only for large before/after deltas.

## Trap

- After long emulator use, `uiautomator dump` can lag the screen by tens of seconds while still
  returning valid but shallow dumps. Reboot the emulator before a baseline-quality run.
