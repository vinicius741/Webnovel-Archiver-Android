//! `simd.rs` for x86-64 with AVX-512 BF16 (Zen 4 and later). The matrix products take bf16 pairs and
//! add up in float32.

use super::simd;
use std::arch::x86_64::*;

pub type Vector = __m512;
/// What weights and transformed signals are stored as: a pair of bf16.
pub type Number = u32;
pub const PRECISION: &str = "bf16";
/// Channels in a vector.
pub const LANES: usize = 16;
/// Numbers for one weight in one bin.
pub const WEIGHTS: usize = 1;
/// Numbers for one input's two taps in an upsampler.
pub const TAPS: usize = 1;
/// Forms of each transformed value that [product] needs.
pub const COPIES: usize = 2;
/// Input steps an upsampler takes at a time.
pub const UPSAMPLE_STEPS: usize = 12;
pub const MAX_BLOCKS: usize = 15;
pub const MAX_CHUNK: usize = 512;
/// Most right-hand columns one kernel call takes.
const COLUMNS: usize = 12;

/// Blocks one chunk transforms at a time; both spectra must fit in a core's L2 cache. Half or twice
/// as many run at the same speed on a Ryzen Z1 Extreme.
pub fn blocks_for(channels: usize) -> usize {
    if channels == 256 {
        6
    } else {
        12
    }
}

pub fn supported() -> bool {
    std::is_x86_feature_detected!("avx512f")
        && std::is_x86_feature_detected!("avx512bw")
        && std::is_x86_feature_detected!("avx512vl")
        && std::is_x86_feature_detected!("avx512dq")
        && std::is_x86_feature_detected!("avx512bf16")
}

/// Called on each of the generator's threads as it starts.
pub fn prepare_thread() {}

/// bf16 as the processor rounds it: to nearest, ties to even.
fn bf16(value: f32) -> u32 {
    let bits = value.to_bits();
    (bits + 0x7fff + ((bits >> 16) & 1)) >> 16
}

fn pair(low: f32, high: f32) -> u32 {
    bf16(low) | (bf16(high) << 16)
}

/// Puts a weight pair in a matrix of [rows] by [columns], kept as `[rows / 16][columns][16]`.
fn set(matrix: &mut [u32], columns: usize, row: usize, column: usize, value: u32) {
    matrix[(row / LANES * columns + column) * LANES + row % LANES] = value;
}

/// Puts one weight of a bin in its square matrix. In bin 0, [re] and [im] are two real bins.
pub fn set_weight(matrix: &mut [Number], channels: usize, row: usize, column: usize, re: f32, im: f32) {
    set(matrix, channels, row, column, pair(re, im));
}

/// Puts an upsampler's two taps in its matrix: for the current input frame and the one before.
pub fn set_taps(matrix: &mut [Number], _rows: usize, inputs: usize, row: usize, input: usize, now: f32, before: f32) {
    set(matrix, inputs, row, input, pair(now, before));
}

simd! {
pub unsafe fn zero() -> Vector {
    _mm512_setzero_ps()
}
}
simd! {
pub unsafe fn splat(value: f32) -> Vector {
    _mm512_set1_ps(value)
}
}
simd! {
pub unsafe fn load(from: *const f32) -> Vector {
    _mm512_loadu_ps(from)
}
}
simd! {
pub unsafe fn store(to: *mut f32, value: Vector) {
    _mm512_storeu_ps(to, value);
}
}
simd! {
pub unsafe fn add(a: Vector, b: Vector) -> Vector {
    _mm512_add_ps(a, b)
}
}
simd! {
pub unsafe fn sub(a: Vector, b: Vector) -> Vector {
    _mm512_sub_ps(a, b)
}
}
simd! {
pub unsafe fn mul(a: Vector, b: Vector) -> Vector {
    _mm512_mul_ps(a, b)
}
}
simd! {
pub unsafe fn mul_add(a: Vector, b: Vector, c: Vector) -> Vector {
    _mm512_fmadd_ps(a, b, c)
}
}
simd! {
pub unsafe fn mul_sub(a: Vector, b: Vector, c: Vector) -> Vector {
    _mm512_fmsub_ps(a, b, c)
}
}
simd! {
pub unsafe fn round(a: Vector) -> Vector {
    _mm512_roundscale_ps::<{ _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC }>(a)
}
}
simd! {
pub unsafe fn leaky(a: Vector, slope: f32) -> Vector {
    let negative = _mm512_cmp_ps_mask::<_CMP_LT_OQ>(a, _mm512_setzero_ps());
    _mm512_mask_mul_ps(a, negative, a, _mm512_set1_ps(slope))
}
}

simd! {
/// 16 pairs of bf16: [first] in the low halves, [second] in the high ones.
unsafe fn pairs(first: __m512, second: __m512) -> __m512i {
    let first: __m256i = std::mem::transmute(_mm512_cvtneps_pbh(first));
    let second: __m256i = std::mem::transmute(_mm512_cvtneps_pbh(second));
    _mm512_or_si512(_mm512_cvtepu16_epi32(first), _mm512_slli_epi32::<16>(_mm512_cvtepu16_epi32(second)))
}
}

