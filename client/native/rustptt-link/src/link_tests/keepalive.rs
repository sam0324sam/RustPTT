//! The keepalive pong deadline: quick when a ping goes unanswered, free when it does not.

use std::io::{ErrorKind, Read, Write};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread;
use std::time::Duration;

use prost::Message as _;
use rustls::StreamOwned;

use super::{accept_once, connect, expect, handshake};
use crate::{msg, proto};

pub(super) const KEY: [u8; 16] = [1; 16];
pub(super) const CLIENT_NONCE: [u8; 16] = [2; 16];
pub(super) const SERVER_NONCE: [u8; 16] = [3; 16];

/// A logged-in server that counts TCP pings and answers those `answer` accepts (0-based).
pub(super) struct Synced {
    pub(super) port: u16,
    pub(super) pings: Arc<AtomicUsize>,
    pub(super) stop: Arc<AtomicBool>,
}

impl Drop for Synced {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
    }
}

fn frame(ty: u16, body: &[u8]) -> Vec<u8> {
    let mut f = ty.to_be_bytes().to_vec();
    f.extend_from_slice(&u32::try_from(body.len()).unwrap().to_be_bytes());
    f.extend_from_slice(body);
    f
}

pub(super) fn synced_server(answer: impl Fn(usize) -> bool + Send + 'static) -> Synced {
    let pings = Arc::new(AtomicUsize::new(0));
    let stop = Arc::new(AtomicBool::new(false));
    let (count, quit) = (pings.clone(), stop.clone());
    let port = accept_once(move |sock| {
        let Some(conn) = handshake(&sock) else {
            return;
        };
        sock.set_read_timeout(Some(Duration::from_millis(50)))
            .unwrap();
        let mut tls = StreamOwned::new(conn, sock);
        let crypt = proto::CryptSetup {
            key: Some(KEY.to_vec()),
            client_nonce: Some(CLIENT_NONCE.to_vec()),
            server_nonce: Some(SERVER_NONCE.to_vec()),
        };
        let sync = proto::ServerSync {
            session: Some(1),
            ..Default::default()
        };
        let _ = tls.write_all(&frame(msg::CRYPT_SETUP, &crypt.encode_to_vec()));
        let _ = tls.write_all(&frame(msg::SERVER_SYNC, &sync.encode_to_vec()));
        let mut buf = Vec::new();
        let mut chunk = [0u8; 4096];
        while !quit.load(Ordering::SeqCst) {
            match tls.read(&mut chunk) {
                Ok(0) => return,
                Ok(n) => buf.extend_from_slice(&chunk[..n]),
                Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {}
                Err(_) => return,
            }
            while buf.len() >= 6 {
                let len = u32::from_be_bytes(buf[2..6].try_into().unwrap()) as usize;
                if buf.len() < 6 + len {
                    break;
                }
                let ping: Vec<u8> = buf.drain(..6 + len).collect();
                if u16::from_be_bytes([ping[0], ping[1]]) == msg::PING
                    && answer(count.fetch_add(1, Ordering::SeqCst))
                {
                    let _ = tls.write_all(&ping);
                }
            }
        }
    });
    Synced { port, pings, stop }
}

#[test]
fn unanswered_keepalive_ping_ends_the_link_within_seconds() {
    let srv = synced_server(|_| false);
    let (link, events) = connect(srv.port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    expect(&events, "PING_TIMEOUT", Duration::from_secs(23));
    assert_eq!(
        srv.pings.load(Ordering::SeqCst),
        3,
        "the keepalive ping and two quick retries"
    );
    link.disconnect();
}

#[test]
fn one_lost_pong_costs_one_extra_ping_and_keeps_the_link() {
    let srv = synced_server(|n| n > 0);
    let (link, events) = connect(srv.port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    assert!(
        events.recv_timeout(Duration::from_secs(25)).is_err(),
        "the link must survive"
    );
    assert!(link.is_synchronized());
    assert_eq!(srv.pings.load(Ordering::SeqCst), 2);
    link.disconnect();
}

#[test]
fn healthy_link_sends_only_the_scheduled_pings() {
    let standby = synced_server(|_| true);
    let short = synced_server(|_| true);
    let (a, a_events) = connect(standby.port, true, 435);
    let (b, b_events) = connect(short.port, true, 10);
    for ev in [&a_events, &b_events] {
        expect(ev, "connected", Duration::from_secs(5));
        expect(ev, "synchronized", Duration::from_secs(5));
    }
    thread::sleep(Duration::from_secs(25));
    assert!(a.is_synchronized() && b.is_synchronized());
    assert_eq!(
        standby.pings.load(Ordering::SeqCst),
        1,
        "435 s interval: only the ping at sync"
    );
    assert_eq!(
        short.pings.load(Ordering::SeqCst),
        3,
        "10 s interval: pings at 0, 10 and 20 s"
    );
    a.disconnect();
    b.disconnect();
}
