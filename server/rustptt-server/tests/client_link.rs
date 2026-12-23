//! End-to-end tests of the client connection core (`client/native/rustptt-link`, the code the
//! Android app runs) against a real server on a loopback port.
//!
//! The link runs its own std threads, so these tests are plain `#[test]`s: the server runs on a
//! multi-threaded tokio runtime and the test thread waits on the link's events.

mod common;

use common::{parse_relayed, start, test_config, SU_PASSWORD};
use prost::Message;
use rustptt_link::{msg, proto, DisconnectReason, Event, Host, Link, LinkConfig, Probe, VoiceSink};
use rustptt_server::proto::mp;
use rustptt_server::RunningServer;
use rustptt_wire::{tcp, udp};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use mp::rustptt_floor::Kind;

const WAIT: Duration = Duration::from_secs(5);

#[derive(Clone, Debug, PartialEq)]
enum Ev {
    Connected,
    Synchronized(u32),
    Message(u16, Vec<u8>),
    Warning(String),
    KeepaliveLog(String),
    Disconnected(&'static str, String),
}

/// Records every event (and received voice packet) for the test thread to wait on.
#[derive(Default)]
struct Recorder {
    events: Mutex<Vec<Ev>>,
    voice: Mutex<Vec<Vec<u8>>>,
    cv: Condvar,
}

impl Host for Recorder {
    fn on_event(&self, ev: Event<'_>) {
        let ev = match ev {
            Event::Connected => Ev::Connected,
            Event::Synchronized { session, .. } => Ev::Synchronized(session),
            Event::Message { msg_type, body } => Ev::Message(msg_type, body.to_vec()),
            Event::Warning(w) => Ev::Warning(w.to_owned()),
            Event::Log { keepalive: true, line } => Ev::KeepaliveLog(line.to_owned()),
            Event::Log { keepalive: false, .. } | Event::NextHeartbeat { .. } => return,
            Event::Disconnected { reason, message } => Ev::Disconnected(reason.as_str(), message.to_owned()),
        };
        self.events.lock().unwrap().push(ev);
        self.cv.notify_all();
    }

    fn ping_extras(&self) -> Vec<u8> {
        Vec::new()
    }

    fn voice_active(&self) -> bool {
        false
    }
}

impl VoiceSink for Recorder {
    fn push_voice(&self, packet: &[u8]) {
        self.voice.lock().unwrap().push(packet.to_vec());
        self.cv.notify_all();
    }
}

impl Recorder {
    fn events(&self) -> Vec<Ev> {
        self.events.lock().unwrap().clone()
    }

    /// Waits until `done` holds for the whole event history.
    fn wait(&self, what: &str, mut done: impl FnMut(&[Ev]) -> bool) {
        let deadline = Instant::now() + WAIT;
        let mut ev = self.events.lock().unwrap();
        while !done(&ev) {
            let left = deadline.checked_duration_since(Instant::now()).unwrap_or_else(|| panic!("timed out waiting for {what}: {ev:?}"));
            ev = self.cv.wait_timeout(ev, left).unwrap().0;
        }
    }

    /// Waits for the `n`th voice packet (1-based) and returns it.
    fn wait_voice(&self, n: usize) -> Vec<u8> {
        let deadline = Instant::now() + WAIT;
        let mut v = self.voice.lock().unwrap();
        while v.len() < n {
            let left = deadline.checked_duration_since(Instant::now()).unwrap_or_else(|| panic!("timed out waiting for voice packet {n}"));
            v = self.cv.wait_timeout(v, left).unwrap().0;
        }
        v[n - 1].clone()
    }

    fn messages(&self, ty: u16) -> Vec<Vec<u8>> {
        self.events().into_iter().filter_map(|e| matches!(&e, Ev::Message(t, _) if *t == ty).then(|| if let Ev::Message(_, b) = e { b } else { unreachable!() })).collect()
    }

