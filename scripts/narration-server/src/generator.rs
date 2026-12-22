//! Kokoro v1.0's generator (the stage that turns features into sound, most of the model's work),
//! written for processors with AVX-512 BF16.
//!
//! It computes the same function as the exported model. What makes it fast:
//! - Convolutions run in the frequency domain: a 32-point transform of each block turns a kernel of
//!   11 taps into 2.8 multiplications per output instead of 11 (7 taps: 2.4, 3 taps: 2.1). That is
//!   exact in real arithmetic, and each frequency is rounded on its own scale.
//! - Those multiplications are matrix products in bf16 with float32 sums; all else is float32.
//! - Each normalization and activation runs on the block about to be convolved, while it is in cache,
//!   and each result's mean and variance are taken as it is written, for the next normalization.
//!
//! Signals are stored a frame at a time (`[frame][channel]`).

use crate::pool::Pool;
use crate::simd::{self, Activation, BINS, LANES, N};
use std::alloc::{alloc_zeroed, dealloc, handle_alloc_error, Layout};
use std::collections::HashMap;
use std::path::Path;
use std::sync::Mutex;

const HAR: usize = 22;
const STYLE: usize = 128;
const FEATURES: usize = 512;
const WIDE: usize = 256;
const NARROW: usize = 128;
const EPSILON: f64 = 1e-5;
const SPECTRUM: usize = 11;
const WINDOW: usize = 20;
const HOP: usize = 5;
/// Decoder frames (12.5 ms each) from which a sentence's memory is freed at once, not kept: 20 s.
const LARGE_SENTENCE: usize = 1600;
const MAGIC: &[u8; 8] = b"WNAGEN1\n";

/// Zeroed memory on a cache-line boundary.
struct Aligned<T> {
    data: *mut T,
    len: usize,
}

// SAFETY: it owns plain numbers.
unsafe impl<T: Send> Send for Aligned<T> {}
unsafe impl<T: Sync> Sync for Aligned<T> {}

impl<T: Copy> Aligned<T> {
    fn new(len: usize) -> Aligned<T> {
        let layout = Self::layout(len);
        // SAFETY: the layout has a size above zero; f32 and u32, the types used, may be all zeros.
        let data = unsafe { alloc_zeroed(layout) } as *mut T;
        if data.is_null() {
            handle_alloc_error(layout);
        }
        Aligned { data, len }
    }

    fn layout(len: usize) -> Layout {
        Layout::array::<T>(len.max(1)).and_then(|l| l.align_to(64)).expect("a buffer size that fits in memory")
    }

    fn slice(&mut self) -> &mut [T] {
        // SAFETY: data holds len initialized values.
        unsafe { std::slice::from_raw_parts_mut(self.data, self.len) }
    }
}

impl<T> Drop for Aligned<T> {
    fn drop(&mut self) {
        let layout = Layout::array::<T>(self.len.max(1)).and_then(|l| l.align_to(64)).expect("the layout it was made with");
        // SAFETY: allocated in new with this layout.
        unsafe { dealloc(self.data.cast(), layout) };
    }
}

/// A pointer several threads use on separate parts.
struct Shared<T>(*mut T);
impl<T> Clone for Shared<T> {
    fn clone(&self) -> Self {
        *self
    }
}
impl<T> Copy for Shared<T> {}
// SAFETY: every pass writes each part from one chunk only.
unsafe impl<T> Send for Shared<T> {}
unsafe impl<T> Sync for Shared<T> {}
impl<T> Shared<T> {
    /// (A method, so closures capture the wrapper and not the bare pointer.)
    fn at(self, offset: usize) -> *mut T {
        // SAFETY: callers stay inside the buffer they made this from.
        unsafe { self.0.add(offset) }
    }
}

struct Tensor {
    shape: Vec<usize>,
    data: Vec<f32>,
}

/// The weights file `split_kokoro.py` writes: magic, count, then each tensor's name, shape, floats.
fn read_weights(path: &Path) -> Result<HashMap<String, Tensor>, String> {
    let bytes = std::fs::read(path).map_err(|e| format!("could not read {}: {e}", path.display()))?;
    let bad = || format!("{} is damaged", path.display());
    let mut rest = bytes.strip_prefix(MAGIC.as_slice()).ok_or_else(bad)?;
    let mut take = |count: usize| -> Result<&[u8], String> {
        let (head, tail) = rest.split_at_checked(count).ok_or_else(bad)?;
        rest = tail;
        Ok(head)
    };
    let number = |bytes: &[u8]| u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) as usize;
    let count = number(take(4)?);
    let mut tensors = HashMap::new();
    for _ in 0..count {
        let length = number(take(4)?);
        let name = String::from_utf8(take(length)?.to_vec()).map_err(|_| bad())?;
        let rank = number(take(4)?);
        if rank > 4 {
            return Err(bad());
        }
        let shape: Vec<usize> = take(4 * rank)?.as_chunks::<4>().0.iter().map(|b| number(b)).collect();
        let size = shape.iter().try_fold(4usize, |size, &n| size.checked_mul(n)).ok_or_else(bad)?;
        let data = take(size)?.as_chunks::<4>().0.iter().map(|b| f32::from_le_bytes(*b)).collect();
        tensors.insert(name, Tensor { shape, data });
    }
    Ok(tensors)
}

