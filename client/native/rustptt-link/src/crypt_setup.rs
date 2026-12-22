//! Mumble CryptSetup handling, ported from the Java `CryptSession`: the key and nonces from the
//! server, the server-nonce resync, and the client-nonce reply. The cipher itself runs only in
//! the UDP engine, which owns the live nonces once it has keys; this keeps the copy that a
//! connection without UDP (TCP only) still needs for the reply, and the resync count reported
//! in Ping.
//!
//! The UDP engine is started at most once per TCP connection (the old `UdpStartGuard`): once
//! it encrypts, the copy here has a stale TX IV, and reusing it under the same key would be
//! OCB2 nonce reuse.

const BLOCK: usize = 16;

/// The engine side of the crypt state (the UDP engine; a fake in tests).
pub(crate) trait CryptEngine {
    fn set_keys(&self, key: &[u8; BLOCK], enc_iv: &[u8; BLOCK], dec_iv: &[u8; BLOCK]);
    /// False when the engine has no keys yet.
    fn set_decrypt_iv(&self, dec_iv: &[u8; BLOCK]) -> bool;
    fn encrypt_iv(&self) -> Option<[u8; BLOCK]>;
}

impl CryptEngine for crate::udp::UdpEngine {
    fn set_keys(&self, key: &[u8; BLOCK], enc_iv: &[u8; BLOCK], dec_iv: &[u8; BLOCK]) {
        crate::udp::UdpEngine::set_keys(self, key, enc_iv, dec_iv);
    }

    fn set_decrypt_iv(&self, dec_iv: &[u8; BLOCK]) -> bool {
        crate::udp::UdpEngine::set_decrypt_iv(self, dec_iv)
    }

    fn encrypt_iv(&self) -> Option<[u8; BLOCK]> {
        crate::udp::UdpEngine::encrypt_iv(self)
    }
}

