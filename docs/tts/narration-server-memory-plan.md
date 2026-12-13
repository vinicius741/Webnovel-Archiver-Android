# Narration server memory

The ladder and thresholds are in `docs/tts/remote-narration-servers.md` ("Memory").

## Worker rules

- Never load a model in the server process. If a worker fails to start, answer 503. No in-process
  fallback: spawns fail mostly under memory pressure, and a fallback would load 1.6 GB into the
  parent. Only `--bench` loads in-process.
- Do not use `PR_SET_PDEATHSIG` for workers. On Linux it fires when the spawning thread exits, and
  workers are spawned from short-lived HTTP and preload threads. The worker exits on stdin EOF
  instead, which also covers a `kill -9` of the parent and macOS.

## Not done, on purpose

- Do not split very long sentences under memory pressure. It changes prosody, and quality changes
  need the owner's ears first.
- The governor reads system-wide PSI. The unit's own `memory.pressure` would separate the server's
  stalls from the emulator's; it is an open option.

## Validating memory changes

Run a test instance on another port beside the Bazzite service, then:

- check idle RSS after start and after each model loads and unloads;
- walk a memory hog down: release, fewer slots, recycle, normal path, stop, resume;
- `kill -9` the worker mid-chapter and during load: expect 503s, a cooldown, then recovery;
- confirm closing connections and the preload thread do not kill the worker, and that killing the
  parent leaves no orphan;
- under `systemd-run --user -p MemoryMax=... -p OOMPolicy=continue`, a worker OOM kill must leave the
  parent answering.

Then reinstall with `setup.sh --service` and check `/v1/status`.
