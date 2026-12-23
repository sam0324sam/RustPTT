//! A connect that stalls must end by itself, so the app can retry.

use std::io::Write;
use std::thread;
use std::time::{Duration, Instant};

use super::{accept_once, connect, expect, handshake};

#[test]
fn silent_peer_ends_the_handshake_after_ten_seconds() {
    let port = accept_once(|sock| {
        thread::sleep(Duration::from_secs(20));
        drop(sock);
    });
    let (link, events) = connect(port, true, 435);
    expect(&events, "CONNECT_TIMEOUT", Duration::from_secs(12));
    link.disconnect();
}

#[test]
fn trickling_peer_cannot_stretch_the_handshake() {
    let port = accept_once(|mut sock| {
        // The header of a 16 kB handshake record, then its body a byte at a time.
        let _ = sock.write_all(&[0x16, 3, 3, 0x40, 0]);
        for _ in 0..80 {
            thread::sleep(Duration::from_millis(250));
            if sock.write_all(&[2]).is_err() {
                return;
            }
        }
    });
    let (link, events) = connect(port, true, 435);
    expect(&events, "CONNECT_TIMEOUT", Duration::from_secs(12));
    link.disconnect();
}

#[test]
fn login_without_server_sync_ends_after_fifteen_seconds() {
    let port = accept_once(|sock| {
        if handshake(&sock).is_none() {
            return;
        }
        thread::sleep(Duration::from_secs(25));
        drop(sock);
    });
    let start = Instant::now();
    let (link, events) = connect(port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "CONNECT_TIMEOUT", Duration::from_secs(17));
    assert!(start.elapsed() > Duration::from_secs(14), "gave up early");
    link.disconnect();
}

#[test]
fn connection_closed_during_the_handshake_is_not_a_tls_failure() {
    // A server going down accepts and closes. TLS_HANDSHAKE_FAILED would stop auto-reconnect.
    let port = accept_once(drop);
    let (link, events) = connect(port, true, 435);
    expect(&events, "SOCKET_IO_ERROR", Duration::from_secs(5));
    link.disconnect();
}