    fn floor(&self) -> Vec<mp::RustpttFloor> {
        self.messages(tcp::RUSTPTT_FLOOR).iter().map(|b| mp::RustpttFloor::decode(b.as_slice()).unwrap()).collect()
    }
}

fn wait_until(what: &str, mut cond: impl FnMut() -> bool) {
    let deadline = Instant::now() + WAIT;
    while !cond() {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(20));
    }
}

struct Harness {
    rt: tokio::runtime::Runtime,
    srv: RunningServer,
    _dir: tempfile::TempDir,
}

fn server() -> Harness {
    let dir = tempfile::tempdir().unwrap();
    let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    let srv = rt.block_on(start(test_config(dir.path())));
    Harness { rt, srv, _dir: dir }
}

struct Client {
    link: Link,
    rec: Arc<Recorder>,
    session: u32,
}

impl Harness {
    fn config(&self, force_tcp: bool) -> LinkConfig {
        LinkConfig {
            host: self.srv.addr.ip().to_string(),
            port: self.srv.addr.port(),
            force_tcp,
            ping_interval_s: 45,
            tcp_standby: false,
        }
    }

    /// Connects and logs in the way the app does: Version + Authenticate once Connected.
    fn login(&self, name: &str, password: &str, force_tcp: bool) -> Client {
        let rec = Arc::new(Recorder::default());
        let link = Link::connect(self.config(force_tcp), rec.clone(), Some(rec.clone() as Arc<dyn VoiceSink>));
        rec.wait("Connected", |ev| ev.contains(&Ev::Connected));
        let version = proto::Version { version_v1: Some(0x010205), release: Some("client_link".into()), ..Default::default() };
        link.send(msg::VERSION, &version.encode_to_vec());
        let auth = proto::Authenticate {
            username: Some(name.into()),
            password: Some(password.into()),
            opus: Some(true),
            rustptt_role: Some(1),
            rustptt_device_id: (name != "SuperUser").then(|| common::device_for(name)),
            ..Default::default()
        };
        link.send(msg::AUTHENTICATE, &auth.encode_to_vec());
        rec.wait("login result", |ev| ev.iter().any(|e| matches!(e, Ev::Synchronized(_) | Ev::Disconnected(..))));
        let session = rec.events().iter().find_map(|e| if let Ev::Synchronized(s) = e { Some(*s) } else { None }).unwrap_or(0);
        Client { link, rec, session }
    }

    fn logged_in(&self, name: &str) -> Client {
        let c = self.login(name, "", false);
        assert!(c.session > 0, "{name} synced: {:?}", c.rec.events());
        c
    }
}

impl Client {
    /// UDP is proven: an encrypted UDP ping came back and the server counted ours.
    fn wait_udp(&self) {
        wait_until("UDP pong", || self.link.metrics().good > 0);
        wait_until("server UDP stats", || {
            self.link.ping_and_await_pong(WAIT);
            self.link.metrics().remote_good > 0
        });
    }

    fn take_floor(&self) {
        let before = self.rec.floor().len();
        let req = mp::RustpttFloor { kind: Some(Kind::Request as i32), request_id: Some(self.session), ..Default::default() };
        self.link.send(tcp::RUSTPTT_FLOOR, &req.encode_to_vec());
        self.rec.wait("GRANTED", |ev| decode_floor(ev)[before..].iter().any(|f| f.kind() == Kind::Granted));
    }
}

fn decode_floor(ev: &[Ev]) -> Vec<mp::RustpttFloor> {
    ev.iter()
        .filter_map(|e| match e {
            Ev::Message(t, b) if *t == tcp::RUSTPTT_FLOOR => Some(mp::RustpttFloor::decode(b.as_slice()).unwrap()),
            _ => None,
        })
        .collect()
}