struct Weights(HashMap<String, Tensor>);

impl Weights {
    fn take(&mut self, name: &str, shape: &[usize]) -> Result<Vec<f32>, String> {
        let tensor = self.0.remove(name).ok_or_else(|| format!("the generator's weights have no {name}"))?;
        if tensor.shape != shape {
            return Err(format!("{name} is {:?}, not {shape:?}", tensor.shape));
        }
        Ok(tensor.data)
    }
}

/// bf16 as the processor rounds it: to nearest, ties to even.
fn bf16(value: f32) -> u32 {
    let bits = value.to_bits();
    (bits + 0x7fff + ((bits >> 16) & 1)) >> 16
}

fn pair(low: f32, high: f32) -> u32 {
    bf16(low) | (bf16(high) << 16)
}

/// A normalization's style projection and the Snake activation after it.
struct Norm {
    /// `[2 * channels][STYLE]`: gamma, then beta.
    project: Vec<f32>,
    offset: Vec<f32>,
    alpha: Vec<f32>,
}

impl Norm {
    fn activation(&self, style: &[f32], moments: &Moments) -> Activation {
        let channels = self.alpha.len();
        let project = |row: usize| -> f32 {
            self.offset[row] + self.project[row * STYLE..(row + 1) * STYLE].iter().zip(style).map(|(w, s)| w * s).sum::<f32>()
        };
        let mut act =
            Activation { scale: vec![0.0; channels], shift: vec![0.0; channels], turns: vec![0.0; channels], inverse: vec![0.0; channels] };
        for c in 0..channels {
            let scale = f64::from(1.0 + project(c)) / (moments.variance[c] + EPSILON).sqrt();
            act.scale[c] = scale as f32;
            act.shift[c] = (f64::from(project(channels + c)) - moments.mean[c] * scale) as f32;
            act.turns[c] = self.alpha[c] * std::f32::consts::FRAC_1_PI;
            act.inverse[c] = 1.0 / self.alpha[c];
        }
        act
    }
}

/// A convolution with its kernel's transform: `[bin][channels / 16][channels][16]` pairs (re, im).
struct Conv {
    channels: usize,
    taps: usize,
    dilation: usize,
    weights: Aligned<u32>,
    bias: Vec<f32>,
    norm: Norm,
}

impl Conv {
    fn new(channels: usize, taps: usize, dilation: usize, kernel: &[f32], bias: Vec<f32>, norm: Norm) -> Conv {
        let mut weights = Aligned::<u32>::new(BINS * channels * channels);
        for (bin, out) in weights.slice().chunks_exact_mut(channels * channels).enumerate() {
            // What each tap adds to the pair. The inverse transform multiplies by N; undone here.
            let waves: Vec<(f32, f32)> = (0..taps)
                .map(|k| {
                    let turn = |bin: usize| (-2.0 * std::f64::consts::PI * (bin * k % N) as f64 / N as f64).sin_cos();
                    // Bins 0 and N / 2 are real and share a pair.
                    let (re, im) = if bin == 0 { (turn(0).1, turn(N / 2).1) } else { (turn(bin).1, turn(bin).0) };
                    ((re / N as f64) as f32, (im / N as f64) as f32)
                })
                .collect();
            for (index, taps) in kernel.chunks_exact(taps).enumerate() {
                let (row, column) = (index / channels, index % channels);
                let (re, im) = taps.iter().zip(&waves).fold((0.0, 0.0), |(re, im), (w, wave)| (re + w * wave.0, im + w * wave.1));
                out[(row / LANES * channels + column) * LANES + row % LANES] = pair(re, im);
            }
        }
        Conv { channels, taps, dilation, weights, bias, norm }
    }
}

/// Three rounds of two convolutions with a skip connection around each round.
struct Block {
    rounds: Vec<[Conv; 2]>,
}

/// An upsampler (transposed convolution whose kernel is twice its stride): each input frame and the
/// one before it give [stride] output frames. `[outputs * stride / 16][inputs][16]` pairs.
struct Upsampler {
    inputs: usize,
    outputs: usize,
    stride: usize,
    padding: usize,
    weights: Aligned<u32>,
    bias: Vec<f32>,
}

impl Upsampler {
    fn new(inputs: usize, outputs: usize, stride: usize, padding: usize, kernel: &[f32], bias: Vec<f32>) -> Upsampler {
        let mut weights = Aligned::<u32>::new(outputs * stride * inputs);
        let w = weights.slice();
        for input in 0..inputs {
            for output in 0..outputs {
                let taps = &kernel[(input * outputs + output) * 2 * stride..][..2 * stride];
                for phase in 0..stride {
                    let row = phase * outputs + output;
                    w[(row / LANES * inputs + input) * LANES + row % LANES] = pair(taps[phase], taps[phase + stride]);
                }
            }
        }
        Upsampler { inputs, outputs, stride, padding, weights, bias }
    }
}

/// A plain float32 convolution over whole windows: `[outputs / 16][taps * inputs][16]`.
struct Window {
    inputs: usize,
    outputs: usize,
    taps: usize,
    stride: usize,
    padding: usize,
    weights: Aligned<f32>,
    bias: Vec<f32>,
}

