//! Hardware status LED controller for PoC walkie-talkies (e.g. Anysecu G393 / `soc:gpio-leds`).
//!
//! Follows international two-way radio (DMR / LMR / PoC) LED conventions:
//! - `0` (`OFF`): Both LEDs off
//! - `1` (`IDLE_CONNECTED`): Short green heartbeat blink (200 ms on / 4500 ms off)
//! - `2` (`DISCONNECTED`): Slow red alert blink (300 ms on / 1500 ms off)
//! - `3` (`TX_TALKING`): Solid red
//! - `4` (`RX_RECEIVING`): Solid green
//! - `5` (`LOW_BATTERY_IDLE`): Short amber (red + green) heartbeat blink (200 ms on / 3500 ms off)
//! - `6` (`BUSY_ERROR`): Fast red flash (100 ms on / 100 ms off)
//! - `7` (`TX_NOTICE`): Slower red flash (300 ms on / 300 ms off): not heard yet, or soon cut off
//!
//! On standard Android phones without writable `/sys/class/leds/{red,green}` nodes,
//! availability is cached as `false` on first probe and subsequent calls are zero-cost no-ops.

use std::fs;
use std::path::Path;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicI32, Ordering};

const DEFAULT_LED_BASE: &str = "/sys/class/leds";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum LedState {
    Off = 0,
    IdleConnected = 1,
    Disconnected = 2,
    TxTalking = 3,
    RxReceiving = 4,
    LowBatteryIdle = 5,
    BusyError = 6,
    TxNotice = 7,
}

impl LedState {
    pub fn from_i32(raw: i32) -> Option<Self> {
        match raw {
            0 => Some(Self::Off),
            1 => Some(Self::IdleConnected),
            2 => Some(Self::Disconnected),
            3 => Some(Self::TxTalking),
            4 => Some(Self::RxReceiving),
            5 => Some(Self::LowBatteryIdle),
            6 => Some(Self::BusyError),
            7 => Some(Self::TxNotice),
            _ => None,
        }
    }
}

static LED_AVAILABLE: OnceLock<bool> = OnceLock::new();
static LAST_STATE: AtomicI32 = AtomicI32::new(-1);

fn probe_leds(base: &Path) -> bool {
    let red_b = base.join("red").join("brightness");
    let green_b = base.join("green").join("brightness");
    if !red_b.exists() || !green_b.exists() {
        return false;
    }
    fs::OpenOptions::new().write(true).open(&red_b).is_ok()
        && fs::OpenOptions::new().write(true).open(&green_b).is_ok()
}

fn is_available() -> bool {
    *LED_AVAILABLE.get_or_init(|| probe_leds(Path::new(DEFAULT_LED_BASE)))
}

fn write_node(dir: &Path, name: &str, value: &str) -> bool {
    fs::write(dir.join(name), value).is_ok()
}

fn set_channel_off(dir: &Path) -> bool {
    let _ = write_node(dir, "blink", "0");
    write_node(dir, "brightness", "0")
}

fn set_channel_solid(dir: &Path) -> bool {
    let _ = write_node(dir, "blink", "0");
    write_node(dir, "brightness", "255")
}

fn set_channel_blink(dir: &Path, on_ms: u32, off_ms: u32) -> bool {
    let _ = write_node(dir, "blink", "0");
    let _ = write_node(dir, "brightness", "0");
    let ok_on = write_node(dir, "blink_onms", &on_ms.to_string());
    let ok_off = write_node(dir, "blink_offms", &off_ms.to_string());
    let ok_blink = write_node(dir, "blink", "255");
    ok_on && ok_off && ok_blink
}

