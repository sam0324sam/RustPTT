//! What Java and Rust must agree on without a compiler to check it: the set of `NativeAudio`
//! natives, and the numbers exchanged over JNI without a type (tone types, talk states, LED
//! states, UDP engine events, the permit tone length), and the wire numbers and timings the
//! Java side shares with the server through `rustptt-wire` (TCP message ids, UDP types,
//! heartbeat margin, floor hold limit). These tests read the Java sources and fail when the
//! sides drift, so CI catches it before a radio does.

#[cfg(test)]
mod tests {
    use std::collections::{BTreeSet, HashMap};
    use std::path::PathBuf;

    use mumla_audio::{replay, rx_mixer};
    use rustptt_wire::{tcp, timing, udp};

    use crate::hardware_led::LedState;
    use crate::jni_link::METRICS_LEN;
    use crate::jni_realtime;

    const HUMLA: &str = "humla/src/main/java/se/lublin/humla";
    const APP: &str = "app/src/main/java/se/lublin/mumla";

    /// Source of `<dir>/<class>.java`, `dir` relative to `client/`.
    fn java_source(dir: &str, class: &str) -> String {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../..")
            .join(dir)
            .join(format!("{class}.java"));
        std::fs::read_to_string(&path)
            .unwrap_or_else(|e| panic!("cannot read {}: {e}", path.display()))
    }

    /// `[public|private|protected] static final int|long NAME = VALUE;` constants of one class.
    fn java_constants_in(dir: &str, class: &str) -> HashMap<String, i64> {
        let src = java_source(dir, class);
        let mut out = HashMap::new();
        for line in src.lines() {
            let line = line.split("//").next().unwrap_or_default().trim();
            let line = ["public ", "private ", "protected "]
                .iter()
                .find_map(|m| line.strip_prefix(m))
                .unwrap_or(line);
            let Some(rest) = line
                .strip_prefix("static final int ")
                .or_else(|| line.strip_prefix("static final long "))
            else {
                continue;
            };
            let Some((name, value)) = rest.split_once('=') else {
                continue;
            };
            let value = value
                .trim()
                .trim_end_matches(';')
                .trim()
                .trim_end_matches('L')
                .replace('_', "");
            let value = value.as_str();
            let parsed = match value.strip_prefix("0x") {
                Some(hex) => i64::from_str_radix(hex, 16),
                None => value.parse(),
            };
            if let Ok(v) = parsed {
                out.insert(name.trim().to_owned(), v);
            }
        }
        out
    }

    /// One constant, panicking with the class name when it is missing or not a literal.
    fn java_constant(dir: &str, class: &str, name: &str) -> i64 {
        *java_constants_in(dir, class)
            .get(name)
            .unwrap_or_else(|| panic!("{class}.{name} is not a literal int/long constant"))
    }

    fn check(class: &str, pairs: &[(&str, i64)]) {
        let java = java_constants_in(&format!("{HUMLA}/audio"), class);
        for (name, rust) in pairs {
            assert_eq!(
                java.get(*name),
                Some(rust),
                "{class}.{name} does not match the Rust value {rust}"
            );
        }
    }

    #[test]
    fn rx_engine_constants_match() {
        check(
            "RxEngineNative",
            &[
                ("RX_LOCAL_TONE_STOP", rx_mixer::LOCAL_TONE_STOP.into()),
                ("RX_LOCAL_TONE_START", rx_mixer::LOCAL_TONE_START.into()),
                ("RX_LOCAL_TONE_END", rx_mixer::LOCAL_TONE_END.into()),
                ("RX_LOCAL_TONE_BUSY", rx_mixer::LOCAL_TONE_BUSY.into()),
                ("RX_LOCAL_TONE_LOCK", rx_mixer::LOCAL_TONE_LOCK.into()),
                (
                    "RX_LOCAL_TONE_UNLOCK_ACK",
                    rx_mixer::LOCAL_TONE_UNLOCK_ACK.into(),
                ),
                (
                    "RX_LOCAL_TONE_TOT_WARNING",
                    rx_mixer::LOCAL_TONE_TOT_WARNING.into(),
                ),
                (
                    "RX_LOCAL_TONE_SERVER_DOWN",
                    rx_mixer::LOCAL_TONE_SERVER_DOWN.into(),
                ),
                ("TALK_STATE_TALKING", rx_mixer::TALK_STATE_TALKING.into()),
                ("TALK_STATE_SHOUTING", rx_mixer::TALK_STATE_SHOUTING.into()),
                (
                    "TALK_STATE_WHISPERING",
                    rx_mixer::TALK_STATE_WHISPERING.into(),
                ),
                ("TALK_STATE_PASSIVE", rx_mixer::TALK_STATE_PASSIVE.into()),
                (
                    "TALK_EVENT_PERMIT_TONE_END",
                    rx_mixer::TALK_EVENT_PERMIT_TONE_END.into(),
                ),
                (
                    "PERMIT_TONE_DURATION_MS",
                    i64::try_from(rx_mixer::PERMIT_TONE_DURATION_MS).unwrap(),
                ),
                ("REPLAY_NOTHING", jni_realtime::REPLAY_NOTHING),
                ("REPLAY_LIVE", jni_realtime::REPLAY_LIVE),
                ("REPLAY_DONE", jni_realtime::REPLAY_DONE.into()),
                (
                    "REPLAY_INTERRUPTED",
                    jni_realtime::REPLAY_INTERRUPTED.into(),
                ),
                (
                    "REPLAY_MAX_SAMPLES",
                    i64::try_from(replay::MAX_REPLAY_SAMPLES).unwrap(),
                ),
            ],
        );
    }

