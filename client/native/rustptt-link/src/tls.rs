//! The TLS control channel: TCP connect (10 s), a rustls client that accepts any server
//! certificate (RustPTT servers are self-signed; users identify with the server password, so
//! the channel stays encrypted without ever asking to trust a certificate), and the 6-byte
//! Mumble framing (`[type u16][length u32][body]`, big-endian).
//!
//! One `TlsChannel` is shared by a reader thread and any number of writers: the rustls state
//! sits behind one mutex, the reader blocks on its own clone of the socket outside that lock.

use std::io::{self, ErrorKind, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct, SignatureScheme};

use crate::DisconnectReason;
use crate::keepalive::{CONNECT_TIMEOUT_MS, HANDSHAKE_TIMEOUT_MS, MAX_FRAME_LEN};

/// A failure while connecting, with the reason the app's reconnect policy keys on.
#[derive(Debug, Clone)]
pub struct ConnectError {
    pub reason: DisconnectReason,
    pub message: String,
}

impl ConnectError {
    fn new(reason: DisconnectReason, message: impl Into<String>) -> Self {
        Self {
            reason,
            message: message.into(),
        }
    }
}

#[derive(Debug)]
struct AcceptAnyServerCert(Arc<rustls::crypto::CryptoProvider>);

impl ServerCertVerifier for AcceptAnyServerCert {
    fn verify_server_cert(
        &self,
        _: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &self.0.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &self.0.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.signature_verification_algorithms.supported_schemes()
    }
}

// The ring provider without post-quantum key exchange: RustPTT-Server uses the same.
#[allow(deprecated)]
fn client_config() -> Arc<ClientConfig> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let config = ClientConfig::builder_with_provider(provider.clone())
        .with_safe_default_protocol_versions()
        .expect("ring supports the default protocol versions")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AcceptAnyServerCert(provider)))
        .with_no_client_auth();
    Arc::new(config)
}

/// The TLS state, the scratch buffer frames are assembled in (one TLS record per frame, no
/// allocation per voice packet) and the encrypted bytes not yet handed to the socket, in
/// record order.
struct Tls {
    conn: ClientConnection,
    scratch: Vec<u8>,
    out: Vec<u8>,
}

/// One TLS connection shared by the reader and the writer. Encryption and decryption happen
/// under `tls`; socket writes happen only under `wr`, never under `tls`, so a stalled socket
/// write never blocks the reader's decryption.
pub struct TlsChannel {
    tls: Mutex<Tls>,
    /// Held for every socket write; the buffer the pending records are swapped into.
    wr: Mutex<Vec<u8>>,
    sock: TcpStream,
    peer: SocketAddr,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

fn is_timeout(e: &io::Error) -> bool {
    matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut)
}

/// The socket during the handshake: every read and write gets only the time left until the
/// deadline, so a peer that trickles bytes cannot stretch it.
struct UntilDeadline<'a> {
    sock: &'a TcpStream,
    deadline: Instant,
}

impl UntilDeadline<'_> {
    fn left(&self) -> io::Result<Option<Duration>> {
        let left = self.deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(ErrorKind::TimedOut.into());
        }
        Ok(Some(left))
    }
}

impl Read for UntilDeadline<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.sock.set_read_timeout(self.left()?)?;
        self.sock.read(buf)
    }
}

impl Write for UntilDeadline<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.sock.set_write_timeout(self.left()?)?;
        self.sock.write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.sock.flush()
    }
}