impl Window {
    fn new(inputs: usize, outputs: usize, [taps, stride, padding]: [usize; 3], kernel: &[f32], mut bias: Vec<f32>) -> Window {
        let rows = outputs.next_multiple_of(LANES);
        let mut weights = Aligned::<f32>::new(rows * taps * inputs);
        let w = weights.slice();
        for output in 0..outputs {
            for input in 0..inputs {
                for tap in 0..taps {
                    w[(output / LANES * taps * inputs + tap * inputs + input) * LANES + output % LANES] =
                        kernel[(output * inputs + input) * taps + tap];
                }
            }
        }
        bias.resize(rows, 0.0);
        Window { inputs, outputs: rows, taps, stride, padding, weights, bias }
    }
}

/// Each channel's mean and variance over a whole signal.
struct Moments {
    mean: Vec<f64>,
    variance: Vec<f64>,
}

/// One chunk's part of the [Moments].
#[derive(Clone)]
struct Part {
    frames: usize,
    mean: [f32; WIDE],
    squares: [f32; WIDE],
}

impl Moments {
    fn join(parts: &[Part], channels: usize) -> Moments {
        let frames: f64 = parts.iter().map(|p| p.frames as f64).sum::<f64>().max(1.0);
        let (mut mean, mut variance) = (vec![0.0f64; channels], vec![0.0f64; channels]);
        for part in parts {
            for (mean, &m) in mean.iter_mut().zip(&part.mean) {
                *mean += f64::from(m) * part.frames as f64 / frames;
            }
        }
        for part in parts {
            for c in 0..channels {
                let off = f64::from(part.mean[c]) - mean[c];
                variance[c] += (f64::from(part.squares[c]) + off * off * part.frames as f64) / frames;
            }
        }
        Moments { mean, variance }
    }
}

/// A thread's own working memory, sized for the largest chunk.
struct Scratch {
    signal: Aligned<f32>,
    x: Aligned<u32>,
    y: Aligned<f32>,
}

/// Blocks one chunk transforms at a time, per width; both spectra must fit in a core's L2 cache.
/// Half or twice as many run at the same speed on a Ryzen Z1 Extreme.
fn blocks_for(channels: usize) -> usize {
    if channels == WIDE {
        6
    } else {
        12
    }
}
const MAX_BLOCKS: usize = 15;
const MAX_CHUNK: usize = 512;
/// Extra room between bins, so 16 bins do not compete for the same few cache lines.
const BIN_GAP: usize = 3 * LANES;

impl Scratch {
    fn new() -> Scratch {
        Scratch {
            signal: Aligned::new(MAX_CHUNK * WIDE),
            x: Aligned::new(BINS * (2 * MAX_BLOCKS * WIDE + BIN_GAP)),
            y: Aligned::new(BINS * (2 * MAX_BLOCKS * WIDE + BIN_GAP)),
        }
    }
}

/// One sentence's signals, kept for the next sentence.
struct Work {
    buffers: [Aligned<f32>; 4],
    parts: Vec<Part>,
}

/// What a convolution pass does with its result.
struct Finish<'a> {
    add: &'a [Shared<f32>],
    /// Divide by three (the blocks' average) and apply a leaky ReLU with this slope.
    last: Option<f32>,
    out: Shared<f32>,
}

pub struct Generator {
    pool: Pool<Scratch>,
    noise: [(Window, Block); 2],
    ups: [Upsampler; 2],
    blocks: [[Block; 3]; 2],
    post: Window,
    /// The inverse transform's cosine and sine parts, `[SPECTRUM][WINDOW]`, window included.
    waves: [Vec<f32>; 2],
    idle: Mutex<Vec<Work>>,
}

const PANICKED: &str = "the generator failed on this sentence";

