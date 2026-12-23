//! Which path voice takes, ported unchanged from the Java client (`TransportController`,
//! `UdpTxPath`, `RxUdpPing`). Pure state machines: the caller passes the clock and the facts
//! (connected, UDP running, last UDP datagram age), so every rule is tested without a socket.
//! The link keeps them behind its state lock.

use std::collections::HashMap;

// ---------------------------------------------------------------------------------------------
// TransportController: UDP vs. TCP tunnel, UDP liveness, cellular TCP standby
// ---------------------------------------------------------------------------------------------

pub const MAX_MISSED_UDP_PINGS: u32 = 2;
pub const UDP_RECOVERY_PING_THRESHOLD: u32 = 3;
pub const INITIAL_UDP_CHECK_DELAY_US: u64 = 20_000_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StandbyTransition {
    None,
    SwitchToTcp,
    PromoteToUdp,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IdleTimeoutAction {
    None,
    Reschedule,
    DemoteToTcpStandby,
}

/// Whether voice goes over UDP.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UdpPath {
    /// Voice uses UDP.
    Active,
    /// Voice is tunnelled over TCP (forced, standby, or before UDP came up).
    Tcp,
    /// UDP failed its liveness checks; TCP until enough pongs come back.
    Blocked,
}

impl UdpPath {
    /// UDP stops being used; a blocked path stays blocked.
    fn without_udp(self) -> Self {
        if self == Self::Active {
            Self::Tcp
        } else {
            self
        }
    }

    /// A pong arrived: UDP is no longer considered blocked.
    fn unblocked(self) -> Self {
        if self == Self::Blocked {
            Self::Tcp
        } else {
            self
        }
    }
}

/// Cellular TCP standby and its on-demand voice-UDP promotion.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Standby {
    /// Standby off.
    Off,
    /// Standby on, idle: voice is forced onto TCP.
    Idle,
    /// Standby on, voice promoted to UDP until the idle timeout.
    VoiceUdp,
    /// Standby turned off while not connected and synced, during a voice-UDP promotion: the
    /// promotion flag is only cleared by the next connect/disconnect reset (or by a standby
    /// change while connected), so turning standby back on before that resumes `VoiceUdp`.
    OffVoiceUdp,
}

impl Standby {
    fn of(standby: bool, voice_udp: bool) -> Self {
        match (standby, voice_udp) {
            (true, true) => Self::VoiceUdp,
            (true, false) => Self::Idle,
            (false, true) => Self::OffVoiceUdp,
            (false, false) => Self::Off,
        }
    }

    pub fn standby(self) -> bool {
        matches!(self, Self::Idle | Self::VoiceUdp)
    }

    fn voice_udp(self) -> bool {
        matches!(self, Self::VoiceUdp | Self::OffVoiceUdp)
    }

    fn with_standby(self, on: bool) -> Self {
        Self::of(on, self.voice_udp())
    }

    fn without_voice_udp(self) -> Self {
        Self::of(self.standby(), false)
    }
}

/// The whole transport state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct State {
    pub udp: UdpPath,
    pub standby: Standby,
}

impl std::fmt::Display for State {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let udp = match self.udp {
            UdpPath::Active => "ACTIVE",
            UdpPath::Tcp => "TCP",
            UdpPath::Blocked => "BLOCKED",
        };
        let standby = match self.standby {
            Standby::Off => "OFF",
            Standby::Idle => "IDLE",
            Standby::VoiceUdp => "VOICE_UDP",
            Standby::OffVoiceUdp => "OFF_VOICE_UDP",
        };
        write!(f, "{udp}/{standby}")
    }
}

const INITIAL: State = State {
    udp: UdpPath::Active,
    standby: Standby::Off,
};

/// Single source of truth for voice transport selection (UDP vs. TCP tunnel), sliding-window
/// UDP liveness checks, and cellular TCP-standby on-demand UDP promotion. Forcing TCP is
/// configuration, not state.
#[derive(Debug)]
pub struct TransportController {
    force_tcp: bool,
    state: State,
    awaiting_udp_pong: bool,
    missed_udp_pings: u32,
    good_udp_pings: u32,
    udp_fallback_count: u64,
}