/// Applies `state` to `<base>/red` and `<base>/green`.
pub fn apply_state_in_dir(base: &Path, state: LedState) -> bool {
    let red = base.join("red");
    let green = base.join("green");
    match state {
        LedState::Off => set_channel_off(&red) & set_channel_off(&green),
        LedState::IdleConnected => set_channel_off(&red) & set_channel_blink(&green, 200, 4500),
        LedState::Disconnected => set_channel_off(&green) & set_channel_blink(&red, 300, 1500),
        LedState::TxTalking => set_channel_off(&green) & set_channel_solid(&red),
        LedState::RxReceiving => set_channel_off(&red) & set_channel_solid(&green),
        LedState::LowBatteryIdle => {
            set_channel_blink(&red, 200, 3500) & set_channel_blink(&green, 200, 3500)
        }
        LedState::BusyError => set_channel_off(&green) & set_channel_blink(&red, 100, 100),
        LedState::TxNotice => set_channel_off(&green) & set_channel_blink(&red, 300, 300),
    }
}

/// Sets the hardware LED state on `/sys/class/leds/{red,green}`.
/// Returns `true` if supported hardware was updated (or already in that state).
pub fn set_state(raw_state: i32, force: bool) -> bool {
    let Some(state) = LedState::from_i32(raw_state) else {
        return false;
    };
    if !is_available() {
        return false;
    }
    if !force && LAST_STATE.load(Ordering::Relaxed) == raw_state {
        return true;
    }
    let ok = apply_state_in_dir(Path::new(DEFAULT_LED_BASE), state);
    if ok {
        LAST_STATE.store(raw_state, Ordering::Relaxed);
    }
    ok
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn make_temp_led_dir() -> std::path::PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("mumla_led_test_{nanos}"));
        for color in ["red", "green"] {
            let cdir = dir.join(color);
            fs::create_dir_all(&cdir).unwrap();
            for f in ["brightness", "blink", "blink_onms", "blink_offms"] {
                fs::write(cdir.join(f), "0").unwrap();
            }
        }
        dir
    }

    #[test]
    fn applies_all_international_led_states_cleanly() {
        let dir = make_temp_led_dir();
        let read = |c: &str, f: &str| fs::read_to_string(dir.join(c).join(f)).unwrap();

        assert!(apply_state_in_dir(&dir, LedState::TxTalking));
        assert_eq!(read("red", "brightness"), "255");
        assert_eq!(read("red", "blink"), "0");
        assert_eq!(read("green", "brightness"), "0");

        assert!(apply_state_in_dir(&dir, LedState::RxReceiving));
        assert_eq!(read("green", "brightness"), "255");
        assert_eq!(read("red", "brightness"), "0");

        assert!(apply_state_in_dir(&dir, LedState::IdleConnected));
        assert_eq!(read("green", "blink"), "255");
        assert_eq!(read("green", "blink_onms"), "200");
        assert_eq!(read("green", "blink_offms"), "4500");
        assert_eq!(read("red", "brightness"), "0");

        assert!(apply_state_in_dir(&dir, LedState::Disconnected));
        assert_eq!(read("red", "blink"), "255");
        assert_eq!(read("red", "blink_onms"), "300");
        assert_eq!(read("red", "blink_offms"), "1500");
        assert_eq!(read("green", "blink"), "0");

        assert!(apply_state_in_dir(&dir, LedState::LowBatteryIdle));
        assert_eq!(read("red", "blink"), "255");
        assert_eq!(read("green", "blink"), "255");
        assert_eq!(read("red", "blink_offms"), "3500");

        assert!(apply_state_in_dir(&dir, LedState::BusyError));
        assert_eq!(read("red", "blink"), "255");
        assert_eq!(read("red", "blink_onms"), "100");
        assert_eq!(read("red", "blink_offms"), "100");
        assert_eq!(read("green", "brightness"), "0");

        assert!(apply_state_in_dir(&dir, LedState::TxNotice));
        assert_eq!(read("red", "blink"), "255");
        assert_eq!(read("red", "blink_onms"), "300");
        assert_eq!(read("red", "blink_offms"), "300");
        assert_eq!(read("green", "brightness"), "0");

        assert!(apply_state_in_dir(&dir, LedState::Off));
        assert_eq!(read("red", "brightness"), "0");
        assert_eq!(read("green", "brightness"), "0");

        let _ = fs::remove_dir_all(&dir);
    }
}
