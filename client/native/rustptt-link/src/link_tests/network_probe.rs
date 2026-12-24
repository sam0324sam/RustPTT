//! The probe after a network change or recovery: a live link keeps going, a dead one ends once,
//! however often the network flapped.

use std::sync::atomic::Ordering;
use std::thread;
use std::time::{Duration, Instant};

use super::keepalive::synced_server;
use super::{connect, expect};

/// Longer than the 3 s a probe waits for its pong.
const PROBE_VERDICT: Duration = Duration::from_millis(4500);

#[test]
fn probes_of_a_flapping_network_keep_a_live_link() {
    let srv = synced_server(|_| true);
    let (link, events) = connect(srv.port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    for _ in 0..3 {
        link.probe_network();
        thread::sleep(Duration::from_millis(200));
    }
    assert!(events.recv_timeout(PROBE_VERDICT).is_err());
    assert!(link.is_synchronized());
    // The keepalive ping of the login, then one ping per probe.
    assert_eq!(srv.pings.load(Ordering::SeqCst), 1 + 3);
    link.disconnect();
}

#[test]
fn probes_of_a_flapping_network_end_a_dead_link_once() {
    let srv = synced_server(|n| n == 0);
    let (link, events) = connect(srv.port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    thread::sleep(Duration::from_millis(300)); // the pong of the login's own ping
    let start = Instant::now();
    for _ in 0..3 {
        link.probe_network();
        thread::sleep(Duration::from_millis(500));
    }
    expect(&events, "NETWORK_LOST", PROBE_VERDICT);
    // The last probe counts: 1 s after the first, and 3 s for its pong.
    assert!(start.elapsed() >= Duration::from_millis(3900));
    assert!(events.recv_timeout(PROBE_VERDICT).is_err());
    link.disconnect();
}

/// PTT presses that get no answer, one after the other, on a dead link.
#[test]
fn repeated_link_checks_neither_stack_nor_extend_the_deadline() {
    let srv = synced_server(|n| n == 0);
    let (link, events) = connect(srv.port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    thread::sleep(Duration::from_millis(300)); // the pong of the login's own ping
    let start = Instant::now();
    for _ in 0..5 {
        link.check_link();
        thread::sleep(Duration::from_millis(500));
    }
    expect(&events, "NETWORK_LOST", PROBE_VERDICT);
    // The first check counts, not the last: that one, 2 s later, would take 5 s.
    let took = start.elapsed();
    assert!(took >= Duration::from_millis(2900), "{took:?}");
    assert!(took < Duration::from_millis(4900), "{took:?}");
    assert_eq!(srv.pings.load(Ordering::SeqCst), 1 + 1);
    assert!(events.recv_timeout(PROBE_VERDICT).is_err());
    link.disconnect();
}

#[test]
fn link_checks_keep_a_live_link_and_an_answered_one_can_be_repeated() {
    let srv = synced_server(|_| true);
    let (link, events) = connect(srv.port, true, 435);
    expect(&events, "connected", Duration::from_secs(5));
    expect(&events, "synchronized", Duration::from_secs(5));
    thread::sleep(Duration::from_millis(300));
    for _ in 0..2 {
        link.check_link();
        thread::sleep(Duration::from_millis(500)); // its pong
    }
    assert_eq!(srv.pings.load(Ordering::SeqCst), 1 + 2);
    assert!(events.recv_timeout(PROBE_VERDICT).is_err());
    assert!(link.is_synchronized());
    link.disconnect();
}
