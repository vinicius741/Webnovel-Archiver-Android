//! Vector building blocks for `generator.rs`: a 32-point real FFT on several channels at once, and
//! Kokoro's activation. The vectors, and the matrix products between the two transforms, come from
//! the processor's own module: `avx512.rs` (bf16 products) or `apple.rs` (float32 ones).
//!
//! Everything here is unsafe because it needs the features in [supported] and takes raw pointers;
//! each function says what must be valid.

#[cfg(target_arch = "aarch64")]
#[path = "simd/apple.rs"]
mod arch;
#[cfg(target_arch = "x86_64")]
#[path = "simd/avx512.rs"]
mod arch;

pub use arch::*;

/// Points in each transform.
pub const N: usize = 32;
/// Complex frequency bins kept: bin 0 holds bins 0 and 16, which are both real, as one pair.
pub const BINS: usize = N / 2;
/// Floats in a cache line, whose channels are worked on together.
const LINE: usize = 16;

/// cos and sin of 2 pi k / 32.
const COS: [f32; 9] = [1.0, 0.980_785_25, 0.923_879_5, 0.831_469_6, 0.707_106_77, 0.555_570_24, 0.382_683_43, 0.195_090_32, 0.0];

#[derive(Clone, Copy)]
struct Half<const M: usize> {
    re: [Vector; M],
    im: [Vector; M],
}

