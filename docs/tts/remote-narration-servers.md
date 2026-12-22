# Generating narration on your computers

Kokoro chapters can generate on the owner's computers (`scripts/narration-server/`, a Rust server)
instead of the phone. The app writes the clips into the same chapter packs, so playback does not change.

## Why

- The owner listens at 1.8x. A warm phone generates about 1.56x, so it falls behind even when it never
  stops. A computer runs 6-23x and the phone stays cool.
- The server runs on CPU. GPUs do not help this model: CoreML rejects its dynamic shapes and MLX ships only
  Kokoro v1.0. The Bazzite iGPU runs the generator's convolutions through Vulkan no faster than the CPU
  does in bf16 (720-910 against about 1,000 billion multiplications a second, 2026-12-22), and it would
  share the same 30 W and the desktop.

## Server rules

- Keep `SHERPA_VERSION` in `scripts/narration-server/setup.sh` equal to the sherpa-onnx version in
  `android/app/build.gradle`, and keep the PCM conversion equal to `TtsWavWriter` (clamp, x32767, round
  half up). Clips from the phone and the computers must be interchangeable inside one chapter.
- Setup builds the server's shared library from the pinned source with a C++ compiler. It installs
  CMake and Ninja in a temporary environment. Re-run `scripts/narration-server/setup.sh --service`
  on each computer when updating from the stock library. Existing models and tokens stay in place.
