# ocb-aes128-rs

OCB-AES128 for Mumla's voice crypto.

- `src/ocb.rs`: the cipher. The Java reference implementation lives in
  `client/native/ocb-aes128-ref` and is used by humla's `CryptStateTest`.
- `src/jni_fast.rs`: the JNI entry points, linked into `libmumla_native.so` through
  `client/native/mumla-native`.

```sh
cargo clippy --all-targets -- -D warnings
cargo test
```