impl Generator {
    pub fn load(path: &Path, threads: usize) -> Result<Generator, String> {
        if !simd::supported() {
            return Err("this processor has no AVX-512 BF16".to_string());
        }
        let mut w = Weights(read_weights(path)?);
        let mut block = |name: String, channels: usize, taps: usize| -> Result<Block, String> {
            let mut rounds = Vec::new();
            for (round, dilation) in [1, 3, 5].into_iter().enumerate() {
                let mut conv = |set: usize, dilation: usize| -> Result<Conv, String> {
                    let norm = Norm {
                        project: w.take(&format!("{name}.adain{set}.{round}.fc.weight"), &[2 * channels, STYLE])?,
                        offset: w.take(&format!("{name}.adain{set}.{round}.fc.bias"), &[2 * channels])?,
                        alpha: w.take(&format!("{name}.alpha{set}.{round}"), &[1, channels, 1])?,
                    };
                    let kernel = w.take(&format!("{name}.convs{set}.{round}.weight"), &[channels, channels, taps])?;
                    let bias = w.take(&format!("{name}.convs{set}.{round}.bias"), &[channels])?;
                    Ok(Conv::new(channels, taps, dilation, &kernel, bias, norm))
                };
                rounds.push([conv(1, dilation)?, conv(2, 1)?]);
            }
            Ok(Block { rounds })
        };
        let noise_blocks = [block("noise_res.0".into(), WIDE, 7)?, block("noise_res.1".into(), NARROW, 11)?];
        let mut stage = |first: usize, channels: usize| -> Result<[Block; 3], String> {
            Ok([
                block(format!("resblocks.{first}"), channels, 3)?,
                block(format!("resblocks.{}", first + 1), channels, 7)?,
                block(format!("resblocks.{}", first + 2), channels, 11)?,
            ])
        };
        let blocks = [stage(0, WIDE)?, stage(3, NARROW)?];
        let mut window = |name: &str, inputs: usize, outputs: usize, [taps, stride, padding]: [usize; 3]| -> Result<Window, String> {
            let kernel = w.take(&format!("{name}.weight"), &[outputs, inputs, taps])?;
            let bias = w.take(&format!("{name}.bias"), &[outputs])?;
            Ok(Window::new(inputs, outputs, [taps, stride, padding], &kernel, bias))
        };
        let noise_windows = [window("noise_convs.0", HAR, WIDE, [12, 6, 3])?, window("noise_convs.1", HAR, NARROW, [1, 1, 0])?];
        let post = window("conv_post", NARROW, 2 * SPECTRUM, [7, 1, 3])?;
        let mut up = |name: &str, inputs: usize, outputs: usize, stride: usize, padding: usize| -> Result<Upsampler, String> {
            let kernel = w.take(&format!("{name}.weight"), &[inputs, outputs, 2 * stride])?;
            Ok(Upsampler::new(inputs, outputs, stride, padding, &kernel, w.take(&format!("{name}.bias"), &[outputs])?))
        };
        let ups = [up("ups.0", FEATURES, WIDE, 10, 5)?, up("ups.1", WIDE, NARROW, 6, 3)?];
        let waves =
            [w.take("stft.weight_backward_real", &[SPECTRUM, 1, WINDOW])?, w.take("stft.weight_backward_imag", &[SPECTRUM, 1, WINDOW])?];
        let [w0, w1] = noise_windows;
        let [b0, b1] = noise_blocks;
        Ok(Generator {
            pool: Pool::new(threads, Scratch::new),
            noise: [(w0, b0), (w1, b1)],
            ups,
            blocks,
            post,
            waves,
            idle: Mutex::new(Vec::new()),
        })
    }

    /// Turns the features of one sentence into samples at 24 kHz: [har] is `[22][60 * T + 1]`, [x]
    /// `[512][T]` and [style] 128 long, as the exported model lays them out.
    pub fn run(&self, har: &[f32], x: &[f32], style: &[f32]) -> Result<Vec<f32>, String> {
        let steps = x.len() / FEATURES;
        if steps == 0 || x.len() != steps * FEATURES || har.len() != HAR * (60 * steps + 1) || style.len() != STYLE {
            return Err("the generator's inputs do not have the expected sizes".to_string());
        }
        let size = (60 * steps + 1) * NARROW;
        let kept = self.idle.lock().unwrap_or_else(|p| p.into_inner()).pop();
        let mut work = match kept {
            Some(work) if work.buffers[0].len >= size => work,
            _ => Work { buffers: std::array::from_fn(|_| Aligned::new(size + size / 4)), parts: Vec::new() },
        };
        let result = self.speak(&mut work, har, x, steps, style);
        if steps < LARGE_SENTENCE {
            self.idle.lock().unwrap_or_else(|p| p.into_inner()).push(work);
        }
        result
    }

    /// Frees the memory kept for the next sentence.
    pub fn release(&self) {
        self.idle.lock().unwrap_or_else(|p| p.into_inner()).clear();
    }

    fn speak(&self, work: &mut Work, har: &[f32], x: &[f32], steps: usize, style: &[f32]) -> Result<Vec<f32>, String> {
        let [a, b, c, d] = &work.buffers;
        let [stage, spare, residual, total] = [Shared(a.data), Shared(b.data), Shared(c.data), Shared(d.data)];
        let parts = &mut work.parts;
        let har = rows(har, HAR, self.noise[0].0.padding);
        let har_frames = 60 * steps + 1;
        let mut input = rows(x, FEATURES, 1);
        for (index, slope) in [0.1, 0.01].into_iter().enumerate() {
            let (window, block) = &self.noise[index];
            let up = &self.ups[index];
            let channels = up.outputs;
            let frames = if index == 0 { 10 * steps } else { har_frames };
            // The harmonic source, through its own block, into `stage`.
            self.window(window, &har[(self.noise[0].0.padding - window.padding) * HAR..], frames, stage, parts)?;
            let moments = Moments::join(parts, channels);
            self.block(block, stage, spare, residual, stage, &[], None, frames, &moments, style, parts)?;
            // Plus the signal so far, upsampled. The second stage starts one frame late, mirrored.
            let late = index;
            Self::upsample(&self.pool, up, &input, frames - late, spare)?;
            self.join(stage, spare, frames, late, channels, parts)?;
            let moments = Moments::join(parts, channels);
            // The average of three blocks goes to `total`.
            for (n, block) in self.blocks[index].iter().enumerate() {
                let so_far = if n == 0 { &[][..] } else { &[total][..] };
                self.block(block, stage, spare, residual, total, so_far, (n == 2).then_some(slope), frames, &moments, style, parts)?;
            }
            if index == 0 {
                // SAFETY: total holds frames * channels floats, and no pass is running.
                let total = unsafe { std::slice::from_raw_parts(total.0, frames * channels) };
                input = vec![0.0; (frames + 2) * channels];
                input[channels..(frames + 1) * channels].copy_from_slice(total);
            }
        }
        self.sound(total, har_frames)
    }