/// Resolves `host`, connects and completes the TLS handshake (10 s each), all before
/// `deadline` except that a blocking DNS lookup cannot be cut short. `read_timeout` applies to
/// every read and write after the handshake.
pub fn connect(
    host: &str,
    port: u16,
    deadline: Instant,
    read_timeout: Duration,
) -> Result<TlsChannel, ConnectError> {
    let timed_out = || ConnectError::new(DisconnectReason::ConnectTimeout, "Connection timed out");
    let addr: SocketAddr = (host, port)
        .to_socket_addrs()
        .ok()
        .and_then(|mut a| a.next())
        .ok_or_else(|| ConnectError::new(DisconnectReason::DnsFailed, "Could not resolve host"))?;
    let left = deadline.saturating_duration_since(Instant::now());
    if left.is_zero() {
        return Err(timed_out());
    }
    let tcp_timeout = left.min(Duration::from_millis(CONNECT_TIMEOUT_MS));
    let sock = TcpStream::connect_timeout(&addr, tcp_timeout).map_err(|e| {
        if is_timeout(&e) {
            timed_out()
        } else {
            ConnectError::new(
                DisconnectReason::SocketIoError,
                format!("Socket error while communicating with host: {e}"),
            )
        }
    })?;
    let io_err = |e: io::Error| {
        ConnectError::new(
            DisconnectReason::SocketIoError,
            format!("Socket error while communicating with host: {e}"),
        )
    };
    sock.set_nodelay(true).map_err(io_err)?;
    socket2::SockRef::from(&sock)
        .set_keepalive(true)
        .map_err(io_err)?;

    // An IP address gives ServerName::IpAddress, which sends no SNI; a DNS name sends it.
    let name = ServerName::try_from(host.to_owned())
        .map_err(|_| ConnectError::new(DisconnectReason::DnsFailed, "Invalid host name"))?;
    let mut conn = ClientConnection::new(client_config(), name).map_err(|e| {
        ConnectError::new(
            DisconnectReason::TlsHandshakeFailed,
            format!("TLS handshake failed: {e}"),
        )
    })?;
    let mut io = UntilDeadline {
        sock: &sock,
        deadline: deadline.min(Instant::now() + Duration::from_millis(HANDSHAKE_TIMEOUT_MS)),
    };
    while conn.is_handshaking() {
        if let Err(e) = conn.complete_io(&mut io) {
            return Err(if is_timeout(&e) {
                timed_out()
            } else if e.kind() == ErrorKind::InvalidData {
                // rustls reports TLS errors as InvalidData. This reason is retried only once a minute.
                ConnectError::new(
                    DisconnectReason::TlsHandshakeFailed,
                    format!("TLS handshake failed: {e}"),
                )
            } else {
                // The connection broke, e.g. a server going down accepted and closed: retry.
                io_err(e)
            });
        }
    }
    sock.set_read_timeout(Some(read_timeout)).map_err(io_err)?;
    sock.set_write_timeout(Some(read_timeout)).map_err(io_err)?;
    Ok(TlsChannel {
        tls: Mutex::new(Tls {
            conn,
            scratch: Vec::with_capacity(2048),
            out: Vec::with_capacity(4096),
        }),
        wr: Mutex::new(Vec::with_capacity(4096)),
        sock,
        peer: addr,
    })
}

impl TlsChannel {
    /// The server address this channel is connected to.
    pub fn peer(&self) -> SocketAddr {
        self.peer
    }

    /// Writes one frame as one TLS record. Blocks while the socket is full (bounded by the
    /// write timeout).
    pub fn write_frame(&self, msg_type: u16, body: &[u8]) -> io::Result<()> {
        let len = u32::try_from(body.len()).map_err(|_| io::Error::other("frame too large"))?;
        let mut wr = lock(&self.wr);
        {
            let mut tls = lock(&self.tls);
            let Tls { conn, scratch, out } = &mut *tls;
            scratch.clear();
            scratch.extend_from_slice(&msg_type.to_be_bytes());
            scratch.extend_from_slice(&len.to_be_bytes());
            scratch.extend_from_slice(body);
            conn.writer().write_all(scratch)?;
            while conn.wants_write() {
                conn.write_tls(out)?;
            }
        }
        self.flush_locked(&mut wr)
    }

    /// Writes every pending record to the socket; `wr` is the held write lock. The TLS lock is
    /// taken only to move the bytes out.
    fn flush_locked(&self, wr: &mut Vec<u8>) -> io::Result<()> {
        wr.clear();
        std::mem::swap(wr, &mut lock(&self.tls).out);
        let r = (&self.sock).write_all(wr);
        wr.clear();
        r
    }

    pub fn read_timeout(&self) -> Option<Duration> {
        self.sock.read_timeout().ok().flatten()
    }

