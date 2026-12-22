//! What Java and Rust must agree on without a compiler to check it: the set of `NativeAudio`
//! natives, and the numbers exchanged over JNI without a type (tone types, talk states, LED
//! states, UDP engine events, the permit tone length). These tests read the Java sources and
//! fail when the two sides drift, so CI catches it before a radio does.

#[cfg(test)]
mod tests {
    use std::collections::{BTreeSet, HashMap};
    use std::path::PathBuf;

    use mumla_audio::rx_mixer;

    use crate::hardware_led::LedState;
    use crate::jni_udp::{EVENT_RESYNC, EVENT_SOCKET_ERROR, EVENT_STOPPED};

    /// `public static final int|long NAME = VALUE;` constants of one humla audio facade.
    fn java_constants(class: &str) -> HashMap<String, i64> {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../libraries/humla/src/main/java/se/lublin/humla/audio")
            .join(format!("{class}.java"));
        let src = std::fs::read_to_string(&path)
            .unwrap_or_else(|e| panic!("cannot read {}: {e}", path.display()));
        let mut out = HashMap::new();
        for line in src.lines() {
            let line = line.trim();
            let Some(rest) = line
                .strip_prefix("public static final int ")
                .or_else(|| line.strip_prefix("public static final long "))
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
                .trim_end_matches('L');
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

    fn check(class: &str, pairs: &[(&str, i64)]) {
        let java = java_constants(class);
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
    fn udp_engine_events_match() {
        check(
            "UdpEngineNative",
            &[
                ("EVENT_RESYNC", EVENT_RESYNC.into()),
                ("EVENT_SOCKET_ERROR", EVENT_SOCKET_ERROR.into()),
                ("EVENT_STOPPED", EVENT_STOPPED.into()),
            ],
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

    #[test]
    fn native_audio_declarations_match_the_exports() {
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let java = std::fs::read_to_string(
            root.join("../../libraries/humla/src/main/java/se/lublin/humla/audio/NativeAudio.java"),
        )
        .expect("NativeAudio.java");
        // `static native <type> nativeFoo(`: the name is the token right before `(`.
        let declared: BTreeSet<String> = java
            .split("static native ")
            .skip(1)
            .filter_map(|decl| {
                let head = decl.split('(').next()?;
                Some(head.split_whitespace().last()?.to_owned())
            })
            .collect();
        let mut exported = BTreeSet::new();
        for entry in std::fs::read_dir(root.join("src")).expect("src dir") {
            let path = entry.expect("dir entry").path();
            if path.extension().is_some_and(|e| e == "rs") {
                let src = std::fs::read_to_string(&path).expect("rust source");
                exported.extend(names_after(
                    &src,
                    "fn Java_se_lublin_humla_audio_NativeAudio_",
                ));
            }
        }
        let missing: Vec<_> = declared.difference(&exported).collect();
        let unused: Vec<_> = exported.difference(&declared).collect();
        assert!(
            missing.is_empty(),
            "declared in Java, not exported: {missing:?}"
        );
        assert!(
            unused.is_empty(),
            "exported, not declared in Java: {unused:?}"
        );
    }
}