    /// Runs a residual block on [input] (whose moments are given) into [out], adding [add] at the end.
    #[allow(clippy::too_many_arguments)]
    fn block(
        &self,
        block: &Block,
        input: Shared<f32>,
        spare: Shared<f32>,
        residual: Shared<f32>,
        out: Shared<f32>,
        add: &[Shared<f32>],
        last: Option<f32>,
        frames: usize,
        moments: &Moments,
        style: &[f32],
        parts: &mut Vec<Part>,
    ) -> Result<(), String> {
        let mut source = input;
        let mut owned: Option<Moments> = None;
        for (round, [first, second]) in block.rounds.iter().enumerate() {
            let act = first.norm.activation(style, owned.as_ref().unwrap_or(moments));
            Self::convolve(&self.pool, first, &act, source, frames, &Finish { add: &[], last: None, out: spare }, Some(parts))?;
            let act = second.norm.activation(style, &Moments::join(parts, first.channels));
            if round + 1 < block.rounds.len() {
                Self::convolve(
                    &self.pool,
                    second,
                    &act,
                    spare,
                    frames,
                    &Finish { add: &[source], last: None, out: residual },
                    Some(parts),
                )?;
                owned = Some(Moments::join(parts, first.channels));
                source = residual;
            } else {
                let mut all = vec![source];
                all.extend_from_slice(add);
                Self::convolve(&self.pool, second, &act, spare, frames, &Finish { add: &all, last, out }, None)?;
            }
        }
        Ok(())
    }

    fn convolve(
        pool: &Pool<Scratch>,
        conv: &Conv,
        act: &Activation,
        source: Shared<f32>,
        frames: usize,
        finish: &Finish,
        parts: Option<&mut Vec<Part>>,
    ) -> Result<(), String> {
        let (dilation, fresh) = (conv.dilation, N + 1 - conv.taps);
        let span = dilation * fresh;
        let groups = blocks_for(conv.channels).div_ceil(dilation);
        let size = groups * span;
        let chunks = frames.div_ceil(size);
        let slots = parts.map(|parts| Self::slots(parts, chunks));
        let done = pool.run(chunks, &|chunk, scratch| {
            let start = chunk * size;
            // SAFETY: chunks write separate frames of `out` and separate slots; the processor's
            // features were checked in load.
            unsafe {
                match conv.channels {
                    WIDE => convolve_chunk::<WIDE>(conv, act, source, frames, start, groups, finish, scratch),
                    _ => convolve_chunk::<NARROW>(conv, act, source, frames, start, groups, finish, scratch),
                }
                if let Some(slots) = slots {
                    measure(finish.out, conv.channels, start, size.min(frames - start), slots.at(chunk));
                }
            }
        });
        done.then_some(()).ok_or_else(|| PANICKED.to_string())
    }

    fn slots(parts: &mut Vec<Part>, count: usize) -> Shared<Part> {
        parts.clear();
        parts.resize(count, Part { frames: 0, mean: [0.0; WIDE], squares: [0.0; WIDE] });
        Shared(parts.as_mut_ptr())
    }

    fn window(&self, window: &Window, input: &[f32], frames: usize, out: Shared<f32>, parts: &mut Vec<Part>) -> Result<(), String> {
        const SIZE: usize = 256;
        assert!(((frames - 1) * window.stride + window.taps) * window.inputs <= input.len());
        let count = frames.div_ceil(SIZE);
        let slots = Self::slots(parts, count);
        let done = self.pool.run(count, &|chunk, _| {
            let start = chunk * SIZE;
            let size = SIZE.min(frames - start);
            // SAFETY: the windows are inside input (asserted), and chunks write separate frames.
            unsafe {
                for t in start..start + size {
                    let x = input.as_ptr().add(t * window.stride * window.inputs);
                    simd::multiply_f32(
                        window.weights.data,
                        window.bias.as_ptr(),
                        window.outputs,
                        x,
                        window.taps * window.inputs,
                        out.at(t * window.outputs),
                    );
                }
                measure(out, window.outputs, start, size, slots.at(chunk));
            }
        });
        done.then_some(()).ok_or_else(|| PANICKED.to_string())
    }