impl Default for TransportController {
    fn default() -> Self {
        Self::new()
    }
}

impl TransportController {
    pub fn new() -> Self {
        Self {
            force_tcp: false,
            state: INITIAL,
            awaiting_udp_pong: false,
            missed_udp_pings: 0,
            good_udp_pings: 0,
            udp_fallback_count: 0,
        }
    }

    pub fn state(&self) -> State {
        self.state
    }

    pub fn is_hard_tcp_only(&self) -> bool {
        self.force_tcp
    }

    pub fn should_force_tcp(&self) -> bool {
        Self::forced(self.force_tcp, self.state)
    }

    fn forced(hard_tcp_only: bool, s: State) -> bool {
        hard_tcp_only || s.standby == Standby::Idle
    }

    pub fn is_using_udp(&self) -> bool {
        self.state.udp == UdpPath::Active
    }

    pub fn is_tcp_standby(&self) -> bool {
        self.state.standby.standby()
    }

    pub fn is_udp_blocked(&self) -> bool {
        self.state.udp == UdpPath::Blocked
    }

    pub fn udp_fallback_count(&self) -> u64 {
        self.udp_fallback_count
    }

    pub fn set_force_tcp(&mut self, force_tcp: bool) {
        self.force_tcp = force_tcp;
    }

    pub fn reset_for_new_connection(&mut self) {
        let s = self.state;
        let standby = s.standby.without_voice_udp();
        let udp = if Self::forced(self.force_tcp, s) {
            UdpPath::Tcp
        } else {
            UdpPath::Active
        };
        self.state = State { udp, standby };
        self.awaiting_udp_pong = false;
        self.missed_udp_pings = 0;
        self.good_udp_pings = 0;
    }

    pub fn reset_for_disconnect(&mut self) {
        let s = self.state;
        self.state = State {
            udp: s.udp.unblocked(),
            standby: s.standby.without_voice_udp(),
        };
        self.awaiting_udp_pong = false;
        self.missed_udp_pings = 0;
        self.good_udp_pings = 0;
    }

    /// Updates cellular TCP standby mode. Returns the transport action the caller must execute.
    pub fn set_tcp_standby(
        &mut self,
        tcp_standby: bool,
        connected_and_synced: bool,
        udp_running: bool,
    ) -> StandbyTransition {
        let mut s = self.state;
        if s.standby.standby() == tcp_standby {
            return StandbyTransition::None;
        }
        s.standby = s.standby.with_standby(tcp_standby);
        if !connected_and_synced {
            self.state = s;
            return StandbyTransition::None;
        }
        s.standby = s.standby.without_voice_udp();
        if tcp_standby {
            s.udp = s.udp.without_udp();
            self.state = s;
            self.awaiting_udp_pong = false;
            self.good_udp_pings = 0;
            return StandbyTransition::SwitchToTcp;
        }
        if !self.is_hard_tcp_only() && s.udp != UdpPath::Blocked && udp_running {
            s.udp = UdpPath::Active;
            self.state = s;
            return StandbyTransition::PromoteToUdp;
        }
        self.state = s;
        StandbyTransition::None
    }

    /// Records TX or RX voice activity. Returns `true` if transport just promoted from cellular
    /// TCP standby to active UDP (the caller sends one UDP ping at once).
    pub fn on_voice_activity(&mut self, connected_and_synced: bool, udp_running: bool) -> bool {
        let s = self.state;
        if !s.standby.standby()
            || self.is_hard_tcp_only()
            || s.udp == UdpPath::Blocked
            || !connected_and_synced
            || !udp_running
        {
            return false;
        }
        if s.standby == Standby::Idle {
            self.state = State {
                udp: UdpPath::Active,
                standby: Standby::VoiceUdp,
            };
            return true;
        }
        false
    }

    /// The cellular voice-UDP idle timer fired.
    pub fn on_voice_udp_idle_timeout(
        &mut self,
        connected_and_synced: bool,
        voice_still_active: bool,
    ) -> IdleTimeoutAction {
        let s = self.state;
        if !connected_and_synced || s.standby != Standby::VoiceUdp {
            return IdleTimeoutAction::None;
        }
        if voice_still_active {
            return IdleTimeoutAction::Reschedule;
        }
        self.state = State {
            udp: s.udp.without_udp(),
            standby: Standby::Idle,
        };
        self.awaiting_udp_pong = false;
        self.good_udp_pings = 0;
        IdleTimeoutAction::DemoteToTcpStandby
    }

