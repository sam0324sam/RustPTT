//! Pure safe Rust implementation of Mumble OCB-AES128 authenticated encryption.

#![forbid(unsafe_code)]

use aes::Aes128;
use aes::cipher::{Block, BlockDecrypt, BlockEncrypt, KeyInit};

pub const AES_BLOCK_SIZE: usize = 16;
const BATCH_BLOCKS: usize = 8;

/// Pre-expanded AES-128 cipher state for zero-allocation OCB-AES128 block operations.
pub struct OcbAes128Cipher {
    cipher: Aes128,
}

impl OcbAes128Cipher {
    /// Creates a new OCB-AES128 cipher from a 16-byte key.
    #[must_use]
    pub fn new(key: &[u8; AES_BLOCK_SIZE]) -> Self {
        let key_block = Block::<Aes128>::from(*key);
        Self {
            cipher: Aes128::new(&key_block),
        }
    }

    #[inline(always)]
    fn encrypt_block(&self, input: &[u8; AES_BLOCK_SIZE]) -> [u8; AES_BLOCK_SIZE] {
        let mut block = Block::<Aes128>::from(*input);
        self.cipher.encrypt_block(&mut block);
        block.into()
    }

    #[cfg(test)]
    fn decrypt_block(&self, input: &[u8; AES_BLOCK_SIZE]) -> [u8; AES_BLOCK_SIZE] {
        let mut block = Block::<Aes128>::from(*input);
        self.cipher.decrypt_block(&mut block);
        block.into()
    }

    #[inline(always)]
    fn process_full_blocks(
        &self,
        encrypt: bool,
        head: &mut [u8],
        delta: &mut u128,
        checksum: &mut u128,
    ) {
        let mut deltas = [0u128; BATCH_BLOCKS];
        let mut blocks = [Block::<Aes128>::default(); BATCH_BLOCKS];

        for batch in head.chunks_mut(AES_BLOCK_SIZE * BATCH_BLOCKS) {
            let (in_chunks, _) = batch.as_chunks::<AES_BLOCK_SIZE>();
            let count = in_chunks.len();
            for (i, &in_bytes) in in_chunks.iter().enumerate() {
                let next_delta = s2_u128(*delta);
                *delta = next_delta;
                let d_ne = u128::from_ne_bytes(next_delta.to_be_bytes());
                deltas[i] = d_ne;

                let in_ne = u128::from_ne_bytes(in_bytes);
                if encrypt {
                    *checksum ^= in_ne;
                }
                blocks[i] = Block::<Aes128>::from((in_ne ^ d_ne).to_ne_bytes());
            }

            if encrypt {
                self.cipher.encrypt_blocks(&mut blocks[..count]);
            } else {
                self.cipher.decrypt_blocks(&mut blocks[..count]);
            }

            let (out_chunks, _) = batch.as_chunks_mut::<AES_BLOCK_SIZE>();
            for (i, chunk) in out_chunks.iter_mut().enumerate() {
                let block_bytes: [u8; AES_BLOCK_SIZE] = blocks[i].into();
                let out_ne = u128::from_ne_bytes(block_bytes) ^ deltas[i];
                if !encrypt {
                    *checksum ^= out_ne;
                }
                *chunk = out_ne.to_ne_bytes();
            }
        }
    }

    #[inline(always)]
    fn final_pad(&self, delta: u128, rem: usize) -> [u8; AES_BLOCK_SIZE] {
        let mut tmp = [0u8; AES_BLOCK_SIZE];
        let num = (rem as u64).wrapping_mul(8);
        tmp[AES_BLOCK_SIZE - 2] = ((num >> 8) & 0xFF) as u8;
        tmp[AES_BLOCK_SIZE - 1] = (num & 0xFF) as u8;
        let pad_in =
            (u128::from_ne_bytes(tmp) ^ u128::from_ne_bytes(delta.to_be_bytes())).to_ne_bytes();
        self.encrypt_block(&pad_in)
    }

    #[inline(always)]
    fn compute_tag(&self, delta: u128, checksum: u128) -> [u8; AES_BLOCK_SIZE] {
        let tag_delta = s3_u128(delta);
        let tag_in = (u128::from_ne_bytes(tag_delta.to_be_bytes()) ^ checksum).to_ne_bytes();
        self.encrypt_block(&tag_in)
    }

