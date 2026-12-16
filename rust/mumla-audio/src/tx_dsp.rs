//! Pure-Rust TX & RX voice conditioning DSP:
//! - 2nd-order Butterworth High-Pass Filter (80 Hz TX wind/rumble; 100 Hz RX small-speaker protection)
//! - 2nd-order Biquad Peaking EQ (~2.8–2.9 kHz presence boost for consonant intelligibility)
//! - VAD-gated Soft Noise Gate (-18 dB attenuation during non-speech residual noise)
//! - VAD-gated smooth RMS Auto-Gain Control + soft-knee peak limiter (prevents pumping & clipping)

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

    /// 2nd-order Peaking EQ filter (Audio EQ Cookbook) for consonant presence boost.
    pub fn peaking_eq(sample_rate: f32, center_hz: f32, q: f32, gain_db: f32) -> Self {
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * std::f32::consts::PI * (center_hz / sample_rate.max(8_000.0));
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q.max(0.1));
        let a0 = 1.0 + alpha / a;
        let a0_inv = 1.0 / a0;

        Self {
            b0: (1.0 + alpha * a) * a0_inv,
            b1: (-2.0 * cos_w0) * a0_inv,
            b2: (1.0 - alpha * a) * a0_inv,
            a1: (-2.0 * cos_w0) * a0_inv,
            a2: (1.0 - alpha / a) * a0_inv,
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

/// VAD + speech-band energy gated smooth noise gate: attenuates idle residual hiss
/// without cutting off speech when strong wind suppresses neural VAD probability.
pub struct VadSoftNoiseGate {
    gain: f32,
    floor_gain: f32,
}

impl Default for VadSoftNoiseGate {
    fn default() -> Self {
        Self::new()
    }
}

impl VadSoftNoiseGate {
    pub fn new() -> Self {
        Self {
            gain: 1.0,
            floor_gain: 0.35, // ~ -9 dB gentle floor so voice tails never vanish
        }
    }

    pub fn current_gain(&self) -> f32 {
        self.gain
    }

    pub fn process_in_place(&mut self, samples: &mut [i16], vad_prob: f32) {
        self.process_in_place_with_energy(samples, vad_prob, 0.0);
    }

    pub fn process_in_place_with_energy(
        &mut self,
        samples: &mut [i16],
        vad_prob: f32,
        speech_band_rms: f32,
    ) {
        if samples.is_empty() {
            return;
        }
        let target = if vad_prob >= 0.22 || speech_band_rms >= 320.0 {
            1.0
        } else if vad_prob < 0.14 {
            self.floor_gain
        } else {
            self.gain
        };
        let alpha = if target > self.gain { 0.50 } else { 0.08 };
        let start_gain = self.gain;
        self.gain += alpha * (target - self.gain);
        let end_gain = self.gain;
        let n = samples.len() as f32;
        for (i, s) in samples.iter_mut().enumerate() {
            let g = start_gain + (end_gain - start_gain) * (i as f32 / n);
            *s = (f32::from(*s) * g)
                .clamp(f32::from(i16::MIN), f32::from(i16::MAX))
                .round() as i16;
        }
    }
}

/// VAD-gated smooth AGC + soft peak limiter operating on 10 ms frames.
pub struct VoiceAgcLimiter {
    gain: f32,
    target_rms: f32,
    min_gain: f32,
    max_gain: f32,
}

impl Default for VoiceAgcLimiter {
    fn default() -> Self {
        Self::new()
    }
}

impl VoiceAgcLimiter {
    pub fn new() -> Self {
        Self::with_target(4_500.0, 0.35, 3.0)
    }

    pub fn with_target(target_rms: f32, min_gain: f32, max_gain: f32) -> Self {
        Self {
            gain: 1.0,
            target_rms,
            min_gain,
            max_gain,
        }
    }

    pub fn current_gain(&self) -> f32 {
        self.gain
    }

    /// Updates gain only when `vad_prob >= 0.45` (speech active) and applies soft-knee limiting.
    pub fn process_in_place(&mut self, samples: &mut [i16], vad_prob: f32) {
        if samples.is_empty() {
            return;
        }
        let mut sum_sq = 0.0f32;
        for &s in samples.iter() {
            let v = f32::from(s);
            sum_sq += v * v;
        }
        let rms = (sum_sq / samples.len() as f32).sqrt();

        if vad_prob >= 0.45 && rms > 120.0 {
            let desired = (self.target_rms / rms).clamp(self.min_gain, self.max_gain);
            // Smooth gain tracking: faster ducking (attack) than boosting (release)
            let alpha = if desired < self.gain { 0.18 } else { 0.06 };
            self.gain += alpha * (desired - self.gain);
        } else if vad_prob < 0.25 {
            // Gently relax excessive boost toward unity during silence to avoid sudden noise burst on next syllable
            self.gain += 0.01 * (1.0 - self.gain);
        }

        let g = self.gain;
        const KNEE: f32 = 26_000.0;
        const CEIL: f32 = 32_767.0;
        const HEADROOM: f32 = CEIL - KNEE;

        for s in samples.iter_mut() {
            let scaled = f32::from(*s) * g;
            let abs = scaled.abs();
            let limited = if abs > KNEE {
                let excess = (abs - KNEE) / HEADROOM;
                let soft = KNEE + HEADROOM * (excess / (1.0 + excess));
                soft.copysign(scaled)
            } else {
                scaled
            };
            *s = limited.clamp(-CEIL, CEIL).round() as i16;
        }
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
        assert!(rumble_tail_rms < 1_000.0, "expected 25Hz rumble attenuated, rms={rumble_tail_rms:.1}");

        let mut hpf_voice = HighPassFilter80Hz::new(48_000.0);
        let mut voice = synth_sine(4_800, 48_000.0, 500.0, 10_000.0);
        hpf_voice.process_in_place(&mut voice);
        let voice_tail_rms = (voice[2400..]
            .iter()
            .map(|&s| f32::from(s) * f32::from(s))
            .sum::<f32>()
            / 2400.0)
            .sqrt();
        assert!(voice_tail_rms > 6_500.0, "expected 500Hz voice preserved, rms={voice_tail_rms:.1}");
    }

    #[test]
    fn agc_boosts_quiet_speech_ignores_noise_and_limits_peaks() {
        let mut agc = VoiceAgcLimiter::new();
        // Low VAD noise must not boost gain
        let mut noise = synth_sine(480, 48_000.0, 300.0, 300.0);
        agc.process_in_place(&mut noise, 0.1);
        assert!((agc.current_gain() - 1.0).abs() < 0.05);

        // Quiet speech with high VAD should boost gain smoothly
        for _ in 0..20 {
            let mut quiet = synth_sine(480, 48_000.0, 350.0, 1_000.0);
            agc.process_in_place(&mut quiet, 0.9);
        }
        assert!(agc.current_gain() > 1.8, "expected gain boost, got {}", agc.current_gain());

        // Loud peak should never clip above i16::MAX
        let mut loud = synth_sine(480, 48_000.0, 400.0, 32_000.0);
        agc.process_in_place(&mut loud, 0.95);
        assert!(loud.iter().all(|&s| s.unsigned_abs() <= 32_767));
    }

    #[test]
    fn presence_eq_boosts_consonant_band_and_soft_gate_suppresses_noise() {
        let mut eq = BiquadFilter::peaking_eq(48_000.0, 2_900.0, 1.1, 2.5);
        let mut highs = synth_sine(4_800, 48_000.0, 2_900.0, 4_000.0);
        eq.process_in_place(&mut highs);
        let highs_rms = (highs[2400..]
            .iter()
            .map(|&s| f32::from(s) * f32::from(s))
            .sum::<f32>()
            / 2400.0)
            .sqrt();
        // Original sine RMS is ~2828; +2.5 dB should boost it above 3500
        assert!(highs_rms > 3_500.0, "expected presence boost at 2.9kHz, rms={highs_rms:.1}");

        let mut gate = VadSoftNoiseGate::new();
        for _ in 0..40 {
            let mut silence = synth_sine(480, 48_000.0, 500.0, 1_000.0);
            gate.process_in_place(&mut silence, 0.05);
        }
        assert!(gate.current_gain() < 0.45, "expected gate closed on low VAD, got {}", gate.current_gain());

        let mut onset = synth_sine(480, 48_000.0, 500.0, 4_000.0);
        gate.process_in_place(&mut onset, 0.9);
        assert!(gate.current_gain() > 0.65, "expected fast gate attack on speech, got {}", gate.current_gain());

        // Even if neural VAD fails (0.05) during loud wind, strong speech-band energy keeps gate open!
        for _ in 0..10 {
            let mut windy_speech = synth_sine(480, 48_000.0, 800.0, 2_000.0);
            gate.process_in_place_with_energy(&mut windy_speech, 0.05, 800.0);
        }
        assert!(gate.current_gain() > 0.90, "expected gate open when speech_band_rms is high, got {}", gate.current_gain());
    }

    #[test]
    fn adaptive_wind_guard_engages_on_100hz_blast_and_relaxes_on_speech() {
        let mut guard = AdaptiveWindGuard::new(48_000.0);
        for _ in 0..8 {
            let mut wind = synth_sine(480, 48_000.0, 100.0, 5_000.0);
            guard.process_in_place(&mut wind);
        }
        assert!(guard.wind_blend() > 0.70, "expected wind guard engaged, blend={}", guard.wind_blend());

        for _ in 0..35 {
            let mut speech = synth_sine(480, 48_000.0, 600.0, 5_000.0);
            guard.process_in_place(&mut speech);
        }
        assert!(guard.wind_blend() < 0.15, "expected wind guard relaxed on speech, blend={}", guard.wind_blend());
    }

    #[test]
    fn pure_tone_detector_matches_beeps_and_rejects_speech_pulses() {
        let roger_beep = synth_sine(480, 48_000.0, 650.0, 2_700.0);
        assert!(is_pure_tone_frame(&roger_beep), "650 Hz roger beep should bypass RNNoise");

        let mut speech_like = vec![0i16; 480];
        for (i, s) in speech_like.iter_mut().enumerate() {
            let env = if i % 120 < 20 { 1.0 } else { 0.15 };
            let theta = 2.0 * std::f32::consts::PI * 300.0 * (i as f32) / 48_000.0;
            *s = (theta.sin() * 8_000.0 * env) as i16;
        }
        assert!(!is_pure_tone_frame(&speech_like), "impulsive speech must not be treated as pure tone");
    }
}