#[test]
fn connects_syncs_and_pings_with_crypt_stats() {
    let h = server();
    let a = h.logged_in("Alice");
    // logged_in returns on Synchronized, which the link delivers just before the ServerSync
    // message itself: wait for that message before looking at the order.
    a.rec.wait("ServerSync message", |ev| {
        ev.iter().any(|e| matches!(e, Ev::Message(t, _) if *t == msg::SERVER_SYNC))
    });
    let ev = a.rec.events();
    // Connected comes first; Synchronized before the ServerSync message itself.
    assert_eq!(ev.first(), Some(&Ev::Connected));
    let sync = ev.iter().position(|e| matches!(e, Ev::Synchronized(_))).unwrap();
    // (Only messages are ordered: the timer thread's first keepalive log may land in between.)
    let next_msg = ev[sync + 1..].iter().find(|e| matches!(e, Ev::Message(..)));
    assert!(matches!(next_msg, Some(Ev::Message(t, _)) if *t == msg::SERVER_SYNC), "{ev:?}");
    let server_sync = proto::ServerSync::decode(a.rec.messages(msg::SERVER_SYNC)[0].as_slice()).unwrap();
    assert_eq!(server_sync.session, Some(a.session));
    // CryptSetup and UDPTunnel stay inside the link; the rest of the login reaches the app.
    assert!(a.rec.messages(msg::CRYPT_SETUP).is_empty());
    assert!(!a.rec.messages(msg::CODEC_VERSION).is_empty());
    assert!(a.link.is_connected() && a.link.is_synchronized());

    // The first keepalive tick runs at sync; the UDP ping proves UDP.
    a.wait_udp();
    assert!(a.link.is_using_udp());
    let m = a.link.metrics();
    assert!(m.using_udp && m.udp_rtt_us > 0 && m.tcp_rtt_us > 0, "{m:?}");
    // Every pong reaches the app too, carrying the server's view of our UDP stream.
    let pong = proto::Ping::decode(a.rec.messages(msg::PING).last().unwrap().as_slice()).unwrap();
    assert!(pong.good.unwrap_or(0) > 0, "{pong:?}");
    let ev = a.rec.events();
    assert!(ev.iter().any(|e| matches!(e, Ev::KeepaliveLog(l) if l == "PING cfg=45s standby=false forceTcp=false missed=0")), "{ev:?}");
    assert!(ev.iter().any(|e| matches!(e, Ev::KeepaliveLog(l) if l.starts_with("PONG rtt=") && l.ends_with("ms"))));
    assert!(ev.iter().any(|e| matches!(e, Ev::KeepaliveLog(l) if l.starts_with("SESSION "))));

    a.link.set_ping_interval(5); // clamped to 10
    assert_eq!(a.link.ping_interval_s(), 10);
    a.rec.wait("INTERVAL log", |ev| ev.contains(&Ev::KeepaliveLog("INTERVAL 10s".into())));
    a.link.disconnect();
    a.link.disconnect(); // idempotent
    assert!(!a.link.is_connected());
    h.srv.shutdown.cancel();
}

#[test]
fn udp_voice_between_two_links() {
    let h = server();
    let a = h.logged_in("Alice");
    let b = h.logged_in("Bob");
    a.wait_udp();
    b.wait_udp();
    a.take_floor();

    a.link.on_tx_press();
    assert!(a.link.active_udp().is_some(), "fresh UDP: the spurt starts on UDP");
    let b_good = b.link.metrics().good;
    a.link.send_voice(&udp::build_opus(0, 100, &[3; 60], false));
    let got = b.rec.wait_voice(1);
    assert_eq!(parse_relayed(&got), (a.session, 100, vec![3; 60], false));
    wait_until("voice counted as UDP", || b.link.metrics().good > b_good);
    a.link.on_tx_talk(false);
    a.link.disconnect();
    b.link.disconnect();
    h.srv.shutdown.cancel();
}

