//! A refused UDP port is a passing fault: voice returns to UDP on the same connection.

use std::net::UdpSocket;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use super::keepalive::{CLIENT_NONCE, KEY, SERVER_NONCE, synced_server};
use super::{connect, expect};
use crate::crypt::CryptState;

/// Answers encrypted UDP pings on `port` and counts every datagram.
fn udp_echo(port: u16, stop: Arc<AtomicBool>) -> Arc<AtomicUsize> {
    let sock = UdpSocket::bind(("127.0.0.1", port)).unwrap();
    sock.set_read_timeout(Some(Duration::from_millis(50)))
        .unwrap();
    let seen = Arc::new(AtomicUsize::new(0));
    let count = seen.clone();
    thread::spawn(move || {
        let mut crypt = CryptState::new();
        crypt.set_keys(&KEY, &SERVER_NONCE, &CLIENT_NONCE);
        let (mut rx, mut plain, mut out) = ([0u8; 2048], [0u8; 2048], [0u8; 2048]);
        while !stop.load(Ordering::SeqCst) {
            let Ok((n, from)) = sock.recv_from(&mut rx) else {
                continue;
            };
            count.fetch_add(1, Ordering::SeqCst);
            if let Ok(len) = crypt.decrypt(&rx[..n], &mut plain)
                && let Some(n) = crypt.encrypt(&plain[..len], &mut out)
            {
                let _ = sock.send_to(&out[..n], from);
            }
        }
    });
    seen
}

#[test]
fn refused_udp_port_recovers_on_the_next_press_without_idle_traffic() {
    let srv = synced_server(|_| true);
    let (link, events) = connect(srv.port, false, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    // The ping at sync hits the closed port; its refusal comes straight back on loopback.
    thread::sleep(Duration::from_millis(500));
    let seen = udp_echo(srv.port, srv.stop.clone());
    // Past the first backoff: an idle link must not try UDP by itself.
    thread::sleep(Duration::from_secs(4));
    assert_eq!(seen.load(Ordering::SeqCst), 0, "UDP traffic while idle");

    link.on_tx_press();
    let deadline = Instant::now() + Duration::from_secs(3);
    while link.active_udp().is_none() {
        assert!(Instant::now() < deadline, "voice never returned to UDP");
        thread::sleep(Duration::from_millis(20));
    }
    assert!(link.metrics().good > 0);
    link.on_tx_talk(false);
    link.disconnect();
}
