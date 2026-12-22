//! Minimal pure-Rust TX & RX voice conditioning DSP.
//!
//! Neural denoising and loudness normalisation live on RustPTT-Server (DeepFilterNet3-LL), so the
//! walkie-talkie keeps only stateless/linear protection stages that never pump or lift the noise floor:
//! - 2nd-order Butterworth High-Pass Filter (80 Hz TX wind/rumble; 100 Hz RX small-speaker protection)
//! - Adaptive wind guard (180 Hz HPF crossfaded in only during low-band wind blasts)
//! - Transparent unity-gain soft-knee peak limiter (ceiling -1 dBFS, linear below -4 dBFS)

/// Detects stationary narrowband sine tones (e.g., DMR permit / roger beeps whose
/// crest factor `peak / rms ≈ 1.414`) so neural denoisers do not mistake them for noise.
pub fn is_pure_tone_frame(samples: &[i16]) -> bool {
    if samples.is_empty() {
        return false;
    }
    let mut sum_sq = 0.0f32;
    let mut peak = 0.0f32;
    for &s in samples.iter() {
        let v = f32::from(s).abs();
        sum_sq += v * v;
        if v > peak {
            peak = v;
        }
    }
    let rms = (sum_sq / samples.len() as f32).sqrt();
    rms >= 450.0 && (peak / rms) < 1.95
}

/// Generic Direct Form II Transposed 2nd-order Biquad filter.
#[derive(Clone, Debug)]
pub struct BiquadFilter {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl BiquadFilter {
    /// 2nd-order Butterworth high-pass filter.
    pub fn high_pass(sample_rate: f32, cutoff_hz: f32) -> Self {
        let q = std::f32::consts::FRAC_1_SQRT_2;
        let w0 = 2.0 * std::f32::consts::PI * (cutoff_hz / sample_rate.max(8_000.0));
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q);
        let a0_inv = 1.0 / (1.0 + alpha);

        Self {
            b0: ((1.0 + cos_w0) * 0.5) * a0_inv,
            b1: -(1.0 + cos_w0) * a0_inv,
            b2: ((1.0 + cos_w0) * 0.5) * a0_inv,
            a1: (-2.0 * cos_w0) * a0_inv,
            a2: (1.0 - alpha) * a0_inv,
            z1: 0.0,
            z2: 0.0,
        }
    }

    #[inline]
    pub fn process_sample(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        y
    }

    pub fn process_in_place(&mut self, samples: &mut [i16]) {
        for s in samples.iter_mut() {
            let y = self.process_sample(f32::from(*s));
            *s = y.clamp(f32::from(i16::MIN), f32::from(i16::MAX)).round() as i16;
        }
    }
}

/// 2nd-order Butterworth 80 Hz high-pass filter tuned for TX wind/handling rumble removal.
pub struct HighPassFilter80Hz(BiquadFilter);

impl HighPassFilter80Hz {
    pub fn new(sample_rate: f32) -> Self {
        Self(BiquadFilter::high_pass(sample_rate, 80.0))
    }

    #[inline]
    pub fn process_sample(&mut self, x: f32) -> f32 {
        self.0.process_sample(x)
    }

    pub fn process_in_place(&mut self, samples: &mut [i16]) {
        self.0.process_in_place(samples);
    }
}

/// Adaptive wind-noise guard: monitors low-band wind rumble vs >180 Hz speech-band energy
/// and smoothly crossfades in a 180 Hz high-pass filter only during wind blasts.
pub struct AdaptiveWindGuard {
    hpf_180hz: BiquadFilter,
    wind_blend: f32,
    last_high_rms: f32,
}

impl AdaptiveWindGuard {
    pub fn new(sample_rate: f32) -> Self {
        Self {
            hpf_180hz: BiquadFilter::high_pass(sample_rate, 180.0),
            wind_blend: 0.0,
            last_high_rms: 0.0,
        }
    }

    pub fn wind_blend(&self) -> f32 {
        self.wind_blend
    }

    pub fn last_high_rms(&self) -> f32 {
        self.last_high_rms
    }