#[test]
fn forced_tcp_link_tunnels_voice_both_ways() {
    let h = server();
    let a = h.logged_in("Alice");
    let t = h.login("Tess", "", true);
    assert!(t.session > 0);
    a.wait_udp();
    assert!(!t.link.is_using_udp());
    assert!(t.link.active_udp().is_none());
    t.link.ping_and_await_pong(WAIT).expect("TCP pong");
    assert_eq!(t.link.metrics().good, 0, "no UDP socket at all");

    // TCP-only sender: voice goes through the tunnel and reaches the UDP receiver.
    t.take_floor();
    t.link.send_voice(&udp::build_opus(0, 7, &[9; 20], false));
    assert_eq!(parse_relayed(&a.rec.wait_voice(1)), (t.session, 7, vec![9; 20], false));
    // The terminator frees the floor (a terminator before any voice would be dropped).
    t.link.send_voice(&udp::build_opus(0, 8, &[], true));
    assert_eq!(parse_relayed(&a.rec.wait_voice(2)), (t.session, 8, vec![], true));
    a.rec.wait("IDLE", |ev| decode_floor(ev).last().is_some_and(|f| f.kind() == Kind::Idle));

    // And the server tunnels voice to it (it asked for TCP with the 3-byte UDPTunnel).
    a.take_floor();
    a.link.on_tx_press();
    a.link.send_voice(&udp::build_opus(0, 8, &[5; 20], false));
    assert_eq!(parse_relayed(&t.rec.wait_voice(1)), (a.session, 8, vec![5; 20], false));
    a.link.disconnect();
    t.link.disconnect();
    h.srv.shutdown.cancel();
}

#[test]
fn standby_tunnels_voice_until_activity_promotes_it_back_to_udp() {
    let h = server();
    let a = h.logged_in("Alice");
    let b = h.logged_in("Bob");
    a.wait_udp();
    b.wait_udp();

    // Cellular TCP standby: voice comes through the tunnel.
    b.link.set_tcp_standby(true);
    assert!(b.link.is_tcp_standby() && !b.link.is_using_udp());
    b.rec.wait("STANDBY log", |ev| ev.contains(&Ev::KeepaliveLog("STANDBY true".into())));
    std::thread::sleep(Duration::from_millis(200)); // let the server see the 3-byte UDPTunnel
    a.take_floor();
    a.link.on_tx_press();
    let b_good = b.link.metrics().good;
    a.link.send_voice(&udp::build_opus(0, 1, &[1; 30], false));
    assert_eq!(parse_relayed(&b.rec.wait_voice(1)).1, 1);

    // RX voice promotes standby to UDP (a UDP ping tells the server); later voice is UDP. The ping
    // leaves before the voice is handed over, so its pong may already be here.
    wait_until("RX promotion", || b.link.is_using_udp());
    wait_until("UDP pong after promotion", || b.link.metrics().good > b_good);
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(b.link.metrics().good, b_good + 1, "only the pong: the voice was tunnelled, not UDP");
    let b_good = b.link.metrics().good;
    a.link.send_voice(&udp::build_opus(0, 2, &[2; 30], false));
    assert_eq!(parse_relayed(&b.rec.wait_voice(2)).1, 2);
    wait_until("voice over UDP again", || b.link.metrics().good > b_good);
    a.link.send_voice(&udp::build_opus(0, 3, &[], true));
    a.link.on_tx_talk(false);

    // With no voice for 10 s, standby returns to the tunnel.
    let deadline = Instant::now() + Duration::from_secs(15);
    while b.link.is_using_udp() {
        assert!(Instant::now() < deadline, "voice-UDP idle return");
        std::thread::sleep(Duration::from_millis(100));
    }
    assert!(b.link.is_tcp_standby());

    // A PTT press in standby promotes at once, and the spurt moves to UDP when the pong lands.
    b.link.on_tx_press();
    assert!(b.link.is_using_udp());
    wait_until("TX on UDP", || b.link.active_udp().is_some());
    a.link.disconnect();
    b.link.disconnect();
    h.srv.shutdown.cancel();
}

#[test]
fn floor_datagram_goes_over_udp_and_is_answered_on_both_paths() {
    let h = server();
    let a = h.logged_in("Alice");
    a.wait_udp();
    let before = a.rec.floor().len();
    let req = mp::RustpttFloor { kind: Some(Kind::Request as i32), request_id: Some(41), ..Default::default() };
    assert!(a.link.send_floor_datagram(&req.encode_to_vec()));
    // GRANTED arrives twice: over UDP (forwarded as type 103 too) and over TCP.
    a.rec.wait("two GRANTED", |ev| decode_floor(ev)[before..].iter().filter(|f| f.kind() == Kind::Granted && f.request_id == Some(41)).count() == 2);
    a.link.disconnect();
    h.srv.shutdown.cancel();
}