    /// Encrypts `data` in place using batched OCB-AES128 and writes the 16-byte tag to `out_tag`.
    pub fn encrypt_in_place(
        &self,
        nonce: &[u8; AES_BLOCK_SIZE],
        data: &mut [u8],
        out_tag: &mut [u8; AES_BLOCK_SIZE],
    ) {
        let mut checksum = 0u128;
        let mut delta = u128::from_be_bytes(self.encrypt_block(nonce));

        let full_blocks = if data.len() > AES_BLOCK_SIZE {
            (data.len() - 1) / AES_BLOCK_SIZE
        } else {
            0
        };
        let (head, tail) = data.split_at_mut(full_blocks * AES_BLOCK_SIZE);
        self.process_full_blocks(true, head, &mut delta, &mut checksum);

        let rem = tail.len();
        delta = s2_u128(delta);
        let pad = self.final_pad(delta, rem);

        let mut tmp = [0u8; AES_BLOCK_SIZE];
        tmp[..rem].copy_from_slice(tail);
        tmp[rem..AES_BLOCK_SIZE].copy_from_slice(&pad[rem..AES_BLOCK_SIZE]);
        let tmp_ne = u128::from_ne_bytes(tmp);
        checksum ^= tmp_ne;
        let out_bytes = (tmp_ne ^ u128::from_ne_bytes(pad)).to_ne_bytes();
        tail.copy_from_slice(&out_bytes[..rem]);

        *out_tag = self.compute_tag(delta, checksum);
    }

    /// Decrypts `data` in place using batched OCB-AES128 and writes the computed 16-byte tag to `out_tag`.
    pub fn decrypt_in_place(
        &self,
        nonce: &[u8; AES_BLOCK_SIZE],
        data: &mut [u8],
        out_tag: &mut [u8; AES_BLOCK_SIZE],
    ) {
        let mut checksum = 0u128;
        let mut delta = u128::from_be_bytes(self.encrypt_block(nonce));

        let full_blocks = if data.len() > AES_BLOCK_SIZE {
            (data.len() - 1) / AES_BLOCK_SIZE
        } else {
            0
        };
        let (head, tail) = data.split_at_mut(full_blocks * AES_BLOCK_SIZE);
        self.process_full_blocks(false, head, &mut delta, &mut checksum);

        let rem = tail.len();
        delta = s2_u128(delta);
        let pad = self.final_pad(delta, rem);

        let mut tmp = [0u8; AES_BLOCK_SIZE];
        tmp[..rem].copy_from_slice(tail);
        let dec_ne = u128::from_ne_bytes(tmp) ^ u128::from_ne_bytes(pad);
        checksum ^= dec_ne;
        let dec_bytes = dec_ne.to_ne_bytes();
        tail.copy_from_slice(&dec_bytes[..rem]);

        *out_tag = self.compute_tag(delta, checksum);
    }

    /// Encrypts `plain` into `out_cipher[..plain.len()]` and writes the 16-byte tag to `out_tag`.
    pub fn encrypt_into(
        &self,
        nonce: &[u8; AES_BLOCK_SIZE],
        plain: &[u8],
        out_cipher: &mut [u8],
        out_tag: &mut [u8; AES_BLOCK_SIZE],
    ) -> Result<(), &'static str> {
        if out_cipher.len() < plain.len() {
            return Err("output cipher buffer shorter than plaintext");
        }
        let target = &mut out_cipher[..plain.len()];
        target.copy_from_slice(plain);
        self.encrypt_in_place(nonce, target, out_tag);
        Ok(())
    }

    /// Decrypts `cipher` into `out_plain[..cipher.len()]` and writes the computed 16-byte tag to `out_tag`.
    pub fn decrypt_into(
        &self,
        nonce: &[u8; AES_BLOCK_SIZE],
        cipher: &[u8],
        out_plain: &mut [u8],
        out_tag: &mut [u8; AES_BLOCK_SIZE],
    ) -> Result<(), &'static str> {
        if out_plain.len() < cipher.len() {
            return Err("output plain buffer shorter than ciphertext");
        }
        let target = &mut out_plain[..cipher.len()];
        target.copy_from_slice(cipher);
        self.decrypt_in_place(nonce, target, out_tag);
        Ok(())
    }
}

