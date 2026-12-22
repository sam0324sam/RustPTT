//! The OCB2-AES128 crypt state of one UDP voice channel (Mumble's CryptState): the key, the two
//! nonces, the replay window and the good/late/lost counters. Moved unchanged from
//! `mumla-native/src/udp_engine.rs`; the server has its own copy in `rustptt-server/src/crypt.rs`.

use std::time::{Duration, Instant};

use ocb_aes128_rs::ocb::{AES_BLOCK_SIZE, OcbAes128Cipher};

pub(crate) struct CryptState {
    init: bool,
    cipher: Option<OcbAes128Cipher>,
    encrypt_iv: [u8; AES_BLOCK_SIZE],
    decrypt_iv: [u8; AES_BLOCK_SIZE],
    decrypt_history: [u8; 256],
    pub(crate) ui_good: u32,
    pub(crate) ui_late: u32,
    pub(crate) ui_lost: u32,
    last_good: Instant,
    last_request: Instant,
}

impl CryptState {
    pub(crate) fn new() -> Self {
        let now = Instant::now();
        Self {
            init: false,
            cipher: None,
            encrypt_iv: [0; AES_BLOCK_SIZE],
            decrypt_iv: [0; AES_BLOCK_SIZE],
            decrypt_history: [0; 256],
            ui_good: 0,
            ui_late: 0,
            ui_lost: 0,
            last_good: now,
            last_request: now,
        }
    }

    pub(crate) fn set_keys(
        &mut self,
        key: &[u8; 16],
        encrypt_iv: &[u8; 16],
        decrypt_iv: &[u8; 16],
    ) {
        self.cipher = Some(OcbAes128Cipher::new(key));
        self.encrypt_iv.copy_from_slice(encrypt_iv);
        self.decrypt_iv.copy_from_slice(decrypt_iv);
        self.seed_decrypt_history();
        self.init = true;
    }

    /// Mirrors Java `CryptState`: history starts at `decrypt_iv[1] - 1` so the first packet
    /// after a loss is not mistaken for a replay when `decrypt_iv[1] == 0`.
    fn seed_decrypt_history(&mut self) {
        self.decrypt_history
            .fill(self.decrypt_iv[1].wrapping_sub(1));
    }

    /// Replaces only the decrypt IV (server-initiated resync); the encrypt IV, cipher and
    /// counters are left untouched. Returns false without changing anything before keys are set.
    pub(crate) fn set_decrypt_iv(&mut self, decrypt_iv: &[u8; 16]) -> bool {
        if !self.init {
            return false;
        }
        self.decrypt_iv.copy_from_slice(decrypt_iv);
        self.seed_decrypt_history();
        true
    }

    pub(crate) fn current_encrypt_iv(&self) -> Option<[u8; 16]> {
        self.init.then_some(self.encrypt_iv)
    }

    pub(crate) fn encrypt(&mut self, plain: &[u8], out_cipher: &mut [u8]) -> Option<usize> {
        let cipher = self.cipher.as_ref()?;
        if !self.init || out_cipher.len() < plain.len() + 4 {
            return None;
        }
        for b in self.encrypt_iv.iter_mut() {
            *b = b.wrapping_add(1);
            if *b != 0 {
                break;
            }
        }
        let mut tag = [0u8; AES_BLOCK_SIZE];
        cipher
            .encrypt_into(&self.encrypt_iv, plain, &mut out_cipher[4..], &mut tag)
            .ok()?;
        out_cipher[0] = self.encrypt_iv[0];
        out_cipher[1] = tag[0];
        out_cipher[2] = tag[1];
        out_cipher[3] = tag[2];
        Some(plain.len() + 4)
    }

    /// Decrypts `packet` into `out_plain`. Returns `Ok(plain_len)` or `Err(should_resync)`.
    pub(crate) fn decrypt(&mut self, packet: &[u8], out_plain: &mut [u8]) -> Result<usize, bool> {
        let Some(ref cipher) = self.cipher else {
            return Err(false);
        };
        if !self.init || packet.len() < 4 || out_plain.len() < packet.len() - 4 {
            return Err(false);
        }
        let plain_len = packet.len() - 4;
        let save_iv = self.decrypt_iv;
        let iv_byte = packet[0];
        let cur_iv0 = self.decrypt_iv[0];
        let mut restore = false;
        let mut lost: i32 = 0;
        let mut late: i32 = 0;

        if cur_iv0.wrapping_add(1) == iv_byte {
            if iv_byte > cur_iv0 {
                self.decrypt_iv[0] = iv_byte;
            } else if iv_byte < cur_iv0 {
                self.decrypt_iv[0] = iv_byte;
                for b in self.decrypt_iv[1..].iter_mut() {
                    *b = b.wrapping_add(1);
                    if *b != 0 {
                        break;
                    }
                }
            } else {
                return Err(self.check_resync());
            }
        } else {
            let mut diff = i32::from(iv_byte) - i32::from(cur_iv0);
            if diff > 128 {
                diff -= 256;
            } else if diff < -128 {
                diff += 256;
            }
            if iv_byte < cur_iv0 && diff > -30 && diff < 0 {
                late = 1;
                lost = -1;
                self.decrypt_iv[0] = iv_byte;
                restore = true;
            } else if iv_byte > cur_iv0 && diff > -30 && diff < 0 {
                late = 1;
                lost = -1;
                self.decrypt_iv[0] = iv_byte;
                for b in self.decrypt_iv[1..].iter_mut() {
                    let prev = *b;
                    *b = prev.wrapping_sub(1);
                    if prev != 0 {
                        break;
                    }
                }
                restore = true;
            } else if iv_byte > cur_iv0 && diff > 0 {
                lost = i32::from(iv_byte) - i32::from(cur_iv0) - 1;
                self.decrypt_iv[0] = iv_byte;
            } else if iv_byte < cur_iv0 && diff > 0 {
                lost = 256 - i32::from(cur_iv0) + i32::from(iv_byte) - 1;
                self.decrypt_iv[0] = iv_byte;
                for b in self.decrypt_iv[1..].iter_mut() {
                    *b = b.wrapping_add(1);
                    if *b != 0 {
                        break;
                    }
                }
            } else {
                return Err(self.check_resync());
            }

            if self.decrypt_history[usize::from(self.decrypt_iv[0])] == self.decrypt_iv[1] {
                self.decrypt_iv = save_iv;
                return Err(self.check_resync());
            }
        }

        let mut tag = [0u8; AES_BLOCK_SIZE];
        if cipher
            .decrypt_into(
                &self.decrypt_iv,
                &packet[4..],
                &mut out_plain[..plain_len],
                &mut tag,
            )
            .is_err()
        {
            self.decrypt_iv = save_iv;
            return Err(self.check_resync());
        }
        if tag[0] != packet[1] || tag[1] != packet[2] || tag[2] != packet[3] {
            self.decrypt_iv = save_iv;
            return Err(self.check_resync());
        }
        self.decrypt_history[usize::from(self.decrypt_iv[0])] = self.decrypt_iv[1];
        if restore {
            self.decrypt_iv = save_iv;
        }
        self.ui_good = self.ui_good.wrapping_add(1);
        self.ui_late = self.ui_late.wrapping_add(late as u32);
        self.ui_lost = self.ui_lost.wrapping_add(lost as u32);
        self.last_good = Instant::now();
        Ok(plain_len)
    }

