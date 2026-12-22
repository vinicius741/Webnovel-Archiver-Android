//! AVX-512 (Zen 4 and later) building blocks for `generator.rs`: a 32-point real FFT on 16 channels
//! at once, the bf16 and f32 matrix kernels, and Kokoro's activation.
//!
//! Everything here is unsafe because it needs the features in [supported] and takes raw pointers;
//! each function says what must be valid.

use std::arch::x86_64::*;

/// Points in each transform.
pub const N: usize = 32;
/// Complex frequency bins kept: bin 0 holds bins 0 and 16, which are both real, as one pair.
pub const BINS: usize = N / 2;
/// Channels in a vector.
pub const LANES: usize = 16;
/// Most right-hand columns one kernel call takes.
const COLUMNS: usize = 12;

pub fn supported() -> bool {
    std::is_x86_feature_detected!("avx512f")
        && std::is_x86_feature_detected!("avx512bw")
        && std::is_x86_feature_detected!("avx512vl")
        && std::is_x86_feature_detected!("avx512dq")
        && std::is_x86_feature_detected!("avx512bf16")
}

/// cos and sin of 2 pi k / 32.
const COS: [f32; 9] = [1.0, 0.980_785_25, 0.923_879_5, 0.831_469_6, 0.707_106_77, 0.555_570_24, 0.382_683_43, 0.195_090_32, 0.0];

#[derive(Clone, Copy)]
struct Half<const M: usize> {
    re: [__m512; M],
    im: [__m512; M],
}