    pub fn process_in_place(&mut self, samples: &mut [i16]) {
        if samples.is_empty() {
            return;
        }
        let mut low_sq = 0.0f32;
        let mut high_sq = 0.0f32;
        let mut filtered_buf = [0.0f32; 480];
        let use_stack = samples.len() <= filtered_buf.len();

        if use_stack {
            for (i, &s) in samples.iter().enumerate() {
                let raw = f32::from(s);
                let hi = self.hpf_180hz.process_sample(raw);
                let lo = raw - hi;
                low_sq += lo * lo;
                high_sq += hi * hi;
                filtered_buf[i] = hi;
            }
            let n = samples.len() as f32;
            let low_rms = (low_sq / n).sqrt();
            let high_rms = (high_sq / n).sqrt();
            self.last_high_rms = high_rms;
            let windy = low_rms > 650.0 && low_rms > high_rms * 1.45;
            let target = if windy { 1.0 } else { 0.0 };
            let alpha = if target > self.wind_blend { 0.35 } else { 0.08 };
            self.wind_blend += alpha * (target - self.wind_blend);

            if self.wind_blend > 0.02 {
                let w = self.wind_blend;
                let dry_w = 1.0 - w;
                for (i, s) in samples.iter_mut().enumerate() {
                    let out = f32::from(*s) * dry_w + filtered_buf[i] * w;
                    *s = out.clamp(f32::from(i16::MIN), f32::from(i16::MAX)).round() as i16;
                }
            }
        } else {
            for s in samples.iter_mut() {
                let hi = self.hpf_180hz.process_sample(f32::from(*s));
                if self.wind_blend > 0.5 {
                    *s = hi.clamp(f32::from(i16::MIN), f32::from(i16::MAX)).round() as i16;
                }
            }
        }
    }
}

/// Soft-knee start of the transparent peak limiter (normalised full scale, ≈ -4 dBFS).
pub const SOFT_LIMIT_KNEE: f32 = 0.631;
/// Asymptotic output ceiling of the peak limiter (normalised full scale, -1 dBFS).
pub const SOFT_LIMIT_CEIL: f32 = 0.891;

/// Transparent, stateless, unity-gain soft-knee peak limiter on a normalised (`±1.0` = full scale)
/// sample. Samples below the knee pass bit-exact, so it can never raise the noise floor or pump;
/// peaks above the knee are compressed smoothly toward (but never past) the -1 dBFS ceiling.
#[inline]
pub fn soft_limit(x: f32) -> f32 {
    let abs = x.abs();
    if abs <= SOFT_LIMIT_KNEE {
        return x;
    }
    let headroom = SOFT_LIMIT_CEIL - SOFT_LIMIT_KNEE;
    let excess = (abs - SOFT_LIMIT_KNEE) / headroom;
    (SOFT_LIMIT_KNEE + headroom * (excess / (1.0 + excess))).copysign(x)
}

/// Applies [`soft_limit`] to 16-bit PCM in place.
pub fn soft_limit_i16_in_place(samples: &mut [i16]) {
    const SCALE: f32 = 32_768.0;
    for s in samples.iter_mut() {
        let y = soft_limit(f32::from(*s) / SCALE) * SCALE;
        *s = y.clamp(f32::from(i16::MIN), f32::from(i16::MAX)).round() as i16;
    }
}

