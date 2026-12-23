//! The link against a scripted local server: stalled logins, unanswered keepalive pings and a
//! refused UDP port. These run in real time against the shipped timeouts; the tests run in
//! parallel, so the file takes about as long as its slowest test.

mod connect;
mod keepalive;
mod network_probe;
mod udp;

use std::net::{TcpListener, TcpStream, UdpSocket};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use rustls::{ServerConfig, ServerConnection};

use crate::{Event, Host, Link, LinkConfig};

struct TestHost(Mutex<Sender<String>>);

impl Host for TestHost {
    fn on_event(&self, ev: Event<'_>) {
        let name = match ev {
            Event::Connected => "connected".to_owned(),
            Event::Synchronized { .. } => "synchronized".to_owned(),
            Event::Disconnected { reason, .. } => reason.as_str().to_owned(),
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

fn connect(port: u16, force_tcp: bool, interval: u32) -> (Link, Receiver<String>) {
    let (tx, rx) = channel();
    let cfg = LinkConfig {
        host: "127.0.0.1".into(),
        port,
        force_tcp,
        ping_interval_s: interval,
        tcp_standby: false,
    };
    (
        Link::connect(cfg, Arc::new(TestHost(Mutex::new(tx))), None),
        rx,
    )
}

fn expect(events: &Receiver<String>, want: &str, within: Duration) {
    match events.recv_timeout(within) {
        Ok(got) => assert_eq!(got, want),
        Err(_) => panic!("no {want} within {within:?}"),
    }
}

#[allow(deprecated)] // ring without post-quantum key exchange, as the server and the link use
fn server_config() -> Arc<ServerConfig> {
    let key = rcgen::KeyPair::generate().unwrap();
    let cert = rcgen::CertificateParams::new(vec!["localhost".into()])
        .unwrap()
        .self_signed(&key)
        .unwrap();
    let cfg =
        ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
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

/// A TCP listener whose port number is also free for UDP.
fn listener() -> (TcpListener, u16) {
    loop {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        if UdpSocket::bind(("127.0.0.1", port)).is_ok() {
            return (l, port);
        }
    }
}

/// Accepts one connection and hands it to `serve`.
fn accept_once(serve: impl FnOnce(TcpStream) + Send + 'static) -> u16 {
    let (l, port) = listener();
    thread::spawn(move || serve(l.accept().unwrap().0));
    port
}

/// The server side of the TLS handshake; `None` when the client went away.
fn handshake(sock: &TcpStream) -> Option<ServerConnection> {
    let mut conn = ServerConnection::new(server_config()).unwrap();
    let mut io = sock;
    while conn.is_handshaking() {
        conn.complete_io(&mut io).ok()?;
    }
    Some(conn)
}
