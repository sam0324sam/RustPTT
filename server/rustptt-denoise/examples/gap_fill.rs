//! Runs recorded client packets with artificial upload loss through the server's voice path, with
//! and without gap filling, to compare the two offline.
//!
//! Usage: gap_fill IN OUT_DIR
//!   IN has one client packet per line: `<frame number> <opus hex>`.
//!   For each loss pattern, OUT_DIR gets `<pattern>_before.pkts` and `<pattern>_after.pkts`, one
//!   relayed packet per line: `<index of the client packet that released it> <frame number>
//!   <opus hex>`, and `<pattern>.lost`, the lost packet indices. Stdout: one line per run.
//! Loss is random but fixed by a seed, and the same for before and after.

use std::fmt::Write as _;
use std::time::Instant;

use rustptt_denoise::{DenoiseConfig, GapFill, Model, Outcome, MAX_OPUS_PACKET};

// Like the server: musl's own malloc is much slower and would distort the times.
#[global_allocator]
static ALLOC: mimalloc::MiMalloc = mimalloc::MiMalloc;

/// (name, percent of packets lost, packets lost in a row)
const PATTERNS: [(&str, f64, usize); 7] = [
    ("loss00", 0.0, 1),
    ("loss01_single", 1.0, 1),
    ("loss05_single", 5.0, 1),
    ("loss10_single", 10.0, 1),
    ("loss01_double", 1.0, 2),
    ("loss05_double", 5.0, 2),
    ("loss10_double", 10.0, 2),
];

fn unhex(s: &str) -> Vec<u8> {
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).expect("hex")).collect()
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().fold(String::new(), |mut s, b| {
        let _ = write!(s, "{b:02x}");
        s
    })
}

/// Which packets are lost: runs of exactly `run`, never touching, `percent` of all packets.
fn lose(n: usize, percent: f64, run: usize) -> Vec<bool> {
    let mut lost = vec![false; n];
    let mut seed = 20_261_224u32;
    let mut left = (n as f64 * percent / 100.0 / run as f64).round() as usize;
    while left > 0 {
        seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        let at = 1 + (seed >> 8) as usize % (n - run - 2);
        if lost[at - 1..=at + run].iter().all(|l| !l) {
            lost[at..at + run].fill(true);
            left -= 1;
        }
    }
    lost
}

fn mean_max(ms: &[f64]) -> (f64, f64) {
    (ms.iter().sum::<f64>() / ms.len().max(1) as f64, ms.iter().copied().fold(0.0, f64::max))
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let (input, out_dir) = (&args[0], &args[1]);
    let packets: Vec<(u64, Vec<u8>)> = std::fs::read_to_string(input)?
        .lines()
        .map(|l| {
            let (seq, opus) = l.split_once(' ').expect("two fields");
            (seq.parse().expect("frame number"), unhex(opus))
        })
        .collect();
    let model = Model::new(DenoiseConfig { enabled: true, bitrate: 32_000 })?;
    let mut out = vec![0u8; MAX_OPUS_PACKET];
    for (name, percent, run) in PATTERNS {
        let lost = lose(packets.len(), percent, run);
        let list: String = (0..lost.len()).filter(|&i| lost[i]).map(|i| format!("{i}\n")).collect();
        std::fs::write(format!("{out_dir}/{name}.lost"), list)?;
        for fill in [false, true] {
            let mut speaker = model.speaker()?;
            let (mut relayed, mut total) = (String::new(), GapFill::default());
            // Time spent on each received packet, and the extra time where a gap was filled.
            let (mut packet_ms, mut fill_ms) = (Vec::new(), Vec::new());
            for (i, (seq, opus)) in packets.iter().enumerate().filter(|(i, _)| !lost[*i]) {
                if fill {
                    let started = Instant::now();
                    let f = speaker.fill_gap(*seq, opus, &mut out, |n, o| {
                        let _ = writeln!(relayed, "{i} {n} {}", hex(o));
                    });
                    if f.fec + f.plc > 0 {
                        fill_ms.push(started.elapsed().as_secs_f64() * 1e3);
                    }
                    total.fec += f.fec;
                    total.plc += f.plc;
                    total.blank += f.blank;
                }
                let started = Instant::now();
                let outcome = speaker.process(*seq, opus, &mut out);
                packet_ms.push(started.elapsed().as_secs_f64() * 1e3);
                let Outcome::Encoded(len) = outcome else { panic!("packet {i}: {outcome:?}") };
                let _ = writeln!(relayed, "{i} {seq} {}", hex(&out[..len]));
            }
            let mode = if fill { "after" } else { "before" };
            std::fs::write(format!("{out_dir}/{name}_{mode}.pkts"), relayed)?;
            let ((p_mean, p_max), (f_mean, f_max)) = (mean_max(&packet_ms), mean_max(&fill_ms));
            println!(
                "{name} {mode} packets={} lost={} fec={} plc={} blank={} packet_ms={p_mean:.2}/{p_max:.2} gaps={} gap_ms={f_mean:.2}/{f_max:.2}",
                packets.len(),
                lost.iter().filter(|l| **l).count(),
                total.fec,
                total.plc,
                total.blank,
                fill_ms.len(),
            );
        }
    }
    Ok(())
}
