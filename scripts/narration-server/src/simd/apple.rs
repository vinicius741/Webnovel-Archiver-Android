//! `simd.rs` for Apple silicon. The matrix products go to Accelerate, which runs them on the matrix
//! unit each cluster of cores shares: about 1,000 billion float32 multiplications a second on an M1
//! Pro, against some 150 for half precision written for the cores themselves. So nothing is reduced.
//!
//! A complex product takes three real ones here (Gauss's way), not four.

use super::{simd, BINS};
use std::arch::aarch64::*;

pub type Vector = float32x4_t;
/// What weights and transformed signals are stored as.
pub type Number = f32;
pub const PRECISION: &str = "f32";
/// Channels in a vector.
pub const LANES: usize = 4;
/// Numbers for one weight in one bin: its real part, its imaginary part, and their difference.
pub const WEIGHTS: usize = 3;
/// Numbers for one input's two taps in an upsampler.
pub const TAPS: usize = 2;
/// Forms of each transformed value that [product] needs: real, imaginary, and their sum.
pub const COPIES: usize = 3;
/// Input steps an upsampler takes at a time.
pub const UPSAMPLE_STEPS: usize = 32;
pub const MAX_BLOCKS: usize = 20;
pub const MAX_CHUNK: usize = 640;

/// Blocks one chunk transforms at a time: the matrix unit works on 16 columns at once. Twice as many
/// run at the same speed on an M1 Pro, half as many slower.
pub fn blocks_for(_channels: usize) -> usize {
    16
}

pub fn supported() -> bool {
    true
}

const COLUMN_MAJOR: i32 = 102;
const PLAIN: i32 = 111;
const SINGLE_THREADED: u32 = 1;

#[link(name = "Accelerate", kind = "framework")]
extern "C" {
    #[link_name = "cblas_sgemm$NEWLAPACK"]
    fn cblas_sgemm(
        order: i32,
        turn_a: i32,
        turn_b: i32,
        m: i32,
        n: i32,
        k: i32,
        alpha: f32,
        a: *const f32,
        lda: i32,
        b: *const f32,
        ldb: i32,
        beta: f32,
        c: *mut f32,
        ldc: i32,
    );
    /// macOS 15 and later. Applies to the calling thread only.
    fn BLASSetThreading(threading: u32) -> i32;
}

/// Called on each of the generator's threads as it starts: they share the work out themselves.
pub fn prepare_thread() {
    // SAFETY: changes how Accelerate runs this thread's own calls.
    unsafe { BLASSetThreading(SINGLE_THREADED) };
}

/// c = a b + [keep] c, all column by column: a is [rows] by [inner].
unsafe fn multiply(a: *const f32, rows: usize, inner: usize, b: *const f32, columns: usize, keep: f32, c: *mut f32) {
    let (m, k, n) = (rows as i32, inner as i32, columns as i32);
    cblas_sgemm(COLUMN_MAJOR, PLAIN, PLAIN, m, n, k, 1.0, a, m, b, k, keep, c, m);
}

/// Puts one weight of a bin in its three square matrices. In bin 0, [re] and [im] are two real bins.
pub fn set_weight(matrix: &mut [Number], channels: usize, row: usize, column: usize, re: f32, im: f32) {
    let (at, size) = (column * channels + row, channels * channels);
    matrix[at] = re;
    matrix[size + at] = im;
    matrix[2 * size + at] = re - im;
}

/// Puts an upsampler's two taps in its matrix: for the current input frame and the one before.
/// The earlier frame's matrix comes first.
pub fn set_taps(matrix: &mut [Number], rows: usize, inputs: usize, row: usize, input: usize, now: f32, before: f32) {
    matrix[input * rows + row] = before;
    matrix[(inputs + input) * rows + row] = now;
}

simd! {
pub unsafe fn zero() -> Vector {
    vdupq_n_f32(0.0)
}
}
simd! {
pub unsafe fn splat(value: f32) -> Vector {
    vdupq_n_f32(value)
}
}
simd! {
pub unsafe fn load(from: *const f32) -> Vector {
    vld1q_f32(from)
}
}
simd! {
pub unsafe fn store(to: *mut f32, value: Vector) {
    vst1q_f32(to, value);
}
}
simd! {
pub unsafe fn add(a: Vector, b: Vector) -> Vector {
    vaddq_f32(a, b)
}
}
simd! {
pub unsafe fn sub(a: Vector, b: Vector) -> Vector {
    vsubq_f32(a, b)
}
}
simd! {
pub unsafe fn mul(a: Vector, b: Vector) -> Vector {
    vmulq_f32(a, b)
}
}
simd! {
pub unsafe fn mul_add(a: Vector, b: Vector, c: Vector) -> Vector {
    vfmaq_f32(c, a, b)
}
}
simd! {
pub unsafe fn mul_sub(a: Vector, b: Vector, c: Vector) -> Vector {
    vnegq_f32(vfmsq_f32(c, a, b))
}
}
simd! {
pub unsafe fn round(a: Vector) -> Vector {
    vrndnq_f32(a)
}
}
simd! {
pub unsafe fn leaky(a: Vector, slope: f32) -> Vector {
    vbslq_f32(vcltzq_f32(a), vmulq_n_f32(a, slope), a)
}
}

simd! {
/// Stores a transformed value in the forms [product] takes.
pub unsafe fn store_bin(re: Vector, im: Vector, out: *mut Number, copy: usize) {
    store(out, re);
    store(out.add(copy), im);
    store(out.add(2 * copy), add(re, im));
}
}

simd! {
/// The same for bin 0: two real bins, each with its own weight.
pub unsafe fn store_ends(first: Vector, last: Vector, out: *mut Number, copy: usize) {
    store(out, first);
    store(out.add(copy), last);
}
}

/// One bin of a convolution, C channels in and out: the conjugate of its weights times the
/// [columns] transformed blocks at [x] (which it may overwrite), with [COPIES] forms
/// `columns * C` apart. Real parts go to [y], imaginary parts `columns * C` later.
pub unsafe fn product<const C: usize>(weights: *const Number, bin: usize, x: *mut Number, columns: usize, y: *mut f32) {
    debug_assert!(bin < BINS);
    let size = columns * C;
    let (re, im) = (y, y.add(size));
    multiply(weights, C, C, x, columns, 0.0, re);
    if bin == 0 {
        multiply(weights.add(C * C), C, C, x.add(size), columns, 0.0, im);
        return;
    }
    // (a - ib)(c + id) = (ac + bd) + i((a - b)(c + d) - ac + bd). The space of c, now read, holds bd.
    multiply(weights.add(C * C), C, C, x.add(size), columns, 0.0, x);
    multiply(weights.add(2 * C * C), C, C, x.add(2 * size), columns, 0.0, im);
    for j in (0..size).step_by(LANES) {
        let (ac, bd) = (load(re.add(j)), load(x.add(j)));
        store(re.add(j), add(ac, bd));
        store(im.add(j), add(sub(load(im.add(j)), ac), bd));
    }
}

/// An upsampler's product for [count] input frames after the one at [before]: [rows] results each.
pub unsafe fn upsample(weights: *const Number, rows: usize, inputs: usize, before: *const f32, count: usize, _x: *mut Number, y: *mut f32) {
    multiply(weights, rows, inputs, before, count, 0.0, y);
    multiply(weights.add(rows * inputs), rows, inputs, before.add(inputs), count, 1.0, y);
}