    #[test]
    fn hardware_led_constants_match() {
        check(
            "HardwareLedNative",
            &[
                ("LED_OFF", LedState::Off as i64),
                ("LED_IDLE_CONNECTED", LedState::IdleConnected as i64),
                ("LED_DISCONNECTED", LedState::Disconnected as i64),
                ("LED_TX_TALKING", LedState::TxTalking as i64),
                ("LED_RX_RECEIVING", LedState::RxReceiving as i64),
                ("LED_LOW_BATTERY_IDLE", LedState::LowBatteryIdle as i64),
                ("LED_BUSY_ERROR", LedState::BusyError as i64),
            ],
        );
    }

    #[test]
    fn tcp_message_ids_match_the_wire_crate() {
        let src: String = java_source(&format!("{HUMLA}/net"), "HumlaTCPMessageType")
            .lines()
            .map(|l| l.split("//").next().unwrap_or_default())
            .collect::<Vec<_>>()
            .join("\n");
        for (name, id) in [
            ("RustpttLocation", tcp::RUSTPTT_LOCATION),
            ("RustpttOta", tcp::RUSTPTT_OTA),
            ("RustpttLog", tcp::RUSTPTT_LOG),
            ("RustpttFloor", tcp::RUSTPTT_FLOOR),
        ] {
            assert!(
                src.contains(&format!("{name}({id})")),
                "HumlaTCPMessageType.{name} is not wire id {id}"
            );
        }
    }

    #[test]
    fn udp_types_match_the_wire_crate() {
        // HumlaUDPMessageType is indexed by ordinal (the 3-bit header type).
        let src = java_source(&format!("{HUMLA}/net"), "HumlaUDPMessageType");
        let body = src
            .split_once("enum HumlaUDPMessageType {")
            .and_then(|(_, b)| b.split_once('}'))
            .map(|(b, _)| b)
            .expect("enum body");
        let names: Vec<&str> = body
            .split([',', ';'])
            .map(str::trim)
            .filter(|n| !n.is_empty())
            .collect();
        let ordinal = |n: &str| names.iter().position(|x| *x == n).expect(n);
        assert_eq!(ordinal("UDPPing"), usize::from(udp::TYPE_PING));
        assert_eq!(ordinal("UDPVoiceOpus"), usize::from(udp::TYPE_OPUS));
    }

    #[test]
    fn heartbeat_margin_matches_the_wire_crate() {
        let margin = java_constant(
            &format!("{HUMLA}/net"),
            "KeepaliveLearner",
            "SERVER_MARGIN_S",
        );
        assert_eq!(margin, i64::try_from(timing::HEARTBEAT_MARGIN_S).unwrap());
    }

    #[test]
    fn client_talk_timers_fit_the_server_floor_hold() {
        let hold = i64::try_from(timing::FLOOR_MAX_HOLD_MS).unwrap();
        // The radio's own TOT must end a press before the server revokes the floor.
        let tot = java_constant(&format!("{APP}/service"), "PttController", "TOT_TIMEOUT_MS");
        assert!(
            tot < hold,
            "TOT_TIMEOUT_MS {tot} must be below the server hold {hold}"
        );
        // The mic warm window outlives any spurt the server can let through.
        let warm = java_constant(
            &format!("{HUMLA}/audio"),
            "MicWarmWindow",
            "MAX_REMOTE_SPURT_HOLD_MS",
        );
        assert!(
            warm > hold,
            "MAX_REMOTE_SPURT_HOLD_MS {warm} must exceed the server hold {hold}"
        );
    }