simd! {
/// Two rows of 16 floats as bf16 pairs, for kernels that take two inputs at a time.
unsafe fn store_pairs(first: *const f32, second: *const f32, out: *mut u32) {
    _mm512_storeu_si512(out.cast(), pairs(_mm512_loadu_ps(first), _mm512_loadu_ps(second)));
}
}

simd! {
/// Stores a transformed value as the pairs (re, im) and (im, -re). With a weight pair (Wr, Wi), the
/// first gives the real part of conj(W) * X and the second its imaginary part.
pub unsafe fn store_bin(re: Vector, im: Vector, out: *mut Number, copy: usize) {
    _mm512_storeu_si512(out.cast(), pairs(re, im));
    _mm512_storeu_si512(out.add(copy).cast(), pairs(im, _mm512_sub_ps(_mm512_setzero_ps(), re)));
}
}

simd! {
/// The same for bin 0: two real bins, each with its own weight.
pub unsafe fn store_ends(first: Vector, last: Vector, out: *mut Number, copy: usize) {
    let zero = _mm512_setzero_ps();
    _mm512_storeu_si512(out.cast(), pairs(first, zero));
    _mm512_storeu_si512(out.add(copy).cast(), pairs(zero, last));
}
}

simd! {
/// 32 outputs by COLS columns of a bf16 matrix product; see [multiply].
unsafe fn block<const IN: usize, const COLS: usize>(weights: *const u32, x: *const u32, y: *mut f32, y_stride: usize) {
    let mut sums = [[_mm512_setzero_ps(); 2]; COLS];
    let second = weights.add(IN * LANES);
    for i in 0..IN {
        let a: __m512bh = std::mem::transmute(_mm512_loadu_si512(weights.add(i * LANES).cast()));
        let b: __m512bh = std::mem::transmute(_mm512_loadu_si512(second.add(i * LANES).cast()));
        for (c, sum) in sums.iter_mut().enumerate() {
            let pair: __m512bh = std::mem::transmute(_mm512_set1_epi32(*x.add(c * IN + i) as i32));
            sum[0] = _mm512_dpbf16_ps(sum[0], a, pair);
            sum[1] = _mm512_dpbf16_ps(sum[1], b, pair);
        }
    }
    for (c, sum) in sums.iter().enumerate() {
        _mm512_storeu_ps(y.add(c * y_stride), sum[0]);
        _mm512_storeu_ps(y.add(c * y_stride + LANES), sum[1]);
    }
}
}

simd! {
/// y = W x in bf16 with float32 sums, for [columns] columns. IN is the pairs in a column.
/// [weights] holds [outputs] rows in panels of 16: `[outputs / 16][IN][16]` pairs. Column c of x is
/// at `x + c * IN`, of y at `y + c * y_stride`. [outputs] must be a multiple of 32.
unsafe fn multiply<const IN: usize>(weights: *const u32, outputs: usize, x: *const u32, columns: usize, y: *mut f32, y_stride: usize) {
    for row in (0..outputs).step_by(2 * LANES) {
        let weights = weights.add(row * IN);
        let y = y.add(row);
        let mut c = 0;
        while c < columns {
            let (x, y) = (x.add(c * IN), y.add(c * y_stride));
            macro_rules! pick {
                ($($n:literal)*) => {
                    match columns - c {
                        $($n => block::<IN, $n>(weights, x, y, y_stride),)*
                        _ => block::<IN, COLUMNS>(weights, x, y, y_stride),
                    }
                };
            }
            pick!(1 2 3 4 5 6 7 8 9 10 11);
            c += COLUMNS;
        }
    }
}
}

simd! {
/// One bin of a convolution, C channels in and out: the conjugate of its weights times the
/// [columns] transformed blocks at [x] (which it may overwrite), with [COPIES] forms
/// `columns * C` apart. Real parts go to [y], imaginary parts `columns * C` later.
pub unsafe fn product<const C: usize>(weights: *const Number, _bin: usize, x: *mut Number, columns: usize, y: *mut f32) {
    multiply::<C>(weights, C, x, 2 * columns, y, C);
}
}

simd! {
/// An upsampler's product for [count] input frames after the one at [before]: [rows] results each.
pub unsafe fn upsample(weights: *const Number, rows: usize, inputs: usize, before: *const f32, count: usize, x: *mut Number, y: *mut f32) {
    for n in 0..count {
        let before = before.add(n * inputs);
        for j in (0..inputs).step_by(LANES) {
            store_pairs(before.add(inputs + j), before.add(j), x.add(n * inputs + j));
        }
    }
    match inputs {
        512 => multiply::<512>(weights, rows, x, count, y, rows),
        256 => multiply::<256>(weights, rows, x, count, y, rows),
        _ => unreachable!("an upsampler with {inputs} inputs"),
    }
}
}