    /// The initial 20 s uplink/downlink UDP check, on a TCP pong. Returns the user-facing
    /// warning when it fell back to TCP.
    pub fn evaluate_initial_udp_check(
        &mut self,
        elapsed_us: u64,
        remote_good: u64,
        local_good: u64,
    ) -> Option<&'static str> {
        let s = self.state;
        if Self::forced(self.force_tcp, s)
            || s.standby.standby()
            || s.udp != UdpPath::Active
            || elapsed_us <= INITIAL_UDP_CHECK_DELAY_US
        {
            return None;
        }
        if remote_good > 0 && local_good > 0 {
            return None;
        }
        self.state.udp = UdpPath::Blocked;
        self.udp_fallback_count += 1;
        Some(if remote_good == 0 && local_good == 0 {
            "UDP packets cannot be sent to or received from the server. Switching to TCP mode."
        } else if remote_good == 0 {
            "UDP packets cannot be sent to the server. Switching to TCP mode."
        } else {
            "UDP packets cannot be received from the server. Switching to TCP mode."
        })
    }

    /// On each keepalive tick before sending a UDP ping. Returns `true` if consecutive missed
    /// UDP pongs just triggered the TCP fallback.
    pub fn on_udp_ping_tick_check_fallback(&mut self) -> bool {
        let s = self.state;
        if Self::forced(self.force_tcp, s) {
            return false;
        }
        if self.awaiting_udp_pong {
            self.missed_udp_pings += 1;
            self.good_udp_pings = 0;
            if s.udp == UdpPath::Active && self.missed_udp_pings >= MAX_MISSED_UDP_PINGS {
                self.state.udp = UdpPath::Blocked;
                self.udp_fallback_count += 1;
                return true;
            }
        }
        false
    }

    pub fn mark_udp_ping_sent(&mut self) {
        self.awaiting_udp_pong = true;
    }

    /// An authenticated UDP pong arrived. Returns `true` if UDP recovered from the TCP fallback.
    pub fn on_udp_pong_received(&mut self, udp_running: bool, remote_good: u64) -> bool {
        self.awaiting_udp_pong = false;
        self.missed_udp_pings = 0;
        let mut s = self.state;
        s.udp = s.udp.unblocked();
        self.good_udp_pings += 1;
        if s.udp != UdpPath::Active
            && !Self::forced(self.force_tcp, s)
            && udp_running
            && self.good_udp_pings >= UDP_RECOVERY_PING_THRESHOLD
            && remote_good > 0
        {
            s.udp = UdpPath::Active;
            self.state = s;
            return true;
        }
        self.state = s;
        false
    }

    pub fn on_udp_connection_error(&mut self) {
        self.state.udp = self.state.udp.without_udp();
        self.udp_fallback_count += 1;
    }
}

// ---------------------------------------------------------------------------------------------
// UdpTxPath: the path of each TX voice packet within a spurt
// ---------------------------------------------------------------------------------------------

/// At a press, UDP counts as fresh if a datagram arrived this recently.
pub const FRESH_MS: i64 = 5_000;
/// On UDP, the spurt falls back to the tunnel after this long without a datagram.
pub const STALE_MS: i64 = 2_000;
/// A ping goes out this often while the spurt lasts, on either path.
pub const PING_INTERVAL_MS: i64 = 1_000;

/// What a packet decision changed, for the caller's log.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Switch {
    None,
    /// Moved to UDP: a datagram arrived while on the tunnel.
    ToUdp,
    /// Moved to the tunnel: no datagram for [`STALE_MS`].
    ToTunnel,
}