macro_rules! simd {
    ($(#[$meta:meta])* $vis:vis unsafe fn $($rest:tt)*) => {
        $(#[$meta])*
        #[inline]
        #[cfg_attr(target_arch = "x86_64", target_feature(enable = "avx512f,avx512bw,avx512vl,avx512dq,avx512bf16"))]
        $vis unsafe fn $($rest)*
    };
}
use simd;

simd! {
/// Real transform of 4 values: bins 0..=2.
unsafe fn forward4(x: [Vector; 4]) -> Half<3> {
    let none = zero();
    let (e0, e1) = (add(x[0], x[2]), sub(x[0], x[2]));
    let (o0, o1) = (add(x[1], x[3]), sub(x[3], x[1]));
    Half { re: [add(e0, o0), e1, sub(e0, o0)], im: [none, o1, none] }
}
}

/// Joins the transforms of the even and odd samples (`$h` points each) into one of `2 * $h`.
macro_rules! forward {
    ($name:ident, $half:ident, $points:expr) => {
        simd! {
        unsafe fn $name(x: [Vector; $points]) -> Half<{ $points / 2 + 1 }> {
            const H: usize = $points / 2;
            let none = zero();
            let (mut even, mut odd) = ([none; H], [none; H]);
            for i in 0..H {
                even[i] = x[2 * i];
                odd[i] = x[2 * i + 1];
            }
            let (e, o) = ($half(even), $half(odd));
            let mut out = Half { re: [none; H + 1], im: [none; H + 1] };
            out.re[0] = add(e.re[0], o.re[0]);
            out.re[H] = sub(e.re[0], o.re[0]);
            for k in 1..H / 2 {
                // t = o[k] * exp(-2 pi i k / points)
                let step = k * (N / $points);
                let (c, s) = (splat(COS[step]), splat(COS[8 - step]));
                let re = mul_add(o.re[k], c, mul(o.im[k], s));
                let im = mul_sub(o.im[k], c, mul(o.re[k], s));
                out.re[k] = add(e.re[k], re);
                out.im[k] = add(e.im[k], im);
                out.re[H - k] = sub(e.re[k], re);
                out.im[H - k] = sub(im, e.im[k]);
            }
            out.re[H / 2] = e.re[H / 2];
            out.im[H / 2] = sub(none, o.re[H / 2]);
            out
        }
        }
    };
}
forward!(forward8, forward4, 8);
forward!(forward16, forward8, 16);
forward!(forward32, forward16, 32);

simd! {
unsafe fn inverse4(x: Half<3>) -> [Vector; 4] {
    let (sum, difference) = (add(x.re[0], x.re[2]), sub(x.re[0], x.re[2]));
    let (re, im) = (add(x.re[1], x.re[1]), add(x.im[1], x.im[1]));
    [add(sum, re), sub(difference, im), sub(sum, re), add(difference, im)]
}
}

/// The reverse of [forward!], without the division: the result is `$points` times the signal.
macro_rules! inverse {
    ($name:ident, $half:ident, $points:expr) => {
        simd! {
        unsafe fn $name(x: Half<{ $points / 2 + 1 }>) -> [Vector; $points] {
            const H: usize = $points / 2;
            let none = zero();
            let (mut e, mut o) = (Half { re: [none; H / 2 + 1], im: [none; H / 2 + 1] }, Half { re: [none; H / 2 + 1], im: [none; H / 2 + 1] });
            e.re[0] = add(x.re[0], x.re[H]);
            o.re[0] = sub(x.re[0], x.re[H]);
            for k in 1..H / 2 {
                e.re[k] = add(x.re[k], x.re[H - k]);
                e.im[k] = sub(x.im[k], x.im[H - k]);
                let re = sub(x.re[k], x.re[H - k]);
                let im = add(x.im[k], x.im[H - k]);
                // times exp(2 pi i k / points)
                let step = k * (N / $points);
                let (c, s) = (splat(COS[step]), splat(COS[8 - step]));
                o.re[k] = mul_sub(re, c, mul(im, s));
                o.im[k] = mul_add(im, c, mul(re, s));
            }
            e.re[H / 2] = add(x.re[H / 2], x.re[H / 2]);
            o.re[H / 2] = mul(x.im[H / 2], splat(-2.0));
            let (even, odd) = ($half(e), $half(o));
            let mut out = [none; $points];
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
/// Transforms 32 samples of [LANES] channels, [step] floats apart, into what [product] multiplies.
/// Bin b goes to `out + b * bin`, in [COPIES] forms [copy] numbers apart.
pub unsafe fn transform(x: *const f32, step: usize, out: *mut Number, bin: usize, copy: usize) {
    let mut samples = [zero(); N];
    for (n, sample) in samples.iter_mut().enumerate() {
        *sample = load(x.add(n * step));
    }
    let f = forward32(samples);
    store_ends(f.re[0], f.re[BINS], out, copy);
    for b in 1..BINS {
        store_bin(f.re[b], f.im[b], out.add(b * bin), copy);
    }
}
}

simd! {
/// The reverse, from [product]'s results: real parts at `b * bin`, imaginary parts [copy] floats
/// later. Returns 32 times the samples.
pub unsafe fn restore(spectrum: *const f32, bin: usize, copy: usize) -> [Vector; N] {
    let none = zero();
    let mut x = Half { re: [none; BINS + 1], im: [none; BINS + 1] };
    x.re[0] = load(spectrum);
    x.re[BINS] = load(spectrum.add(copy));
    for b in 1..BINS {
        x.re[b] = load(spectrum.add(b * bin));
        x.im[b] = load(spectrum.add(b * bin + copy));
    }
    inverse32(x)
}
}

simd! {
/// y = W x + bias in float32 for one column of [inputs] values; [outputs] is a multiple of [LANES].
pub unsafe fn multiply_f32(weights: *const f32, bias: *const f32, outputs: usize, x: *const f32, inputs: usize, y: *mut f32) {
    for row in (0..outputs).step_by(LANES) {
        let weights = weights.add(row * inputs);
        let mut sums = [zero(); 8];
        let mut i = 0;
        while i < inputs {
            let lanes = (inputs - i).min(8);
            for (k, sum) in sums.iter_mut().enumerate().take(lanes) {
                *sum = mul_add(load(weights.add((i + k) * LANES)), splat(*x.add(i + k)), *sum);
            }
            i += 8;
        }
        let mut total = load(bias.add(row));
        for sum in sums {
            total = add(total, sum);
        }
        store(y.add(row), total);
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
    for line in (0..channels).step_by(LINE) {
        for t in 0..frames {
            for j in (line..line + LINE).step_by(LANES) {
                let scale = load(act.scale.as_ptr().add(j));
                let shift = load(act.shift.as_ptr().add(j));
                let y = mul_add(load(x.add(t * channels + j)), scale, shift);
                let u = mul(y, load(act.turns.as_ptr().add(j)));
                let r = sub(u, round(u));
                let z = mul(r, r);
                let mut q = splat(SIN2[6]);
                for k in (0..6).rev() {
                    q = mul_add(q, z, splat(SIN2[k]));
                }
                store(out.add(t * channels + j), mul_add(mul(q, z), load(act.inverse.as_ptr().add(j)), y));
            }
        }
    }
}
}

simd! {
/// Each channel's mean over [frames] rows, and its sum of squared differences from that mean.
pub unsafe fn moments(x: *const f32, channels: usize, frames: usize, mean: *mut f32, squares: *mut f32) {
    const PARTS: usize = LINE / LANES;
    for line in (0..channels).step_by(LINE) {
        let mut sums = [zero(); PARTS];
        for t in 0..frames {
            for (k, sum) in sums.iter_mut().enumerate() {
                *sum = add(*sum, load(x.add(t * channels + line + k * LANES)));
            }
        }
        let middles = sums.map(|sum| mul(sum, splat(1.0 / frames as f32)));
        let mut totals = [zero(); PARTS];
        for t in 0..frames {
            for (k, total) in totals.iter_mut().enumerate() {
                let d = sub(load(x.add(t * channels + line + k * LANES)), middles[k]);
                *total = mul_add(d, d, *total);
            }
        }
        for k in 0..PARTS {
            store(mean.add(line + k * LANES), middles[k]);
            store(squares.add(line + k * LANES), totals[k]);
        }
    }
}
}

simd! {
/// out = value + bias + the rows in [add], then, with [last], a third of that through a leaky ReLU.
pub unsafe fn finish(value: Vector, bias: *const f32, rows: &[*const f32], last: Option<f32>, out: *mut f32) {
    let mut sum = add(value, load(bias));
    for &row in rows {
        sum = add(sum, load(row));
    }
    if let Some(slope) = last {
        sum = leaky(mul(sum, splat(1.0 / 3.0)), slope);
    }
    store(out, sum);
}
}
