//! The keepalive probe: a side TLS connection to the same port, used only to learn how long an
//! idle TCP flow survives the carrier NAT (ported from the Java `KeepaliveProbe`). It never
//! authenticates: RustPTT-Server recognises the `rustptt_probe` ping, answers it with its
//! inactivity timeout and exempts the connection from the handshake timeout. A stock Mumble
//! server ignores the ping, so [`Probe::open`] returns `Ok(None)`. All calls block.

use std::sync::Arc;
use std::time::{Duration, Instant};

use prost::Message as _;

use crate::keepalive::CONNECT_TIMEOUT_MS;
use crate::msg;
use crate::proto::Ping;
use crate::tls::{self, FrameReader, ReadError, TlsChannel};

/// Frames larger than this are not pings.
const MAX_PAYLOAD: usize = 64 * 1024;

pub struct Probe {
    chan: Arc<TlsChannel>,
    reader: FrameReader,
    server_timeout_s: u32,
    start: Instant,
}

impl std::fmt::Debug for Probe {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Probe")
            .field("server_timeout_s", &self.server_timeout_s)
            .finish_non_exhaustive()
    }
}

#[derive(Debug)]
pub enum ProbeError {
    /// Could not connect, or the flow died (reset, EOF, timeout).
    Dead(String),
}

impl Probe {
    /// Connects and exchanges a first probe ping. `Ok(None)`: the server does not support
    /// probing.
    pub fn open(host: &str, port: u16, timeout: Duration) -> Result<Option<Probe>, ProbeError> {
        let deadline = Instant::now() + Duration::from_millis(CONNECT_TIMEOUT_MS) + timeout;
        let chan =
            tls::connect(host, port, deadline, timeout).map_err(|e| ProbeError::Dead(e.message))?;
        let chan = Arc::new(chan);
        let reader = chan.reader().map_err(|e| ProbeError::Dead(e.to_string()))?;
        let mut probe = Probe {
            chan,
            reader,
            server_timeout_s: 0,
            start: Instant::now(),
        };
        // RustPTT servers always answer; a failed first exchange is a dead flow (retried by the
        // caller), never "unsupported".
        let reply = match probe.exchange(timeout) {
            Ok(r) => r,
            Err(e) => {
                probe.close();
                return Err(e);
            }
        };
        match (reply.rustptt_probe, reply.rustptt_timeout_s) {
            (Some(true), Some(t)) if t > 0 => {
                probe.server_timeout_s = t;
                Ok(Some(probe))
            }
            _ => {
                probe.close();
                Ok(None)
            }
        }
    }

    /// The server's inactivity timeout, from its first reply.
    pub fn server_timeout_s(&self) -> u32 {
        self.server_timeout_s
    }

    /// Sends a probe ping and waits for its echo: the round trip, or `Dead`.
    pub fn ping(&mut self, timeout: Duration) -> Result<Duration, ProbeError> {
        let start = Instant::now();
        self.exchange(timeout)?;
        Ok(start.elapsed())
    }

    fn exchange(&mut self, timeout: Duration) -> Result<Ping, ProbeError> {
        let timestamp = u64::try_from(self.start.elapsed().as_nanos()).unwrap_or(u64::MAX) | 1;
        let body = Ping {
            timestamp: Some(timestamp),
            rustptt_probe: Some(true),
            ..Default::default()
        }
        .encode_to_vec();
        self.chan
            .write_frame(msg::PING, &body)
            .map_err(|e| ProbeError::Dead(e.to_string()))?;
        let deadline = Instant::now() + timeout;
        loop {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Err(ProbeError::Dead("probe ping timed out".into()));
            }
            self.chan.set_read_timeout(left);
            let (ty, frame) = self.reader.next_frame().map_err(|e| {
                ProbeError::Dead(match e {
                    ReadError::Eof => "EOF".into(),
                    ReadError::Timeout => "probe ping timed out".into(),
                    ReadError::BadFrame(m) => m,
                    ReadError::Io(e) => e.to_string(),
                })
            })?;
            if ty != msg::PING || frame.len() > MAX_PAYLOAD {
                continue; // e.g. the server's Version message on connect
            }
            let Ok(reply) = Ping::decode(frame) else {
                continue;
            };
            if reply.timestamp == Some(timestamp) {
                return Ok(reply);
            }
        }
    }

    pub fn close(&self) {
        self.chan.shutdown();
    }
}

impl Drop for Probe {
    fn drop(&mut self) {
        self.chan.shutdown();
    }
}