/// Picks the path of each TX voice packet: UDP only while UDP is proven fresh, else the TCP
/// tunnel.
///
/// - At each press the caller sends a UDP ping at once. The spurt starts on UDP if a UDP
///   datagram (pong or voice) arrived within [`FRESH_MS`]; otherwise on the tunnel.
/// - On the tunnel, the first datagram that arrives after the switch (normally the press ping's
///   pong) moves the spurt to UDP.
/// - During a spurt, a ping goes out every [`PING_INTERVAL_MS`] on either path. On UDP, if no
///   datagram arrived for [`STALE_MS`], the spurt moves back to the tunnel.
///
/// It only narrows UDP down: when [`TransportController`] says TCP, voice goes over TCP.
/// Ages are milliseconds since the last UDP datagram, negative when none arrived.
#[derive(Debug)]
pub struct UdpTxPath {
    udp: bool,
    /// ms at which the path last went to the tunnel.
    tunnel_since_ms: i64,
    spurt: bool,
    last_ping_ms: i64,
    last_switch: Switch,
}

impl Default for UdpTxPath {
    fn default() -> Self {
        Self::new()
    }
}

impl UdpTxPath {
    pub fn new() -> Self {
        Self {
            udp: false,
            tunnel_since_ms: i64::MIN,
            spurt: false,
            last_ping_ms: 0,
            last_switch: Switch::None,
        }
    }

    /// A press: the spurt starts. The caller sends a UDP ping right after. Returns true when
    /// the spurt starts on UDP.
    pub fn on_press(&mut self, now_ms: i64, last_rx_age_ms: i64) -> bool {
        self.spurt = true;
        self.last_ping_ms = now_ms;
        self.udp = (0..=FRESH_MS).contains(&last_rx_age_ms);
        if !self.udp {
            self.tunnel_since_ms = now_ms;
        }
        self.last_switch = Switch::None;
        self.udp
    }

    /// Talking started without a press (voice activation); same as a press.
    pub fn on_talk_start_without_press(&mut self, now_ms: i64, last_rx_age_ms: i64) -> bool {
        if self.spurt {
            return false;
        }
        self.on_press(now_ms, last_rx_age_ms);
        true
    }

    /// The spurt is over: no more pings. The path holds for any trailing packet.
    pub fn on_spurt_end(&mut self) {
        self.spurt = false;
    }

    /// The path for one voice packet: true for UDP, false for the tunnel.
    pub fn use_udp(&mut self, now_ms: i64, last_rx_age_ms: i64) -> bool {
        self.last_switch = Switch::None;
        let known = last_rx_age_ms >= 0;
        if self.udp {
            if !known || last_rx_age_ms > STALE_MS {
                self.udp = false;
                self.tunnel_since_ms = now_ms;
                self.last_switch = Switch::ToTunnel;
            }
        } else if known
            && last_rx_age_ms <= STALE_MS
            && now_ms.saturating_sub(last_rx_age_ms) > self.tunnel_since_ms
        {
            self.udp = true;
            self.last_switch = Switch::ToUdp;
        }
        self.udp
    }

    /// What the last [`Self::use_udp`] call changed.
    pub fn last_switch(&self) -> Switch {
        self.last_switch
    }

    /// True when a ping is due now (during a spurt, on either path); marks it sent.
    pub fn ping_due(&mut self, now_ms: i64) -> bool {
        if !self.spurt || now_ms - self.last_ping_ms < PING_INTERVAL_MS {
            return false;
        }
        self.last_ping_ms = now_ms;
        true
    }

    pub fn in_spurt(&self) -> bool {
        self.spurt
    }

    /// A new connection: nothing is known about the new UDP socket.
    pub fn reset(&mut self) {
        *self = Self::new();
    }
}

// ---------------------------------------------------------------------------------------------
// UdpRefusal: the server's UDP port refused a datagram
// ---------------------------------------------------------------------------------------------

/// How long after the first, second and every later refusal UDP is left alone.
const REFUSED_BACKOFF_MS: [i64; 3] = [1_000, 5_000, 30_000];

/// Backoff after "connection refused" (an ICMP port unreachable) on the UDP socket. A passing
/// fault: the socket and its crypt state stay, voice takes the tunnel, and any datagram from
/// the server ends it. There is no timer: once the backoff is over, the next ping that voice
/// sends anyway tries UDP again, so an idle link sends nothing.
#[derive(Debug, Default)]
pub struct UdpRefusal {
    /// When UDP may be tried again, and the next step of the backoff.
    state: Option<(i64, usize)>,
}