    pub fn set_read_timeout(&self, timeout: Duration) {
        let _ = self.sock.set_read_timeout(Some(timeout));
        let _ = self.sock.set_write_timeout(Some(timeout));
    }

    /// Unblocks the reader and fails every later write.
    pub fn shutdown(&self) {
        let _ = self.sock.shutdown(Shutdown::Both);
    }

    pub fn reader(self: &Arc<Self>) -> io::Result<FrameReader> {
        Ok(FrameReader {
            chan: self.clone(),
            sock: self.sock.try_clone()?,
            net: vec![0; 16 * 1024],
            plain: Vec::with_capacity(16 * 1024),
            pos: 0,
            eof: false,
        })
    }
}

/// How a read ended.
#[derive(Debug)]
pub enum ReadError {
    /// The server closed the connection.
    Eof,
    /// No byte within the read timeout.
    Timeout,
    /// A bad frame header.
    BadFrame(String),
    Io(io::Error),
}

/// Reads frames from the channel; owned by one thread.
pub struct FrameReader {
    chan: Arc<TlsChannel>,
    sock: TcpStream,
    net: Vec<u8>,
    plain: Vec<u8>,
    pos: usize,
    eof: bool,
}

impl FrameReader {
    /// The next frame. The body is valid until the next call.
    pub fn next_frame(&mut self) -> Result<(u16, &[u8]), ReadError> {
        loop {
            let avail = &self.plain[self.pos..];
            if avail.len() >= 6 {
                let ty = u16::from_be_bytes([avail[0], avail[1]]);
                let len = u32::from_be_bytes([avail[2], avail[3], avail[4], avail[5]]) as usize;
                if len > MAX_FRAME_LEN {
                    return Err(ReadError::BadFrame(format!(
                        "Invalid TCP packet length: {len}"
                    )));
                }
                if avail.len() >= 6 + len {
                    let start = self.pos + 6;
                    self.pos = start + len;
                    return Ok((ty, &self.plain[start..start + len]));
                }
            }
            if self.eof {
                return Err(ReadError::Eof);
            }
            // Keep the unread tail only.
            if self.pos > 0 {
                self.plain.drain(..self.pos);
                self.pos = 0;
            }
            self.fill()?;
        }
    }

    fn fill(&mut self) -> Result<(), ReadError> {
        let n = match self.sock.read(&mut self.net) {
            Ok(0) => {
                self.eof = true;
                return Ok(());
            }
            Ok(n) => n,
            Err(e) if is_timeout(&e) => return Err(ReadError::Timeout),
            Err(e) if e.kind() == ErrorKind::Interrupted => return Ok(()),
            Err(e) => return Err(ReadError::Io(e)),
        };
        let mut tls = lock(&self.chan.tls);
        let conn = &mut tls.conn;
        let mut input = &self.net[..n];
        while !input.is_empty() {
            conn.read_tls(&mut input).map_err(ReadError::Io)?;
            let state = conn
                .process_new_packets()
                .map_err(|e| ReadError::Io(io::Error::new(ErrorKind::InvalidData, e)))?;
            let mut chunk = [0u8; 4096];
            loop {
                match conn.reader().read(&mut chunk) {
                    Ok(0) => {
                        self.eof = true;
                        break;
                    }
                    Ok(k) => self.plain.extend_from_slice(&chunk[..k]),
                    Err(e) if e.kind() == ErrorKind::WouldBlock => break,
                    Err(e) => return Err(ReadError::Io(e)),
                }
            }
            if state.peer_has_closed() {
                self.eof = true;
            }
        }
        // Alerts or key updates the reads produced: queued in record order behind any frame
        // being written, and sent now unless the writer holds the socket (it sends them with
        // its next frame). Never waits for a socket write.
        let mut pending = false;
        {
            let Tls { conn, out, .. } = &mut *tls;
            while conn.wants_write() {
                if conn.write_tls(out).is_err() {
                    break;
                }
                pending = true;
            }
        }
        drop(tls);
        if pending && let Ok(mut wr) = self.chan.wr.try_lock() {
            let _ = self.chan.flush_locked(&mut wr);
        }
        Ok(())
    }
}