#[inline(always)]
fn s2_u128(v: u128) -> u128 {
    let carry = v >> 127;
    (v << 1) ^ carry.wrapping_mul(0x87)
}

#[inline(always)]
fn s3_u128(v: u128) -> u128 {
    v ^ s2_u128(v)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nist_fips_197_aes128_vector() {
        let key: [u8; 16] = [
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d,
            0x0e, 0x0f,
        ];
        let pt: [u8; 16] = [
            0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd,
            0xee, 0xff,
        ];
        let expected_ct: [u8; 16] = [
            0x69, 0xc4, 0xe0, 0xd8, 0x6a, 0x7b, 0x04, 0x30, 0xd8, 0xcd, 0xb7, 0x80, 0x70, 0xb4,
            0xc5, 0x5a,
        ];
        let cipher = OcbAes128Cipher::new(&key);
        let ct = cipher.encrypt_block(&pt);
        assert_eq!(ct, expected_ct);
        assert_eq!(cipher.decrypt_block(&ct), pt);
    }

    #[test]
    fn ocb_round_trip_all_lengths_and_high_bits() {
        let key: [u8; 16] = [
            0x80, 0xFF, 0x7F, 0x01, 0xFE, 0x55, 0xAA, 0x93, 0xC4, 0x10, 0x20, 0xB7, 0x42, 0xDE,
            0xAD, 0xBE,
        ];
        let nonce: [u8; 16] = [
            0xF0, 0x0F, 0x81, 0x99, 0x00, 0xFF, 0x7E, 0x80, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC,
            0xDE, 0xF1,
        ];
        let cipher = OcbAes128Cipher::new(&key);

        let lengths = [0usize, 1, 5, 15, 16, 17, 31, 32, 33, 64, 128, 129, 256, 512];
        for &len in &lengths {
            let plain: Vec<u8> = (0..len)
                .map(|i| ((i * 131 + len * 17 + 0x83) & 0xFF) as u8)
                .collect();
            let mut encrypted = vec![0u8; len];
            let mut tag = [0u8; AES_BLOCK_SIZE];
            assert!(
                cipher
                    .encrypt_into(&nonce, &plain, &mut encrypted, &mut tag)
                    .is_ok()
            );

            let mut in_place_buf = plain.clone();
            let mut in_place_tag = [0u8; AES_BLOCK_SIZE];
            cipher.encrypt_in_place(&nonce, &mut in_place_buf, &mut in_place_tag);
            assert_eq!(
                in_place_buf, encrypted,
                "in-place encrypt mismatch at len={len}"
            );
            assert_eq!(
                in_place_tag, tag,
                "in-place encrypt tag mismatch at len={len}"
            );

            let mut decrypted = vec![0u8; len];
            let mut dec_tag = [0u8; AES_BLOCK_SIZE];
            assert!(
                cipher
                    .decrypt_into(&nonce, &encrypted, &mut decrypted, &mut dec_tag)
                    .is_ok()
            );
            assert_eq!(decrypted, plain, "plaintext mismatch at len={len}");
            assert_eq!(dec_tag, tag, "tag mismatch at len={len}");

            cipher.decrypt_in_place(&nonce, &mut in_place_buf, &mut in_place_tag);
            assert_eq!(
                in_place_buf, plain,
                "in-place decrypt mismatch at len={len}"
            );
            assert_eq!(
                in_place_tag, tag,
                "in-place decrypt tag mismatch at len={len}"
            );

            if len > 0 {
                let mut tampered = encrypted.clone();
                tampered[len - 1] ^= 0x01;
                let mut bad_plain = vec![0u8; len];
                let mut bad_tag = [0u8; AES_BLOCK_SIZE];
                assert!(
                    cipher
                        .decrypt_into(&nonce, &tampered, &mut bad_plain, &mut bad_tag)
                        .is_ok()
                );
                assert_ne!(
                    bad_tag, tag,
                    "tampered ciphertext must change tag at len={len}"
                );
            }
        }
    }
}