    /// Writes [frames] upsampled frames. [input] has a zero frame before and after the signal.
    fn upsample(pool: &Pool<Scratch>, up: &Upsampler, input: &[f32], frames: usize, out: Shared<f32>) -> Result<(), String> {
        const SIZE: usize = 12;
        // Input frame q (0-based, one past the end included) gives output frames q * stride - padding on.
        let steps = input.len() / up.inputs - 1;
        assert!(frames + up.padding <= steps * up.stride);
        let done = pool.run(steps.div_ceil(SIZE), &|chunk, scratch| {
            let start = chunk * SIZE;
            let count = SIZE.min(steps - start);
            let rows = up.outputs * up.stride;
            // SAFETY: input holds steps + 1 frames; each input step writes its own output frames.
            unsafe {
                for n in 0..count {
                    let before = input.as_ptr().add((start + n) * up.inputs);
                    for j in (0..up.inputs).step_by(LANES) {
                        simd::store_pairs(before.add(up.inputs + j), before.add(j), scratch.x.data.add(n * up.inputs + j));
                    }
                }
                match up.inputs {
                    FEATURES => simd::multiply::<FEATURES>(up.weights.data, rows, scratch.x.data, count, scratch.y.data, rows),
                    _ => simd::multiply::<WIDE>(up.weights.data, rows, scratch.x.data, count, scratch.y.data, rows),
                }
                for n in 0..count {
                    for phase in 0..up.stride {
                        let Some(t) = ((start + n) * up.stride + phase).checked_sub(up.padding).filter(|&t| t < frames) else { continue };
                        for c in 0..up.outputs {
                            *out.at(t * up.outputs + c) = *scratch.y.data.add(n * rows + phase * up.outputs + c) + up.bias[c];
                        }
                    }
                }
            }
        });
        done.then_some(()).ok_or_else(|| PANICKED.to_string())
    }

    /// stage += more, where [more] starts [late] frames in and its second frame stands in for the first.
    fn join(
        &self,
        stage: Shared<f32>,
        more: Shared<f32>,
        frames: usize,
        late: usize,
        channels: usize,
        parts: &mut Vec<Part>,
    ) -> Result<(), String> {
        const SIZE: usize = 256;
        let count = frames.div_ceil(SIZE);
        let slots = Self::slots(parts, count);
        let done = self.pool.run(count, &|chunk, _| {
            let start = chunk * SIZE;
            let size = SIZE.min(frames - start);
            // SAFETY: chunks write separate frames of stage; more holds frames - late frames.
            unsafe {
                for t in start..start + size {
                    let from = t.checked_sub(late).unwrap_or(1);
                    for c in 0..channels {
                        *stage.at(t * channels + c) += *more.at(from * channels + c);
                    }
                }
                measure(stage, channels, start, size, slots.at(chunk));
            }
        });
        done.then_some(()).ok_or_else(|| PANICKED.to_string())
    }

    /// The last convolution and the inverse short-time transform, in float32.
    fn sound(&self, signal: Shared<f32>, frames: usize) -> Result<Vec<f32>, String> {
        const SIZE: usize = 256;
        let post = &self.post;
        let mut audio = vec![0.0f32; (frames - 1) * HOP];
        let out = Shared(audio.as_mut_ptr());
        let (length, reach) = (audio.len(), WINDOW / HOP - 1);
        let done = self.pool.run((frames - 1).div_ceil(SIZE), &|chunk, scratch| {
            // Samples of hops first..first + size, counted with the WINDOW / 2 that are cut off.
            let first = chunk * SIZE + WINDOW / 2 / HOP;
            let end = (first + SIZE).min(frames - 1 + WINDOW / 2 / HOP);
            let mut sound = [0.0f32; (SIZE + 8) * HOP + WINDOW];
            let origin = first - reach.min(first);
            for t in origin..end.min(frames) {
                let mut bands = [0.0f32; 32];
                // SAFETY: rows outside the signal are zeros in the scratch copy.
                unsafe {
                    let window = scratch.signal.data;
                    let x = if t >= post.padding && t + post.padding < frames {
                        signal.at((t - post.padding) * post.inputs).cast_const()
                    } else {
                        for k in 0..post.taps {
                            let row = std::slice::from_raw_parts_mut(window.add(k * post.inputs), post.inputs);
                            match (t + k).checked_sub(post.padding).filter(|&from| from < frames) {
                                Some(from) => row.copy_from_slice(std::slice::from_raw_parts(signal.at(from * post.inputs), post.inputs)),
                                None => row.fill(0.0),
                            }
                        }
                        window.cast_const()
                    };
                    simd::multiply_f32(post.weights.data, post.bias.as_ptr(), post.outputs, x, post.taps * post.inputs, bands.as_mut_ptr());
                }
                let place = &mut sound[(t - origin) * HOP..][..WINDOW];
                for band in 0..SPECTRUM {
                    let (size, phase) = (bands[band].exp(), bands[SPECTRUM + band].sin());
                    let (re, im) = (size * phase.cos(), size * phase.sin());
                    let (cosine, sine) = (&self.waves[0][band * WINDOW..][..WINDOW], &self.waves[1][band * WINDOW..][..WINDOW]);
                    for (s, (c, i)) in place.iter_mut().zip(cosine.iter().zip(sine)) {
                        *s += re * c - im * i;
                    }
                }
            }
            for hop in first..end {
                for s in 0..HOP {
                    let to = hop * HOP + s - WINDOW / 2;
                    if to < length {
                        // SAFETY: inside audio, and each hop belongs to one chunk.
                        unsafe { *out.at(to) = sound[(hop - origin) * HOP + s] };
                    }
                }
            }
        });
        done.then_some(audio).ok_or_else(|| PANICKED.to_string())
    }
}

