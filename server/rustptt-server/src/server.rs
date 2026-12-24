//! Shared server state and control-message handling. Per-connection state and its outgoing
//! queue live in `crate::client`; location sharing and log uploads in the submodules below.

mod locations;
mod log_upload;

use locations::PendingUpdates;

use crate::config::Config;
use crate::crypt::DecryptError;
use crate::floor::{Action, Floors, Requested};
use crate::guard::{ip_key, AuthThrottle, PreAuthGuard, PreAuthLimiter, AUTH_THROTTLE_MAX_IPS};
use crate::loc_io::{LocDir, LocWriter};
use crate::location::LocationStore;
use crate::logs::{self, RateLimiter};
use crate::names::{self, name_key, DeviceId, Names, NamesStore, Who, MAX_NAME_LEN};
use crate::ota::{self, OtaStore};
use crate::proto::{frame, mp, perm, MsgType};
use crate::state::{constant_time_eq, ChannelRecord, PasswordHash, State, Store};
use rustptt_wire::udp;
use crate::voice_out::VoiceOut;
use crate::client::{Client, Out};
use bytes::Bytes;
use prost::Message;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};
use tokio::net::UdpSocket;
use tokio::sync::{mpsc, Semaphore};
use tracing::{debug, info, warn};

pub const SERVER_VERSION: u32 = crate::proto::version_v1(1, 2, 5);
pub const SUPERUSER_ID: u32 = 0;
pub const SUPERUSER_NAME: &str = "SuperUser";
const MAX_TEXT_LEN: usize = 5000;
/// How often the floor timeouts are checked.
pub const FLOOR_TICK: Duration = Duration::from_millis(100);
/// Sent to a session replaced by a newer login of the same device, or of SuperUser (shown on the
/// kicked device).
const REPLACED_REASON: &str = "此裝置已在另一個連線登入";
const SU_REPLACED_REASON: &str = "管理員已在其他裝置登入";
/// Reject text (as `WrongVersion`) for a login without a valid device id.
const NO_DEVICE_ID_REASON: &str = "App 版本太舊，無法登入，請更新 App";
/// Reject text (sent as `RejectType::None`) for logins from an address banned for failed
/// logins. The wait is the ban length rounded up to whole minutes, so the two never disagree.
pub fn banned_reason(ban: Duration) -> String {
    let minutes = ban.as_millis().div_ceil(60_000).max(1);
    format!("登入失敗次數過多，請 {minutes} 分鐘後再試")
}
/// Concurrent SuperUser password checks (PBKDF2 on the blocking pool).
pub(crate) const SU_VERIFY_PERMITS: usize = 1;
/// How often the server logs its `status:` lines (a multiple of the one-second sweep tick).
pub const STATUS_INTERVAL: Duration = Duration::from_secs(300);
/// How long shutdown waits for queued state writes (see `net::SHUTDOWN_WAIT`).
pub const STATE_FLUSH_WAIT: Duration = Duration::from_secs(5);
/// `TextMessage`s naming more `session` or `channel_id` targets than this are ignored.
pub const MAX_TEXT_TARGETS: usize = 256;

#[derive(Clone, Debug)]
pub struct UserInfo {
    pub name: String,
    /// The name asked for at login (empty: none); `name` is what the server made of it.
    pub requested: String,
    /// None only for SuperUser. Never sent to anyone and logged in short form only.
    pub device: Option<DeviceId>,
    pub user_id: Option<u32>,
    pub channel: u32,
    pub self_mute: bool,
    pub self_deaf: bool,
    /// Declared RustPTT role: 0 = stock client, 1 = radio, 2 = phone. Reporters are 1 and 2.
    pub role: u32,
    /// Phone subscribed to location updates (map screen open).
    pub subscribed: bool,
}

impl UserInfo {
    fn is_admin(&self) -> bool {
        self.user_id == Some(SUPERUSER_ID)
    }

    fn who(&self) -> Who {
        Who {
            name: self.name.clone(),
            requested: self.requested.clone(),
            device: self.device.as_ref().map(|d| d.short().to_string()).unwrap_or_default(),
        }
    }

    fn perms(&self) -> u32 {
        if self.is_admin() { perm::ADMIN } else { perm::USER }
    }
}

pub enum Phase {
    Pending,
    Probe,
    Authed(UserInfo),
}

pub struct Conn {
    pub client: Arc<Client>,
    pub phase: Phase,
}

#[derive(Clone, Debug)]
pub struct Channel {
    pub parent: Option<u32>,
    pub name: String,
    pub position: i32,
}

pub struct World {
    pub channels: BTreeMap<u32, Channel>,
    pub conns: HashMap<u32, Conn>,
    next_session: u32,
    state: State,
    /// Which device has which name, online or not.
    names: Names,
    /// Who holds the floor of each channel.
    pub floor: Floors,
    /// For the UDP copies of floor messages.
    voice_out: Arc<VoiceOut>,
}

impl World {
    fn authed(&self) -> impl Iterator<Item = (&Arc<Client>, &UserInfo)> {
        self.conns.values().filter_map(|c| match &c.phase {
            Phase::Authed(u) => Some((&c.client, u)),
            _ => None,
        })
    }

    fn user(&self, session: u32) -> Option<&UserInfo> {
        match &self.conns.get(&session)?.phase {
            Phase::Authed(u) => Some(u),
            _ => None,
        }
    }

    fn user_mut(&mut self, session: u32) -> Option<&mut UserInfo> {
        match &mut self.conns.get_mut(&session)?.phase {
            Phase::Authed(u) => Some(u),
            _ => None,
        }
    }

    fn broadcast(&self, frame: &Bytes) {
        for (c, _) in self.authed() {
            c.send(frame.clone());
        }
    }

    fn authed_client(&self, session: u32) -> Option<&Arc<Client>> {
        let conn = self.conns.get(&session)?;
        matches!(conn.phase, Phase::Authed(_)).then_some(&conn.client)
    }

    fn members(&self, channel: u32) -> impl Iterator<Item = &Arc<Client>> {
        self.authed().filter(move |(_, u)| u.channel == channel).map(|(c, _)| c)
    }

    /// Sends what the floor arbiter decided: on TCP, and a UDP copy to every recipient whose
    /// UDP is proven (the same rule as voice). TAKEN and IDLE, which every listener needs at
    /// once, get one more UDP copy 20 ms later.
    fn emit_floor(&self, actions: Vec<Action>) {
        use mp::rustptt_floor::Kind;
        for a in actions {
            match a {
                Action::Granted { to, channel, request_id, seq } => {
                    debug!(session = to, channel, request_id, seq, "floor granted");
                    if let Some(c) = self.authed_client(to) {
                        self.send_floor(c, &FloorMsg::new(Kind::Granted, channel, Some(to), request_id, None, seq), false);
                    }
                }
                Action::Denied { to, channel, request_id, holder, reason, seq } => {
                    debug!(session = to, channel, holder, reason, "floor denied");
                    if let Some(c) = self.authed_client(to) {
                        let m = FloorMsg::new(Kind::Denied, channel, holder, request_id, Some(reason), seq);
                        self.send_floor(c, &m, false);
                    }
                }
                Action::Taken { channel, holder, seq } => {
                    let m = FloorMsg::new(Kind::Taken, channel, Some(holder), None, None, seq);
                    for c in self.members(channel).filter(|c| c.session != holder) {
                        self.send_floor(c, &m, true);
                    }
                }
                Action::Idle { channel, holder, seq } => {
                    let m = FloorMsg::new(Kind::Idle, channel, Some(holder), None, None, seq);
                    for c in self.members(channel) {
                        self.send_floor(c, &m, true);
                    }
                }
                Action::Revoked { to, channel, reason, seq } => {
                    info!(session = to, channel, reason, "floor revoked");
                    if let Some(c) = self.authed_client(to) {
                        self.send_floor(c, &FloorMsg::new(Kind::Revoked, channel, Some(to), None, Some(reason), seq), false);
                    }
                }
            }
        }
    }