/// Applies [`soft_limit`] to normalised float PCM in place.
pub fn soft_limit_f32_in_place(samples: &mut [f32]) {
    for s in samples.iter_mut() {
        *s = soft_limit(*s);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synth_sine(len: usize, sample_rate: f32, freq: f32, amp: f32) -> Vec<i16> {
        (0..len)
            .map(|i| {
                let theta = 2.0 * std::f32::consts::PI * freq * (i as f32) / sample_rate;
                (theta.sin() * amp) as i16
            })
            .collect()
    }

    #[test]
    fn hpf_attenuates_25hz_rumble_and_preserves_500hz_voice() {
        let mut hpf_low = HighPassFilter80Hz::new(48_000.0);
        let mut rumble = synth_sine(4_800, 48_000.0, 25.0, 10_000.0);
        hpf_low.process_in_place(&mut rumble);
        let rumble_tail_rms = (rumble[2400..]
            .iter()
            .map(|&s| f32::from(s) * f32::from(s))
            .sum::<f32>()
            / 2400.0)
            .sqrt();
        assert!(
            rumble_tail_rms < 1_000.0,
            "expected 25Hz rumble attenuated, rms={rumble_tail_rms:.1}"
        );

        let mut hpf_voice = HighPassFilter80Hz::new(48_000.0);
        let mut voice = synth_sine(4_800, 48_000.0, 500.0, 10_000.0);
        hpf_voice.process_in_place(&mut voice);
        let voice_tail_rms = (voice[2400..]
            .iter()
            .map(|&s| f32::from(s) * f32::from(s))
            .sum::<f32>()
            / 2400.0)
            .sqrt();
        assert!(
            voice_tail_rms > 6_500.0,
            "expected 500Hz voice preserved, rms={voice_tail_rms:.1}"
        );
    }

    #[test]
    fn soft_limiter_is_transparent_below_knee_and_never_exceeds_ceiling() {
        // Quiet noise floor and normal speech pass bit-exact (no gain, no pumping).
        let mut quiet = synth_sine(480, 48_000.0, 300.0, 300.0);
        let quiet_ref = quiet.clone();
        soft_limit_i16_in_place(&mut quiet);
        assert_eq!(quiet, quiet_ref);

        let mut speech = synth_sine(480, 48_000.0, 400.0, 18_000.0);
        let speech_ref = speech.clone();
        soft_limit_i16_in_place(&mut speech);
        assert_eq!(speech, speech_ref);

        // Full-scale peaks are held under -1 dBFS (29 204) without hard clipping.
        let mut loud = synth_sine(480, 48_000.0, 400.0, 32_767.0);
        soft_limit_i16_in_place(&mut loud);
        let peak = loud.iter().map(|s| s.unsigned_abs()).max().unwrap();
        assert!(peak <= 29_204, "peak={peak}");
        assert!(
            peak > 24_000,
            "limiter must not over-attenuate, peak={peak}"
        );

        // Monotonic and sign preserving, even for overdriven float mixes.
        assert!(soft_limit(-3.0) < -0.85 && soft_limit(-3.0) > -SOFT_LIMIT_CEIL);
        assert!(soft_limit(0.8) < soft_limit(0.9));
    }

    #[test]
    fn adaptive_wind_guard_engages_on_100hz_blast_and_relaxes_on_speech() {
        let mut guard = AdaptiveWindGuard::new(48_000.0);
        for _ in 0..8 {
            let mut wind = synth_sine(480, 48_000.0, 100.0, 5_000.0);
            guard.process_in_place(&mut wind);
        }
        assert!(
            guard.wind_blend() > 0.70,
            "expected wind guard engaged, blend={}",
            guard.wind_blend()
        );

        for _ in 0..35 {
            let mut speech = synth_sine(480, 48_000.0, 600.0, 5_000.0);
            guard.process_in_place(&mut speech);
        }
        assert!(
            guard.wind_blend() < 0.15,
            "expected wind guard relaxed on speech, blend={}",
            guard.wind_blend()
        );
    }

    #[test]
    fn pure_tone_detector_matches_beeps_and_rejects_speech_pulses() {
        let roger_beep = synth_sine(480, 48_000.0, 650.0, 2_700.0);
        assert!(
            is_pure_tone_frame(&roger_beep),
            "650 Hz roger beep should bypass RNNoise"
        );

        let mut speech_like = vec![0i16; 480];
        for (i, s) in speech_like.iter_mut().enumerate() {
            let env = if i % 120 < 20 { 1.0 } else { 0.15 };
            let theta = 2.0 * std::f32::consts::PI * 300.0 * (i as f32) / 48_000.0;
            *s = (theta.sin() * 8_000.0 * env) as i16;
        }
        assert!(
            !is_pure_tone_frame(&speech_like),
            "impulsive speech must not be treated as pure tone"
        );
    }
}
