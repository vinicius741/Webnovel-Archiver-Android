# Offline simulation

`scripts/simulate.py` runs AI, source import, download and Cloudflare flows on the debug app with scripted responses, a disposable library and a dummy key. Commands and scenarios: `python3 scripts/simulate.py --help` and `list`.

## Reading results

- `run` returns once the session is ready, so you can drive the screen while work goes on. Add `--until completed` to wait for the scenario's assertions.
- An error scenario passes when its intended fault causes the failure. Any unexpected request fails the run.
- An interrupted or nonterminal report is never a pass.
- A held request expires after two real minutes. Releasing a stage also lets later requests at that stage through.
- AI work does not survive process death; the report marks it incomplete, so start a new run. Downloads resume when `continue` restarts the session.
- `fast` runs a 100x logical clock. Billing timestamps, socket deadlines and Android event delivery stay real time.
- `--seed` fixes fixtures and receipt ids, not thread scheduling.

## Leaving simulation

- Return to the normal library only with `scripts/simulate.py stop`. Never `pm clear`, uninstall, restore a backup, or delete `session.json` by hand.
- The session is chosen before `AppContainer` is built and stays fixed for the whole process, service-only starts included.

## Changing the app or fixtures

- A new external transport (HTTP client, WebView load, browser handoff) must take its client from `AppContainer.simulation` or be disabled while `DevEnvironment.requested`. Otherwise simulation reaches the real network.
- Read time from `AppContainer.time`, not the system clock, so simulated scheduling applies. Persisted billing timestamps stay real wall time.
- Routes in `android/app/src/debug/assets/simulation/replay.json` match exactly. Add each route and its local payload on purpose; there is no record-on-miss. Never add API keys, cookies, private chapters or unreviewed recordings.
- For WebView or network-blocking changes, also run `OfflineBrowserDeviceTest` on the instrumentation variant. `:app:ci` does not run it.

## Limits

- Simulation does not test AI writing or art quality, current site markup, real provider latency, or Cloudflare's live challenge decisions. Check those live and separately.
