//! Timings one side relies on the other to keep. Each value names the side that enforces it
//! and the side that depends on it.

/// Server: default inactivity timeout. Client: learns the server's real value from probe
/// replies and keeps its heartbeat below [`max_heartbeat_s`] of it.
pub const SERVER_TIMEOUT_DEFAULT_S: u64 = 900;

/// Client: headroom kept below the server timeout so two missed heartbeats still do not trip it.
pub const HEARTBEAT_MARGIN_S: u64 = 30;

/// Longest heartbeat interval the client may learn for a server timeout of `timeout_s`:
/// two of them, plus the margin, still fit inside the timeout.
pub const fn max_heartbeat_s(timeout_s: u64) -> u64 {
    timeout_s.saturating_sub(HEARTBEAT_MARGIN_S) / 2
}

/// Server: longest a granted floor is held before it is revoked. Client: its own
/// transmit time-out timer must end a press before this, so the server never cuts a talker.
pub const FLOOR_MAX_HOLD_MS: u64 = 65_000;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_timeout_lets_the_cellular_heartbeat_reach_435s() {
        assert_eq!(max_heartbeat_s(SERVER_TIMEOUT_DEFAULT_S), 435);
        assert_eq!(max_heartbeat_s(10), 0);
    }
}
