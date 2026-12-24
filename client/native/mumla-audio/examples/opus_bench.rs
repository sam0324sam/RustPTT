//! Compares two builds of the vendored Opus: CPU per 20 ms packet and stream compatibility.
//!
//! ```text
//! opus_bench clips <mop1-dir> <out.pcm>     decode the voice prompts to a 48 kHz mono test signal
//! opus_bench encode <in.pcm> <out.pkts>     encode with the app's TX settings
//! opus_bench decode <in.pkts> <out.pcm>     decode packets written by any build
//! opus_bench run <in.pcm> [rounds]          time encoding and decoding
//! ```
//!
//! Cross-compiled for `armv7-linux-androideabi` it runs on a radio from `/data/local/tmp`.

use std::time::Instant;
use std::{env, fs};

use mumla_audio::{
    OPUS_APPLICATION_VOIP, OPUS_BANDWIDTH_WIDEBAND, OPUS_SET_MAX_BANDWIDTH_REQUEST, OPUS_SET_BITRATE_REQUEST, OPUS_SET_COMPLEXITY_REQUEST,
    OPUS_SET_DTX_REQUEST, OPUS_SET_INBAND_FEC_REQUEST, OPUS_SET_PACKET_LOSS_PERC_REQUEST,
    OPUS_SET_SIGNAL_REQUEST, OPUS_SET_VBR_REQUEST, OPUS_SIGNAL_VOICE, OpusDecoder, OpusEncoder,
    opus_version, rx_mixer::decode_mop1_to_48k,
};

const FRAME: usize = 960; // 20 ms at 48 kHz

/// The settings of `VoiceTxPipeline::new` at the app's default bitrate.
fn encoder() -> OpusEncoder {
    let mut enc = OpusEncoder::new(48_000, 1, OPUS_APPLICATION_VOIP).expect("encoder");
    for (request, value) in [
        (OPUS_SET_VBR_REQUEST, 1),
        (OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_VOICE),
        (OPUS_SET_BITRATE_REQUEST, 34_000),
        (OPUS_SET_MAX_BANDWIDTH_REQUEST, OPUS_BANDWIDTH_WIDEBAND),
        (OPUS_SET_COMPLEXITY_REQUEST, 6),
        (OPUS_SET_INBAND_FEC_REQUEST, 1),
        (OPUS_SET_PACKET_LOSS_PERC_REQUEST, 5),
        (OPUS_SET_DTX_REQUEST, 0),
    ] {
        assert_eq!(enc.ctl_set_int(request, value), 0, "ctl {request}");
    }
    enc
}

fn read_pcm(path: &str) -> Vec<i16> {
    let bytes = fs::read(path).expect("read pcm");
    let (pairs, _) = bytes.as_chunks::<2>();
    pairs.iter().map(|&p| i16::from_le_bytes(p)).collect()
}

fn write_pcm(path: &str, pcm: &[i16]) {
    let bytes: Vec<u8> = pcm.iter().flat_map(|s| s.to_le_bytes()).collect();
    fs::write(path, bytes).expect("write pcm");
}

fn encode_all(pcm: &[i16]) -> (Vec<Vec<u8>>, u128) {
    let mut enc = encoder();
    let mut buf = [0u8; 1276];
    let mut packets = Vec::with_capacity(pcm.len() / FRAME);
    let start = Instant::now();
    for frame in pcm.as_chunks::<FRAME>().0 {
        let n = enc.encode(frame, FRAME, &mut buf).expect("encode");
        packets.push(buf[..n].to_vec());
    }
    (packets, start.elapsed().as_nanos())
}

fn decode_all(packets: &[Vec<u8>]) -> (Vec<i16>, u128) {
    let mut dec = OpusDecoder::new(48_000, 1).expect("decoder");
    let mut pcm = vec![0i16; packets.len() * FRAME];
    let start = Instant::now();
    for (packet, out) in packets.iter().zip(pcm.as_chunks_mut::<FRAME>().0) {
        let n = dec
            .decode_short(Some(packet), out, FRAME, false)
            .expect("decode");
        assert_eq!(n, FRAME);
    }
    (pcm, start.elapsed().as_nanos())
}

fn summary(packets: &[Vec<u8>]) -> String {
    let bytes: usize = packets.iter().map(Vec::len).sum();
    // The TOC's config number: 0-11 SILK, 12-15 hybrid, 16-31 CELT.
    let count = |lo: u8, hi: u8| {
        packets
            .iter()
            .filter(|p| (lo..=hi).contains(&(p[0] >> 3)))
            .count()
    };
    format!(
        "packets={} kbps={:.1} silk={} hybrid={} celt={}",
        packets.len(),
        bytes as f64 * 8.0 / (packets.len() as f64 * 20.0),
        count(0, 11),
        count(12, 15),
        count(16, 31)
    )
}

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    let args: Vec<&str> = args.iter().map(String::as_str).collect();
    println!("{}", opus_version());
    match args[..] {
        ["clips", dir, out] => {
            let mut paths: Vec<_> = fs::read_dir(dir)
                .expect("read dir")
                .map(|e| e.expect("entry").path())
                .filter(|p| p.extension().is_some_and(|e| e == "opus"))
                .collect();
            paths.sort();
            let mut pcm = Vec::new();
            for path in paths {
                decode_mop1_to_48k(&fs::read(path).expect("read clip"), 1.0, &mut pcm);
            }
            println!("seconds={:.1}", pcm.len() as f64 / 48_000.0);
            write_pcm(out, &pcm);
        }
        ["encode", input, out] => {
            let (packets, _) = encode_all(&read_pcm(input));
            println!("{}", summary(&packets));
            let mut bytes = Vec::new();
            for p in &packets {
                bytes.extend_from_slice(&(p.len() as u16).to_le_bytes());
                bytes.extend_from_slice(p);
            }
            fs::write(out, bytes).expect("write packets");
        }
        ["decode", input, out] => {
            let bytes = fs::read(input).expect("read packets");
            let mut rest = &bytes[..];
            let mut packets = Vec::new();
            while let Some((len, tail)) = rest.split_first_chunk::<2>() {
                let (packet, tail) = tail.split_at(usize::from(u16::from_le_bytes(*len)));
                packets.push(packet.to_vec());
                rest = tail;
            }
            println!("{}", summary(&packets));
            write_pcm(out, &decode_all(&packets).0);
        }
        ["run", input, ref rounds @ ..] => {
            let rounds: usize = rounds.first().map_or(5, |r| r.parse().expect("rounds"));
            let pcm = read_pcm(input);
            let (mut enc_ns, mut dec_ns) = (Vec::new(), Vec::new());
            let mut packets = Vec::new();
            for _ in 0..rounds {
                let (p, e) = encode_all(&pcm);
                let (_, d) = decode_all(&p);
                packets = p;
                enc_ns.push(e);
                dec_ns.push(d);
            }
            println!("{}", summary(&packets));
            for (name, ns) in [("encode", &mut enc_ns), ("decode", &mut dec_ns)] {
                ns.sort_unstable();
                let us = |total: u128| total as f64 / 1000.0 / packets.len() as f64;
                println!(
                    "{name}: median {:.1} us, best {:.1} us per 20 ms packet",
                    us(ns[ns.len() / 2]),
                    us(ns[0])
                );
            }
        }
        _ => panic!("see the usage at the top of examples/opus_bench.rs"),
    }
}
