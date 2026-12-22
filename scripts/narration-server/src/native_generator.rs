//! Runs `generator.rs` for the fast path (see `fast.rs`): a few sentences at a time, so memory stays
//! bounded, and gives its memory back between batches.

use crate::fast::{append, Chunk, Options};
use crate::sherpa::to_pcm16;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::{Condvar, Mutex, MutexGuard};

/// Sentences in the generator at once. All its threads work on each, so more would add memory (about
/// 12 MB per second of audio) and little speed; the other slots run the front model meanwhile.
const RUNNING: usize = 2;

pub struct Generator {
    generator: crate::generator::Generator,
    gate: Mutex<Gate>,
    ready: Condvar,
}

#[derive(Default)]
struct Gate {
    running: usize,
    waiting: usize,
}

impl Generator {
    pub fn load(fast: &Path, threads: usize, _options: &Options) -> Result<Generator, String> {
        let generator = crate::generator::Generator::load(&fast.join("generator.bin"), threads)?;
        Ok(Generator { generator, gate: Mutex::default(), ready: Condvar::new() })
    }

    fn gate(&self) -> MutexGuard<'_, Gate> {
        self.gate.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Turns the front model's output for one request into 16-bit PCM.
    pub fn finish(&self, packed: &[f32], sample_rate: u32) -> Result<Vec<u8>, String> {
        let mut gate = self.gate();
        gate.waiting += 1;
        while gate.running >= RUNNING {
            gate = self.ready.wait(gate).unwrap_or_else(|poisoned| poisoned.into_inner());
        }
        gate.waiting -= 1;
        gate.running += 1;
        drop(gate);
        // A panic must still give its place back below.
        let result = catch_unwind(AssertUnwindSafe(|| self.run(packed, sample_rate)))
            .unwrap_or_else(|_| Err("the model panicked on this sentence".to_string()));
        let mut gate = self.gate();
        gate.running -= 1;
        if gate.running == 0 && gate.waiting == 0 {
            self.generator.release();
        }
        drop(gate);
        self.ready.notify_one();
        result
    }

    fn run(&self, mut packed: &[f32], sample_rate: u32) -> Result<Vec<u8>, String> {
        let mut samples = Vec::new();
        while !packed.is_empty() {
            let Chunk { har, har_frames, x, x_frames, style } = Chunk::read(&mut packed)?;
            if har_frames != 60 * x_frames + 1 {
                return Err(format!("{har_frames} source frames do not match {x_frames} feature frames"));
            }
            append(&self.generator.run(har, x, style)?, sample_rate, &mut samples)?;
        }
        Ok(to_pcm16(&samples))
    }
}
