# Generating narration on your computers

Kokoro chapters can generate on one of the owner's computers instead of the phone. The computer runs
the same model, generates several sentences at once, and the app writes the audio into the same chapter
packs the phone makes. Playback does not change: a chapter plays from its pack on the phone either way.

## Why

Measured on 2026-11-11 with the phone's model (`kokoro-en-v0_19`, Bella), in seconds of audio
generated per second:

| Where | Speed | A 20-minute chapter |
|---|---|---|
| Galaxy Z Fold7, warm (the app's speed test) | 1.56x | about 13 min |
| MacBook Pro M1 Pro, 4 model copies x 2 threads | 6.6x (6.9x over HTTP) | about 3 min |
| Bazzite (Ryzen Z1 Extreme), 4 copies x 2 threads | 7.1x | about 3 min |
| Emulator → Mac server, in the app (network and emulator included) | 5.4x | about 4 min |
| The same with the Rust server (2026-11-12, below) | 6.0x | about 3.5 min |

The owner listens at 1.8x. A warm phone generates 1.56x, so it falls behind even when it generates
continuously. A computer stays about 3.5x ahead, and the phone stays cool. GPUs do not help with this
model: CoreML rejects its dynamic shapes, MLX ships only Kokoro v1.0 (a different voice), and the
Bazzite iGPU runs only a PyTorch v1.0 build. So the server runs on CPU.

## Models (server 3.0, 2026-11-16)

The server runs every model it has installed under `models/`: `kokoro-en-v0_19`,
`kokoro-multi-lang-v1_0` (sherpa-onnx, US lexicon) and `phonon-31m-en` (Gradium's ptts 0.7.1, the
library behind the app's `libptts_ffi.so`, with voices in `voices/<Name>.safetensors`). Each model
is its own `Engine` (`src/models.rs`): it loads when a chapter first asks for it, has its own slots,
and unloads after 5 idle minutes, so a server with all three holds none of them until asked. Before
a model loads, the others that sit idle are unloaded (`Shared::make_room_for`). Each model runs in its
own worker process (3.1), so each engine learns its own memory costs even while another is loaded.
`setup.sh` checks Phonon's files against the same SHA-256 sums the app pins.
Since server 3.1 (2026-11-24) each loaded model runs in its own worker process, so an unloaded model
leaves nothing behind: about 12 MB before any model loads and after any number of loads and unloads
(before, in one process, it was 80 MB after one round and 320 MB after a few days, from native memory
the runtimes never returned).
`--bench --model NAME` measures one model; on Bazzite, four slots: Kokoro v1.0 7.7x (1.0 GB peak),
Phonon 20.4x (0.75 GB). Since 2026-11-21 Kokoro v1.0 takes a fast path on both computers, 11.0x there and 10.6x on the Mac
(see [Kokoro v1.0's fast path](#kokoro-v10s-fast-path-2026-11-21)). Apps before 3.0 send no `model` and
keep getting `kokoro-en-v0_19`. See `built-in-models.md` for the app side.

## The server (`scripts/narration-server/`)

A Rust program (since 2026-11-12; it replaced a Python server with one model copy per worker process).
It calls the sherpa-onnx C API at **1.12.21, the version the app ships**, so clips come from the same
library as the phone's. The Python server ran the PyPI build 1.12.26.

| File | Role |
|---|---|
| `src/sherpa.rs` | FFI to the sherpa-onnx C API (struct layouts from its `c-api.h` at v1.12.21). PCM conversion matches `TtsWavWriter` exactly (clamp, ×32767, round half up). |
| `src/engine.rs` | **One shared model** and its generation slots: load on first use, pause, recycle, unload when idle or short of memory. One engine per installed model. |
| `src/worker.rs` | The model's own process (the same binary with `--worker`), framed requests over its stdin and stdout, and what the server does when the kernel kills it. |
| `src/models.rs`, `src/phonon.rs` | The models the server knows, how each is checked, loaded and addressed (Kokoro by speaker number, Phonon by voice name); Phonon through the `ptts` crate. |
| `src/fast.rs`, `src/openvino.rs` | Kokoro v1.0's fast path: the generator's trunk through OpenVINO at reduced precision, the rest as before; and the OpenVINO C API it needs, opened at run time so a server without it starts as before. |
| `split_kokoro.py` | Cuts the Kokoro v1.0 export into the fast path's three models, written for the precision they will run in (`bf16` or `f16`). `setup.sh` runs it. |
| `src/memory.rs` | Memory probes (Linux: `/proc/meminfo`, PSI, cgroup v2 limits; macOS: `host_statistics64`, the kernel's memory-pressure level, own footprint) and the pure `decide` policy. |
| `src/http.rs` | HTTP/1.1 with keep-alive, one thread per connection, bounded reads. |
| `setup.sh` | Installs into one folder per user: Rust (rustup) when missing, the sherpa-onnx 1.12.21 shared libraries (`lib/`), the built server (`bin/narration-server`), the models (each downloaded once; re-running adds missing ones, Phonon's files at pinned revisions), a token and, where the processor allows it, the fast path's OpenVINO libraries (`lib/openvino`) and split model. `--service` adds a launchd agent (macOS) or a systemd user unit (Linux). `--uninstall` removes the service. Re-running it upgrades a Python install in place and keeps the token; without `--service` it leaves the Python files alone while a service still runs them. |

Data folders: `~/Library/Application Support/WebnovelNarration` on macOS,
`~/.local/share/webnovel-narration` on Linux. Logs: `server.log` there on macOS,
`journalctl --user -u webnovel-narration.service` on Linux. Port 8790 (`NARRATION_PORT` overrides it).
On a Mac, the server holds an idle-sleep assertion (`caffeinate -i`) for two minutes after each request,
so a batch does not stop halfway. Closing the lid still sleeps the Mac. On Linux, the service starts at
login. `loginctl enable-linger` keeps it running while logged out.

Options (`narration-server --help`): `--threads` (default: one per performance core), `--max-slots`
(sentences at once; default 4 on 8+ cores), `--reserve-mb`, `--critical-mb`, `--idle-unload-s` (default
300), `--no-fast` (Kokoro v1.0 at full precision), `--verbose`. `narration-server --bench` measures speed and memory at each slot count on the
machine; use it to tune a new computer.

### One shared model

ONNX Runtime's `Session::Run` is thread-safe, and sherpa-onnx serializes the espeak-ng phonemizer behind
a mutex. So every request runs on **one** model copy, and up to `--max-slots` sentences generate on it at
once, all sharing one intra-op thread pool sized to the performance cores. Measured on Bazzite (Ryzen Z1
Extreme, 8 cores), 32 sentences, same machine and day:

| Layout | Speed | Peak memory |
|---|---|---|
| 4 model copies × 2 threads (the Python layout, via the same C API) | 6.40x | 2.4 GB |
| 1 model, 1 slot × 8 threads | 4.64x | 0.84 GB |
| 1 model, 2 slots × 8 threads | 5.55x | 1.04 GB |
| 1 model, 4 slots × 8 threads (default) | **6.88x** | **1.3 GB** |
| 1 model, 6 slots × 8 threads | 7.06x | 1.7 GB |

Over HTTP with five sentences in flight (as the app sends them) and `Nice=10`: 6.67-6.82x, peak 1.4-1.6 GB.
The Python server held about 3 GB from start to stop. The Rust server holds ~12 MB whenever no model
is loaded (3.1; ~60 MB after an idle unload before that).

Measured on the MacBook Pro (M1 Pro, 8 performance + 2 efficiency cores, 32 GB, macOS 26) with
`--bench` (16 sentences), 2026-11-12. Speeds are from runs on a quiet machine:

| Layout | Speed | Peak memory |
|---|---|---|
| 4 model copies × 2 threads (the Python server, measured the day before) | 6.6x | 3.9 GB, held from start to stop |
| 1 model, 1 slot × 8 threads | 5.1x | 0.58 GB |
| 1 model, 2 slots × 8 threads | 6.4x | 0.66 GB |
| 1 model, 4 slots × 8 threads (default) | **7.3x** | **0.78 GB** |
| 1 model, 6 slots × 8 threads | 7.5x | 0.91 GB |
| 1 model, 5 slots × 10 threads (efficiency cores too) | 6.7x | 0.83 GB |
| 1 model, 8 slots × 2 threads | 6.4x | 1.16 GB |

So the defaults hold on Apple silicon: one thread per **performance** core (the efficiency cores slow
the rest down) and four slots; more slots add 2-3%. Over HTTP with five in flight: 7.2-7.4x from a
terminal and 6.9x as the launchd service at `Nice` 10, with other work on the machine. Real chapters have
longer sentences than the benchmark, so the server holds 1.3-1.7 GB while it generates them, 2 MB
before the model loads and 16-18 MB after an idle unload. As a background-priority process macOS holds
it to the efficiency cores (0.22x against 5.1x on one slot), so the agent runs as `ProcessType`
`Interactive`.

### Where the processor time goes

Measured on Bazzite (ROG Ally X, Ryzen Z1 Extreme, on mains, 30 W limit) on 2026-11-14 with `--bench 2`
and nothing else running. "Per CPU-second" is seconds of audio for each second of processor time
the process used:

| Layout | Speed | Logical CPUs busy | Audio per CPU-second | Peak memory |
|---|---|---|---|---|
| 1 thread, 1 slot | 1.44x | 1.0 | 1.45 s | 0.85 GB |
| 1 thread, 4 slots | 4.49x | 3.5 | 1.28 s | 1.4 GB |
| 1 thread, 8 slots | 6.55x | 6.2 | 1.05 s | 2.1 GB |
| 1 thread, 16 slots | 6.80x | 11.6 | 0.59 s | 2.3 GB |
| 2 threads, 8 slots | 6.77x | 7.6 | 0.89 s | 2.1 GB |
| 4 threads, 4 slots | 6.52x | 6.5 | 1.00 s | 1.4 GB |
| 8 threads, 4 slots (default) | 6.93-7.05x | 10.3 | 0.68 s | 1.4 GB |
| 8 threads, 6 slots | 7.38x | 11.9 | 0.62 s | 1.8 GB |
| 16 threads, 4 slots | 6.21x | 14.8 | 0.42 s | 1.4 GB |

The default layout turns under half of its processor time into audio (0.68 s against 1.45 s for one
sentence on one thread); the rest is threads of the shared pool waiting on each other. Giving that
up does not make it faster: every layout ends between 6.5x and 7.4x, because the machine is the
limit. Under this load the processor sits at its 30 W limit (the most the Ally allows sustained) and
84-95 °C with both fans at full speed, at about 3.5-3.8 GHz against 5.1 GHz for one core. A layout
with one thread per sentence gives nearly the same speed with 40% less processor time, but needs
0.7 GB more memory, which this machine does not have to spare. So the default stays. The benchmark has
32 sentences, so layouts with many slots lose a little at the end of the run, when few sentences are
left.

On the Mac (M1 Pro), 8 threads gave 5.09x on 1 slot (0.75 s per CPU-second) and 7.39x on 4 (0.82 s).
One thread per sentence has not been measured there.

### Kokoro v1.0's fast path (2026-11-21)

The owner asked whether Kokoro v1.0 on Bazzite could be at least 10% faster. Two things came out of
it.

**The power limit had dropped.** Steam had lowered the Ally's limit from 30 W to 17 W the day
before. `--bench` at four slots read 6.02x at 17 W and 7.80x at 30 W. `steamosctl get-tdp-limit`
shows it and `steamosctl set-tdp-limit 30` restores it; Steam can lower it again, so check it before
any benchmark and when generation feels slow.

**At full precision nothing is left.** The convolutions that dominate run at 75-85% of what the
processor can compute in float32, and every thread and slot layout lands at about the same speed,
because the 30 W limit is what binds (see the table above). The gain comes from precision. Zen 4
has AVX-512 BF16: 16-bit floats computed at twice the rate of float32. The fast path uses it for the
one part where it is safe (the Mac's variant, at f16, is described [below](#apple-silicon-f16)):

| Part | What it is | Where it runs |
|---|---|---|
| `fast/front.onnx` | Everything up to the generator's trunk: text encoder, durations, pitch, the harmonic source with its random numbers. About a tenth of the work. | sherpa-onnx, float32, as if it were the whole model. So pronunciation, sentence splitting and the voice table are exactly the normal path's. Its "audio" output carries the trunk's inputs (`[magic, L, T, har, x, style]` per model run). |
| `fast/trunk.onnx` | The generator's residual blocks and upsamplers, about 90% of the work. | OpenVINO 2026.4.1, `INFERENCE_PRECISION_HINT=bf16`. Each Snake activation's `sin(y)²` is rewritten as a polynomial (`r = y/π − round(y/π)`, `z = r²`, `z·Q(z)`, error below 6e-6), because OpenVINO computes `Sin` one value at a time. |
| `fast/tail.onnx` | The last convolution and the inverse STFT. | OpenVINO, float32. |

Then the server shortens pauses as sherpa-onnx does (`scale_silence` in `src/fast.rs`, a port of
`GeneratedAudio::ScaleSilence` at v1.12.21, applied once per model run like the original), which the
front model skips (`silence_scale` 1).

Only the trunk is reduced. With the whole model in bf16 the audio is ruined (0 dB against float32,
loudness down by up to 40%): the pitch source accumulates phase and the STFT needs the bits. The
same model, weights and voices are used; nothing is quantized or retrained.

Fidelity, the gate (`kokoro-model-fixed`: never trade quality for speed without the owner's ears).
40 real chapter sentences, Bella, the bf16 trunk against float32 **with the same random source**,
next to two ordinary float32 runs of the same sentence against each other:

| | bf16 trunk vs float32 | float32 vs float32, another run |
|---|---|---|
| SNR | 40.5 dB | 25.5 dB |
| Log-spectral distance | 0.60 dB | 1.39 dB |
| PESQ (wide band) | 4.63 | 4.53 |
| Loudness ratio | 0.998-1.001 | |

So the reduced precision changes the audio less than the model's own randomness does between two
runs. In a blind test (12 pairs, 9 of them full against fast and 3 controls of two full-precision
runs, order hidden), the owner marked all 12 "same". The Rust server's own output was then checked
through HTTP on 12 sentences: fast against normal PESQ 4.55 and LSD 2.58 dB, a second normal run
against the first 4.56 and 2.42 dB, loudness 0.9997, lengths differing by the same few samples.

Speed, `--bench 2` on Bazzite at 30 W with nothing else running; the normal and default rows are
from the installed server, one after the other. Audio is counted after pauses are shortened, which
reads about 20% below the raw model (in the prototype the same step was 9.9x to 13.7x raw):

| Layout | 1 slot | 2 slots | 4 slots | Peak memory |
|---|---|---|---|---|
| Normal path, 8 threads (`--no-fast`) | 5.65x | 6.34x | 7.67x | 0.9-1.4 GB |
| Fast, 1 OpenVINO stream × 8 threads | 8.35x | 9.78x | 10.09x | 1.6-1.9 GB |
| Fast, 2 streams × 4 threads (default) | 6.47x | 10.17x | **10.96x** | 2.2-2.6 GB |
| Fast, 4 streams × 2 threads | 4.3x | 7.5x | | 2.6-3.5 GB |

So four slots gain 43% and two gain 60%.

The front model gets 2 ONNX Runtime threads; OpenVINO's threads are not pinned, since pinning fights
ONNX Runtime's. A model that loads while memory allows one slot takes one stream (faster there, and
0.4-0.7 GB smaller), so the memory governor's shrink-by-reloading also drops the second stream. The
load cost starts at 1.3 GB instead of 0.9 GB and is learned from there. After an idle unload the
server holds about 100 MB, 36 MB of it private; the rest is OpenVINO's library pages, which the
system can reclaim.

OpenVINO keeps the buffers it sized for the longest input a compiled model has run, and Kokoro's
inputs grow with the sentence: on one slot the server went from 0.8 GB to 3.0-3.4 GB over sentences
of 10 to 200 words and stayed there (normal path on the Mac: 0.6 to 1.3 GB). That held memory then
became the learned load cost described under [Memory](#memory). Freeing the requests gives nothing
back; the memory belongs to the compiled models. So when the last running sentence finishes, the
fast path calls `ov::CompiledModel::release_memory()` on the trunk and the tail, then
`malloc_trim`. That takes 2-15 ms and the next sentence allocates what it needs again. Measured on
one slot, same sentences:

| | Held after 200 words | Peak during 100 words | 200 words took |
|---|---|---|---|
| Bazzite, before | 3380 MB | 3086 MB | 9.4 s |
| Bazzite, released | 1334 MB | 1960 MB | 7.7 s |
| Mac, before | 2887 MB | 2958 MB | 10.2 s |
| Mac, released | 1656 MB | 2467 MB | 10.2 s |

With four sentences at once on the Mac it held 2.4 GB instead of 3.8 GB. The C API does not
wrap that method, so `openvino.rs` calls the C++ symbol with the object inside the C handle; it does
so only on OpenVINO 2026.4, the release `setup.sh` pins and whose handle layout was checked, and
leaves the memory held on any other.

That was not all it held. OpenVINO and oneDNN also cache compiled code per input shape, and every
sentence length is a new shape: over a long session on Bazzite (2026-12-11) the worker climbed to the
5.3 GB `MemoryMax`, stalled there and was killed, and `release_memory()` gave none of it back. So the
fast path sets `CPU_RUNTIME_CACHE_CAPACITY=0` and caps oneDNN's cache at 64 entries
(`ONEDNN_PRIMITIVE_CACHE_CAPACITY`), runs at most as many sentences inside OpenVINO as it has streams
(the other slots do their front-model work meanwhile), and drops the buffers again after a sentence of
about 20 s or more. Over 120 sentences of different lengths, four at once, on Bazzite:

| | Worker memory after 30 / 60 / 90 / 120 sentences | Speed |
|---|---|---|
| Before | 2321 / 2836 / 3081 / 3646 MB | 10.64x |
| Capped | 1723 / 1762 / 1761 / 1827 MB | 10.59x |

OpenVINO's Apple silicon library has the same settings, but this has not been measured on the Mac yet.

It applies on x86-64 with AVX-512 BF16 and on Apple silicon (`fast::layout`), when `lib/openvino`
and the model's `fast/` folder, split for that precision, exist. `setup.sh` installs both there
(about 420 MB): it makes a temporary Python environment with uv (fetching a private uv when the
machine has none), takes OpenVINO's libraries from its package, and runs `split_kokoro.py`. If any
of it is missing or fails to load, the server logs why and speaks through sherpa-onnx alone as
before; `--no-fast` turns it off. At start the log reads
`kokoro-multi-lang-v1_0: fast path on (OpenVINO, bf16 generator)`. A sentence whose audio comes out
with a NaN in it fails instead of being written as silence.

#### Apple silicon (f16)

The M1 Pro has no bf16, but it computes half-precision floats (f16) natively, and OpenVINO's ARM
plugin runs the trunk 44% faster that way (17.4x against 11.9-12.3x, trunk alone, all cores). Out of
the box its audio was wrong, so `split_kokoro.py MODEL OUT f16` writes the trunk and tail
differently there. Each rewrite computes the same function (the rewritten models match the originals
to 130 dB in float32):

| What OpenVINO 2026.4.1's ARM plugin does | Rewrite |
|---|---|
| Computes `ConvTranspose1d` with the kernel reversed in time, at any precision (1.3-4.2 dB against float32). | Each becomes an ordinary `Conv` over the output phases plus a depth-to-space reshape (`polyphase`), in the tail's inverse STFT too. |
| Does not compile the inverse STFT's subtraction of two such `Conv`s. | The second kernel is negated and the subtraction becomes an addition (`add_negated`). |
| Its float16 `InstanceNormalization` computes the variance as mean(x²) − mean(x)², which cancels and gives NaN. | Written out as `d = x − mean(x)`, `d / sqrt(mean(d²) + eps)` (`explicit_norms`), which OpenVINO keeps in float32 because `eps` (1e-5) is below float16's range. |
| Its float16 convolution adds its products up in float16 too, about 28 dB per convolution (34-36 dB for the trunk). | A `Conv` summing more than 704 products is split into partial `Conv`s over groups of input channels (`split_convolutions`): 41-42 dB for 8% of the speed. 352 gives 2 dB more for another 17%. |

The polynomial for Snake's `sin²` is not used there: the true `Sin` is as fast on ARM. ONNX Runtime's
own float16 convolution was tried and does not run on macOS (it silently computes in float32).

Fidelity: against the same float32 reference and sentences, the f16 trunk reaches 41.0 dB (worst
sentence) and 42.3 dB (mean), loudness 0.9993-1.0001; the bf16 trunk the owner approved by ear
reaches 37.1 and 38.2 dB there. Through the real server on 12 sentences: fast against normal PESQ
4.55 and LSD 2.57 dB, a second normal run against the first 4.55 and 2.54 dB, loudness 0.9996.

Speed, `--bench 2` on the M1 Pro (8 threads); the normal and default rows are from the installed
server, one after the other, measured twice:

| Layout | 1 slot | 2 slots | 4 slots | Peak memory |
|---|---|---|---|---|
| Normal path (`--no-fast`) | 5.56x | 7.14-7.17x | 8.21-8.23x | 0.8-1.2 GB |
| Fast, 1 OpenVINO stream | 6.74x | 8.61x | 9.04x | 0.9-1.0 GB |
| Fast, 2 streams (default) | 5.08x | 8.78-8.83x | **10.5-10.7x** | 1.3-1.4 GB |
| Fast, 4 streams | 3.2x | 5.8-5.9x | 9.5-10.1x | 2.1-2.3 GB |

Four slots gain 28-30% and two gain 23%. Four streams looked best for the trunk alone but lose once
the front model shares the cores. A single sentence on a model loaded with two streams is 9% slower
than the normal path (it gets half the threads); the app keeps several in flight, and a model that
loads while memory allows one slot takes one stream. After an idle unload the server holds 36-60 MB
there.

Leads not taken: the two upsamplers still run in float32 (a tenth of the trunk's time); the
decoder blocks before the trunk and the text encoder could move too; a hand-written runtime might
reach 16-17x raw. Generating at a higher `speed` in the model instead of 1x plus time-stretching on
the phone would change how it sounds and needs its own listening test.

### Memory

Server 3.1 (2026-11-24) reworked this after the journal showed the server slowing and stopping for the
wrong reason. Over five days of Kokoro v1.0 on Bazzite it had spent 18.5 h at one slot and stopped 87
times, and the median free memory at a stop was **3066 MB**: the rules on swap (zram three-quarters
used → one slot; nearly full and under the 3.1 GB reserve → stop) fired while RAM was still there,
and zram use only grows until a reboot. The plan and the two reviews behind it are in
[narration-server-memory-plan.md](narration-server-memory-plan.md).

**Each model runs in its own process.** Loading a model starts a worker (`narration-server --worker`,
`src/worker.rs`); unloading it ends that process, so all of its memory, and any of it in swap, goes back
at once. The server process itself never loads a model and holds ~12 MB. The worker raises its own
`oom_score_adj` to 1000, so if memory still runs out the kernel kills the worker, not the server, the
desktop or a game. It exits by itself when the server goes away (its stdin closes). Each engine
measures its own worker (resident + swap), so the learned costs are right even with two models loaded.

The governor checks memory every second. Thresholds come from the machine's RAM:
- **Reserve**: slots grow only while this much stays available. 12% of RAM, 1-3 GB (1880 MB on 16 GB).
- **Stop line**: 4% of RAM, 384-768 MB (626 MB on Bazzite); 384 MB higher while swap is nearly full
  (< 5% free, left at ≥ 10%).
- **Emergency line**: half the stop line.

In order, as memory runs out:

| Level | When | What the server does |
|---|---|---|
| Normal | Available above the reserve | Slots = those already paid for + as many more as fit above the reserve (learned cost per slot, 256 MB to start), up to `--max-slots`. |
| Low | Available under the reserve; PSI `some` ≥ 20% or macOS "warning" (one slot fewer); PSI `full` ≥ 10% (one slot) | **Free first:** new sentences are held back for up to 8 s (at most every 30 s) so the running ones finish and the worker frees its between-sentence buffers; an idle model unloads after 60 s instead of 5 min. **Then slow down:** one slot fewer per slot's worth of memory under the reserve, at least one. When slots sit two or more below what the worker grew for (or at one with more grown) for 10 s, the worker is **recycled** at the smaller size and keeps that slot count, if the reload fits; recycles are 60 s apart, doubling to 10 min when they keep coming. Kokoro v1.0 loads its normal path (about 0.4 GB less, same audio, 7.7x instead of 11x) when the fast path does not fit, and is recycled back to the fast path once that has fitted with 384 MB to spare for 15 s at the Normal level (likewise a fast path loaded with one stream). It stays on the normal path if OpenVINO itself failed to load. |
| Critical | Available under the stop line, PSI `full` ≥ 10% with available under the reserve, or macOS "critical" | **Stops generating.** Requests get `503` + `Retry-After: 20`; the worker ends as soon as running sentences finish. |
| Emergency | Available under the emergency line, or PSI `full` ≥ 40% | The worker is killed at once; its sentences get `503` and the app retries them. |

Swap in use no longer slows anything down. Linux's `MemAvailable` already says what is left; only
nearly full swap counts, and it raises the stop line. The server cannot shrink other programs' swap:
their pages come back from zram only when they are used, or with
`sudo swapoff /dev/zram0 && sudo swapon /dev/zram0` (needs enough free RAM). Every level change logs
the rule that fired (`/v1/status` shows it as `memory.reason`); slot changes alone are logged with
`--verbose`, as the fast path's buffers move them with nearly every sentence.

Hysteresis: a level is left only when memory clears its line by 384 MB, and PSI once it falls to half
its threshold. A model loads only when its variant's learned load cost (a measured peak, first sentence
included; 900 MB and 1300 MB to start) fits above the stop line, and not within 15 s of leaving
Critical. That cooldown doubles, up to 5 minutes, each time a reload is followed by another stop within
a minute. A worker that dies (killed by the kernel, crashed) is forgotten at once, its sentences answer
`503`, and the next one starts after 15 s, doubling up to 5 minutes if they keep dying. A worker that
dies while loading counts as memory (`503`); only a load error the worker reports counts toward "broken"
(`500` after two in a row). A worker that does not finish loading within 90 s, or hangs on a sentence for
5 minutes, is killed. The learned costs drift back toward the defaults at each load, and while a
variant is unloaded what its learned load cost holds above its default halves every minute (one long
sentence once kept Kokoro v1.0 at the 4 GB cap and refused every load on Bazzite with 4.6 GB available).
`/v1/status` shows each model's `loadCostMb`, `variant`, `fastStreams`, `workerMb`, `workerSwapMb`, `lost`,
`recycles` and `pauses`. A process cgroup limit (systemd `MemoryMax`, a container) caps slots to what
fits under it, separately from the machine's reserve: one slot fewer once less than a slot's worth is
left, and one slot under 128 MB (or a quarter of a slot's cost). An idle model is unloaded after 5 minutes. It
reloads in about a second (0.9-1.5 s measured with workers) on the next request, and `/v1/info`
starts loading it ahead of the first sentence. A sentence whose client hung up while it waited for a
slot (the app paused or switched) is dropped instead of generated.

Kernel backstops in the systemd unit: `OOMScoreAdjust=500` for the server (its workers raise theirs to
1000), `OOMPolicy=continue` (with the default `stop`, systemd would stop the whole service when the
kernel kills a worker), `MemoryMax=35%`, and `Nice=10`. `systemd-oomd` still acts on whole units: if it
picks this one, the service restarts in 5 s.

#### macOS

- **Available** is the kernel's own figure (`kern.memorystatus_level`): the share of memory that is
  neither wired nor compressed. It counts memory apps hold, the server's own included, so loading or
  unloading the model does not move it, and it stays high until the Mac really is short. The kernel's
  pressure level (`kern.memorystatus_vm_pressure_level`) is what usually drives Low ("warning") and
  Critical ("critical") there. Swap does not count: macOS grows swap on demand, so nearly full
  swapfiles are normal.
- **Freed memory goes back at once.** macOS's allocator caches freed large blocks, and they stay charged
  to the process: after unloading the model the server still held 1560 MB, and no call releases them.
  The allocator reads `MallocLargeCache` only as a process starts, so the server starts itself again
  with `MallocLargeCache=0` (same pid, so launchd is unaffected). Measured: 16 MB after an unload,
  about 250 MB less while generating, and the same speed. Workers (3.1) are started with it set.
- **Workers on a Mac (3.1, checked 2026-11-24 on the M1 Pro).** A worker is a child of the launchd
  agent and runs at its priority (nice 10, not held to the efficiency cores): Kokoro v1.0's fast path
  at 10.5x with five in flight, as before. `workerMb` matched `footprint` on the worker's pid
  (1119 MB). The server holds 2-3 MB of footprint idle; a `kill -9` of the worker mid-batch cost 503s
  and a ~20 s pause, 50 of 50 sentences arrived, and the idle unload gave back 750 MB.
- **No kernel backstop.** launchd offers no memory limit or kill-first setting for an agent, so the
  governor is the only protection. The agent sets `Nice` 10 (apps in use go first when the processor
  is contended; no cost otherwise) and `ProcessType` `Interactive` (see the table above).
- **Addresses.** Tailscale's command lives inside the app (`/Applications/Tailscale.app`), on no
  `PATH`. `setup.sh` finds it and prints the Tailscale address. Started by launchd, that command
  never returns, so the server gives it 3 seconds and looks addresses up beside serving, never
  before it; the service's log lists only the LAN address.

### Protocol 1

Unchanged for existing apps; the additions are optional. Every request carries
`Authorization: Bearer <token>`. Tokens are 12 characters from `23456789abcdefghjkmnpqrstuvwxyz`,
grouped `xxxx-xxxx-xxxx`, and compared case-insensitively.

- `GET /v1/info[?model=NAME]`: `{protocol, model, models, sampleRate, workers, threadsPerWorker, name, server, version, memory}`.
  `models` (3.0) lists the installed models, with Phonon's voice names; `model` stays
  `kokoro-en-v0_19` for older apps. `?model=` preloads that model.
  `workers` is the most sentences at once (the app keeps up to two more in flight; the rest wait in the
  server for a slot, up to 60 s).
- `POST /v1/synthesize` with `{"text", "model", "speakerId"}` (Kokoro) or `{"text", "model", "voice"}`
  (Phonon); no `model` means `kokoro-en-v0_19`. A model or voice the server lacks is a 400.
  Answers `audio/wav`, mono 16-bit PCM, at 1x. Headers
  `X-Generate-Ms`, `X-Queue-Ms`, `X-Slots`.
- `GET /v1/status`: memory level and thresholds, slots, model loaded or not, counters; per model under `models`.
- Errors are JSON `{"error"}`: 400 bad request, 401 wrong token, 500 generation failed, and **503** while
  memory is short: `Retry-After` plus `{"retryAfterMs", "memory", "stopped"}`.
- Connections are kept alive (HTTP/1.1), closed after 75 s idle. `GET /health` needs no token.

## The app

| Piece | Responsibility |
|---|---|
| `NarrationQueueDocument.servers` / `generateOnIds` / `phoneFallback` | The computers (name, local-network `address`, `tailscaleAddress`, token), the chosen ones, and whether this phone stands in while none can generate. Either address may be blank. Stored in `filesDir/narration/queue.json`, which backups leave out, so the token never leaves the phone. Files from before 2026-11-13 hold one `generateOn` id; `NarrationQueue` moves it into `generateOnIds` on load. |
| `reachServer` (in `NarrationServerClient.kt`) | Connects on the first address that answers: the local network first, then Tailscale (`NarrationServerPlanning.routes`). The local address gets a 2.5 s connect timeout while Tailscale is left to try, since away from home it usually does not answer at all. When neither answers, one message covers both; a server that answered (wrong token, another model) is reported over one that could not be reached. Used to open generation, by the connection test, and by the online check. |
| `NarrationServerMonitor` | The online check. While Audio generation is visible, the screen asks every 5 s for the computers not checked in the last 30 s; each check calls `GET /v1/status` on each address in turn (10 s read timeout), which checks the token but neither loads the model nor keeps a Mac awake. Rows read "Online · local network", "Online · Tailscale", "Offline", "Online · … · wrong token" or "stopped, short of memory", with a coloured dot and both addresses. A connection test records its result too. |
| `NarrationServerClient` | HTTP/1.1 over a plain socket, with kept-alive connections reused across sentences (one per sentence in flight, dropped after 45 s idle), so a chapter costs a handful of TCP and Tailscale handshakes instead of one per sentence. A reused connection the server closed is retried once on a fresh one. Cancelling closes the socket. A `503` becomes `NarrationServerBusy` (`retryAfterMs`, `stopped`). It deliberately bypasses Android's cleartext policy, which would otherwise have to allow plain HTTP for the whole app. Tailscale encrypts the traffic. On a home LAN it is plain HTTP with a token. |
| `NarrationServerPlanning` | Compatibility (protocol 1, model `kokoro-en-v0_19`), sentences in flight (one per slot plus two, or plus one at a single slot, at most 9), form checks, and the test summary. |
| `AndroidNarrationSynthesizers` | A Kokoro job goes to the chosen computers when there are any. `location(voice)` (`NarrationPlaces.locationKey`) changes when the choice, the fallback, or a chosen server's addresses or token change. Android-engine voices always generate on the phone. |
| `NarrationPlacePool` | The chosen computers as one synthesizer (see [Several computers](#several-computers)). Its `parallelism` is the sum of their slots, so the generator keeps that many sentences in flight; each sentence goes to the computer with the most free slots. |
| `RemoteKokoroPlace` (in `NarrationSynthesizers.kt`) | One computer in the pool. Prepares the text with `KokoroTextPlanning.spokenText`, as the phone does, and sends it. It uses the phone's voice key (`KokoroVoices.voiceKey`), so clips from the phone and the computers are interchangeable and mix within a chapter. One retry on a dropped connection, after finding the computer again through `reachServer` (so leaving home mid-chapter moves to Tailscale instead of failing over). Sentences that failed together reconnect once, and when that reconnection fails the others fail at once instead of each trying again. A `503` goes up to the pool. |
| `NarrationGenerator` | Keeps `parallelism` sentences unanswered and writes clips in order. Trimming and AAC encoding run on two background threads after the answer, so they hold neither a slot nor the next request. It starts sentences up to three per slot ahead of the one being written (`ClipsAhead`), so a finished clip waiting for its turn never holds a slot (see [Looking ahead](#looking-ahead)). At each sentence it checks the job and the place: choosing another place switches at the next sentence and keeps the clips. A `NarrationServerProblem` (unreachable, wrong token, wrong model) **pauses the queue** with the reason and `pausedForServer`, instead of failing every job. Choosing a place resumes it, and so does Resume. A 400 or 500 for one sentence is retried once, then fails only that chapter. Generation speed is recorded per place (`engine@serverId`). |
| `NarrationProgress.waitingFor` | While every chosen computer has stopped for memory, or none can be reached, the banner reads "Waiting for <name> · 40%" with the reason, and so do the queue row and the notification. While another computer still generates, nothing is shown. Fewer slots are not shown either: sentences just take turns. A computer stopped for 15 minutes counts as out, so with no other place left generation pauses with the reason (`pausedForServer`) and the phone does not stay awake polling for hours. Each computer's slots follow its `X-Slots` (slots + 2, or + 1 at a single slot). |
| `feature/narration/NarrationServersUi.kt` | The **Generate on** section of Audio generation: chips for "This phone" and each computer, any number of computers chosen at once (`NarrationServerPlanning.tapGenerateOn`), a row per computer with its online status (`ServerRows`, redrawn in place as checks return), Add / Edit / Test / Remove. The test sends one sentence per model copy at once and reports the total speed. The banner and queue rows read "Generating on <name>", or "Mac + Bazzite" while several share a chapter. Speeds are kept per computer and per combination (`kokoro@mac+bazzite`); a combination not measured yet adds up its computers' speeds for the estimate. |

## Several computers

Choose several computers and they share each chapter: `NarrationPlacePool` sends each sentence to the
computer with a free slot, and the generator still writes clips in sentence order. Two computers at
about 6x each generate about 11-12x in the app: a 20-minute chapter in about 1.8 minutes instead of
3.5, a 30-chapter batch in under an hour.

### Looking ahead

Clips are written in order, so the sentence being written can be one that is still generating while
later ones have finished. Until 2026-11-14 a finished clip counted against the slots until it was
written: with 10 sentences outstanding for two computers, a long sentence at the front stopped new
ones from being sent. Measured that day on a real batch from the phone (`/v1/status` sampled four
times a second): Bazzite generated 5.4x of its 6.9x and had no sentence at all 14% of the time, the Mac
6.0x of its 7.3x and 11%, 11.4x together. Both had memory to spare and four slots.

The generator now counts only unanswered sentences against the slots, and starts sentences up to
three per slot ahead of the one being written (30 with two computers). Finished clips wait in memory
for their turn: a few MB. A simulation with the sentence lengths of real packs and the phone's
measured network delay gave 11.0-11.4x for the old rule and about 13.6x for this one, of the 14.2x the
two processors deliver; more than three per slot added under 1%. The app's speed with this change
has not been measured yet.

| What happens | What the pool does |
|---|---|
| A computer cannot be reached, rejects the token or runs another model | It is set aside and its sentences go to the others at once. A background probe (`reachServer` + `/v1/status`) checks it after 15 s, then twice as long each time up to 5 minutes, and it rejoins when it answers and is not stopped for memory. |
| A computer answers `503`, stopped for memory | It gets no sentences until its `Retry-After`; the others continue. "Waiting for…" shows only when no computer can generate. A computer stopped for 15 minutes counts as out. |
| A computer answers `503` short of a stop (a slot wait timed out, too many connections) | Only that sentence waits its `Retry-After`; the computer's other slots keep working. |
| No chosen computer can be reached (the phone changing Wi-Fi, a router restarting, a computer asleep) | Generation waits. The banner reads "Waiting for Mac + Bazzite · 40%" with "Can't reach Mac or Bazzite. It resumes by itself". Every computer is checked again after 3 s, then twice as long each time up to 30 s, and generation continues as soon as one answers. After 15 minutes (`MAX_UNREACHABLE_WAIT_MS`) it pauses (`pausedForServer`) with the reason, so a phone that left home does not stay awake checking. The same wait applies when generation starts with no computer in reach. Until 2026-11-14 this paused at once, and a few seconds between two Wi-Fi networks left the queue paused until Resume was tapped. |
| Every chosen computer is out for a reason waiting cannot fix (a wrong token, another model, stopped too long for memory) | Generation pauses (`pausedForServer`) at once with that reason, also when it appears during the wait above. |
| Every chosen computer is out and **This phone** is also chosen | This phone generates, one sentence at a time, until a computer is back. Sentences still waiting for the phone then go to that computer, and the phone frees its model. Without the Kokoro model installed it pauses as above. |
| A sentence returns 400/500 | The generator's one retry may land on another computer. |
| Measured speed | Recorded for the computers that generated the chapter (`kokoro@mac+bazzite`, or `kokoro@bazzite` when the Mac was out throughout). A chapter that mixed places (the phone stood in, or a computer dropped or rejoined) records no speed. |

**This phone** never generates beside the computers. It is about 4x slower, and clips are written in
order, so the computers would sit idle behind its sentence. With computers chosen, its chip only
means "stand in while none can generate". Leaving no computer chosen generates on this phone, as
before.

## Setting it up

1. On the computer: `scripts/narration-server/setup.sh --service`. It prints the token and the LAN and
   Tailscale addresses.
2. In the app: Audio generation → Generate on → **Add a computer**. Enter a name, the local network
   address and the Tailscale address (`ip` or `ip:port`; either may be left blank) and the token.
   Saving runs a connection test. One entry per computer covers home and away: the app tries the local
   network first and falls back to Tailscale.
3. Pick the computer's chip, or several. Kokoro chapters queued from then on, and the one in progress, generate there. Also pick **This phone** to keep generating on the phone while no computer can be reached.

The Tailscale address is the computer's `100.x` address (or its MagicDNS name), which works from anywhere. A Linux firewall may need
port 8790 open for LAN access.

## Verified

- Server 3.1, workers and the memory ladder (2026-11-24, Bazzite): 39 unit tests, clippy clean. A test
  instance beside the service: Kokoro v1.0 fast path 10.2-10.5x over HTTP with five in flight (11.0x
  before; the pipes cost a little), v0.19 6.7x, Phonon answering; the server at 7 MB on start and 12 MB
  after each model loaded and unloaded (320 MB before). `kill -9` of the worker mid-chapter: the five
  sentences in it answered `503`, the next worker started after 15 s, 60 of 60 arrived. With the
  reserve set 1.5 GB under what was free: slots stepped 4 → 3 → 2 → 1 and back as the fast path's
  buffers came and went, 120 of 120 at 9.8x. With the stop line 1.2 GB under: Kokoro v1.0 loaded its
  normal path, stopped below the line, gave back 1.1 GB and resumed after the cooldown, no failed
  sentence. Under `systemd-run -p MemoryMax=1000M`: capped to one slot and recycled 4 → 1; with
  `MemorySwapMax=0` the kernel OOM-killed the worker three times and the server kept its pid and the
  unit stayed active (`OOMPolicy=continue`). `kill -9` of the server left no worker behind.
- Waiting for the network (2026-11-14): `NarrationPlacePoolTest` (both computers out of reach for five seconds mid-chapter and generation going on by itself, the wait shown, the 15-minute limit, a wrong token ending the wait or refusing to start at once). Not yet tried on a phone between two Wi-Fi networks.
- Several computers (2026-11-13): `NarrationPlacePoolTest` (sentences spread over two computers and their slots, one dropping mid-chapter, one coming back through the probe, every computer out with one message, the phone standing in and stepping back, a stop waited out and shown, a stop that lasts 15 minutes, one computer holding back while the other generates) and `NarrationGeneratorTest.computersSharingAChapterWriteItInOrderEvenWhenOneDrops`.

- Unit tests: `NarrationServerClientTest` (token, WAV parsing, 401 vs 500, closed port),
  `NarrationServerPlanningTest`, and `NarrationGeneratorTest` (four sentences in flight written in
  order, an unreachable server pausing with clips kept, switching place mid-chapter).
- Emulator, end to end, against the Mac's launchd service at `10.0.2.2:8790`: the connection test, and a
  real chapter (431 sentences) generated at 5.4x real time with the banner showing the computer.
- Fast path (2026-11-21, Bazzite): `split_kokoro.py`'s three models reproduce the prototype's bit for
  bit; 24 unit tests (silence shortening against sherpa-onnx's rules, chunk parsing); the fidelity and
  speed figures in [Kokoro v1.0's fast path](#kokoro-v10s-fast-path-2026-11-21); the owner's blind
  test; after an idle unload the server went from 1049 MB to 105 MB.
- Fast path (2026-11-21, MacBook Pro M1 Pro): installed with `setup.sh --service` on a machine
  without uv (it fetched its own); the first split's tail did not compile in OpenVINO and the server
  fell back to the normal path by itself, which is how the subtraction above was found; then the
  figures in [Apple silicon (f16)](#apple-silicon-f16), with no invalid audio in either log.
- Learned load cost and released OpenVINO memory (2026-11-21, Bazzite and MacBook Pro M1 Pro): 25 unit
  tests, clippy clean; a test instance beside the installed service on each machine, fed sentences of
  10 to 200 words one at a time and four at once, with the figures in
  [Kokoro v1.0's fast path](#kokoro-v10s-fast-path-2026-11-21) and no failed or invalid sentence. With
  too little memory free for a fresh load, it refused with `503` as before. `/v1/status` reported each
  model's `loadCostMb`.
- Rust server (2026-11-12, Bazzite): unit tests for the memory policy, the PCM conversion and the token
  check; output identical across runs. Squeezed with a memory hog during a five-in-flight load test, it
  dropped to one slot below the reserve, reloaded to shrink (932 → 489 MB), and returned to four slots
  when memory came back. With the reserve forced above what was free, it unloaded (36 MB), answered
  `503` with `Retry-After` instead of loading, and reloaded and finished the run once memory returned. No
  request failed in any run. Forced into Critical, it stopped within a second (0 slots, `503`), unloaded to 37 MB once its two running sentences finished, and resumed by itself. `NarrationServerClientTest` covers kept-alive reuse, a server-closed
  connection and `503` parsing.
- Rust server (2026-11-12, MacBook Pro M1 Pro, macOS 26): built and installed with `setup.sh --service`
  over the Python install (token kept), 14 unit tests, clippy clean (also for Linux x64 and arm64).
  The launchd service generated 48 sentences with five in flight at 6.9x with no failure, and unloaded
  its idle model after 5 minutes (1713 → 18 MB). The levels
  were walked for real during load tests, by wiring memory (`mlock`) with the thresholds set just
  under what was available: below the reserve it dropped to one slot and reloaded to shrink
  (1030 → 520 MB); close to the critical line it kept its one slot instead of unloading; below critical
  it stopped within a second, answered `503` + `Retry-After: 20`, unloaded to 16 MB, and resumed by
  itself when the memory came back. 96 of 96 sentences arrived; none failed. The idle-sleep assertion
  (`caffeinate`) showed in `pmset -g assertions` during requests.
- Emulator on the Mac, end to end, with the app built from the same change (2026-11-12): a queued
  chapter (370 sentences) generated on the launchd service at 6.0x real time in the app and was
  published. With a test instance forced into Critical mid-chapter, the banner read "Waiting for Mac
  Pro · 56%" with the server's reason, the notification "waiting for Mac Pro", and generation resumed by
  itself when the memory came back.