macro_rules! simd {
    ($(#[$meta:meta])* $vis:vis unsafe fn $($rest:tt)*) => {
        $(#[$meta])*
        #[inline]
        #[target_feature(enable = "avx512f,avx512bw,avx512vl,avx512dq,avx512bf16")]
        $vis unsafe fn $($rest)*
    };
}

simd! {
/// Real transform of 4 values: bins 0..=2.
unsafe fn forward4(x: [__m512; 4]) -> Half<3> {
    let zero = _mm512_setzero_ps();
    let (e0, e1) = (_mm512_add_ps(x[0], x[2]), _mm512_sub_ps(x[0], x[2]));
    let (o0, o1) = (_mm512_add_ps(x[1], x[3]), _mm512_sub_ps(x[3], x[1]));
    Half { re: [_mm512_add_ps(e0, o0), e1, _mm512_sub_ps(e0, o0)], im: [zero, o1, zero] }
}
}

/// Joins the transforms of the even and odd samples (`$h` points each) into one of `2 * $h`.
macro_rules! forward {
    ($name:ident, $half:ident, $points:expr) => {
        simd! {
        unsafe fn $name(x: [__m512; $points]) -> Half<{ $points / 2 + 1 }> {
            const H: usize = $points / 2;
            let zero = _mm512_setzero_ps();
            let (mut even, mut odd) = ([zero; H], [zero; H]);
            for i in 0..H {
                even[i] = x[2 * i];
                odd[i] = x[2 * i + 1];
            }
            let (e, o) = ($half(even), $half(odd));
            let mut out = Half { re: [zero; H + 1], im: [zero; H + 1] };
            out.re[0] = _mm512_add_ps(e.re[0], o.re[0]);
            out.re[H] = _mm512_sub_ps(e.re[0], o.re[0]);
            for k in 1..H / 2 {
                // t = o[k] * exp(-2 pi i k / points)
                let step = k * (N / $points);
                let (c, s) = (_mm512_set1_ps(COS[step]), _mm512_set1_ps(COS[8 - step]));
                let re = _mm512_fmadd_ps(o.re[k], c, _mm512_mul_ps(o.im[k], s));
                let im = _mm512_fmsub_ps(o.im[k], c, _mm512_mul_ps(o.re[k], s));
                out.re[k] = _mm512_add_ps(e.re[k], re);
                out.im[k] = _mm512_add_ps(e.im[k], im);
                out.re[H - k] = _mm512_sub_ps(e.re[k], re);
                out.im[H - k] = _mm512_sub_ps(im, e.im[k]);
            }
            out.re[H / 2] = e.re[H / 2];
            out.im[H / 2] = _mm512_sub_ps(zero, o.re[H / 2]);
            out
        }
        }
    };
}
forward!(forward8, forward4, 8);
forward!(forward16, forward8, 16);
forward!(forward32, forward16, 32);

simd! {
unsafe fn inverse4(x: Half<3>) -> [__m512; 4] {
    let (sum, difference) = (_mm512_add_ps(x.re[0], x.re[2]), _mm512_sub_ps(x.re[0], x.re[2]));
    let (re, im) = (_mm512_add_ps(x.re[1], x.re[1]), _mm512_add_ps(x.im[1], x.im[1]));
    [_mm512_add_ps(sum, re), _mm512_sub_ps(difference, im), _mm512_sub_ps(sum, re), _mm512_add_ps(difference, im)]
}
}

/// The reverse of [forward!], without the division: the result is `$points` times the signal.
macro_rules! inverse {
    ($name:ident, $half:ident, $points:expr) => {
        simd! {
        unsafe fn $name(x: Half<{ $points / 2 + 1 }>) -> [__m512; $points] {
            const H: usize = $points / 2;
            let zero = _mm512_setzero_ps();
            let (mut e, mut o) = (Half { re: [zero; H / 2 + 1], im: [zero; H / 2 + 1] }, Half { re: [zero; H / 2 + 1], im: [zero; H / 2 + 1] });
            e.re[0] = _mm512_add_ps(x.re[0], x.re[H]);
            o.re[0] = _mm512_sub_ps(x.re[0], x.re[H]);
            for k in 1..H / 2 {
                e.re[k] = _mm512_add_ps(x.re[k], x.re[H - k]);
                e.im[k] = _mm512_sub_ps(x.im[k], x.im[H - k]);
                let re = _mm512_sub_ps(x.re[k], x.re[H - k]);
                let im = _mm512_add_ps(x.im[k], x.im[H - k]);
                // times exp(2 pi i k / points)
                let step = k * (N / $points);
                let (c, s) = (_mm512_set1_ps(COS[step]), _mm512_set1_ps(COS[8 - step]));
                o.re[k] = _mm512_fmsub_ps(re, c, _mm512_mul_ps(im, s));
                o.im[k] = _mm512_fmadd_ps(im, c, _mm512_mul_ps(re, s));
            }
            e.re[H / 2] = _mm512_add_ps(x.re[H / 2], x.re[H / 2]);
            o.re[H / 2] = _mm512_mul_ps(x.im[H / 2], _mm512_set1_ps(-2.0));
            let (even, odd) = ($half(e), $half(o));
            let mut out = [zero; $points];
            for i in 0..H {
                out[2 * i] = even[i];
                out[2 * i + 1] = odd[i];
            }
            out
        }
        }
    };
}
inverse!(inverse8, inverse4, 8);
inverse!(inverse16, inverse8, 16);
inverse!(inverse32, inverse16, 32);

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
pub unsafe fn store_pairs(first: *const f32, second: *const f32, out: *mut u32) {
    _mm512_storeu_si512(out.cast(), pairs(_mm512_loadu_ps(first), _mm512_loadu_ps(second)));
}
}

simd! {
/// Transforms 32 samples of 16 channels, [step] floats apart. For each bin b it writes the pairs
/// (re, im) to `out + b * bin` and (im, -re) to `out + b * bin + turned`. With a weight pair
/// (Wr, Wi), the first gives the real part of conj(W) * X and the second its imaginary part.
pub unsafe fn transform(x: *const f32, step: usize, out: *mut u32, bin: usize, turned: usize) {
    let mut samples = [_mm512_setzero_ps(); N];
    for (n, sample) in samples.iter_mut().enumerate() {
        *sample = _mm512_loadu_ps(x.add(n * step));
    }
    let f = forward32(samples);
    let zero = _mm512_setzero_ps();
    _mm512_storeu_si512(out.cast(), pairs(f.re[0], zero));
    _mm512_storeu_si512(out.add(turned).cast(), pairs(zero, f.re[BINS]));
    for b in 1..BINS {
        _mm512_storeu_si512(out.add(b * bin).cast(), pairs(f.re[b], f.im[b]));
        _mm512_storeu_si512(out.add(b * bin + turned).cast(), pairs(f.im[b], _mm512_sub_ps(zero, f.re[b])));
    }
}
}

simd! {
/// The reverse for [spectrum]: real parts at `b * bin`, imaginary parts [turned] floats later.
/// Returns 32 times the samples.
pub unsafe fn restore(spectrum: *const f32, bin: usize, turned: usize) -> [__m512; N] {
    let zero = _mm512_setzero_ps();
    let mut x = Half { re: [zero; BINS + 1], im: [zero; BINS + 1] };
    x.re[0] = _mm512_loadu_ps(spectrum);
    x.re[BINS] = _mm512_loadu_ps(spectrum.add(turned));
    for b in 1..BINS {
        x.re[b] = _mm512_loadu_ps(spectrum.add(b * bin));
        x.im[b] = _mm512_loadu_ps(spectrum.add(b * bin + turned));
    }
    inverse32(x)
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
pub unsafe fn multiply<const IN: usize>(weights: *const u32, outputs: usize, x: *const u32, columns: usize, y: *mut f32, y_stride: usize) {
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
/// y = W x + bias in float32 for one column of [inputs] values; [outputs] is a multiple of 16.
pub unsafe fn multiply_f32(weights: *const f32, bias: *const f32, outputs: usize, x: *const f32, inputs: usize, y: *mut f32) {
    for row in (0..outputs).step_by(LANES) {
        let weights = weights.add(row * inputs);
        let mut sums = [_mm512_setzero_ps(); 8];
        let mut i = 0;
        while i < inputs {
            let lanes = (inputs - i).min(8);
            for (k, sum) in sums.iter_mut().enumerate().take(lanes) {
                *sum = _mm512_fmadd_ps(_mm512_loadu_ps(weights.add((i + k) * LANES)), _mm512_set1_ps(*x.add(i + k)), *sum);
            }
            i += 8;
        }
        let mut total = _mm512_loadu_ps(bias.add(row));
        for sum in sums {
            total = _mm512_add_ps(total, sum);
        }
        _mm512_storeu_ps(y.add(row), total);
    }
}
}

/// sin(y)^2 = z * Q(z), with r = y/pi - round(y/pi) and z = r^2. Q is the degree-6 least-squares fit
/// on Chebyshev nodes over z in [0, 0.25]; evaluated in float32 its error is below 6e-6.
const SIN2: [f32; 7] = [9.869_604, -32.469_696, 42.728_386, -30.121_754, 13.206_61, -3.913_077_6, 0.741_980_1];

/// A layer's normalization and Snake activation, folded into y = scale * x + shift followed by
/// y + sin(alpha * y)^2 / alpha.
pub struct Activation {
    pub scale: Vec<f32>,
    pub shift: Vec<f32>,
    /// alpha / pi.
    pub turns: Vec<f32>,
    /// 1 / alpha.
    pub inverse: Vec<f32>,
}

simd! {
/// Applies [act] to [frames] rows of [channels] (a multiple of 16) floats.
pub unsafe fn activate(act: &Activation, channels: usize, x: *const f32, frames: usize, out: *mut f32) {
    for j in (0..channels).step_by(LANES) {
        let scale = _mm512_loadu_ps(act.scale.as_ptr().add(j));
        let shift = _mm512_loadu_ps(act.shift.as_ptr().add(j));
        let turns = _mm512_loadu_ps(act.turns.as_ptr().add(j));
        let inverse = _mm512_loadu_ps(act.inverse.as_ptr().add(j));
        for t in 0..frames {
            let y = _mm512_fmadd_ps(_mm512_loadu_ps(x.add(t * channels + j)), scale, shift);
            let u = _mm512_mul_ps(y, turns);
            let r = _mm512_sub_ps(u, _mm512_roundscale_ps::<{ _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC }>(u));
            let z = _mm512_mul_ps(r, r);
            let mut q = _mm512_set1_ps(SIN2[6]);
            for k in (0..6).rev() {
                q = _mm512_fmadd_ps(q, z, _mm512_set1_ps(SIN2[k]));
            }
            _mm512_storeu_ps(out.add(t * channels + j), _mm512_fmadd_ps(_mm512_mul_ps(q, z), inverse, y));
        }
    }
}
}

simd! {
/// Each channel's mean over [frames] rows, and its sum of squared differences from that mean.
pub unsafe fn moments(x: *const f32, channels: usize, frames: usize, mean: *mut f32, squares: *mut f32) {
    for j in (0..channels).step_by(LANES) {
        let mut sum = _mm512_setzero_ps();
        for t in 0..frames {
            sum = _mm512_add_ps(sum, _mm512_loadu_ps(x.add(t * channels + j)));
        }
        let middle = _mm512_mul_ps(sum, _mm512_set1_ps(1.0 / frames as f32));
        let mut total = _mm512_setzero_ps();
        for t in 0..frames {
            let d = _mm512_sub_ps(_mm512_loadu_ps(x.add(t * channels + j)), middle);
            total = _mm512_fmadd_ps(d, d, total);
        }
        _mm512_storeu_ps(mean.add(j), middle);
        _mm512_storeu_ps(squares.add(j), total);
    }
}
}

simd! {
/// out = value + bias + the rows in [add], then, with [last], a third of that through a leaky ReLU.
pub unsafe fn finish(value: __m512, bias: *const f32, add: &[*const f32], last: Option<f32>, out: *mut f32) {
    let mut sum = _mm512_add_ps(value, _mm512_loadu_ps(bias));
    for &row in add {
        sum = _mm512_add_ps(sum, _mm512_loadu_ps(row));
    }
    if let Some(slope) = last {
        sum = _mm512_mul_ps(sum, _mm512_set1_ps(1.0 / 3.0));
        let negative = _mm512_cmp_ps_mask::<_CMP_LT_OQ>(sum, _mm512_setzero_ps());
        sum = _mm512_mask_mul_ps(sum, negative, sum, _mm512_set1_ps(slope));
    }
    _mm512_storeu_ps(out, sum);
}
}