impl UdpRefusal {
    /// A datagram was refused. Returns true for the first one since UDP last worked.
    pub fn on_refused(&mut self, now_ms: i64) -> bool {
        let step = match self.state {
            // Several datagrams of one attempt.
            Some((retry_at, _)) if now_ms < retry_at => return false,
            Some((_, step)) => step,
            None => 0,
        };
        let last = REFUSED_BACKOFF_MS.len() - 1;
        self.state = Some((now_ms + REFUSED_BACKOFF_MS[step], (step + 1).min(last)));
        step == 0
    }

    /// Whether UDP may be used now.
    pub fn may_try(&self, now_ms: i64) -> bool {
        self.state.is_none_or(|(retry_at, _)| now_ms >= retry_at)
    }

    /// UDP works, or the connection is new. Returns true if it had been refused.
    pub fn clear(&mut self) -> bool {
        self.state.take().is_some()
    }
}

// ---------------------------------------------------------------------------------------------
// RxUdpPing: keep pinging UDP while remote voice plays
// ---------------------------------------------------------------------------------------------

pub const RX_PING_INTERVAL_MS: u64 = 1_000;
pub const RX_PING_MAX_TALK_MS: i64 = 70_000;

/// Which remote sessions are talking, so a receiver keeps pinging UDP while their voice plays.
/// The server relays voice to a receiver over UDP only with a datagram from it in the last
/// 5 s; a 1 s ping keeps that proof fresh for the whole spurt. A session talking longer than
/// [`RX_PING_MAX_TALK_MS`] (a stuck talk state) stops counting, so pings never run forever.
#[derive(Debug, Default)]
pub struct RxUdpPing {
    talking_since: HashMap<u32, i64>,
}

impl RxUdpPing {
    /// Records a talk state change; returns whether any session is talking afterwards.
    pub fn on_talk_state(&mut self, session: u32, talking: bool, now_ms: i64) -> bool {
        if talking {
            self.talking_since.entry(session).or_insert(now_ms);
        } else {
            self.talking_since.remove(&session);
        }
        !self.talking_since.is_empty()
    }

    /// Whether a ping is due now: some session talks, for no longer than the cap.
    pub fn active(&mut self, now_ms: i64) -> bool {
        self.talking_since
            .retain(|_, since| now_ms - *since <= RX_PING_MAX_TALK_MS);
        !self.talking_since.is_empty()
    }