    /// One floor message to one client: TCP, plus UDP when its UDP is proven.
    fn send_floor(&self, to: &Arc<Client>, m: &FloorMsg, resend: bool) {
        to.send(m.tcp.clone());
        let resends: &[Duration] = if resend { &FLOOR_UDP_RESENDS } else { &[] };
        self.voice_out.send_datagram(to, &m.udp, resends);
    }

    /// The answer to a repeated REQUEST, again, on the path the repeat came by only.
    fn resend_answer(&self, to: &Arc<Client>, a: Action, via_udp: bool) {
        use mp::rustptt_floor::Kind;
        let m = match a {
            Action::Granted { channel, request_id, seq, .. } => {
                FloorMsg::new(Kind::Granted, channel, Some(to.session), request_id, None, seq)
            }
            Action::Denied { channel, request_id, holder, reason, seq, .. } => {
                FloorMsg::new(Kind::Denied, channel, holder, request_id, Some(reason), seq)
            }
            _ => return,
        };
        debug!(session = to.session, via_udp, "floor answer repeated");
        if via_udp {
            self.voice_out.send_datagram(to, &m.udp, &[]);
        } else {
            to.send(m.tcp);
        }
    }

    /// `session` (still connected) moved out of channel `old`: release the floor it held there,
    /// then tell it the floor state of its new channel.
    fn floor_moved(&mut self, old: u32, session: u32) {
        let actions = self.floor.leave(old, session, true, Instant::now());
        self.emit_floor(actions);
        if let Some(c) = self.authed_client(session).cloned() {
            self.send_floor_snapshot(&c);
        }
    }

    /// The floor state of `client`'s channel: TAKEN with the holder, or IDLE.
    fn send_floor_snapshot(&self, client: &Client) {
        use mp::rustptt_floor::Kind;
        let Some(u) = self.user(client.session) else { return };
        let seq = self.floor.seq(u.channel);
        let f = match self.floor.holder(u.channel) {
            Some(h) => FloorMsg::new(Kind::Taken, u.channel, Some(h), None, None, seq),
            None => FloorMsg::new(Kind::Idle, u.channel, None, None, None, seq),
        };
        client.send(f.tcp);
    }

    /// Channels in tree order (parents before children).
    fn channels_tree_order(&self) -> Vec<u32> {
        let mut out = vec![0];
        let mut i = 0;
        while i < out.len() {
            let parent = out[i];
            let mut kids: Vec<(i32, &str, u32)> = self
                .channels
                .iter()
                .filter(|(_, c)| c.parent == Some(parent))
                .map(|(id, c)| (c.position, c.name.as_str(), *id))
                .collect();
            kids.sort();
            out.extend(kids.into_iter().map(|(_, _, id)| id));
            i += 1;
        }
        out
    }

    fn subtree(&self, root: u32) -> Vec<u32> {
        let mut out = vec![root];
        let mut i = 0;
        while i < out.len() {
            let p = out[i];
            out.extend(self.channels.iter().filter(|(_, c)| c.parent == Some(p)).map(|(id, _)| *id));
            i += 1;
        }
        out
    }
}

fn channel_state(id: u32, c: &Channel) -> mp::ChannelState {
    mp::ChannelState {
        channel_id: Some(id),
        parent: c.parent,
        name: Some(c.name.clone()),
        position: Some(c.position),
        ..Default::default()
    }
}

fn user_state(client: &Client, u: &UserInfo) -> mp::UserState {
    mp::UserState {
        session: Some(client.session),
        name: Some(u.name.clone()),
        user_id: u.user_id,
        channel_id: Some(u.channel),
        self_mute: u.self_mute.then_some(true),
        self_deaf: u.self_deaf.then_some(true),
        hash: (!client.cert_hash.is_empty()).then(|| client.cert_hash.clone()),
        ..Default::default()
    }
}

/// One RustpttFloor, encoded once for both paths: the TCP frame (type 103) and the plaintext UDP
/// datagram ([`udp::floor_datagram`]: header `TYPE_FLOOR << 5`, then the same protobuf bytes).
pub(crate) struct FloorMsg {
    pub tcp: Bytes,
    pub udp: Vec<u8>,
}

impl FloorMsg {
    pub(crate) fn new(
        kind: mp::rustptt_floor::Kind,
        channel: u32,
        session: Option<u32>,
        request_id: Option<u32>,
        reason: Option<&str>,
        seq: u32,
    ) -> Self {
        let m = mp::RustpttFloor {
            kind: Some(kind as i32),
            request_id,
            session,
            channel_id: Some(channel),
            reason: reason.map(Into::into),
            seq: Some(seq),
        };
        Self { tcp: frame(MsgType::RustpttFloor, &m), udp: udp::floor_datagram(&m.encode_to_vec()) }
    }
}

/// When the UDP copy of a TAKEN or IDLE is sent once more (after the first).
pub const FLOOR_UDP_RESENDS: [Duration; 1] = [Duration::from_millis(20)];