#[test]
fn server_shutdown_reports_exactly_one_disconnect() {
    let h = server();
    let a = h.logged_in("Alice");
    a.wait_udp();
    h.srv.shutdown.cancel();
    a.rec.wait("Disconnected", |ev| ev.iter().any(|e| matches!(e, Ev::Disconnected(..))));
    std::thread::sleep(Duration::from_millis(500));
    let ev = a.rec.events();
    let disc: Vec<_> = ev.iter().filter(|e| matches!(e, Ev::Disconnected(..))).collect();
    assert_eq!(disc.len(), 1, "{ev:?}");
    assert!(matches!(disc[0], Ev::Disconnected(r, _) if *r == DisconnectReason::SocketEof.as_str() || *r == DisconnectReason::SocketIoError.as_str()), "{disc:?}");
    assert!(matches!(ev.last(), Some(Ev::Disconnected(..))), "nothing after Disconnected: {ev:?}");
    assert!(ev.iter().any(|e| matches!(e, Ev::KeepaliveLog(l) if l.starts_with("FATAL "))));
    assert!(!a.link.is_connected());
    a.link.disconnect(); // after the link already ended
    drop(h.rt);
}

#[test]
fn reject_reaches_the_app_before_disconnected() {
    let h = server();
    let c = h.login("SuperUser", &format!("{SU_PASSWORD}-wrong"), false);
    assert_eq!(c.session, 0);
    let ev = c.rec.events();
    let reject = ev.iter().position(|e| matches!(e, Ev::Message(t, _) if *t == msg::REJECT)).expect("Reject forwarded");
    let disc = ev.iter().position(|e| matches!(e, Ev::Disconnected(r, _) if *r == "REJECT")).expect("Disconnected(REJECT)");
    assert!(reject < disc, "{ev:?}");
    assert_eq!(ev.iter().filter(|e| matches!(e, Ev::Disconnected(..))).count(), 1);
    c.link.disconnect();
    h.srv.shutdown.cancel();
}

#[test]
fn disconnect_from_inside_a_callback_does_not_deadlock() {
    struct SelfStop {
        link: Mutex<Option<Arc<Link>>>,
        done: Mutex<bool>,
        cv: Condvar,
    }
    impl Host for SelfStop {
        fn on_event(&self, ev: Event<'_>) {
            if matches!(ev, Event::Connected) {
                // The link may call back before `connect` returned the handle; wait for it.
                let deadline = Instant::now() + WAIT;
                let link = loop {
                    if let Some(l) = self.link.lock().unwrap().clone() {
                        break l;
                    }
                    assert!(Instant::now() < deadline);
                    std::thread::sleep(Duration::from_millis(5));
                };
                link.disconnect();
                *self.done.lock().unwrap() = true;
                self.cv.notify_all();
            }
        }
        fn ping_extras(&self) -> Vec<u8> {
            Vec::new()
        }
        fn voice_active(&self) -> bool {
            false
        }
    }
    let h = server();
    let host = Arc::new(SelfStop { link: Mutex::new(None), done: Mutex::new(false), cv: Condvar::new() });
    let link = Arc::new(Link::connect(h.config(false), host.clone(), None));
    *host.link.lock().unwrap() = Some(link.clone());
    let done = host.done.lock().unwrap();
    let (done, _) = host.cv.wait_timeout_while(done, WAIT, |d| !*d).unwrap();
    assert!(*done, "disconnect inside the callback returned");
    drop(done);
    link.disconnect();
    assert!(!link.is_connected());
    h.srv.shutdown.cancel();
}

#[test]
fn keepalive_probe_connection() {
    let h = server();
    let mut p = Probe::open(&h.srv.addr.ip().to_string(), h.srv.addr.port(), WAIT).expect("probe connects").expect("server answers probes");
    assert_eq!(p.server_timeout_s(), 900);
    p.ping(WAIT).expect("probe pong");
    p.close();
    h.srv.shutdown.cancel();
}
