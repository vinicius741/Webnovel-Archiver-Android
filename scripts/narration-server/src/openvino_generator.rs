//! Kokoro v1.0's generator in OpenVINO, for Apple silicon at f16 (see `fast.rs`):
//! - `trunk.onnx`, the residual blocks and upsamplers, runs at [Options::precision]. The split
//!   rewrites its upsamplers, normalizations and largest convolutions for OpenVINO's ARM plugin.
//! - `tail.onnx`, the last convolution and the inverse STFT, runs at full precision.

use crate::fast::{append, Chunk, Options, HAR_CHANNELS, STYLE_SIZE, X_CHANNELS};
use crate::openvino::{Compiled, Core, Request};
use crate::sherpa::to_pcm16;
use std::ffi::CStr;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::{Condvar, Mutex};

const HAR: &CStr = c"/decoder/generator/Concat_1_output_0";
const X: &CStr = c"/decoder/generator/LeakyRelu_output_0";
const STYLE: &CStr = c"/Slice_2_output_0";
const TRUNK_OUT: &CStr = c"/decoder/generator/Add_8_output_0";
/// Decoder frames above which an outlier sentence (~20 s+ of audio, at 12.5 ms/frame) grows
/// OpenVINO's scratch buffers enough to justify releasing them once the in-flight streams finish.
const LARGE_SENTENCE_FRAMES: usize = 1600;

/// The generator's two models.
pub struct Generator {
    pool: Mutex<Pool>,
    ready: Condvar,
    /// Concurrent OpenVINO requests allowed: matched to `NUM_STREAMS`, so extra HTTP slots can run
    /// `front.onnx` in parallel without allocating idle `InferRequest` buffer sets inside OpenVINO.
    max_running: usize,
    trunk: Compiled,
    tail: Compiled,
    // Last, so the models above are dropped before the runtime that made them.
    _core: Core,
}

/// Requests not in use, a trunk and a tail each (at most [Generator::max_running] live at once), and
/// the scheduling state for draining the pool when scratch buffers need to be released.
#[derive(Default)]
struct Pool {
    idle: Vec<(Request, Request)>,
    running: usize,
    waiting: usize,
    /// Set after an unusually long sentence so buffers are released once the running streams finish.
    needs_release: bool,
    /// Briefly holds new OpenVINO runs while the remaining in-flight stream finishes so `release_memory` can run.
    draining: bool,
}

impl Generator {
    pub fn load(fast: &Path, threads: usize, options: &Options) -> Result<Generator, String> {
        let core = Core::open(&options.library)?;
        let max_running = options.streams.max(1);
        let (streams, threads) = (max_running.to_string(), threads.max(1).to_string());
        // Pinning threads to cores would fight ONNX Runtime's threads, which run the front model.
        // Disable OpenVINO's per-node runtime primitive cache (default 5000): dynamic sentence
        // lengths otherwise accumulate 4+ GB of cached JIT kernels that release_memory() never frees.
        let shared = [
            ("NUM_STREAMS", streams.as_str()),
            ("INFERENCE_NUM_THREADS", threads.as_str()),
            ("ENABLE_CPU_PINNING", "NO"),
            ("CPU_RUNTIME_CACHE_CAPACITY", "0"),
        ];
        let with = |precision: &'static str| [&shared[..], &[("INFERENCE_PRECISION_HINT", precision)]].concat();
        let trunk = core.compile(&fast.join("trunk.onnx"), &with(options.precision))?;
        let tail = core.compile(&fast.join("tail.onnx"), &with("f32"))?;
        Ok(Generator { pool: Mutex::new(Pool::default()), ready: Condvar::new(), max_running, trunk, tail, _core: core })
    }