/// `[channel][frame]` to `[frame][channel]`, with [padding] zero frames on both sides.
fn rows(x: &[f32], channels: usize, padding: usize) -> Vec<f32> {
    let frames = x.len() / channels;
    let mut out = vec![0.0; (frames + 2 * padding) * channels];
    for (c, line) in x.chunks_exact(frames).enumerate() {
        for (t, &value) in line.iter().enumerate() {
            out[(t + padding) * channels + c] = value;
        }
    }
    out
}

/// Writes the [Moments] of [frames] frames of [x] from [start] on.
///
/// SAFETY: needs the features in [simd::supported]; the frames must be inside x and nobody else's now.
#[target_feature(enable = "avx512f,avx512bw,avx512vl,avx512dq,avx512bf16")]
unsafe fn measure(x: Shared<f32>, channels: usize, start: usize, frames: usize, slot: *mut Part) {
    let part = &mut *slot;
    part.frames = frames;
    simd::moments(x.at(start * channels), channels, frames, part.mean.as_mut_ptr(), part.squares.as_mut_ptr());
}

/// Frames from [start] on, [groups] times `dilation * fresh` of them: each group is [dilation]
/// interleaved blocks of 32 samples, of which the first `fresh = 33 - taps` results are whole.
///
/// SAFETY: needs the features in [simd::supported], C == conv.channels, a source of [frames] frames
/// that nobody writes, and an output whose frames in this chunk are nobody else's.
#[allow(clippy::too_many_arguments)]
#[target_feature(enable = "avx512f,avx512bw,avx512vl,avx512dq,avx512bf16")]
unsafe fn convolve_chunk<const C: usize>(
    conv: &Conv,
    act: &Activation,
    source: Shared<f32>,
    frames: usize,
    start: usize,
    groups: usize,
    finish: &Finish,
    scratch: &mut Scratch,
) {
    let (dilation, fresh) = (conv.dilation, N + 1 - conv.taps);
    let span = dilation * fresh;
    let groups = groups.min((frames - start).div_ceil(span));
    let blocks = groups * dilation;
    let padding = (conv.taps - 1) / 2 * dilation;
    let rows = groups * span + 2 * padding;
    assert!(rows <= MAX_CHUNK && blocks <= MAX_BLOCKS);
    let (signal, x, y) = (scratch.signal.data, scratch.x.data, scratch.y.data);

    // The activated input, with zeros outside the signal. Row 0 is frame start - padding.
    let before = padding.saturating_sub(start);
    let from = start + before - padding;
    let inside = (rows - before).min(frames - from);
    std::ptr::write_bytes(signal, 0, before * C);
    simd::activate(act, C, source.at(from * C), inside, signal.add(before * C));
    std::ptr::write_bytes(signal.add((before + inside) * C), 0, (rows - before - inside) * C);

    let (columns, bin) = (2 * blocks, 2 * blocks * C + BIN_GAP);
    for block in 0..blocks {
        let row = block / dilation * span + block % dilation;
        for j in (0..C).step_by(LANES) {
            simd::transform(signal.add(row * C + j), dilation * C, x.add(2 * block * C + j), bin, C);
        }
    }
    for b in 0..BINS {
        simd::multiply::<C>(conv.weights.data.add(b * C * C), C, x.add(b * bin), columns, y.add(b * bin), C);
    }
    for block in 0..blocks {
        let first = start + block / dilation * span + block % dilation;
        for j in (0..C).step_by(LANES) {
            let samples = simd::restore(y.add(2 * block * C + j), bin, C);
            for (m, &sample) in samples.iter().enumerate().take(fresh) {
                let t = first + m * dilation;
                if t < frames {
                    let at = t * C + j;
                    let mut add = [std::ptr::null(); 2];
                    for (to, from) in add.iter_mut().zip(finish.add) {
                        *to = from.at(at).cast_const();
                    }
                    simd::finish(sample, conv.bias.as_ptr().add(j), &add[..finish.add.len()], finish.last, finish.out.at(at));
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Repeatable noise in -1..1.
    fn noise(count: usize, seed: u64) -> Vec<f32> {
        let mut state = seed.wrapping_mul(0x9e37_79b9_7f4a_7c15) | 1;
        (0..count)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 7;
                state ^= state << 17;
                (state >> 40) as f32 / (1u64 << 23) as f32 - 1.0
            })
            .collect()
    }

    fn decibels(expected: &[f64], actual: &[f32]) -> f64 {
        assert_eq!(expected.len(), actual.len());
        let error: f64 = expected.iter().zip(actual).map(|(e, &a)| (e - f64::from(a)).powi(2)).sum();
        10.0 * (expected.iter().map(|e| e * e).sum::<f64>() / error.max(1e-300)).log10()
    }

    #[test]
    fn convolutions_match_the_plain_sum() {
        if !simd::supported() {
            return;
        }
        let pool = Pool::new(3, Scratch::new);
        // Every shape in the model, at lengths around a block, a chunk and several chunks.
        for (channels, taps, dilation) in
            [(NARROW, 3, 1), (NARROW, 7, 3), (NARROW, 11, 1), (NARROW, 11, 5), (WIDE, 3, 5), (WIDE, 7, 1), (WIDE, 11, 3)]
        {
            let kernel = noise(channels * channels * taps, 1);
            let bias = noise(channels, 2);
            let norm = Norm { project: vec![], offset: vec![], alpha: vec![] };
            let conv = Conv::new(channels, taps, dilation, &kernel, bias.clone(), norm);
            let act = Activation {
                scale: noise(channels, 3),
                shift: noise(channels, 4),
                turns: vec![2.0 / std::f32::consts::PI; channels],
                inverse: vec![0.5; channels],
            };
            for frames in [1, 23, 400] {
                let mut x = noise(frames * channels, 5);
                let mut skip = noise(frames * channels, 6);
                let last = (frames == 23).then_some(0.1);
                let active: Vec<f64> = x
                    .iter()
                    .enumerate()
                    .map(|(i, &x)| {
                        let y = f64::from(x) * f64::from(act.scale[i % channels]) + f64::from(act.shift[i % channels]);
                        y + (2.0 * y).sin().powi(2) / 2.0
                    })
                    .collect();
                let mut expected = vec![0.0f64; frames * channels];
                for t in 0..frames {
                    for row in 0..channels {
                        let mut sum = f64::from(bias[row]) + f64::from(skip[t * channels + row]);
                        for tap in 0..taps {
                            let Some(from) = (t + tap * dilation).checked_sub((taps - 1) / 2 * dilation).filter(|&from| from < frames)
                            else {
                                continue;
                            };
                            for column in 0..channels {
                                sum += f64::from(kernel[(row * channels + column) * taps + tap]) * active[from * channels + column];
                            }
                        }
                        if let Some(slope) = last {
                            sum = if sum < 0.0 { sum / 3.0 * f64::from(slope) } else { sum / 3.0 };
                        }
                        expected[t * channels + row] = sum;
                    }
                }
                let mut out = vec![0.0f32; frames * channels];
                let mut parts = Vec::new();
                let finish = Finish { add: &[Shared(skip.as_mut_ptr())], last, out: Shared(out.as_mut_ptr()) };
                Generator::convolve(&pool, &conv, &act, Shared(x.as_mut_ptr()), frames, &finish, Some(&mut parts)).unwrap();
                let quality = decibels(&expected, &out);
                assert!(quality > 45.0, "{channels} channels, {taps} taps, dilation {dilation}, {frames} frames: {quality:.1} dB");
                let moments = Moments::join(&parts, channels);
                for c in [0, channels - 1] {
                    let line: Vec<f64> = out.iter().skip(c).step_by(channels).map(|&v| f64::from(v)).collect();
                    let mean = line.iter().sum::<f64>() / frames as f64;
                    let variance = line.iter().map(|v| (v - mean).powi(2)).sum::<f64>() / frames as f64;
                    assert!((moments.mean[c] - mean).abs() < 1e-4 * (1.0 + mean.abs()));
                    assert!((moments.variance[c] - variance).abs() < 1e-4 * (1.0 + variance));
                }
            }
        }
    }

    #[test]
    fn upsamplers_match_the_transposed_convolution() {
        if !simd::supported() {
            return;
        }
        let pool = Pool::new(3, Scratch::new);
        for (inputs, outputs, stride, padding, steps) in [(FEATURES, WIDE, 10, 5, 30), (WIDE, NARROW, 6, 3, 1)] {
            let kernel = noise(inputs * outputs * 2 * stride, 1);
            let bias = noise(outputs, 2);
            let x = noise(inputs * steps, 3);
            let frames = steps * stride;
            let mut expected = vec![0.0f64; frames * outputs];
            for (i, v) in expected.iter_mut().enumerate() {
                *v = f64::from(bias[i % outputs]);
            }
            for step in 0..steps {
                for tap in 0..2 * stride {
                    let Some(t) = (step * stride + tap).checked_sub(padding).filter(|&t| t < frames) else { continue };
                    for input in 0..inputs {
                        for output in 0..outputs {
                            expected[t * outputs + output] +=
                                f64::from(x[input * steps + step]) * f64::from(kernel[(input * outputs + output) * 2 * stride + tap]);
                        }
                    }
                }
            }
            let mut out = vec![0.0f32; frames * outputs];
            let up = Upsampler::new(inputs, outputs, stride, padding, &kernel, bias);
            Generator::upsample(&pool, &up, &rows(&x, inputs, 1), frames, Shared(out.as_mut_ptr())).unwrap();
            let quality = decibels(&expected, &out);
            assert!(quality > 45.0, "{inputs} to {outputs}: {quality:.1} dB");
        }
    }

    #[test]
    fn damaged_weights_are_refused() {
        let path = std::env::temp_dir().join(format!("wna-generator-{}", std::process::id()));
        for bytes in [&b"nothing"[..], b"WNAGEN1\n", b"WNAGEN1\n\x01\0\0\0\xff\xff\xff\xff", b"WNAGEN1\n\0\0\0\0"] {
            std::fs::write(&path, bytes).unwrap();
            assert!(Generator::load(&path, 1).is_err());
        }
        std::fs::remove_file(&path).unwrap();
    }
}
