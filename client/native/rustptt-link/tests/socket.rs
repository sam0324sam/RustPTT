//! The link against a local TLS server that misbehaves on purpose: a slow handshake, and a
//! peer that stops reading. The real server is exercised by
//! server/rustptt-server/tests/client_link.rs.

use std::net::{TcpListener, TcpStream};
use std::sync::mpsc::{Sender, channel};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use rustptt_link::{Event, Host, Link, LinkConfig};

struct TestHost(Mutex<Sender<String>>);

impl Host for TestHost {
    fn on_event(&self, ev: Event<'_>) {
        let name = match ev {
            Event::Connected => "connected".to_owned(),
            Event::Disconnected { reason, .. } => format!("disconnected {}", reason.as_str()),
            _ => return,
        };
        let _ = self.0.lock().unwrap().send(name);
    }
    fn ping_extras(&self) -> Vec<u8> {
        Vec::new()
    }
    fn voice_active(&self) -> bool {
        false
    }
}

#[allow(deprecated)] // ring without post-quantum key exchange, as the server and the link use
fn server_config() -> Arc<ServerConfig> {
    let key = rcgen::KeyPair::generate().unwrap();
    let cert = rcgen::CertificateParams::new(vec!["localhost".into()])
        .unwrap()
        .self_signed(&key)
        .unwrap();
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let cfg = ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![CertificateDer::from(cert.der().to_vec())],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der())),
        )
        .unwrap();
    Arc::new(cfg)
}

/// Accepts one connection, waits `delay`, completes the handshake, then holds the socket
/// open without ever reading from it until the test ends.
fn serve_once(delay: Duration) -> (u16, thread::JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let cfg = server_config();
    let t = thread::spawn(move || {
        let (sock, _) = listener.accept().unwrap();
        thread::sleep(delay);
        let mut conn = ServerConnection::new(cfg).unwrap();
        let mut s: &TcpStream = &sock;
        while conn.is_handshaking() {
            if conn.complete_io(&mut s).is_err() {
                return;
            }
        }
        let _keep = StreamOwned::new(conn, sock);
        thread::sleep(Duration::from_secs(20));
    });
    (port, t)
}

fn connect(port: u16, force_tcp: bool, interval: u32) -> (Link, std::sync::mpsc::Receiver<String>) {
    let (tx, rx) = channel();
    let link = Link::connect(
        LinkConfig {
            host: "127.0.0.1".into(),
            port,
            force_tcp,
            ping_interval_s: interval,
            tcp_standby: false,
        },
        Arc::new(TestHost(Mutex::new(tx))),
        None,
    );
    (link, rx)
}

#[test]
fn ping_interval_changed_during_the_handshake_sets_the_read_timeout() {
    let (port, _srv) = serve_once(Duration::from_millis(400));
    let (link, events) = connect(port, true, 25);
    // The handshake is still waiting on the server: the socket is not reachable yet.
    link.set_ping_interval(120);
    assert_eq!(
        events.recv_timeout(Duration::from_secs(5)).unwrap(),
        "connected"
    );
    assert_eq!(
        link.tcp_read_timeout(),
        Some(Duration::from_secs(2 * 120 + 10))
    );
    link.disconnect();
}

#[test]
fn tunnel_voice_never_blocks_on_a_stalled_socket() {
    let (port, _srv) = serve_once(Duration::ZERO);
    let (link, events) = connect(port, true, 25);
    assert_eq!(
        events.recv_timeout(Duration::from_secs(5)).unwrap(),
        "connected"
    );
    // ~8 MB: far more than the socket buffers hold while the peer reads nothing.
    let packet = [0x80u8; 1000];
    let start = Instant::now();
    for _ in 0..8000 {
        link.send_voice(&packet);
    }
    let took = start.elapsed();
    assert!(
        took < Duration::from_secs(2),
        "send_voice blocked for {took:?}"
    );
    // Control calls must not block either.
    let start = Instant::now();
    link.ping_now();
    let _ = link.metrics();
    assert!(start.elapsed() < Duration::from_millis(500));
    let start = Instant::now();
    link.disconnect();
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "disconnect waited on the stalled write"
    );
}
