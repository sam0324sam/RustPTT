use std::fs;
use std::path::Path;

use mumla_audio::{
    OPUS_APPLICATION_VOIP, OPUS_SET_BITRATE_REQUEST, OPUS_SET_COMPLEXITY_REQUEST,
    OPUS_SET_SIGNAL_REQUEST, OPUS_SET_VBR_REQUEST, OPUS_SIGNAL_VOICE, OpusDecoder, OpusEncoder,
};

const SAMPLE_RATE: i32 = 16_000;
const FRAME_SAMPLES: usize = 320; // 20 ms @ 16 kHz
const MAGIC: &[u8; 4] = b"MOP1";

fn extract_wav_pcm16(wav: &[u8]) -> Result<Vec<i16>, String> {
    if wav.len() < 12 || &wav[0..4] != b"RIFF" || &wav[8..12] != b"WAVE" {
        return Err("Not a RIFF/WAVE file".to_string());
    }
    let mut offset = 12usize;
    let mut channels = 1u16;
    let mut sample_rate = 0u32;
    let mut bits_per_sample = 16u16;

    while offset + 8 <= wav.len() {
        let chunk_id = &wav[offset..offset + 4];
        let chunk_size =
            u32::from_le_bytes(wav[offset + 4..offset + 8].try_into().unwrap()) as usize;
        let data_start = offset + 8;
        let data_end = data_start.saturating_add(chunk_size).min(wav.len());

        if chunk_id == b"fmt " && data_end - data_start >= 16 {
            channels = u16::from_le_bytes(wav[data_start + 2..data_start + 4].try_into().unwrap());
            sample_rate =
                u32::from_le_bytes(wav[data_start + 4..data_start + 8].try_into().unwrap());
            bits_per_sample =
                u16::from_le_bytes(wav[data_start + 14..data_start + 16].try_into().unwrap());
        } else if chunk_id == b"data" {
            if channels != 1 || sample_rate != SAMPLE_RATE as u32 || bits_per_sample != 16 {
                return Err(format!(
                    "Unsupported WAV format: ch={channels}, sr={sample_rate}, bps={bits_per_sample}"
                ));
            }
            let pcm_bytes = &wav[data_start..data_end];
            let mut samples = Vec::with_capacity(pcm_bytes.len() / 2);
            let (pairs, _) = pcm_bytes.as_chunks::<2>();
            for &pair in pairs {
                samples.push(i16::from_le_bytes(pair));
            }
            return Ok(samples);
        }

        let pad = chunk_size & 1;
        let next = data_start.saturating_add(chunk_size).saturating_add(pad);
        if next <= offset {
            break;
        }
        offset = next;
    }
    Err("Missing data chunk".to_string())
}

fn encode_mop1(samples: &[i16]) -> Result<Vec<u8>, String> {
    let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP)
        .map_err(|e| format!("OpusEncoder::new failed: {e}"))?;
    let _ = enc.ctl_set_int(OPUS_SET_BITRATE_REQUEST, 20_000);
    let _ = enc.ctl_set_int(OPUS_SET_VBR_REQUEST, 1);
    let _ = enc.ctl_set_int(OPUS_SET_COMPLEXITY_REQUEST, 10);
    let _ = enc.ctl_set_int(OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_VOICE);

    let mut out = Vec::with_capacity(8 + (samples.len() / FRAME_SAMPLES + 1) * 60);
    out.extend_from_slice(MAGIC);
    let total_samples = u32::try_from(samples.len()).map_err(|_| "Too many samples".to_string())?;
    out.extend_from_slice(&total_samples.to_le_bytes());

    let mut pkt_buf = [0u8; 1024];
    for chunk in samples.chunks(FRAME_SAMPLES) {
        let mut frame = [0i16; FRAME_SAMPLES];
        frame[..chunk.len()].copy_from_slice(chunk);
        let pkt_len = enc
            .encode(&frame, FRAME_SAMPLES, &mut pkt_buf)
            .map_err(|e| format!("encode failed: {e}"))?;
        let pkt_len_u16 = u16::try_from(pkt_len).map_err(|_| "Packet too large".to_string())?;
        out.extend_from_slice(&pkt_len_u16.to_le_bytes());
        out.extend_from_slice(&pkt_buf[..pkt_len]);
    }
    Ok(out)
}

fn verify_mop1(encoded: &[u8], expected_samples: usize) -> Result<(), String> {
    if encoded.len() < 8 || &encoded[0..4] != MAGIC {
        return Err("Invalid MOP1 magic".to_string());
    }
    let total = u32::from_le_bytes(encoded[4..8].try_into().unwrap()) as usize;
    if total != expected_samples {
        return Err(format!(
            "Sample count mismatch: {total} != {expected_samples}"
        ));
    }
    let mut dec =
        OpusDecoder::new(SAMPLE_RATE, 1).map_err(|e| format!("OpusDecoder::new failed: {e}"))?;
    let mut pos = 8usize;
    let mut decoded_total = 0usize;
    let mut pcm = [0i16; FRAME_SAMPLES];
    while pos + 2 <= encoded.len() {
        let flen = u16::from_le_bytes([encoded[pos], encoded[pos + 1]]) as usize;
        pos += 2;
        if pos + flen > encoded.len() {
            return Err("Truncated frame".to_string());
        }
        let n = dec
            .decode_short(
                Some(&encoded[pos..pos + flen]),
                &mut pcm,
                FRAME_SAMPLES,
                false,
            )
            .map_err(|e| format!("decode_short failed: {e}"))?;
        decoded_total += n;
        pos += flen;
    }
    if decoded_total < total {
        return Err(format!("Decoded fewer samples: {decoded_total} < {total}"));
    }
    Ok(())
}

fn main() {
    let raw_dir = Path::new("client/app/src/main/res/raw");
    let mut wav_paths: Vec<_> = fs::read_dir(raw_dir)
        .expect("read res/raw")
        .filter_map(|e| e.ok().map(|entry| entry.path()))
        .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("wav"))
        .collect();
    wav_paths.sort();

    let mut total_wav = 0usize;
    let mut total_opus = 0usize;

    for wav_path in &wav_paths {
        let wav_bytes = fs::read(wav_path).expect("read wav");
        total_wav += wav_bytes.len();
        let samples = extract_wav_pcm16(&wav_bytes).unwrap_or_else(|e| {
            panic!("Failed parsing {}: {e}", wav_path.display());
        });
        let encoded = encode_mop1(&samples).expect("encode_mop1");
        verify_mop1(&encoded, samples.len()).expect("verify_mop1");
        total_opus += encoded.len();

        let opus_path = wav_path.with_extension("opus");
        fs::write(&opus_path, &encoded).expect("write opus");
        fs::remove_file(wav_path).expect("remove wav");
    }

    println!(
        "Converted {} files: {} B WAV -> {} B MOP1 Opus ({:.1}% reduction)",
        wav_paths.len(),
        total_wav,
        total_opus,
        (1.0 - (total_opus as f64 / total_wav as f64)) * 100.0
    );
}