    fn check_resync(&mut self) -> bool {
        let now = Instant::now();
        if now.duration_since(self.last_good) > Duration::from_secs(5)
            && now.duration_since(self.last_request) > Duration::from_secs(5)
        {
            self.last_request = now;
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn keyed(eiv: [u8; 16], div: [u8; 16]) -> CryptState {
        let mut st = CryptState::new();
        st.set_keys(&[7u8; 16], &eiv, &div);
        st
    }

    fn seal(sender: &mut CryptState, n: usize) -> Vec<Vec<u8>> {
        (0..n)
            .map(|i| {
                let plain = [i as u8, 1, 2, 3];
                let mut out = vec![0u8; plain.len() + 4];
                let len = sender.encrypt(&plain, &mut out).expect("encrypt");
                out.truncate(len);
                out
            })
            .collect()
    }

    fn pair() -> (CryptState, CryptState) {
        let mut iv = [0u8; 16];
        iv[0] = 0x10;
        let mut other = [0u8; 16];
        other[0] = 0x55;
        (keyed(iv, iv), keyed(other, iv))
    }

    #[test]
    fn first_packet_after_loss_accepted_when_div1_is_zero() {
        let (mut sender, mut rx) = pair();
        let pkts = seal(&mut sender, 3);
        let mut out = [0u8; 16];
        assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
        // pkts[1] lost
        assert!(rx.decrypt(&pkts[2], &mut out).is_ok());
    }

    #[test]
    fn replay_still_rejected_after_seeding() {
        let (mut sender, mut rx) = pair();
        let pkts = seal(&mut sender, 3);
        let mut out = [0u8; 16];
        assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
        assert!(rx.decrypt(&pkts[2], &mut out).is_ok());
        assert!(rx.decrypt(&pkts[2], &mut out).is_err());
    }

    fn iv(b0: u8, b1: u8) -> [u8; 16] {
        let mut v = [0u8; 16];
        v[0] = b0;
        v[1] = b1;
        v
    }

    #[test]
    fn set_decrypt_iv_keeps_encrypt_iv() {
        let mut s = keyed(iv(0x10, 0), iv(0x20, 0));
        seal(&mut s, 5);
        assert!(s.set_decrypt_iv(&iv(0x80, 0x05)));
        assert_eq!(s.current_encrypt_iv().unwrap()[0], 0x15);
        assert_eq!(s.decrypt_iv, iv(0x80, 0x05));
    }

    #[test]
    fn current_encrypt_iv_reports_advanced_iv() {
        let mut s = keyed(iv(0x10, 0), [0; 16]);
        seal(&mut s, 300);
        let enc = s.current_encrypt_iv().unwrap();
        assert_eq!((enc[0], enc[1]), (0x3c, 0x01)); // 0x10 + 300 = 0x13c
    }

    #[test]
    fn set_decrypt_iv_rejected_before_keys() {
        let mut s = CryptState::new();
        assert!(!s.set_decrypt_iv(&[1; 16]));
        assert!(s.current_encrypt_iv().is_none());
        assert_eq!(s.decrypt_iv, [0; 16]);
    }

    #[test]
    fn first_packet_after_loss_accepted_after_decrypt_iv_resync() {
        let mut sender = keyed(iv(0x10, 0), iv(0x10, 0));
        // Receiver starts on a different decrypt IV whose seeded history (0x00) would
        // reject pkts[2] as a replay unless set_decrypt_iv reseeds it.
        let mut rx = keyed(iv(0x55, 0), iv(0x20, 0x01));
        assert!(rx.set_decrypt_iv(&iv(0x10, 0)));
        let pkts = seal(&mut sender, 3);
        let mut out = [0u8; 16];
        assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
        // pkts[1] lost
        assert!(rx.decrypt(&pkts[2], &mut out).is_ok());
    }
}