- The server backports the [Kokoro token limit fix](https://github.com/k2-fsa/sherpa-onnx/pull/4396).
  Both Kokoro paths split after phonemization, before selecting a style row. A 510-row table
  permits 509 inner tokens per run. The model joins the audio in order for one sentence response.
  Keep the native boundary test and the `kokoro_over_limit` regression when upgrading the library.
- One model copy serves several sentences at once (slots). ONNX Runtime's run is thread-safe and
  sherpa-onnx locks the phonemizer, so this matches four copies in speed at half the memory.
- Use one thread per performance core. On Apple silicon the efficiency cores slow the rest down.
- Speed is bound by the machine, not the layout. On Bazzite every thread and slot layout of the normal
  path lands at 6.5-7.4x because the 30 W power limit binds. Do not spend time tuning layouts; run
  `narration-server --bench` on a new computer instead.
- Before any Bazzite benchmark, and when generation feels slow, check the power limit with
  `steamosctl get-tdp-limit`. Steam can drop it to 17 W. Restore with `steamosctl set-tdp-limit 30`.
- Each loaded model runs in its own worker process. The native runtimes never give memory back, so only
  ending the process frees it. The worker sets its OOM score to 1000 so the kernel kills it, not the
  server, the desktop or a game.
- The systemd unit needs `OOMPolicy=continue`. With the default, systemd stops the whole service when
  the kernel kills a worker.
- macOS: the allocator keeps freed large blocks charged to the process and reads `MallocLargeCache=0`
  only at start. So the server re-executes itself with it set (same pid), and starts workers with it.
- macOS: the launchd agent must use `ProcessType` Interactive. As a background process macOS holds it
  to the efficiency cores (0.22x against 5.1x). launchd has no memory limit, so the governor is the only
  protection there.
- macOS: the Tailscale command lives inside the app bundle and never returns under launchd. Look
  addresses up beside serving with a short timeout, never before it.
- On a Mac the server holds an idle-sleep assertion for two minutes after each request, so a batch does
  not stop halfway. Closing the lid still sleeps the Mac. On Linux, `loginctl enable-linger` keeps the
  service running while logged out.

## Memory governor

- Policy lives in `decide` in `scripts/narration-server/src/memory.rs`. Design notes are in
  `docs/tts/narration-server-memory-plan.md`.
- Judge memory by what is available and by PSI, not by swap in use. zram use only grows until a reboot;
  rules on swap once stopped the server 87 times in five days with 3 GB of RAM free. Only nearly full
  swap counts on Linux. On macOS swap never counts; the kernel's pressure level drives the levels.
- When memory runs low, free memory first (hold new sentences a few seconds so running ones finish and
  release buffers), then drop slots. Shrinking means reloading the worker at the smaller size, because
  the runtime will not give memory back otherwise.
- Learned load costs must drift back to the defaults. One long sentence once raised the cost to the cap
  and refused every load with 4.6 GB free.
- A `503` with `Retry-After` means "short of memory, try later". The app waits and retries; it is not a
  failure.

## Kokoro v1.0 fast path

- Never trade audio quality for speed without the owner's blind listening test. The fast path passed:
  it changes the audio less than two float32 runs differ from each other (the model is random), and the
  owner marked 12 of 12 pairs "same".
- Only the generator's convolutions run at reduced precision. The front model stays in sherpa-onnx at
  float32, so pronunciation, sentence splitting and voices match the normal path. The tail (last
  convolution and inverse STFT) stays float32.
- Do not reduce more of the model without a new listening test. The whole model in bf16 ruins the audio:
  the pitch source accumulates phase and the inverse STFT needs the bits.
- The front model skips pause shortening. The server does it itself, as a port of sherpa-onnx's at the
  pinned version. Keep the two in step.

### x86-64 with AVX-512 BF16: the server's own generator

- `generator.rs` computes the generator without a runtime library. On Bazzite (2026-12-22, one chapter,
  four sentences at a time) it settles at about 23x with a 0.9 GB worker. OpenVINO at bf16, which it
  replaced, gave about 10.5x with 1.45 GB. The generator alone runs at about 50x.
- It must stay at or above 40.5 dB against float32 on the same inputs, which is what the OpenVINO version
  that passed the listening test measured. It gives 43.5 dB at worst and 44.5 dB on average over the
  16 benchmark sentences.
- The speed comes from three things: convolutions in the frequency domain (exact, about a third of the
  multiplications), bf16 matrix products, and normalizing and activating each block just before it is
  convolved. Block sizes hardly matter.
- Two sentences run in the generator at once while other slots run the front model. A third adds memory
  and no speed. Six slots give 7% more than four.
- What is left is mostly the front model, spread over many small float32 operations.
- `split_kokoro.py ... native` writes its weights to `fast/generator.bin`. OpenVINO is not installed.

### Apple silicon: OpenVINO at f16

- `split_kokoro.py` rewrites the model for OpenVINO's ARM plugin bugs at f16
  (reversed transposed convolutions, an uncompilable subtraction, NaN instance norms, f16 sums). Each
  rewrite computes the same function. Recheck them whenever `OPENVINO_VERSION` changes.
- OpenVINO keeps buffers sized for the longest sentence it has run (up to 3.4 GB). The server releases
  them after the last running sentence through a C++ symbol inside the C handle. It does this only on
  the OpenVINO release whose handle layout was checked; a version bump silently keeps the memory held.
- OpenVINO and oneDNN also cache compiled code per sentence length, which once grew the worker to 5.3 GB.
  Keep `CPU_RUNTIME_CACHE_CAPACITY=0` and the `ONEDNN_PRIMITIVE_CACHE_CAPACITY` cap (the effect was
  measured on Bazzite, not on the Mac).

### Both

- A sentence whose audio contains NaN fails. It must never be written as silence.
- If the fast path is missing or fails to load, the server logs why and uses the normal path.
  `--no-fast` turns it off.
- Generating at a higher model `speed` instead of time-stretching on the phone changes how it sounds.
  It needs its own listening test.

## Protocol

- Protocol 1 only grows by optional fields. Older apps send no `model` and must keep getting
  `kokoro-en-v0_19`.
- `GET /v1/status` checks the token but neither loads a model nor keeps a Mac awake, so the app's online
  check uses it. `GET /v1/info?model=NAME` starts loading that model ahead of the first sentence.
- Tokens avoid look-alike characters and compare case-insensitively.

## App rules

- The server token is stored in the narration `queue.json`, which backups leave out. Keep it that way so
  the token never leaves the phone.
- `NarrationServerClient` bypasses Android's cleartext policy on purpose. The alternative is allowing
  plain HTTP for the whole app. Tailscale encrypts; on a home LAN it is plain HTTP with a token.
- `NarrationServerPlanning.routes` tries the local network first, then Tailscale. The local address gets
  a short connect timeout, because away from home it usually does not answer at all.
- Remote sentences use the phone's text preparation (`KokoroTextPlanning.spokenText`) and voice key
  (`KokoroVoices.voiceKey`), so phone and computer clips mix inside one chapter.
- A server problem (unreachable, wrong token, wrong model) pauses the queue with `pausedForServer`. It
  does not fail every job.
- Clips are written in sentence order. `NarrationGenerator` counts only unanswered sentences against the
  slots and starts up to `ClipsAhead` per slot ahead of the clip being written. Otherwise one long
  sentence at the front leaves the computers idle (measured 11-14% of the time). More than three per
  slot gained under 1%.
- This phone never generates beside the computers. It is about 4x slower, and in-order writing would
  make the computers wait for it. With computers chosen, its chip means "stand in while none can
  generate".
- Generation starts soon after the first computer answers (`START_GRACE_MS`); the others join when they do.
  Every check gives up after `CHECK_LIMIT_MS`, so `/v1/info` and `/v1/status` must answer without waiting
  for a model to load.
- When no computer can be reached, wait and retry, up to `MAX_UNREACHABLE_WAIT_MS`, then pause. A few
  seconds between two Wi-Fi networks must not need Resume, and a phone that left home must not stay
  awake polling. Reasons waiting cannot fix (wrong token, wrong model, stopped too long for memory)
  pause at once.
- A chapter that mixed places (phone stand-in, a computer dropping or rejoining) records no speed.
- Not yet checked: the app's real speed with look-ahead, and a phone moving between two Wi-Fi networks.

## Setting it up

1. On the computer run `scripts/narration-server/setup.sh --service`. It prints the token and the LAN
   and Tailscale addresses.
2. In the app: Audio generation, Generate on, **Add a computer**. Enter both addresses (either may be
   blank) and the token. One entry covers home and away.
3. Pick the computer's chip, or several. Also pick **This phone** to stand in while no computer answers.

A Linux firewall may need port 8790 open for LAN access.