    fn pool(&self) -> std::sync::MutexGuard<'_, Pool> {
        self.pool.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Turns the front model's output for one request into 16-bit PCM.
    pub fn finish(&self, packed: &[f32], sample_rate: u32) -> Result<Vec<u8>, String> {
        let idle = {
            let mut pool = self.pool();
            pool.waiting += 1;
            while pool.draining || pool.running >= self.max_running {
                pool = self.ready.wait(pool).unwrap_or_else(|poisoned| poisoned.into_inner());
            }
            pool.waiting -= 1;
            pool.running += 1;
            pool.idle.pop()
        };
        let mut pair = match idle {
            Some(pair) => Ok(pair),
            None => self.trunk.request().and_then(|trunk| Ok((trunk, self.tail.request()?))),
        };
        let (result, max_x_frames) = match &mut pair {
            // A panic must still give its place back below: the worker answers it as one failed
            // sentence and goes on, and [Pool::running] now decides who may start.
            Ok((trunk, tail)) => catch_unwind(AssertUnwindSafe(|| self.run(trunk, tail, packed, sample_rate)))
                .unwrap_or_else(|_| (Err("the model panicked on this sentence".to_string()), 0)),
            Err(error) => (Err(error.clone()), 0),
        };
        let oversized = max_x_frames >= LARGE_SENTENCE_FRAMES;
        let mut pool = self.pool();
        pool.running -= 1;
        // A pair that failed or grew for an unusually long sentence is dropped (recreating takes ~0.02 ms).
        if let (Ok(pair), Ok(_)) = (pair, &result) {
            if !oversized {
                pool.idle.push(pair);
            }
        }
        if oversized {
            pool.needs_release = true;
            if pool.running > 0 {
                pool.draining = true;
            }
        }
        // Release OpenVINO's dynamic scratch buffers when the pool empties cleanly (between chapters
        // or during a governor pause), or right after an unusually long sentence drains the other
        // stream. Holding the pool's lock prevents any request from starting meanwhile.
        let mut released = false;
        if pool.running == 0 {
            pool.draining = false;
            if pool.needs_release || pool.waiting == 0 {
                pool.needs_release = false;
                released = self.trunk.release_memory() & self.tail.release_memory();
            }
        }
        if pool.draining {
            // Wait for the remaining in-flight stream to finish and wake everyone after releasing.
        } else if released || oversized {
            self.ready.notify_all();
        } else {
            self.ready.notify_one();
        }
        drop(pool);
        if released {
            // glibc would keep the freed buffers for itself otherwise.
            crate::memory::release_free_heap();
        }
        result
    }

    fn run(&self, trunk: &mut Request, tail: &mut Request, mut packed: &[f32], sample_rate: u32) -> (Result<Vec<u8>, String>, usize) {
        let mut samples = Vec::new();
        let mut max_x_frames = 0usize;
        while !packed.is_empty() {
            let chunk = match Chunk::read(&mut packed) {
                Ok(chunk) => chunk,
                Err(error) => return (Err(error), max_x_frames),
            };
            max_x_frames = max_x_frames.max(chunk.x_frames);
            if let Err(error) = trunk
                .set_input(HAR, &[1, HAR_CHANNELS as i64, chunk.har_frames as i64], chunk.har)
                .and_then(|()| trunk.set_input(X, &[1, X_CHANNELS as i64, chunk.x_frames as i64], chunk.x))
                .and_then(|()| trunk.set_input(STYLE, &[1, STYLE_SIZE as i64], chunk.style))
                .and_then(|()| trunk.run())
                .and_then(|()| tail.set_input_tensor(TRUNK_OUT, &trunk.output()?))
                .and_then(|()| tail.run())
            {
                return (Err(error), max_x_frames);
            }
            let audio = match tail.output() {
                Ok(audio) => audio,
                Err(error) => return (Err(error), max_x_frames),
            };
            let audio = match audio.floats() {
                Ok(audio) => audio,
                Err(error) => return (Err(error), max_x_frames),
            };
            if let Err(error) = append(audio, sample_rate, &mut samples) {
                return (Err(error), max_x_frames);
            }
        }
        (Ok(to_pcm16(&samples)), max_x_frames)
    }
}