fn reject(kind: mp::reject::RejectType, reason: &str) -> Bytes {
    frame(MsgType::Reject, &mp::Reject { r#type: Some(kind as i32), reason: Some(reason.into()) })
}

fn deny(permission: u32, channel: u32, session: u32) -> Bytes {
    frame(
        MsgType::PermissionDenied,
        &mp::PermissionDenied {
            permission: Some(permission),
            channel_id: Some(channel),
            session: Some(session),
            r#type: Some(mp::permission_denied::DenyType::Permission as i32),
            ..Default::default()
        },
    )
}

fn deny_kind(kind: mp::permission_denied::DenyType, reason: &str) -> Bytes {
    frame(
        MsgType::PermissionDenied,
        &mp::PermissionDenied { r#type: Some(kind as i32), reason: Some(reason.into()), ..Default::default() },
    )
}

fn valid_name(name: &str) -> bool {
    !name.is_empty() && name.chars().count() <= MAX_NAME_LEN && !name.chars().any(char::is_control)
}

/// Result of handling one control message.
pub enum Flow {
    Continue,
    /// Close the connection (after flushing anything already queued).
    Close(&'static str),
    /// A pending connection sent `Authenticate`: the connection task awaits
    /// `Server::authenticate` (which may wait for the SuperUser password check).
    Authenticate(Box<mp::Authenticate>),
}

/// Server-side denoise activity since the previous `take_counts` (all zero when denoise is off).
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct DenoiseCounts {
    /// Packets denoised and forwarded.
    pub processed: u64,
    /// Of `processed`, those the CPU-debt bypass handled without the model.
    pub bypassed: u64,
    /// Packets relayed unchanged because they could not be decoded or encoded.
    pub passthrough: u64,
    /// Packets dropped because a shard queue was overloaded.
    pub overload_dropped: u64,
    /// Lost upload packets rebuilt from the backup copy in the next packet.
    pub filled_fec: u64,
    /// Lost upload packets rebuilt by Opus concealment.
    pub filled_plc: u64,
    /// Lost upload packets left missing (gap too long to fill).
    pub gap_blank: u64,
}

/// Counters of disconnected clients and what the last `status:` line already reported, so the
/// line's numbers are deltas that survive clients leaving.
#[derive(Default)]
struct StatusTotals {
    retired_voice_dropped: u64,
    retired_resyncs: u64,
    retired_path_switches: u64,
    reported_resyncs: u64,
    reported_path_switches: u64,
}

pub struct Server {
    pub cfg: Config,
    pub epoch: Instant,
    pub world: Arc<Mutex<World>>,
    store: Arc<Store>,
    /// Generation of the last state snapshot taken (bumped under `world`, so it follows the order of changes).
    state_gen: AtomicU64,
    names_store: Arc<NamesStore>,
    names_gen: AtomicU64,
    /// The last write of names.json failed: tried again every hour and at shutdown.
    names_unsaved: Arc<AtomicBool>,
    /// State and names writes queued or running on the blocking pool (waited on at shutdown).
    state_writes: Arc<AtomicUsize>,
    pub udp: Arc<UdpSocket>,
    /// Voice delivery (UDP or tunnel) and the terminator resend; shared with the denoise workers.
    pub voice_out: Arc<VoiceOut>,
    udp_map: Mutex<HashMap<SocketAddr, Arc<Client>>>,
    /// Everyone's latest location and today's track. Lock order: world -> locations; never
    /// take world (or do I/O) while holding this.
    pub locations: Arc<Mutex<LocationStore>>,
    /// Writes locations to disk on its own thread; every call except the flush never blocks.
    pub loc_writer: LocWriter,
    /// The APK on offer; shared by `CHECK`/`GET` and the periodic check.
    pub ota: Arc<OtaStore>,
    ota_checking: Arc<AtomicBool>,
    /// Log uploads per person per hour. Never held with world, and never across an await.
    log_rate: Mutex<RateLimiter>,
    /// A remote-log-request round (or the hourly prune) is still running.
    log_requesting: Arc<AtomicBool>,
    log_pruning: Arc<AtomicBool>,
    /// Bytes of stored logs: scanned at startup, added to per accepted upload, reset by every prune.
    pub(crate) log_total: Arc<AtomicU64>,
    /// Coalesces location `UPDATE`s to one per member per second. Never held with world.
    pending_updates: Mutex<PendingUpdates>,
    /// When the last accepted `LOCATE_NOW` went out (one server-wide cooldown).
    last_locate_now: Mutex<Option<Instant>>,
    /// Per-IP-key slots for connections that have not authenticated yet (taken at accept).
    pub(crate) preauth: Arc<PreAuthLimiter>,
    /// Failed logins per IP key and the resulting bans. Never held together with world.
    auth_throttle: Mutex<AuthThrottle>,
    /// Bounds concurrent SuperUser PBKDF2 checks (run on the blocking pool).
    su_verify: Arc<Semaphore>,
    /// Totals behind the `status:` deltas. Taken while holding world (never the other way round).
    status: Mutex<StatusTotals>,
    /// Bumped by the UDP loop every 5 s; the watchdog treats a stalled count as a hung loop.
    pub udp_beat: AtomicU64,
    /// Set once at startup when server-side denoising is built in, enabled and its model loaded.
    #[cfg(feature = "denoise")]
    pub(crate) denoise: Option<crate::denoise::DenoisePool>,
}

impl Server {
    pub fn new(cfg: Config, mut state: State, store: Store, udp: Arc<UdpSocket>, loc_dir: LocDir) -> anyhow::Result<Self> {
        // A blank password is no password: SuperUser stays locked.
        if let Some(pw) = cfg.superuser_password.as_ref().filter(|pw| !pw.trim().is_empty()) {
            if crate::state::set_superuser_password(&mut state, pw) {
                store.save(&state)?;
                info!("SuperUser password set from MUMBLE_SUPERUSER_PASSWORD");
            } else {
                info!("SuperUser password unchanged");
            }
        }
        let channels = state
            .channels
            .iter()
            .map(|c| (c.id, Channel { parent: c.parent, name: c.name.clone(), position: c.position }))
            .collect();
        let locations = Arc::new(Mutex::new(LocationStore::new()));
        let loc_writer = LocWriter::spawn(loc_dir, locations.clone());
        let ota_dir = cfg.ota_dir.clone();
        let names_store = NamesStore::new(&cfg.data_dir);
        let names = names_store.load(crate::loc_io::now_ms())?;
        let preauth = PreAuthLimiter::new(cfg.max_preauth_per_ip);
        let auth_throttle =
            AuthThrottle::new(cfg.auth_fail_limit, cfg.auth_fail_window, cfg.auth_ban, AUTH_THROTTLE_MAX_IPS);
        let voice_out = Arc::new(VoiceOut::new(udp.clone()));
        Ok(Self {
            cfg,
            epoch: Instant::now(),
            world: Arc::new(Mutex::new(World {
                channels,
                conns: HashMap::new(),
                next_session: 1,
                state,
                names,
                floor: Floors::default(),
                voice_out: voice_out.clone(),
            })),
            store: Arc::new(store),
            state_gen: AtomicU64::new(0),
            names_store: Arc::new(names_store),
            names_gen: AtomicU64::new(0),
            names_unsaved: Arc::new(AtomicBool::new(false)),
            state_writes: Arc::new(AtomicUsize::new(0)),
            voice_out,
            udp,
            udp_map: Mutex::new(HashMap::new()),
            locations,
            loc_writer,
            ota: Arc::new(OtaStore::new(ota_dir)),
            ota_checking: Arc::new(AtomicBool::new(false)),
            log_rate: Mutex::new(RateLimiter::default()),
            log_requesting: Arc::new(AtomicBool::new(false)),
            log_pruning: Arc::new(AtomicBool::new(false)),
            log_total: Arc::new(AtomicU64::new(0)),
            pending_updates: Mutex::new(PendingUpdates::default()),
            last_locate_now: Mutex::new(None),
            preauth,
            auth_throttle: Mutex::new(auth_throttle),
            su_verify: Arc::new(Semaphore::new(SU_VERIFY_PERMITS)),
            status: Mutex::new(StatusTotals::default()),
            udp_beat: AtomicU64::new(0),
            #[cfg(feature = "denoise")]
            denoise: None,
        })
    }

    /// The location store. A panic elsewhere must not stop location reports, so poison is ignored.
    fn locations(&self) -> MutexGuard<'_, LocationStore> {
        self.locations.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn pending_updates(&self) -> MutexGuard<'_, PendingUpdates> {
        self.pending_updates.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The failed-login throttle. Never take world while holding it (or the reverse).
    fn auth_throttle(&self) -> MutexGuard<'_, AuthThrottle> {
        self.auth_throttle.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Drops a speaker's denoise state (disconnected or replaced session).
    fn forget_speaker(&self, _session: u32) {
        #[cfg(feature = "denoise")]
        if let Some(pool) = &self.denoise {
            pool.forget(_session);
        }
    }

    /// Snapshots the channel list into the state while `world` is held (cheap, no I/O), then
    /// writes and fsyncs it on the blocking pool. Writers are ordered by generation, so an older
    /// snapshot never lands after a newer one. Failure is logged, not reported to the caller.
    fn persist(&self, w: &mut World) {
        w.state.channels = w
            .channels
            .iter()
            .map(|(id, c)| ChannelRecord { id: *id, parent: c.parent, name: c.name.clone(), position: c.position })
            .collect();
        let snapshot = w.state.clone();
        let generation = self.state_gen.fetch_add(1, Ordering::Relaxed) + 1;
        let store = self.store.clone();
        let writes = self.state_writes.clone();
        writes.fetch_add(1, Ordering::AcqRel);
        tokio::task::spawn_blocking(move || {
            if let Err(e) = store.save_generation(generation, &snapshot) {
                warn!("saving state failed: {e:#}");
            }
            writes.fetch_sub(1, Ordering::AcqRel);
        });
    }

    /// `persist` for `names.json`; call it while holding `world`, so writes follow the changes.
    fn persist_names(&self, w: &World) {
        let snapshot = w.names.clone();
        let generation = self.names_gen.fetch_add(1, Ordering::Relaxed) + 1;
        let (store, writes) = (self.names_store.clone(), self.state_writes.clone());
        let unsaved = self.names_unsaved.clone();
        unsaved.store(false, Ordering::Release);
        writes.fetch_add(1, Ordering::AcqRel);
        tokio::task::spawn_blocking(move || {
            if let Err(e) = store.save_generation(generation, &snapshot) {
                warn!("saving names failed: {e:#}");
                unsaved.store(true, Ordering::Release);
            }
            writes.fetch_sub(1, Ordering::AcqRel);
        });
    }

    /// Hourly: a device online for weeks must not look unused after a crash.
    pub fn refresh_names(&self, now_ms: i64) {
        let mut w = self.world.lock().unwrap();
        let online: Vec<DeviceId> = w.authed().filter_map(|(_, u)| u.device.clone()).collect();
        let changed = online.iter().fold(false, |acc, d| w.names.seen(d, now_ms) | acc);
        if changed || self.names_unsaved.load(Ordering::Acquire) {
            self.persist_names(&w);
        }
    }

    /// Waits (up to [`STATE_FLUSH_WAIT`]) for queued state writes to finish; called at shutdown.
    pub async fn flush_state(&self) {
        if self.names_unsaved.load(Ordering::Acquire) {
            self.persist_names(&self.world.lock().unwrap());
        }
        let deadline = tokio::time::Instant::now() + STATE_FLUSH_WAIT;
        while self.state_writes.load(Ordering::Acquire) != 0 {
            if tokio::time::Instant::now() >= deadline {
                warn!("state write still pending at shutdown");
                return;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }

    /// Registers a new TLS connection; returns its client handle. `preauth` is the connection's
    /// pre-auth slot, released once it authenticates or becomes a probe.
    pub fn register(
        &self,
        peer: SocketAddr,
        cert_hash: String,
        tx: mpsc::Sender<Out>,
        preauth: Option<PreAuthGuard>,
    ) -> Arc<Client> {
        let mut client = Client::new(0, peer, cert_hash, tx, self.epoch);
        *client.preauth.get_mut().unwrap_or_else(PoisonError::into_inner) = preauth;
        let mut w = self.world.lock().unwrap();
        let mut session = w.next_session;
        while session == 0 || w.conns.contains_key(&session) {
            session = session.wrapping_add(1);
        }
        w.next_session = session.wrapping_add(1);
        client.session = session;
        let client = Arc::new(client);
        w.conns.insert(session, Conn { client: client.clone(), phase: Phase::Pending });
        client
    }

    /// Removes a connection (idempotent; only removes the exact handle given).
    pub fn unregister(&self, client: &Arc<Client>, reason: &str) {
        client.abort_ota();
        client.abort_snapshot();
        let mut w = self.world.lock().unwrap();
        let Some(conn) = w.conns.get(&client.session) else { return };
        if !Arc::ptr_eq(&conn.client, client) {
            return;
        }
        let conn = w.conns.remove(&client.session).unwrap();
        self.udp_map.lock().unwrap().retain(|_, c| !Arc::ptr_eq(c, client));
        let offline_name = match conn.phase {
            Phase::Authed(u) => {
                let actions = w.floor.leave(u.channel, client.session, false, Instant::now());
                w.emit_floor(actions);
                let (voice_dropped, resyncs, path_switches) =
                    (client.queue.voice_dropped(), client.resyncs(), client.path_switches());
                {
                    let mut st = self.status.lock().unwrap_or_else(PoisonError::into_inner);
                    st.retired_voice_dropped += client.queue.voice_dropped_delta();
                    st.retired_resyncs += resyncs;
                    st.retired_path_switches += path_switches;
                }
                info!(
                    session = client.session,
                    voice_dropped,
                    resyncs,
                    path_switches,
                    "disconnected: {reason}: {}",
                    u.who()
                );
                if u.device.as_ref().is_some_and(|d| w.names.seen(d, crate::loc_io::now_ms())) {
                    self.persist_names(&w);
                }
                self.forget_speaker(client.session);
                w.broadcast(&frame(
                    MsgType::UserRemove,
                    &mp::UserRemove { session: client.session, ..Default::default() },
                ));
                Some(u.name)
            }
            Phase::Probe => {
                info!(session = client.session, peer = %client.peer, "keepalive probe closed: {reason}");
                None
            }
            Phase::Pending => {
                debug!(session = client.session, peer = %client.peer, "connection closed: {reason}");
                None
            }
        };
        drop(w); // never hold world while waiting for locations; publish takes world itself
        let offline = offline_name.and_then(|name| self.locations().member(&name, 0));
        if let Some(member) = offline {
            self.publish(member);
        }
    }

    /// The periodic `status:` log lines; empty when nobody is authenticated. Every counter is a
    /// delta since the previous call. World is held only to copy numbers out.
    pub fn status_lines(&self) -> Vec<String> {
        struct Row {
            name: String,
            session: u32,
            udp: bool,
            dropped: u64,
        }
        let (rows, resyncs, path_switches, retired_drops) = {
            let w = self.world.lock().unwrap();
            let rows: Vec<Row> = w
                .authed()
                .map(|(c, u)| Row {
                    name: u.name.clone(),
                    session: c.session,
                    udp: c.udp_active.load(Ordering::Relaxed),
                    dropped: c.queue.voice_dropped_delta(),
                })
                .collect();
            let mut st = self.status.lock().unwrap_or_else(PoisonError::into_inner);
            let live_resyncs: u64 = w.authed().map(|(c, _)| c.resyncs()).sum();
            let live_switches: u64 = w.authed().map(|(c, _)| c.path_switches()).sum();
            let (total_resyncs, total_switches) =
                (live_resyncs + st.retired_resyncs, live_switches + st.retired_path_switches);
            let resyncs = total_resyncs.saturating_sub(std::mem::replace(&mut st.reported_resyncs, total_resyncs));
            let path_switches =
                total_switches.saturating_sub(std::mem::replace(&mut st.reported_path_switches, total_switches));
            (rows, resyncs, path_switches, std::mem::take(&mut st.retired_voice_dropped))
        };
        // Taken even when nobody is on, so every interval reports only its own counts.
        #[cfg(feature = "denoise")]
        let d = self.denoise.as_ref().map(|p| p.take_counts()).unwrap_or_default();
        #[cfg(not(feature = "denoise"))]
        let d = DenoiseCounts::default();
        if rows.is_empty() {
            return Vec::new();
        }
        let udp = rows.iter().filter(|r| r.udp).count();
        let dropped: u64 = rows.iter().map(|r| r.dropped).sum::<u64>() + retired_drops;
        let mut lines = vec![format!(
            "status: users={} udp={} tcp={} voice_dropped={} resyncs={} path_switches={} denoise_processed={} denoise_bypassed={} denoise_overload_dropped={} denoise_filled_fec={} denoise_filled_plc={} denoise_gap_blank={}",
            rows.len(),
            udp,
            rows.len() - udp,
            dropped,
            resyncs,
            path_switches,
            d.processed,
            d.bypassed,
            d.overload_dropped,
            d.filled_fec,
            d.filled_plc,
            d.gap_blank
        )];
        lines.extend(
            rows.iter()
                .filter(|r| r.dropped > 0)
                .map(|r| format!("voice drops: name={} session={} dropped={}", r.name, r.session, r.dropped)),
        );
        lines
    }

    pub fn version_frame() -> Bytes {
        frame(
            MsgType::Version,
            &mp::Version {
                version_v1: Some(SERVER_VERSION),
                release: Some(format!("RustPTT-Server {}", env!("CARGO_PKG_VERSION"))),
                os: Some(std::env::consts::OS.into()),
                os_version: Some(String::new()),
                ..Default::default()
            },
        )
    }

    /// Handles one control message from `client`. A pending connection's `Authenticate` is
    /// returned as `Flow::Authenticate` for the caller to await `authenticate` on.
    pub fn handle(&self, client: &Arc<Client>, ty: u16, body: &[u8]) -> Flow {
        client.touch(self.epoch);
        let Some(ty) = MsgType::from_u16(ty) else {
            debug!(session = client.session, ty, "unknown message type ignored");
            return Flow::Continue;
        };
        let phase = {
            let w = self.world.lock().unwrap();
            match w.conns.get(&client.session).map(|c| &c.phase) {
                Some(Phase::Pending) => 0,
                Some(Phase::Probe) => 1,
                Some(Phase::Authed(_)) => 2,
                None => return Flow::Close("removed"),
            }
        };
        match (phase, ty) {
            (0, MsgType::Version) => Flow::Continue,
            (0, MsgType::Authenticate) => match mp::Authenticate::decode(body) {
                Ok(m) => Flow::Authenticate(Box::new(m)),
                Err(_) => Flow::Close("bad Authenticate"),
            },
            (0 | 1, MsgType::Ping) => match mp::Ping::decode(body) {
                Ok(m) if m.rustptt_probe() => self.probe_ping(client, m, phase == 0),
                _ => Flow::Continue, // stock behaviour: pre-auth pings are ignored
            },
            (2, _) => self.handle_authed(client, ty, body),
            _ => Flow::Continue,
        }
    }

    fn probe_ping(&self, client: &Arc<Client>, m: mp::Ping, first: bool) -> Flow {
        if first {
            let mut w = self.world.lock().unwrap();
            let probes: Vec<IpAddr> = w
                .conns
                .values()
                .filter(|c| matches!(c.phase, Phase::Probe))
                .map(|c| c.client.peer.ip())
                .collect();
            let same_ip = probes.iter().filter(|ip| **ip == client.peer.ip()).count();
            if probes.len() >= self.cfg.max_probes || same_ip >= self.cfg.max_probes_per_ip {
                warn!(peer = %client.peer, "keepalive probe rejected (limit)");
                return Flow::Close("probe limit");
            }
            if let Some(c) = w.conns.get_mut(&client.session) {
                c.phase = Phase::Probe;
            }
            client.release_preauth(); // probes are limited by max_probes_per_ip instead
            info!(session = client.session, peer = %client.peer, "keepalive probe connection");
        }
        client.send(frame(
            MsgType::Ping,
            &mp::Ping {
                timestamp: m.timestamp,
                rustptt_probe: Some(true),
                rustptt_timeout_s: Some(self.cfg.timeout.as_secs() as u32),
                ..Default::default()
            },
        ));
        Flow::Continue
    }

    /// Checks a pending connection's login. The password checks run without `world`; the
    /// SuperUser PBKDF2 runs on the blocking pool behind `su_verify`. Failed logins count toward
    /// a per-IP ban; successful ones never do.
    pub async fn authenticate(self: &Arc<Self>, client: &Arc<Client>, m: mp::Authenticate) -> Flow {
        use mp::reject::RejectType;
        let name = m.username().trim().to_string();
        // An empty name is fine: the server gives one.
        if !name.is_empty() && !valid_name(&name) {
            client.send(reject(RejectType::InvalidUsername, "Invalid username"));
            return Flow::Close("invalid username");
        }
        let key = ip_key(client.peer.ip());
        if self.auth_throttle().is_banned(key, Instant::now()) {
            debug!(peer = %client.peer, "auth refused: address banned after failed logins");
            client.send(reject(RejectType::None, &banned_reason(self.cfg.auth_ban)));
            return Flow::Close("auth throttled");
        }
        // Anything that looks like SuperUser is SuperUser: it needs the admin password and is
        // never let in as an ordinary user or under a numbered name.
        let is_su = names::is_superuser(&name);
        let ok = if is_su {
            // Clone the hash under a short world lock; never verify while holding it.
            let hash = self.world.lock().unwrap().state.superuser.clone();
            match hash {
                Some(_) if m.password().trim().is_empty() => false,
                Some(hash) => self.verify_superuser(hash, m.password().to_owned()).await,
                None => false,
            }
        } else {
            self.cfg.server_password.as_ref().is_none_or(|sp| constant_time_eq(m.password().as_bytes(), sp.as_bytes()))
        };
        if !ok {
            if self.auth_throttle().record_failure(key, Instant::now()) {
                warn!(
                    ip = %key,
                    failures = self.cfg.auth_fail_limit,
                    ban_s = self.cfg.auth_ban.as_secs(),
                    "auth: too many failed logins; refusing this address"
                );
            }
            return if is_su {
                client.send(reject(RejectType::WrongUserPw, "Wrong certificate or password for existing user"));
                Flow::Close("wrong SuperUser password")
            } else {
                client.send(reject(RejectType::WrongServerPw, "Invalid server password"));
                Flow::Close("wrong server password")
            };
        }
        // Only now, with the password right, does the device id count.
        let device = DeviceId::parse(m.rustptt_device_id());
        if device.is_none() && !is_su {
            info!(peer = %client.peer, requested = %name, "login refused: no valid device id (old app)");
            client.send(reject(RejectType::WrongVersion, NO_DEVICE_ID_REASON));
            return Flow::Close("no device id");
        }
        self.finish_auth(client, name, is_su, m.rustptt_role(), device)
    }

    /// Verifies the SuperUser password on the blocking pool, one check at a time. The permit
    /// moves into the blocking task, so an abandoned login cannot start a second PBKDF2 early.
    async fn verify_superuser(&self, hash: PasswordHash, password: String) -> bool {
        let Ok(permit) = self.su_verify.clone().acquire_owned().await else { return false };
        tokio::task::spawn_blocking(move || {
            let _permit = permit;
            hash.verify(&password)
        })
        .await
        .unwrap_or(false)
    }

    /// Admits an authenticated connection (synchronous, under `world`).
    fn finish_auth(&self, client: &Arc<Client>, requested: String, is_su: bool, role: u32, device: Option<DeviceId>) -> Flow {
        use mp::reject::RejectType;
        let mut w = self.world.lock().unwrap();
        // The connection may have been dropped (timeout, shutdown) while the password was checked.
        match w.conns.get(&client.session) {
            Some(c) if Arc::ptr_eq(&c.client, client) => {}
            _ => return Flow::Close("removed"),
        }
        client.release_preauth();

        // The same device (or SuperUser) already connected: the newer login wins. That is mostly a
        // ghost left behind by a dead network path (switching Wi-Fi/4G); the kicked client is told
        // why so it stops reconnecting. Another device with the same name is left alone and this
        // one gets a number. SuperUser and ordinary users never replace each other.
        let existing: Vec<(Arc<Client>, UserInfo)> = w
            .authed()
            .filter(|(c, u)| c.session != client.session && u.is_admin() == is_su && (is_su || u.device == device))
            .map(|(c, u)| (c.clone(), u.clone()))
            .collect();
        for (old, u) in &existing {
            info!(old = old.session, new = client.session, peer = %client.peer, "newer login replaces session: {}", u.who());
            w.conns.remove(&old.session);
            let actions = w.floor.leave(u.channel, old.session, false, Instant::now());
            w.emit_floor(actions);
            self.udp_map.lock().unwrap().retain(|_, c| !Arc::ptr_eq(c, old));
            self.forget_speaker(old.session);
            let reason = if is_su { SU_REPLACED_REASON } else { REPLACED_REASON };
            old.send(frame(
                MsgType::UserRemove,
                &mp::UserRemove { session: old.session, reason: Some(reason.into()), ..Default::default() },
            ));
            w.broadcast(&frame(MsgType::UserRemove, &mp::UserRemove { session: old.session, ..Default::default() }));
            old.close();
            old.cancel.cancel();
        }

        if w.authed().count() as u32 >= self.cfg.max_users {
            client.send(reject(RejectType::ServerFull, "Server is full"));
            return Flow::Close("server full");
        }

        let name = match &device {
            Some(device) if !is_su => {
                let online_names: HashSet<String> = w.authed().map(|(_, u)| name_key(&u.name)).collect();
                let online: HashSet<DeviceId> = w.authed().filter_map(|(_, u)| u.device.clone()).collect();
                let now = crate::loc_io::now_ms();
                let (name, changed) = w.names.assign(device, &requested, &online_names, &online, now);
                if changed {
                    self.persist_names(&w);
                }
                if !w.names.has(device) {
                    warn!(%name, "names.json is full of reserved names; this name is not kept after logout");
                }
                name
            }
            _ => SUPERUSER_NAME.to_string(),
        };
        let info = UserInfo {
            name: name.clone(),
            requested,
            device,
            user_id: is_su.then_some(SUPERUSER_ID),
            channel: 0,
            self_mute: false,
            self_deaf: false,
            role,
            subscribed: false,
        };
        let perms = info.perms();
        if let Some(c) = w.conns.get_mut(&client.session) {
            c.phase = Phase::Authed(info.clone());
        }

        // Crypt keys, codec, channel tree, users, then sync.
        {
            let cs = client.crypt.lock().unwrap();
            client.send(frame(
                MsgType::CryptSetup,
                &mp::CryptSetup {
                    key: Some(cs.key.to_vec()),
                    client_nonce: Some(cs.decrypt_iv.to_vec()),
                    server_nonce: Some(cs.encrypt_iv.to_vec()),
                },
            ));
        }
        client.send(frame(
            MsgType::CodecVersion,
            &mp::CodecVersion { alpha: 0x8000_000Bu32 as i32, beta: 0, prefer_alpha: true, opus: Some(true) },
        ));
        for id in w.channels_tree_order() {
            client.send(frame(MsgType::ChannelState, &channel_state(id, &w.channels[&id])));
        }
        for (c, u) in w.authed().filter(|(c, _)| c.session != client.session) {
            client.send(frame(MsgType::UserState, &user_state(c, u)));
        }
        w.broadcast(&frame(MsgType::UserState, &user_state(client, &info)));
        client.send(frame(
            MsgType::ServerSync,
            &mp::ServerSync {
                session: Some(client.session),
                max_bandwidth: Some(self.cfg.bandwidth),
                welcome_text: Some(self.cfg.welcome_text.clone()),
                permissions: Some(u64::from(perms)),
            },
        ));
        // Floor capability: one snapshot right after ServerSync.
        w.send_floor_snapshot(client);
        client.send(frame(
            MsgType::ServerConfig,
            &mp::ServerConfig {
                allow_html: Some(true),
                message_length: Some(MAX_TEXT_LEN as u32),
                image_message_length: Some(0),
                max_users: Some(self.cfg.max_users),
                ..Default::default()
            },
        ));
        let who = info.who();
        info!(session = client.session, peer = %client.peer, admin = is_su, "authenticated: {who}");
        if who.name != who.requested {
            info!(session = client.session, "name given by the server: {who}");
        }
        // Release world before locking locations (a SUBSCRIBE may hold it while cloning the
        // store) and before publish, which takes world itself.
        drop(w);
        // A device that came back under another name is no longer online as the old one.
        for (_, u) in existing.iter().filter(|(_, u)| u.name.to_lowercase() != name.to_lowercase()) {
            let offline = self.locations().member(&u.name, 0);
            if let Some(member) = offline {
                self.publish(member);
            }
        }
        let online = {
            let mut locations = self.locations();
            if !is_su {
                locations.forget_other_device(&who);
            }
            locations.member(&name, client.session)
        };
        if let Some(member) = online {
            self.publish(member);
        }
        Flow::Continue
    }

    fn handle_authed(&self, client: &Arc<Client>, ty: MsgType, body: &[u8]) -> Flow {
        match ty {
            MsgType::Ping => {
                let Ok(m) = mp::Ping::decode(body) else { return Flow::Continue };
                // Ordinary heartbeats (and stock clients) never touch the location store.
                let ack = if m.rustptt_fixes.is_empty() && m.rustptt_health.is_none() {
                    None
                } else {
                    self.ingest_location(client, &m)
                };
                let s = client.crypt.lock().unwrap().stats;
                client.send(frame(
                    MsgType::Ping,
                    &mp::Ping {
                        timestamp: m.timestamp,
                        good: Some(s.good),
                        late: Some(s.late),
                        lost: Some(s.lost),
                        resync: Some(s.resync),
                        rustptt_fix_ack: ack,
                        ..Default::default()
                    },
                ));
            }
            MsgType::UdpTunnel => {
                client.set_udp_active(false);
                self.route_voice(client, body);
            }
            MsgType::CryptSetup => {
                let Ok(m) = mp::CryptSetup::decode(body) else { return Flow::Continue };
                let mut cs = client.crypt.lock().unwrap();
                match m.client_nonce {
                    Some(nonce) => {
                        let resynced = cs.set_decrypt_iv(&nonce);
                        drop(cs); // the crypt lock is on the voice path: never log under it
                        if resynced {
                            client.note_resync(false);
                        }
                    }
                    None => client.send(frame(
                        MsgType::CryptSetup,
                        &mp::CryptSetup { server_nonce: Some(cs.encrypt_iv.to_vec()), ..Default::default() },
                    )),
                }
            }
            MsgType::UserState => {
                if let Ok(m) = mp::UserState::decode(body) {
                    self.user_state(client, m);
                }
            }
            MsgType::ChannelState => {
                if let Ok(m) = mp::ChannelState::decode(body) {
                    self.channel_state(client, m);
                }
            }
            MsgType::ChannelRemove => {
                if let Ok(m) = mp::ChannelRemove::decode(body) {
                    self.channel_remove(client, m.channel_id);
                }
            }
            MsgType::TextMessage => {
                if let Ok(m) = mp::TextMessage::decode(body) {
                    self.text_message(client, m);
                }
            }
            MsgType::RustpttLocation => match mp::RustpttLocation::decode(body) {
                Ok(m) => self.location_request(client, m),
                Err(_) => debug!(session = client.session, "undecodable RustpttLocation ignored"),
            },
            MsgType::RustpttOta => match mp::RustpttOta::decode(body) {
                Ok(m) => self.ota_request(client, m),
                Err(_) => debug!(session = client.session, "undecodable RustpttOta ignored"),
            },
            MsgType::RustpttLog => match mp::RustpttLog::decode(body) {
                Ok(m) => self.log_upload(client, m),
                Err(_) => debug!(session = client.session, "undecodable RustpttLog ignored"),
            },
            MsgType::RustpttFloor => match mp::RustpttFloor::decode(body) {
                Ok(m) => self.floor_message(client, m, false),
                Err(_) => debug!(session = client.session, "undecodable RustpttFloor ignored"),
            },
            MsgType::PermissionQuery => {
                let Ok(m) = mp::PermissionQuery::decode(body) else { return Flow::Continue };
                let w = self.world.lock().unwrap();
                let channel = m.channel_id.unwrap_or(0);
                if let (Some(u), true) = (w.user(client.session), w.channels.contains_key(&channel)) {
                    client.send(frame(
                        MsgType::PermissionQuery,
                        &mp::PermissionQuery { channel_id: Some(channel), permissions: Some(u.perms()), flush: None },
                    ));
                }
            }
            _ => {}
        }
        Flow::Continue
    }

    /// REQUEST and RELEASE, from TCP or (`via_udp`) the UDP copy; every other kind is
    /// server-to-client and ignored. The channel is the one the server has for the client,
    /// whatever `channel_id` says. A copy of a REQUEST already answered gets that answer again,
    /// only on the path the copy came by.
    fn floor_message(&self, client: &Arc<Client>, m: mp::RustpttFloor, via_udp: bool) {
        use mp::rustptt_floor::Kind;
        let mut w = self.world.lock().unwrap();
        let Some(channel) = w.user(client.session).map(|u| u.channel) else { return };
        let now = Instant::now();
        let actions = match m.kind() {
            Kind::Request => match w.floor.request(channel, client.session, m.request_id, now) {
                Requested::Fresh(actions) => actions,
                Requested::Duplicate(answer) => {
                    if let Some(a) = answer {
                        w.resend_answer(client, a, via_udp);
                    }
                    return;
                }
            },
            Kind::Release => w.floor.release_request(channel, client.session, m.request_id, now),
            _ => return,
        };
        w.emit_floor(actions);
    }

    /// Floor timeouts (silence, tot); called every [`FLOOR_TICK`].
    pub fn floor_tick(&self) {
        let mut w = self.world.lock().unwrap();
        let actions = w.floor.tick(Instant::now());
        if !actions.is_empty() {
            w.emit_floor(actions);
        }
    }

    /// `CHECK` and `GET` from radios and phones; everything else (and stock clients) is ignored.
    fn ota_request(&self, client: &Arc<Client>, m: mp::RustpttOta) {
        use mp::rustptt_ota::Kind;
        let kind = m.kind.and_then(|k| Kind::try_from(k).ok()).unwrap_or(Kind::Unspecified);
        if !matches!(kind, Kind::Check | Kind::Get) {
            return;
        }
        let role = self.world.lock().unwrap().user(client.session).map_or(0, |u| u.role);
        if role != 1 && role != 2 {
            debug!(session = client.session, role, ?kind, "RustpttOta from a stock client ignored");
            return;
        }
        let (store, c) = (self.ota.clone(), client.clone());
        if kind == Kind::Check {
            tokio::spawn(ota::answer_check(store, c));
        } else {
            let task = tokio::spawn(ota::answer_get(store, c, m.sha256.unwrap_or_default(), m.offset.unwrap_or(0)));
            client.set_ota_task(task.abort_handle());
        }
    }

    /// Called from the 1 s tick: every 30 s looks at the OTA files (stat only unless they
    /// changed), so a new APK is verified and announced without waiting for a `CHECK`.
    pub fn ota_tick(&self, tick: u64) {
        if !tick.is_multiple_of(30) || self.ota_checking.swap(true, Ordering::AcqRel) {
            return;
        }
        let ota = self.ota.clone();
        let flag = self.ota_checking.clone();
        tokio::spawn(async move {
            ota.current().await;
            flag.store(false, Ordering::Release);
        });
    }

    fn user_state(&self, client: &Arc<Client>, m: mp::UserState) {
        let mut w = self.world.lock().unwrap();
        let actor = client.session;
        let target = m.session.unwrap_or(actor);
        let Some(actor_info) = w.user(actor).cloned() else { return };
        if w.user(target).is_none() {
            return;
        }
        let mut update = mp::UserState { session: Some(target), actor: Some(actor), ..Default::default() };
        let mut changed = false;
        let mut moved_from = None;

        if target == actor {
            let u = w.user_mut(actor).unwrap();
            if let Some(deaf) = m.self_deaf {
                u.self_deaf = deaf;
                if deaf {
                    u.self_mute = true;
                }
                changed = true;
            }
            if let Some(mute) = m.self_mute {
                u.self_mute = mute;
                if !mute {
                    u.self_deaf = false;
                }
                changed = true;
            }
            if changed {
                update.self_mute = Some(u.self_mute);
                update.self_deaf = Some(u.self_deaf);
            }
        }

        if let Some(channel) = m.channel_id {
            let needed = if target == actor { perm::ENTER } else { perm::MOVE };
            if !w.channels.contains_key(&channel) {
                return;
            }
            if actor_info.perms() & needed == 0 {
                client.send(deny(needed, channel, target));
                return;
            }
            let u = w.user_mut(target).unwrap();
            if u.channel != channel {
                moved_from = Some(u.channel);
                u.channel = channel;
                update.channel_id = Some(channel);
                changed = true;
                info!(actor, target, channel, "moved");
            }
        }

        if changed {
            w.broadcast(&frame(MsgType::UserState, &update));
        }
        if let Some(old) = moved_from {
            w.floor_moved(old, target);
        }
    }

    fn channel_state(&self, client: &Arc<Client>, m: mp::ChannelState) {
        use mp::permission_denied::DenyType;
        if m.channel_id.is_some() {
            return; // editing existing channels is not supported by the app
        }
        let mut w = self.world.lock().unwrap();
        let Some(u) = w.user(client.session).cloned() else { return };
        let Some(parent) = m.parent.filter(|p| w.channels.contains_key(p)) else { return };
        if u.perms() & perm::MAKE_CHANNEL == 0 {
            client.send(deny(perm::MAKE_CHANNEL, parent, client.session));
            return;
        }
        let name = m.name().trim().to_string();
        if !valid_name(&name) {
            client.send(deny_kind(DenyType::ChannelName, "Invalid channel name"));
            return;
        }
        if w.channels.values().any(|c| c.parent == Some(parent) && c.name.eq_ignore_ascii_case(&name)) {
            client.send(deny_kind(DenyType::ChannelName, "A channel with this name already exists"));
            return;
        }
        let id = w.channels.keys().max().copied().unwrap_or(0) + 1;
        let ch = Channel { parent: Some(parent), name: name.clone(), position: m.position.unwrap_or(0) };
        let msg = frame(MsgType::ChannelState, &channel_state(id, &ch));
        w.channels.insert(id, ch);
        self.persist(&mut w);
        w.broadcast(&msg);
        info!(actor = client.session, id, parent, name = %name, "channel created");
    }

    fn channel_remove(&self, client: &Arc<Client>, channel: u32) {
        let mut w = self.world.lock().unwrap();
        let Some(u) = w.user(client.session).cloned() else { return };
        let Some(target) = w.channels.get(&channel).cloned() else { return };
        let Some(dest) = target.parent else { return }; // root cannot be removed
        if u.perms() & perm::WRITE == 0 {
            client.send(deny(perm::WRITE, channel, client.session));
            return;
        }
        let doomed = w.subtree(channel);
        let doomed_set: HashSet<u32> = doomed.iter().copied().collect();
        let moved: Vec<(u32, u32)> =
            w.authed().filter(|(_, u)| doomed_set.contains(&u.channel)).map(|(c, u)| (c.session, u.channel)).collect();
        for &(s, _) in &moved {
            w.user_mut(s).unwrap().channel = dest;
            w.broadcast(&frame(
                MsgType::UserState,
                &mp::UserState { session: Some(s), actor: Some(client.session), channel_id: Some(dest), ..Default::default() },
            ));
        }
        for (s, old) in moved {
            w.floor_moved(old, s);
        }
        for id in doomed.iter().rev() {
            w.channels.remove(id);
            w.broadcast(&frame(MsgType::ChannelRemove, &mp::ChannelRemove { channel_id: *id }));
        }
        self.persist(&mut w);
        info!(actor = client.session, channel, removed = doomed.len(), "channel removed");
    }

    fn text_message(&self, client: &Arc<Client>, m: mp::TextMessage) {
        use mp::permission_denied::DenyType;
        if m.session.len() > MAX_TEXT_TARGETS || m.channel_id.len() > MAX_TEXT_TARGETS {
            debug!(
                session = client.session,
                sessions = m.session.len(),
                channels = m.channel_id.len(),
                "TextMessage with too many targets ignored"
            );
            return;
        }
        let w = self.world.lock().unwrap();
        let Some(u) = w.user(client.session) else { return };
        if u.perms() & perm::TEXT_MESSAGE == 0 {
            return;
        }
        if m.message.len() > MAX_TEXT_LEN {
            client.send(deny_kind(DenyType::TextTooLong, "Message too long"));
            return;
        }
        let channels: HashSet<u32> = m.channel_id.iter().copied().collect();
        let sessions: HashSet<u32> = m.session.iter().copied().collect();
        let out = frame(
            MsgType::TextMessage,
            &mp::TextMessage {
                actor: Some(client.session),
                session: m.session.clone(),
                channel_id: m.channel_id.clone(),
                tree_id: vec![],
                message: m.message.clone(),
            },
        );
        for (c, ru) in w.authed() {
            if c.session != client.session && (sessions.contains(&c.session) || channels.contains(&ru.channel)) {
                c.send(out.clone());
            }
        }
    }

    /// Routes one client voice packet (legacy format, already decrypted) to its listeners.
    /// Normal channel talk goes through the floor arbiter: a non-holder's voice is dropped.
    pub fn route_voice(&self, sender: &Arc<Client>, packet: &[u8]) {
        if udp::packet_type(packet) != Some(udp::TYPE_OPUS) {
            return;
        }
        let target = udp::target(packet).unwrap_or(0);
        let terminator = udp::parse_opus(packet).is_some_and(|p| p.terminator);
        let (receivers, floor_actions) = {
            let mut w = self.world.lock().unwrap();
            let Some(u) = w.user(sender.session) else { return };
            if u.self_mute {
                return;
            }
            let channel = u.channel;
            match target {
                udp::TARGET_NORMAL => {
                    let (relay, actions) = w.floor.voice(channel, sender.session, terminator, Instant::now());
                    if !relay {
                        w.emit_floor(actions);
                        return;
                    }
                    let receivers: Vec<Arc<Client>> = w
                        .authed()
                        .filter(|(c, ru)| c.session != sender.session && ru.channel == channel && !ru.self_deaf)
                        .map(|(c, _)| c.clone())
                        .collect();
                    (receivers, actions)
                }
                udp::TARGET_LOOPBACK => (vec![sender.clone()], vec![]),
                _ => return, // whisper/shout targets are not supported
            }
        };
        self.relay_voice(sender, packet, terminator, receivers);
        // IDLE follows the relayed terminator.
        if !floor_actions.is_empty() {
            self.world.lock().unwrap().emit_floor(floor_actions);
        }
    }

    fn relay_voice(&self, sender: &Arc<Client>, packet: &[u8], terminator: bool, receivers: Vec<Arc<Client>>) {
        #[cfg(feature = "denoise")]
        if let Some(pool) = &self.denoise {
            if receivers.is_empty() {
                // Nobody listening: skip the neural work, but end the utterance cleanly.
                if terminator {
                    pool.end_utterance(sender.session);
                }
            } else if udp::parse_opus(packet).is_some() {
                pool.submit(sender.session, packet.to_vec(), terminator, receivers);
            }
            return;
        }
        if receivers.is_empty() {
            return;
        }
        let out = udp::relay(packet, 0, sender.session);
        for r in &receivers {
            self.voice_out.deliver(r, &out, terminator);
        }
    }

    /// Handles one UDP datagram.
    pub fn handle_udp(&self, data: &[u8], from: SocketAddr) {
        // Checked before the world lock: every voice datagram passes here.
        if self.cfg.allow_ping && udp::is_info_ping(data) {
            let users = self.world.lock().unwrap().authed().count() as u32;
            if let Some(reply) = udp::info_ping_reply(data, SERVER_VERSION, users, self.cfg.max_users, self.cfg.bandwidth) {
                let _ = self.udp.try_send_to(&reply, from);
                return;
            }
        }

        let known = self.udp_map.lock().unwrap().get(&from).cloned();
        let (client, plain) = match known {
            Some(c) => {
                let res = c.crypt.lock().unwrap().decrypt(data);
                match res {
                    Ok(p) => (c, p),
                    Err(DecryptError::NeedResync) => {
                        c.note_resync(true);
                        c.send(frame(MsgType::CryptSetup, &mp::CryptSetup::default()));
                        return;
                    }
                    Err(DecryptError::Invalid) => return,
                }
            }
            None => match self.match_unknown_udp(data, from) {
                Some(x) => x,
                None => return,
            },
        };

        client.note_udp_rx();
        client.set_udp_active(true);
        match udp::packet_type(&plain) {
            Some(udp::TYPE_PING) => {
                let enc = client.crypt.lock().unwrap().encrypt(&plain);
                let _ = self.udp.try_send_to(&enc, from);
            }
            Some(udp::TYPE_OPUS) => self.route_voice(&client, &plain),
            Some(udp::TYPE_FLOOR) => match mp::RustpttFloor::decode(&plain[1..]) {
                Ok(m) => self.floor_message(&client, m, true),
                Err(_) => debug!(session = client.session, "undecodable UDP RustpttFloor ignored"),
            },
            _ => {}
        }
    }

    /// A datagram from an address we have not seen: find the authenticated user whose key
    /// decrypts it (same IP first), then remember the address.
    fn match_unknown_udp(&self, data: &[u8], from: SocketAddr) -> Option<(Arc<Client>, Vec<u8>)> {
        let mut candidates: Vec<Arc<Client>> = {
            let w = self.world.lock().unwrap();
            w.authed().map(|(c, _)| c.clone()).collect()
        };
        candidates.sort_by_key(|c| c.peer.ip() != from.ip());
        for c in candidates {
            let res = c.crypt.lock().unwrap().decrypt(data);
            if let Ok(plain) = res {
                let mut map = self.udp_map.lock().unwrap();
                map.retain(|_, x| !Arc::ptr_eq(x, &c));
                map.insert(from, c.clone());
                *c.udp_addr.lock().unwrap() = Some(from);
                info!(session = c.session, %from, "UDP address learned");
                return Some((c, plain));
            }
        }
        None
    }

    /// Disconnects connections past their handshake or inactivity timeout.
    pub fn sweep_timeouts(&self) {
        let w = self.world.lock().unwrap();
        let timeout_ms = self.cfg.timeout.as_millis() as u64;
        for conn in w.conns.values() {
            let c = &conn.client;
            let expired = match conn.phase {
                Phase::Pending => c.connected_at.elapsed() > self.cfg.handshake_timeout,
                Phase::Probe | Phase::Authed(_) => c.idle_ms(self.epoch) > timeout_ms,
            };
            if expired {
                info!(session = c.session, peer = %c.peer, "timeout");
                c.cancel.cancel();
            }
        }
    }

}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn banned_reason_rounds_the_ban_up_to_whole_minutes() {
        let mins = |secs| banned_reason(Duration::from_secs(secs));
        assert_eq!(mins(300), "登入失敗次數過多，請 5 分鐘後再試");
        assert!(mins(301).contains("請 6 分鐘"));
        assert!(mins(1).contains("請 1 分鐘"));
        assert!(banned_reason(Duration::ZERO).contains("請 1 分鐘"));
    }

}