    pub fn reset(&mut self) {
        self.talking_since.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn st(udp: UdpPath, standby: Standby) -> State {
        State { udp, standby }
    }

    fn connected() -> TransportController {
        let mut tc = TransportController::new();
        tc.reset_for_new_connection();
        tc
    }

    // --- TransportControllerTest ------------------------------------------------------------

    #[test]
    fn wifi_healthy_udp_never_falls_back_when_both_sides_have_good_packets() {
        let mut tc = connected();
        assert!(tc.is_using_udp());
        assert_eq!(tc.evaluate_initial_udp_check(45_000_000, 5, 5), None);
        assert!(tc.is_using_udp());
        assert!(!tc.is_udp_blocked());
        assert_eq!(tc.udp_fallback_count(), 0);
    }

    #[test]
    fn initial_udp_check_falls_back_when_local_good_is_zero_after_20s() {
        let mut tc = connected();
        assert_eq!(tc.evaluate_initial_udp_check(15_000_000, 2, 0), None);
        assert!(tc.evaluate_initial_udp_check(25_000_000, 2, 0).is_some());
        assert!(!tc.is_using_udp());
        assert!(tc.is_udp_blocked());
        assert_eq!(tc.udp_fallback_count(), 1);
    }

    #[test]
    fn cellular_tcp_standby_promotes_on_voice_and_demotes_on_idle() {
        let mut tc = connected();
        assert_eq!(
            tc.set_tcp_standby(true, true, true),
            StandbyTransition::SwitchToTcp
        );
        assert!(!tc.is_using_udp());
        assert!(tc.should_force_tcp());
        assert!(tc.on_voice_activity(true, true));
        assert!(tc.is_using_udp());
        assert!(!tc.should_force_tcp());
        assert!(!tc.on_voice_activity(true, true));
        assert_eq!(
            tc.on_voice_udp_idle_timeout(true, true),
            IdleTimeoutAction::Reschedule
        );
        assert!(tc.is_using_udp());
        assert_eq!(
            tc.on_voice_udp_idle_timeout(true, false),
            IdleTimeoutAction::DemoteToTcpStandby
        );
        assert!(!tc.is_using_udp());
        assert!(tc.should_force_tcp());
    }

    #[test]
    fn sliding_window_fallback_and_recovery_work_deterministically() {
        let mut tc = connected();
        tc.mark_udp_ping_sent();
        assert!(!tc.on_udp_ping_tick_check_fallback());
        tc.mark_udp_ping_sent();
        assert!(tc.on_udp_ping_tick_check_fallback());
        assert!(!tc.is_using_udp());
        assert!(tc.is_udp_blocked());
        assert!(!tc.on_udp_pong_received(true, 10));
        assert!(!tc.on_udp_pong_received(true, 11));
        assert!(tc.on_udp_pong_received(true, 12));
        assert!(tc.is_using_udp());
        assert!(!tc.is_udp_blocked());
    }

    // --- TransportStateMachineTest (transition table) -----------------------------------------

    #[test]
    fn standby_on_while_connected_forces_tcp_and_off_promotes_udp() {
        let mut tc = connected();
        assert_eq!(tc.state(), st(UdpPath::Active, Standby::Off));
        assert_eq!(
            tc.set_tcp_standby(true, true, true),
            StandbyTransition::SwitchToTcp
        );
        assert_eq!(tc.state(), st(UdpPath::Tcp, Standby::Idle));
        assert_eq!(
            tc.set_tcp_standby(false, true, true),
            StandbyTransition::PromoteToUdp
        );
        assert_eq!(tc.state(), st(UdpPath::Active, Standby::Off));
    }

    #[test]
    fn voice_activity_promotes_idle_standby_and_the_idle_timer_demotes_it() {
        let mut tc = TransportController::new();
        tc.set_tcp_standby(true, true, true);
        assert!(tc.on_voice_activity(true, true));
        assert_eq!(tc.state(), st(UdpPath::Active, Standby::VoiceUdp));
        assert_eq!(
            tc.on_voice_udp_idle_timeout(true, false),
            IdleTimeoutAction::DemoteToTcpStandby
        );
        assert_eq!(tc.state(), st(UdpPath::Tcp, Standby::Idle));
    }

    #[test]
    fn missed_pongs_block_udp_and_pongs_unblock_it() {
        let mut tc = connected();
        tc.mark_udp_ping_sent();
        tc.on_udp_ping_tick_check_fallback();
        tc.mark_udp_ping_sent();
        assert!(tc.on_udp_ping_tick_check_fallback());
        assert_eq!(tc.state().udp, UdpPath::Blocked);
        tc.on_udp_pong_received(false, 1);
        assert_eq!(tc.state().udp, UdpPath::Tcp);
    }

    #[test]
    fn standby_off_while_disconnected_keeps_the_pending_voice_promotion() {
        let mut tc = TransportController::new();
        tc.set_tcp_standby(true, true, true);
        tc.on_voice_activity(true, true);
        tc.set_tcp_standby(false, false, true);
        assert_eq!(tc.state().standby, Standby::OffVoiceUdp);
        tc.set_tcp_standby(true, false, true);
        assert_eq!(tc.state().standby, Standby::VoiceUdp);
        tc.reset_for_disconnect();
        assert_eq!(tc.state().standby, Standby::Idle);
    }

    #[test]
    fn force_tcp_never_uses_udp() {
        let mut tc = TransportController::new();
        tc.set_force_tcp(true);
        tc.reset_for_new_connection();
        assert!(!tc.is_using_udp());
        assert!(tc.should_force_tcp());
        assert!(!tc.on_voice_activity(true, true));
        tc.mark_udp_ping_sent();
        assert!(!tc.on_udp_ping_tick_check_fallback());
        assert!(!tc.on_udp_pong_received(true, 5));
        assert!(!tc.on_udp_pong_received(true, 5));
        assert!(!tc.on_udp_pong_received(true, 5));
        assert!(!tc.is_using_udp());
    }

    // --- UdpTxPathTest ------------------------------------------------------------------------

    const NONE: i64 = -1;

    fn age(now_ms: i64, rx_at_ms: i64) -> i64 {
        now_ms - rx_at_ms
    }

    #[test]
    fn press_starts_on_udp_only_when_a_datagram_arrived_within_five_seconds() {
        let mut p = UdpTxPath::new();
        assert!(p.on_press(10_000, 5_000));
        assert!(!p.on_press(20_000, 5_001));
        assert!(!p.on_press(30_000, NONE));
    }

    #[test]
    fn blocked_udp_sends_the_whole_spurt_over_the_tunnel() {
        let mut p = UdpTxPath::new();
        let press = 100_000;
        let last_rx = press - 40_000;
        assert!(!p.on_press(press, age(press, last_rx)));
        let mut pings = 0;
        let mut t = press + 300;
        while t < press + 4_500 {
            assert!(!p.use_udp(t, age(t, last_rx)), "packet at +{}", t - press);
            if p.ping_due(t) {
                pings += 1;
            }
            t += 20;
        }
        assert_eq!(pings, 4, "one ping a second on the tunnel too");
    }

    #[test]
    fn unblocked_udp_brings_a_tunnel_spurt_back_within_the_same_spurt() {
        let mut p = UdpTxPath::new();
        let press = 100_000;
        let mut last_rx = press - 100;
        let unblock_at = press + 6_000;
        let mut pong_lands = -1;
        assert!(p.on_press(press, age(press, last_rx)));
        let mut went_to_tunnel = false;
        let mut back_on_udp_at = -1;
        let mut t = press + 20;
        while t < press + 10_000 {
            if pong_lands >= 0 && t >= pong_lands {
                last_rx = pong_lands;
                pong_lands = -1;
            }
            if p.ping_due(t) && t >= unblock_at {
                pong_lands = t + 80;
            }
            let udp = p.use_udp(t, age(t, last_rx));
            if !udp {
                went_to_tunnel = true;
            } else if went_to_tunnel && back_on_udp_at < 0 {
                back_on_udp_at = t;
            }
            t += 20;
        }
        assert!(went_to_tunnel);
        assert!(
            back_on_udp_at > unblock_at && back_on_udp_at <= unblock_at + PING_INTERVAL_MS + 100,
            "back on UDP at {back_on_udp_at}"
        );
    }

    #[test]
    fn the_press_pings_pong_moves_a_tunnel_spurt_to_udp() {
        let mut p = UdpTxPath::new();
        let press = 100_000;
        let old_rx = press - 40_000;
        assert!(!p.on_press(press, age(press, old_rx)));
        assert!(!p.use_udp(press + 20, age(press + 20, old_rx)));
        let pong = press + 60;
        assert!(p.use_udp(press + 80, age(press + 80, pong)));
        assert_eq!(p.last_switch(), Switch::ToUdp);
        assert!(p.use_udp(press + 100, age(press + 100, pong)));
        assert_eq!(p.last_switch(), Switch::None);
    }

    #[test]
    fn a_datagram_from_before_the_switch_does_not_count_as_the_pong() {
        let mut p = UdpTxPath::new();
        let press = 100_000;
        let rx = press - 6_000;
        assert!(!p.on_press(press, age(press, rx)));
        assert!(!p.use_udp(press + 500, age(press + 500, rx)));
    }

    #[test]
    fn udp_falls_back_to_the_tunnel_after_two_seconds_without_a_datagram() {
        let mut p = UdpTxPath::new();
        let press = 100_000;
        let rx = press - 100;
        assert!(p.on_press(press, age(press, rx)));
        assert!(p.use_udp(rx + 2_000, 2_000));
        assert!(!p.use_udp(rx + 2_001, 2_001));
        assert_eq!(p.last_switch(), Switch::ToTunnel);
        let late = rx + 2_300;
        assert!(p.use_udp(late + 10, 10));
        assert_eq!(p.last_switch(), Switch::ToUdp);
    }

    #[test]
    fn on_udp_a_ping_goes_out_every_second_of_the_spurt() {
        let mut p = UdpTxPath::new();
        assert!(p.on_press(0, 100));
        assert!(!p.ping_due(999));
        assert!(p.ping_due(1_000));
        assert!(!p.ping_due(1_500));
        assert!(p.ping_due(2_000));
        p.on_spurt_end();
        assert!(!p.ping_due(5_000));
    }

    #[test]
    fn healthy_udp_stays_on_udp_while_pongs_keep_coming() {
        let mut p = UdpTxPath::new();
        let mut last_rx = -50;
        let mut pong_lands = -1;
        assert!(p.on_press(0, 50));
        let mut t = 20;
        while t < 10_000 {
            if pong_lands >= 0 && t >= pong_lands {
                last_rx = pong_lands;
                pong_lands = -1;
            }
            if p.ping_due(t) {
                pong_lands = t + 80;
            }
            assert!(p.use_udp(t, age(t, last_rx)), "packet at {t}");
            t += 20;
        }
    }

    #[test]
    fn unknown_age_on_udp_means_the_tunnel() {
        let mut p = UdpTxPath::new();
        assert!(p.on_press(0, 0));
        assert!(!p.use_udp(20, NONE));
    }

    #[test]
    fn voice_activation_opens_a_spurt_only_without_a_press() {
        let mut p = UdpTxPath::new();
        assert!(p.on_talk_start_without_press(0, NONE));
        assert!(p.in_spurt());
        p.on_spurt_end();
        p.on_press(1_000, 10);
        assert!(!p.on_talk_start_without_press(1_100, 10));
    }

    #[test]
    fn without_a_spurt_only_a_fresh_datagram_picks_udp() {
        let mut p = UdpTxPath::new();
        assert!(!p.use_udp(100_000, 30_000));
        assert!(p.use_udp(100_020, 30));
        p.reset();
        assert!(!p.in_spurt());
        assert!(!p.use_udp(100_040, 2_500));
    }

    // --- RxUdpPingTest ------------------------------------------------------------------------

    #[test]
    fn pings_while_any_remote_session_talks() {
        let mut p = RxUdpPing::default();
        assert!(!p.active(0));
        assert!(p.on_talk_state(5, true, 0));
        assert!(p.on_talk_state(7, true, 100));
        assert!(p.active(1000));
        assert!(p.on_talk_state(5, false, 1500));
        assert!(p.active(2000));
        assert!(!p.on_talk_state(7, false, 2500));
        assert!(!p.active(3000));
    }

    #[test]
    fn a_refused_port_is_retried_after_one_five_then_thirty_seconds() {
        let mut r = UdpRefusal::default();
        assert!(r.may_try(0));
        assert!(r.on_refused(0));
        assert!(!r.on_refused(10), "the same attempt");
        assert!(!r.may_try(999) && r.may_try(1_000));
        assert!(!r.on_refused(1_000), "still down: not news");
        assert!(!r.may_try(5_999) && r.may_try(6_000));
        for start in [6_000, 100_000] {
            r.on_refused(start);
            assert!(!r.may_try(start + 29_999) && r.may_try(start + 30_000));
        }
        assert!(r.clear() && !r.clear());
        assert!(r.may_try(100_001) && r.on_refused(100_001));
        assert!(r.may_try(101_001), "the backoff starts over");
    }

    #[test]
    fn a_repeated_talking_update_keeps_the_first_start_time() {
        let mut p = RxUdpPing::default();
        p.on_talk_state(5, true, 0);
        p.on_talk_state(5, true, 60_000);
        assert!(p.active(RX_PING_MAX_TALK_MS));
        assert!(!p.active(RX_PING_MAX_TALK_MS + 1));
    }

    #[test]
    fn a_stuck_talk_state_stops_the_pings_after_the_cap() {
        let mut p = RxUdpPing::default();
        p.on_talk_state(5, true, 0);
        p.on_talk_state(9, true, 50_000);
        assert!(p.active(RX_PING_MAX_TALK_MS + 1));
        assert!(!p.active(50_000 + RX_PING_MAX_TALK_MS + 1));
    }

    #[test]
    fn reset_forgets_everyone() {
        let mut p = RxUdpPing::default();
        p.on_talk_state(5, true, 0);
        p.reset();
        assert!(!p.active(1));
    }
}