/// What applying a CryptSetup did, for the log and the reply.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum CryptSetupResult {
    /// Keys installed (or a message with a wrong-size field, ignored).
    Keys,
    /// Server nonce resync; the label says where it went.
    Resync(&'static str),
    /// The client nonce to send back in a CryptSetup.
    Reply([u8; BLOCK], &'static str),
}

#[derive(Debug, Default)]
pub(crate) struct CryptSetupState {
    valid: bool,
    key: [u8; BLOCK],
    enc_iv: [u8; BLOCK],
    dec_iv: [u8; BLOCK],
    resync: u32,
}

fn block(v: &[u8]) -> Option<[u8; BLOCK]> {
    v.try_into().ok()
}

impl CryptSetupState {
    pub(crate) fn is_valid(&self) -> bool {
        self.valid
    }

    pub(crate) fn resync_count(&self) -> u32 {
        self.resync
    }

    /// Pushes the key and both IVs into a newly started engine.
    pub(crate) fn sync_to(&self, engine: &dyn CryptEngine) {
        if self.valid {
            engine.set_keys(&self.key, &self.enc_iv, &self.dec_iv);
        }
    }

    /// Applies one CryptSetup. `engine` is the running UDP engine, if any.
    pub(crate) fn apply(
        &mut self,
        engine: Option<&dyn CryptEngine>,
        key: Option<&[u8]>,
        client_nonce: Option<&[u8]>,
        server_nonce: Option<&[u8]>,
    ) -> CryptSetupResult {
        if let (Some(k), Some(c), Some(s)) = (key, client_nonce, server_nonce) {
            if let (Some(k), Some(c), Some(s)) = (block(k), block(c), block(s)) {
                self.key = k;
                self.enc_iv = c;
                self.dec_iv = s;
                self.valid = true;
                if let Some(e) = engine {
                    self.sync_to(e);
                }
            }
            return CryptSetupResult::Keys;
        }
        if let Some(s) = server_nonce {
            let Some(s) = block(s) else {
                return CryptSetupResult::Resync("ignored");
            };
            // The copy here stays current for the resync count and a later full sync.
            self.dec_iv = s;
            self.resync = self.resync.wrapping_add(1);
            return CryptSetupResult::Resync(match engine {
                None => "server nonce resync: java",
                Some(e) if e.set_decrypt_iv(&s) => "server nonce resync: native",
                Some(e) => {
                    // The engine has no keys yet: the IVs here are the right values to push.
                    self.sync_to(e);
                    "server nonce resync: full-sync fallback"
                }
            });
        }
        match engine.and_then(CryptEngine::encrypt_iv) {
            Some(iv) => CryptSetupResult::Reply(iv, "client nonce reply: native"),
            None => CryptSetupResult::Reply(self.enc_iv, "client nonce reply: java"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;

    type Keys = ([u8; 16], [u8; 16], [u8; 16]);

    #[derive(Default)]
    struct Fake {
        keys: RefCell<Option<Keys>>,
        dec_ivs: RefCell<Vec<[u8; 16]>>,
        reject_dec_iv: bool,
        tx_iv: Option<[u8; 16]>,
    }

    impl CryptEngine for Fake {
        fn set_keys(&self, key: &[u8; 16], enc_iv: &[u8; 16], dec_iv: &[u8; 16]) {
            *self.keys.borrow_mut() = Some((*key, *enc_iv, *dec_iv));
        }
        fn set_decrypt_iv(&self, dec_iv: &[u8; 16]) -> bool {
            if self.reject_dec_iv {
                return false;
            }
            self.dec_ivs.borrow_mut().push(*dec_iv);
            true
        }
        fn encrypt_iv(&self) -> Option<[u8; 16]> {
            self.tx_iv
        }
    }

    const K: [u8; 16] = [1; 16];
    const C: [u8; 16] = [2; 16];
    const S: [u8; 16] = [3; 16];

    #[test]
    fn full_setup_syncs_the_running_engine() {
        let e = Fake::default();
        let mut st = CryptSetupState::default();
        assert_eq!(
            st.apply(Some(&e), Some(&K), Some(&C), Some(&S)),
            CryptSetupResult::Keys
        );
        assert!(st.is_valid());
        assert_eq!(*e.keys.borrow(), Some((K, C, S)));
    }

    #[test]
    fn server_nonce_only_updates_only_the_engine_decrypt_iv() {
        let e = Fake::default();
        let mut st = CryptSetupState::default();
        st.apply(Some(&e), Some(&K), Some(&C), Some(&S));
        *e.keys.borrow_mut() = None;
        let n = [9; 16];
        assert_eq!(
            st.apply(Some(&e), None, None, Some(&n)),
            CryptSetupResult::Resync("server nonce resync: native")
        );
        assert_eq!(*e.dec_ivs.borrow(), vec![n]);
        assert_eq!(*e.keys.borrow(), None, "no full sync");
        assert_eq!(st.resync_count(), 1);
    }

    #[test]
    fn server_nonce_only_falls_back_to_full_sync_when_the_engine_rejects() {
        let e = Fake {
            reject_dec_iv: true,
            ..Default::default()
        };
        let mut st = CryptSetupState::default();
        st.apply(None, Some(&K), Some(&C), Some(&S));
        let n = [9; 16];
        assert_eq!(
            st.apply(Some(&e), None, None, Some(&n)),
            CryptSetupResult::Resync("server nonce resync: full-sync fallback")
        );
        assert_eq!(*e.keys.borrow(), Some((K, C, n)));
    }

    #[test]
    fn server_nonce_without_engine_is_kept_here() {
        let mut st = CryptSetupState::default();
        assert_eq!(
            st.apply(None, None, None, Some(&S)),
            CryptSetupResult::Resync("server nonce resync: java")
        );
        assert_eq!(st.resync_count(), 1);
    }

    #[test]
    fn empty_request_replies_with_the_engine_tx_iv_else_the_java_iv() {
        let mut st = CryptSetupState::default();
        st.apply(None, Some(&K), Some(&C), Some(&S));
        let e = Fake {
            tx_iv: Some([7; 16]),
            ..Default::default()
        };
        assert_eq!(
            st.apply(Some(&e), None, None, None),
            CryptSetupResult::Reply([7; 16], "client nonce reply: native")
        );
        let keyless = Fake::default();
        assert_eq!(
            st.apply(Some(&keyless), None, None, None),
            CryptSetupResult::Reply(C, "client nonce reply: java")
        );
        assert_eq!(
            st.apply(None, None, None, None),
            CryptSetupResult::Reply(C, "client nonce reply: java")
        );
    }

    #[test]
    fn wrong_size_nonces_are_ignored() {
        let e = Fake::default();
        let mut st = CryptSetupState::default();
        st.apply(Some(&e), Some(&K), Some(&C[..15]), Some(&S));
        assert!(!st.is_valid());
        assert_eq!(*e.keys.borrow(), None);
        st.apply(Some(&e), None, None, Some(&S[..8]));
        assert!(e.dec_ivs.borrow().is_empty());
        assert_eq!(st.resync_count(), 0);
    }
}