    #[test]
    fn led_from_i32_round_trips() {
        for raw in 0..=6 {
            let state = LedState::from_i32(raw).expect("valid LED state");
            assert_eq!(state as i32, raw);
        }
        assert!(LedState::from_i32(7).is_none());
    }

    /// Method names after `prefix` in `src`, up to the next non-identifier character.
    fn names_after(src: &str, prefix: &str) -> BTreeSet<String> {
        src.match_indices(prefix)
            .map(|(i, _)| {
                src[i + prefix.len()..]
                    .chars()
                    .take_while(|c| c.is_ascii_alphanumeric() || *c == '_')
                    .collect::<String>()
            })
            .filter(|n| !n.is_empty())
            .collect()
    }

    /// `static native` method names declared in `client/<dir>/<class>.java`.
    fn java_natives(dir: &str, class: &str) -> BTreeSet<String> {
        // `static native <type> foo(`: the name is the token right before `(`.
        java_source(dir, class)
            .split("static native ")
            .skip(1)
            .filter_map(|decl| {
                let head = decl.split('(').next()?;
                Some(head.split_whitespace().last()?.to_owned())
            })
            .collect()
    }

    /// Names exported from this crate's sources as `fn <prefix><name>`.
    fn rust_exports(prefix: &str) -> BTreeSet<String> {
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let mut exported = BTreeSet::new();
        for entry in std::fs::read_dir(root.join("src")).expect("src dir") {
            let path = entry.expect("dir entry").path();
            if path.extension().is_some_and(|e| e == "rs") {
                let src = std::fs::read_to_string(&path).expect("rust source");
                exported.extend(names_after(&src, &format!("fn {prefix}")));
            }
        }
        exported
    }

    fn assert_natives_match(dir: &str, class: &str, prefix: &str) {
        let declared = java_natives(dir, class);
        let exported = rust_exports(prefix);
        let missing: Vec<_> = declared.difference(&exported).collect();
        let unused: Vec<_> = exported.difference(&declared).collect();
        assert!(
            missing.is_empty(),
            "{class}: declared in Java, not exported: {missing:?}"
        );
        assert!(
            unused.is_empty(),
            "{class}: exported, not declared in Java: {unused:?}"
        );
    }

    #[test]
    fn native_audio_declarations_match_the_exports() {
        assert_natives_match(
            &format!("{HUMLA}/audio"),
            "NativeAudio",
            "Java_se_lublin_humla_audio_NativeAudio_",
        );
    }

    #[test]
    fn link_native_declarations_match_the_exports() {
        assert_natives_match(
            &format!("{HUMLA}/net"),
            "LinkNative",
            "Java_se_lublin_humla_net_LinkNative_",
        );
        assert_natives_match(
            &format!("{HUMLA}/net"),
            "ProbeNative",
            "Java_se_lublin_humla_net_ProbeNative_",
        );
    }

    #[test]
    fn link_metrics_layout_matches() {
        // LinkNative declares every index in one `static final int A = 0, B = 1, ...;`.
        let src = java_source(&format!("{HUMLA}/net"), "LinkNative");
        let decl = src
            .split_once("static final int M_")
            .and_then(|(_, rest)| rest.split_once(';'))
            .map(|(d, _)| format!("M_{d}"))
            .expect("metrics declaration");
        let consts: HashMap<&str, i64> = decl
            .split(',')
            .filter_map(|kv| {
                let (k, v) = kv.split_once('=')?;
                Some((k.trim(), v.trim().parse().ok()?))
            })
            .collect();
        assert_eq!(consts["METRICS_LEN"], i64::try_from(METRICS_LEN).unwrap());
        let mut indices: Vec<i64> = consts
            .iter()
            .filter(|(k, _)| k.starts_with("M_"))
            .map(|(_, v)| *v)
            .collect();
        indices.sort_unstable();
        let expected: Vec<i64> = (0..i64::try_from(METRICS_LEN).unwrap()).collect();
        assert_eq!(indices, expected, "M_* must cover 0..METRICS_LEN once each");
    }
}
