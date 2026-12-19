# 客戶端與 CI 加固 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修正原生 UDP 引擎重新同步時的 nonce 重用與 replay 誤判、G393 錄音關閉時的崩潰、幾個 App 小缺陷，並把 OTA 推送從建置 job 隔離出來、加上 staging → production 的手動閘門。

**Architecture:**
- Rust（`rust/mumla-native/src/udp_engine.rs`）在原生 UDP 引擎啟用時擁有 TX 加密 IV：新增「只換解密 IV」與「讀回目前加密 IV」兩個操作，各有 JNI 入口；replay 歷史表依 Java `CryptState` 的方式播種。
- Java 端 CryptSetup 的分支邏輯抽到可單元測試的 `CryptSetupHandler`，`HumlaUDP` 實作它的原生橋接介面；`AudioInput` 的 AudioRecord 釋放權由一個小的 `RecordReleaseGate` 決定（誰最後離開誰釋放）。
- CI：`build` job 只建置與發佈；OTA 推送改到只拿 APK artifact 與 OTA secrets 的 `ota-push` job；production 由新的 `promote-ota.yml`（`workflow_dispatch`）推送。版本號計算抽成 `tools/ota/version-info.sh`，兩個 workflow 共用。

**Tech Stack:** Java 21、Android（minSdk 26 / targetSdk 36）、JUnit 4（沒有 Robolectric / Mockito；`unitTests.returnDefaultValues = true`）、Rust 1.97 edition 2024（`jni` 0.21）、GitHub Actions、bash。

**Spec（已驗證的發現，引用編號）：**
- `C:\Users\Sam\AppData\Local\Temp\verify-client-native.md`：Claim 1（CONFIRMED，Important）、Claim 13（CONFIRMED，Minor）。
- `C:\Users\Sam\AppData\Local\Temp\verify-client-java.md`：#5 附帶發現與 Medium 表「`AudioInput.shutdown()` join 逾時後強制 release」；Medium 表的 OtaClient（#12 Java 部分）、LocationSubscription/XTRA 時鐘、LocationBook 換伺服器、LogUploadClient 佇列。
- `C:\Users\Sam\AppData\Local\Temp\server-arch-review-ops.md`：I4（master 每次 push 都自動 OTA）、I5（APK 供應鏈）。
- 上述檔案在 %TEMP%，可能被清掉；執行所需的決策都已抄進下面〈決策〉一節。

**Repo / 分支：** `C:\Users\Sam\orca\workspaces\mumla\rust`，分支 `feat/client-hardening`（從 origin/master 2554679 開出）。

## 決策（使用者裁定，照做）

1. **Crypt IV 所有權（Claim 1）**：原生 UDP 引擎啟用時，Rust 擁有 TX 加密 IV。
   - 完整 CryptSetup（key + 兩個 nonce）照舊在 Rust 設定 key 與兩個 IV。
   - 只有 server_nonce 的重新同步**只**更新 Rust 的解密 IV（新 JNI `udpEngineSetDecryptIv(handle, byte[16])`）。
   - 回覆空 CryptSetup 時送出從 Rust 讀回的**目前** TX IV（新 JNI `udpEngineGetEncryptIv(handle, byte[16] out)`）；沒有原生引擎時退回 Java `CryptState`。
   - Java `CryptState` 在仍會用到的地方（統計、Java 備援路徑）保持一致。
2. **Replay 歷史播種（Claim 13）**：每次設定 key 或解密 IV 時，把 `decrypt_history` 填成 `decrypt_iv[1].wrapping_sub(1)`，與 `CryptState.java:176,258` 相同。注意：native 驗證報告建議「只換解密 IV 時不要動 history」，但裁定與 Java 現行行為都是要重新播種，以裁定為準。
3. **AudioInput.shutdown 崩潰**：錄音執行緒在 1.5 s join 逾時後可能還在用 AudioRecord 時，絕不 null 或 release 它；改由最後離開的一方釋放。
4. **小加固（一個 task）**：OtaClient 驗證 sha256 符合 `^[0-9a-f]{64}$`；地圖定位冷卻與 XTRA 冷卻改用 `SystemClock.elapsedRealtime()`；LogUploadClient 加 ACK 逾時（60 s → 重送）與有上限的佇列（16 筆，丟最舊的 manual/remote，保留 crash）；換伺服器時清空 LocationBook。
5. **CI 供應鏈（I5）**：`npm install -g rust-anything@6.3.0`（兩處都鎖）；移除 debug keystore 的 `actions/cache`；非 PR 的 run 沒有 `DEBUG_KEYSTORE_BASE64` 就失敗；OTA 推送移到獨立 job（`needs: build`、只下載 APK artifact、唯一持有 OTA secrets、不跑 npm/cargo/gradle）。PR 的 run 絕不能看到 OTA secrets。
6. **OTA 閘門（I4）**：master push 照舊自動推 `OTA_TARGETS`（staging）。新增 `promote-ota.yml`（`workflow_dispatch`，輸入 `run_id`，留空 = 最新一次成功的 master push run），下載該 run 的 APK 用 `push-ota.sh` 推到 `OTA_PROD_TARGETS`（secret，目前可能沒設，此時以清楚訊息失敗）。在 README 與 AGENTS.md 寫明怎麼從手機（GitHub app → Actions → Run workflow）推 production。

## 延後（不在本計畫）

- AAudio callback 沒有 `catch_unwind`、`&mut`/`&` 別名（Claim 2）：只在 API 28+ 執行，G393 不會跑；panic 已是定義好的 abort。
- Handle 表沒有 generation tag（Claim 3）：表內都是 `Arc`，沒有 use-after-free；單一 RxMixer 的重用剛好指向正確目標。
- Speex 路徑（Claim 4、9）：伺服器只送 Opus，RX 迴圈也丟掉非 Opus，是死碼。
- 地圖主執行緒 SQLite（Java #7）：osmdroid 的 `mDb` 是 static，只多幾毫秒；只在手機。
- 其他小項：PBES2 keyLength（Claim 12，只有使用者自選檔案）、RT callback 配置與鎖（Claim 6）、`mEncoderLock` 內 TLS 寫入（#5 本體，需強制 TCP）、`HumlaUDP.disconnect` 在主執行緒 join（#8，≤250 ms）、`HumlaTCP.disconnect` 排進 send executor（#10）、`encryptInto` 未檢查 `mInit`（#11，只在 Java 備援）、DB 非單例（#14）、KeepaliveTuner/KeepaliveLog、手機 `mAaudioTxThread` 逾時後 destroy（API 28+）、伺服器 `crypt.rs:182` 同樣的 history 初值（伺服器 repo）。

## Global Constraints

- 目標裝置：對講機 G393，Android 8.1（API 27）、391 MB RAM；手機是新版 Android。半雙工 PTT，不做全雙工或 AEC。
- 只寫 Java（不用 Kotlin）；Rust 照 `rust/mumla-native/Cargo.toml`（edition 2024、rust-version 1.97）。
- 原生碼必須能照 CI `build` job 的方式為 `arm64-v8a`（aarch64-linux-android）與 `armeabi-v7a`（armv7-linux-androideabi）建置；host 上 `cargo clippy --manifest-path rust/mumla-native/Cargo.toml --all-targets -- -D warnings` 必須乾淨（CI verify job 會跑，測試碼也算）。
- mumla-native 目前沒有任何 Rust 測試，CI 也沒跑 `cargo test`；Task 1 把 `cargo test --manifest-path rust/mumla-native/Cargo.toml` 加進 verify job。
- 本機 Gradle（與 CI 相同的 task 名稱，已在 `build-apk.yml:70,161` 確認）：`./gradlew :libraries:humla:test :app:testFossDebugUnitTest :app:lintFossDebug :app:assembleFossDebug`。lint 會 `abortOnError`。
- 用到 `NativeAudio` 的 Java 測試需要先有 host 版函式庫：`cargo build --release --manifest-path rust/mumla-native/Cargo.toml`（`libraries/humla/build.gradle:72-75` 把 `java.library.path` 指向 `rust/mumla-native/target/release`；沒有時 `Assume` 會跳過，跳過不算通過）。
- `app/src/main/jniLibs/*/libmumla_native.so` 不進 git（`.gitignore:27`）。本機要裝到裝置上的 APK 必須先用下列指令重建兩個 ABI 的 `.so`，否則新的 native 方法會 `UnsatisfiedLinkError`：
  ```bash
  NDK_BIN="$(cygpath -u "$ANDROID_HOME")/ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin"
  CC_aarch64_linux_android="$NDK_BIN/aarch64-linux-android26-clang.cmd" AR_aarch64_linux_android="$NDK_BIN/llvm-ar.exe" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android26-clang.cmd" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--gc-sections" \
    cargo build --release --manifest-path rust/mumla-native/Cargo.toml --target aarch64-linux-android
  CC_armv7_linux_androideabi="$NDK_BIN/armv7a-linux-androideabi26-clang.cmd" AR_armv7_linux_androideabi="$NDK_BIN/llvm-ar.exe" \
  CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$NDK_BIN/armv7a-linux-androideabi26-clang.cmd" \
  CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-C link-arg=-Wl,--gc-sections" \
    cargo build --release --manifest-path rust/mumla-native/Cargo.toml --target armv7-linux-androideabi
  cp rust/mumla-native/target/aarch64-linux-android/release/libmumla_native.so app/src/main/jniLibs/arm64-v8a/
  cp rust/mumla-native/target/armv7-linux-androideabi/release/libmumla_native.so app/src/main/jniLibs/armeabi-v7a/
  ```
- versionCode = `3070300 + git rev-list --count HEAD`，versionName = 最新 `v*` tag 去掉 `v`，沒有就 `2.2.0`（`app/build.gradle:68-100`）；debug 簽章一律用 `DEBUG_KEYSTORE_BASE64` 那把 key。兩者都不能變，已安裝的 APK 才能繼續 OTA 升級。
- 程式碼、log、測試、文件裡不放 secret 或個人資訊；workflow 絕不 echo secret。測試只用 `127.0.0.1`、`10.0.0.x` 與自造的 key。
- 不動伺服器 repo；不在 NAS 上建置。
- Commit 格式 `fix(native|humla|app): …` / `ci: …` / `docs: …`，結尾加一行 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`。

## Review Focus

1. **伺服器只送 server_nonce 時，原生引擎還沒拿到 key**（`HumlaUDP.run()` 的初次同步還沒跑）：預期退回完整同步，不能把 nonce 丟掉。→ Task 2 `set_decrypt_iv_rejected_before_keys`、Task 3 `serverNonceOnlyFallsBackToFullSyncWhenNativeRejects`。
2. **逾時重送後，第一次的 ACK 才遲到**（manual/crash 的 request id 都是空字串）：預期同一個 callback 只被呼叫一次，不丟例外。→ Task 5 `lateAckAfterResendCompletesOnce`。
3. **OTA INFO 的 sha 是大寫或空字串**：大寫照舊接受（轉小寫），空字串照舊表示「沒有更新」，不能被新驗證誤判成錯誤。→ Task 5 `uppercaseShaStillAccepted`、既有的 `sizeZeroMeansNoUpdate`。
4. **錄音執行緒正好在 shutdown 放棄等待的同一刻結束**：預期 AudioRecord 剛好被釋放一次。→ Task 4 `exactlyOneReleaserUnderRace`。
5. **promote 時給了 PR run、失敗的 run、或非 master 的 run id**：預期拒絕，不推任何東西（PR artifact 可能來自不受信任的程式碼與臨時簽章）。→ Task 7 的驗證步驟與合併後手動檢查。

---

### Task 1: Rust 解密歷史表播種（Claim 13）

**Files:**
- Modify: `rust/mumla-native/src/udp_engine.rs:58-64`（`set_keys`），檔尾新增 `#[cfg(test)] mod tests`
- Modify: `.github/workflows/build-apk.yml:50-59`（verify job 加 `cargo test`）

**Interfaces:**
- Produces: `CryptStateInner::seed_decrypt_history(&mut self)`（private）：`self.decrypt_history.fill(self.decrypt_iv[1].wrapping_sub(1))`。Task 2 的 `set_decrypt_iv` 也呼叫它。
- Produces（測試輔助，在 `mod tests` 內）：`fn keyed(eiv: [u8; 16], div: [u8; 16]) -> CryptStateInner`（固定測試 key `[7u8; 16]`）、`fn seal(sender: &mut CryptStateInner, n: usize) -> Vec<Vec<u8>>`（加密 n 個 4 byte 明文，回傳密文）。Task 2 的測試沿用。

- [ ] **Step 1: 寫失敗的測試**（`udp_engine.rs` 的 `mod tests`）

  傳送端 `keyed(iv, iv)`，接收端 `keyed(other, iv)`，`iv = [0x10, 0x00, 0, …]`（`iv[1] == 0` 正是 1/256 的觸發條件）。
  ```rust
  #[test]
  fn first_packet_after_loss_accepted_when_div1_is_zero() {
      let pkts = seal(&mut sender, 3);           // IV 0x11, 0x12, 0x13
      assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
      // pkts[1] 遺失
      assert!(rx.decrypt(&pkts[2], &mut out).is_ok()); // 修正前：被當成 replay 拒絕
  }
  #[test]
  fn replay_still_rejected_after_seeding() {
      // 同上，再解一次 pkts[2]
      assert!(rx.decrypt(&pkts[2], &mut out).is_err());
  }
  ```

- [ ] **Step 2: 執行，確認失敗**

  Run: `cargo test --manifest-path rust/mumla-native/Cargo.toml udp_engine::tests`
  Expected: `first_packet_after_loss_accepted_when_div1_is_zero` FAIL（`is_ok()` 斷言失敗）；`replay_still_rejected_after_seeding` PASS。

- [ ] **Step 3: 實作**：新增 `seed_decrypt_history`，`set_keys` 用它取代 `decrypt_history.fill(0)`。

- [ ] **Step 4: 執行，確認通過，且 clippy 乾淨**

  Run: `cargo test --manifest-path rust/mumla-native/Cargo.toml udp_engine::tests` → 2 passed
  Run: `cargo clippy --manifest-path rust/mumla-native/Cargo.toml --all-targets -- -D warnings` → 沒有 warning

- [ ] **Step 5: CI 跑 mumla-native 測試**：在 `build-apk.yml` verify job 的 `cargo clippy … mumla-native …` 那行之後加 `cargo test --manifest-path rust/mumla-native/Cargo.toml`。

- [ ] **Step 6: Commit**
  ```bash
  git add rust/mumla-native/src/udp_engine.rs .github/workflows/build-apk.yml
  git commit -m "fix(native): seed UDP replay history from the decrypt IV like CryptState"
  ```

### Task 2: Rust 只換解密 IV、讀回加密 IV，含 JNI 與 Java 包裝（Claim 1，native 端）

**Files:**
- Modify: `rust/mumla-native/src/udp_engine.rs`（`CryptStateInner` 新方法；在 `nativeUdpEngineSetCryptKeys`（:431-470）旁新增兩個 JNI 入口；`mod tests` 加測試）
- Modify: `libraries/humla/src/main/java/se/lublin/humla/audio/NativeAudio.java:440-478`（包裝）與 `:828-835`（native 宣告）
- Test: `libraries/humla/src/test/java/se/lublin/humla/test/NativeAudioTest.java`

**Interfaces:**
- Consumes: Task 1 的 `seed_decrypt_history`、`keyed`、`seal`。
- Produces（Rust）：
  - `fn set_decrypt_iv(&mut self, decrypt_iv: &[u8; 16]) -> bool`：`!init` 時回 false 且不改任何狀態；否則複製解密 IV、呼叫 `seed_decrypt_history`，**不動** `encrypt_iv`、`cipher`、統計。
  - `fn current_encrypt_iv(&self) -> Option<[u8; 16]>`：`!init` 時 None。
  - `Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineSetDecryptIv(env, _class, handle: jlong, dec_iv: JByteArray) -> jboolean`
  - `Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineGetEncryptIv(env, _class, handle: jlong, out_enc_iv: JByteArray) -> jboolean`：陣列為 null 或長度 < 16、handle 無效、或 `current_encrypt_iv()` 為 None 時回 false；成功時寫入前 16 byte。兩者都照現有 JNI 入口的寫法包 `catch_unwind`、失敗時 `exception_clear`。
- Produces（Java，`NativeAudio`）：
  - `public static boolean udpEngineSetDecryptIv(long handle, byte[] decIv)`
  - `public static boolean udpEngineGetEncryptIv(long handle, byte[] outEncIv)`
  - 兩者在 `!isAvailable()`、`handle == 0L`、陣列為 null 或長度 < 16 時回 false，不呼叫 native。
  - `private static native boolean nativeUdpEngineSetDecryptIv(long handle, byte[] decIv);`
  - `private static native boolean nativeUdpEngineGetEncryptIv(long handle, byte[] outEncIv);`

- [ ] **Step 1: 寫失敗的 Rust 測試**
  ```rust
  #[test]
  fn set_decrypt_iv_keeps_encrypt_iv() {
      let mut s = keyed([0x10, 0, …], [0x20, 0, …]);
      seal(&mut s, 5);
      assert!(s.set_decrypt_iv(&[0x80, 0x05, …]));
      assert_eq!(s.current_encrypt_iv().unwrap()[0], 0x15);
      assert_eq!(s.decrypt_iv, [0x80, 0x05, …]);
  }
  #[test]
  fn current_encrypt_iv_reports_advanced_iv() {
      let mut s = keyed([0x10, 0, …], [0; 16]);
      seal(&mut s, 300);
      let iv = s.current_encrypt_iv().unwrap();
      assert_eq!((iv[0], iv[1]), (0x3c, 0x01)); // 0x10 + 300 = 0x13c
  }
  #[test]
  fn set_decrypt_iv_rejected_before_keys() {
      let mut s = CryptStateInner::new();
      assert!(!s.set_decrypt_iv(&[1; 16]));
      assert!(s.current_encrypt_iv().is_none());
  }
  #[test]
  fn first_packet_after_loss_accepted_after_decrypt_iv_resync() {
      // 接收端先用別的 div 設 key，再 set_decrypt_iv(傳送端的 [0x10, 0x00, …])，
      // 然後同 Task 1：pkts[0] ok、pkts[1] 遺失、pkts[2] ok
  }
  ```

- [ ] **Step 2: 執行，確認失敗**

  Run: `cargo test --manifest-path rust/mumla-native/Cargo.toml udp_engine::tests`
  Expected: 編譯失敗，`no method named set_decrypt_iv` / `current_encrypt_iv`。

- [ ] **Step 3: 實作兩個 `CryptStateInner` 方法與兩個 JNI 入口**（簽名見 Interfaces）。

- [ ] **Step 4: 執行 Rust 測試與 clippy**

  Run: `cargo test --manifest-path rust/mumla-native/Cargo.toml udp_engine::tests` → 6 passed
  Run: `cargo clippy --manifest-path rust/mumla-native/Cargo.toml --all-targets -- -D warnings` → 乾淨

- [ ] **Step 5: 寫失敗的 JNI 測試**（`NativeAudioTest`，開頭 `Assume.assumeTrue(NativeAudio.isAvailable())`）

  用 `new DatagramSocket(0, InetAddress.getLoopbackAddress())` 當接收端，`udpEngineConnect("127.0.0.1", port, 0L)`，`finally` 裡 `udpEngineDisconnect` 並關 socket。
  ```java
  @Test public void udpEngineKeepsEncryptIvAcrossDecryptIvUpdate() {
      assertTrue(NativeAudio.udpEngineSetCryptKeys(h, key, eiv /*[0x10,0..]*/, div));
      for (int i = 0; i < 3; i++) assertTrue(NativeAudio.udpEngineSend(h, new byte[]{(byte) 0x80, 1, 2, 3}, 4));
      byte[] out = new byte[16];
      assertTrue(NativeAudio.udpEngineGetEncryptIv(h, out));
      assertEquals(0x13, out[0] & 0xff);
      assertTrue(NativeAudio.udpEngineSetDecryptIv(h, div2));
      assertTrue(NativeAudio.udpEngineGetEncryptIv(h, out));
      assertEquals(0x13, out[0] & 0xff);
  }
  @Test public void udpEngineGetEncryptIvFailsBeforeKeys() {
      assertFalse(NativeAudio.udpEngineGetEncryptIv(h, new byte[16]));
      assertFalse(NativeAudio.udpEngineSetDecryptIv(h, new byte[16]));
      assertFalse(NativeAudio.udpEngineGetEncryptIv(h, new byte[15]));
  }
  ```

- [ ] **Step 6: 執行，確認失敗**

  Run: `cargo build --release --manifest-path rust/mumla-native/Cargo.toml && ./gradlew :libraries:humla:testDebugUnitTest --tests se.lublin.humla.test.NativeAudioTest`
  Expected: 編譯失敗（`udpEngineGetEncryptIv` 不存在）。

- [ ] **Step 7: 實作 `NativeAudio` 的包裝與 native 宣告。**

- [ ] **Step 8: 執行，確認通過**（同 Step 6 的指令；兩個新測試必須是 PASS，不能是 skipped）

- [ ] **Step 9: 確認兩個 Android ABI 都能建置，且匯出新符號**：跑 Global Constraints 的交叉編譯指令，然後
  `"$NDK_BIN/llvm-nm.exe" -D --defined-only app/src/main/jniLibs/<abi>/libmumla_native.so | grep -cE "nativeUdpEngine(SetDecryptIv|GetEncryptIv)"` → 每個 ABI 都是 `2`。

- [ ] **Step 10: Commit**
  ```bash
  git add rust/mumla-native/src/udp_engine.rs libraries/humla/src/main/java/se/lublin/humla/audio/NativeAudio.java libraries/humla/src/test/java/se/lublin/humla/test/NativeAudioTest.java
  git commit -m "fix(native): add decrypt-IV-only update and encrypt-IV readback to the UDP engine"
  ```

### Task 3: Java CryptSetup 分支改由 Rust 擁有 TX IV（Claim 1，Java 端）

**Files:**
- Create: `libraries/humla/src/main/java/se/lublin/humla/net/CryptSetupHandler.java`
- Modify: `libraries/humla/src/main/java/se/lublin/humla/net/HumlaUDP.java:44`（implements）、`:272-281` 旁新增兩個方法
- Modify: `libraries/humla/src/main/java/se/lublin/humla/net/HumlaConnection.java:252-286`（`messageCryptSetup` 改成呼叫 handler）
- Test: `libraries/humla/src/test/java/se/lublin/humla/net/CryptSetupHandlerTest.java`

**Interfaces:**
- Consumes: Task 2 的 `NativeAudio.udpEngineSetDecryptIv` / `udpEngineGetEncryptIv`。
- Produces:
  ```java
  final class CryptSetupHandler {
      interface NativeCrypt {
          void syncCryptStateKeys();                 // 既有 HumlaUDP 方法：完整同步 key + 兩個 IV
          boolean setNativeDecryptIv(byte[] div);    // 沒有原生引擎或引擎還沒 key 時回 false
          @Nullable byte[] getNativeEncryptIv();     // 沒有原生引擎或引擎還沒 key 時回 null
      }
      /** @return 要放進回覆 CryptSetup 的 client_nonce；不需要回覆時回 null。 */
      static @Nullable byte[] apply(CryptState crypt, @Nullable NativeCrypt udp,
              @Nullable byte[] key, @Nullable byte[] clientNonce, @Nullable byte[] serverNonce)
              throws InvalidKeyException;
  }
  ```
  `@Nullable` 用 `org.jetbrains.annotations.Nullable`（HumlaUDP 已用同一套件的 `NotNull`）。
- 分支（保留既有的三分支結構與長度檢查）：
  1. key、clientNonce、serverNonce 都有：三者都是 16 byte 才 `crypt.setKeys(...)`，接著 `udp.syncCryptStateKeys()`；回 null。
  2. 只有 serverNonce：16 byte 才處理。先 `crypt.setDecryptIV(serverNonce)`（Java 備援與 resync 統計）；`udp != null` 時呼叫 `udp.setNativeDecryptIv(serverNonce)`，回 false 就改呼叫 `udp.syncCryptStateKeys()`（引擎還沒 key，此時 Java 的 IV 就是正確值）；回 null。
  3. 其他（空請求）：`udp != null ? udp.getNativeEncryptIv() : null`，是 null 就用 `crypt.getEncryptIV()`；回傳這個值。
  - 分支 2 與 3 各打一行 `Log.i("CryptSetup", …)`，只說走了哪條路（`native` / `java` / `full-sync fallback`），**不印 key 或 IV 的內容**。
- `HumlaUDP implements Runnable, CryptSetupHandler.NativeCrypt`：
  - `setNativeDecryptIv(byte[] div)`：`mNativeUdpHandle != 0L && NativeAudio.udpEngineSetDecryptIv(handle, div)`。
  - `getNativeEncryptIv()`：handle 為 0 或 `udpEngineGetEncryptIv` 回 false 時回 null，否則回新的 16 byte 陣列。
- `HumlaConnection.messageCryptSetup`：把 `msg.hasX() ? msg.getX().toByteArray() : null` 交給 `CryptSetupHandler.apply(mCryptState, mUDP, …)`；結果不是 null 就送 `CryptSetup{client_nonce = 結果}`。`InvalidKeyException` 的處理不變。

- [ ] **Step 1: 寫失敗的測試**（`CryptSetupHandlerTest`，同 package；`CryptState` 用 `new CryptState(false)`，走純 Java cipher；`FakeNative` 記錄呼叫次數與參數，`setResult` / `encryptIv` 可設定）
  ```java
  @Test public void fullSetupSetsJavaKeysAndSyncsNative()        // 回 null；fake.syncCount == 1；crypt 的 enc/dec IV == cn/sn
  @Test public void serverNonceOnlyUpdatesOnlyNativeDecryptIv()  // 完整設定後 apply(null, null, sn2)：fake.decryptIvs == [sn2]；syncCount 仍 1；crypt.getDecryptIV() == sn2；回 null
  @Test public void serverNonceOnlyFallsBackToFullSyncWhenNativeRejects() // setResult=false → syncCount == 2
  @Test public void emptyRequestRepliesWithNativeEncryptIv()     // fake.encryptIv = X（≠ cn）→ 回 X
  @Test public void emptyRequestFallsBackToJavaIv()              // udp == null → 回 cn；fake.encryptIv == null → 回 cn
  @Test public void wrongSizeNoncesAreIgnored()                  // 15 byte 的 sn：沒有任何 fake 呼叫、crypt 不變、回 null
  ```

- [ ] **Step 2: 執行，確認失敗**

  Run: `./gradlew :libraries:humla:testDebugUnitTest --tests se.lublin.humla.net.CryptSetupHandlerTest`
  Expected: 編譯失敗（`CryptSetupHandler` 不存在）。

- [ ] **Step 3: 實作 `CryptSetupHandler`、`HumlaUDP` 的兩個方法，並把 `HumlaConnection.messageCryptSetup` 接上。**

- [ ] **Step 4: 執行，確認通過，並跑整個 humla 測試**

  Run: `./gradlew :libraries:humla:test` → 全部通過（`CryptStateTest`、`NativeAudioTest` 不能退步）。

- [ ] **Step 5: 裝置檢查（4G機器 udosmart）**：先建好兩個 ABI 的 `.so`，再 `./gradlew :app:assembleFossDebug`，用 `adb install -r` 安裝。`adb logcat -c` 後連上伺服器、講幾次話，然後關掉行動數據 10 s 讓 UDP 中斷超過 5 s、再打開，等 1 分鐘後再講話。`adb logcat -d | grep -E "CryptSetup|UDP connection"`：有出現 resync 時應該是 `native` 那條路，且沒有 `UDP connection thread failed`；恢復後的 PTT 對方要聽得到、延遲正常。沒有觸發 resync 也照記。結果寫在 commit message 內文。

- [ ] **Step 6: Commit**
  ```bash
  git add libraries/humla/src/main/java/se/lublin/humla/net/CryptSetupHandler.java libraries/humla/src/main/java/se/lublin/humla/net/HumlaUDP.java libraries/humla/src/main/java/se/lublin/humla/net/HumlaConnection.java libraries/humla/src/test/java/se/lublin/humla/net/CryptSetupHandlerTest.java
  git commit -m "fix(humla): keep the TX IV in Rust across CryptSetup resyncs"
  ```

### Task 4: AudioInput 在 join 逾時後不再釋放使用中的 AudioRecord

**Files:**
- Create: `libraries/humla/src/main/java/se/lublin/humla/audio/RecordReleaseGate.java`
- Modify: `libraries/humla/src/main/java/se/lublin/humla/audio/AudioInput.java:231-279`（start/stop/shutdown）、`:375-426`（`run`）
- Test: `libraries/humla/src/test/java/se/lublin/humla/audio/RecordReleaseGateTest.java`

**Interfaces:**
- Produces（package-private，方法都是 `synchronized`）：
  ```java
  final class RecordReleaseGate {
      void threadStarted();                  // startRecording 在 thread.start() 之前呼叫
      boolean shutdownMayRelease();          // 沒有執行緒在跑：回 true（呼叫端立刻釋放）；否則記下「待釋放」並回 false
      boolean threadExitingMustRelease();    // 執行緒結束時呼叫：標記為已結束，回傳是否有「待釋放」
  }
  ```
- `AudioInput`：
  - 新增 `private void releaseNativeResources()`：release aec / NoiseSuppressor / AGC / AudioRecord 並把欄位設為 null（現在 `shutdown()` :263-278 的內容）。
  - `run()` 一開始把 `mAudioRecord` 存到區域變數 `record`，之後一律用它；整個本體（包括 `getState() != STATE_INITIALIZED` 的提早 return）包在 `try/finally`，`finally` 裡照舊 stop，再 `if (mGate.threadExitingMustRelease()) releaseNativeResources();`。
  - `shutdown()`：`stopRecording()`；`if (mGate.shutdownMayRelease()) releaseNativeResources(); else Log.w(TAG, "record thread still running after join timeout; it releases AudioRecord on exit");`。

- [ ] **Step 1: 寫失敗的測試**
  ```java
  @Test public void neverStartedShutdownReleases()              { assertTrue(g.shutdownMayRelease()); }
  @Test public void threadExitedFirstShutdownReleases()          { g.threadStarted(); assertFalse(g.threadExitingMustRelease()); assertTrue(g.shutdownMayRelease()); }
  @Test public void threadStillRunningThreadReleasesOnExit()     { g.threadStarted(); assertFalse(g.shutdownMayRelease()); assertTrue(g.threadExitingMustRelease()); }
  @Test public void exactlyOneReleaserUnderRace()                // 10_000 輪：每輪新 gate、threadStarted()，兩條執行緒用 CyclicBarrier 同時呼叫 shutdownMayRelease / threadExitingMustRelease，兩個結果恰好一個 true
  ```

- [ ] **Step 2: 執行，確認失敗**

  Run: `./gradlew :libraries:humla:testDebugUnitTest --tests se.lublin.humla.audio.RecordReleaseGateTest`
  Expected: 編譯失敗（`RecordReleaseGate` 不存在）。

- [ ] **Step 3: 實作 `RecordReleaseGate` 並接進 `AudioInput`**（見 Interfaces）。

- [ ] **Step 4: 執行，確認通過**：`./gradlew :libraries:humla:test` → 全部通過。

- [ ] **Step 5: 手動檢查（文件化，不需重現）**：錄音執行緒要卡住超過 1.5 s，必須在強制 TCP 時遇到停滯的 TLS 寫入（Java 驗證報告 #5），無法穩定重現。在 G393（WIFI機器 239:5555）上做一般回歸：PTT 講話 → 斷線 → 重連 → 再講，`adb logcat -b crash -d` 必須是空的，`HumlaAudioInput` 的 `started`/`stopped` 成對出現。

- [ ] **Step 6: Commit**
  ```bash
  git add libraries/humla/src/main/java/se/lublin/humla/audio/RecordReleaseGate.java libraries/humla/src/main/java/se/lublin/humla/audio/AudioInput.java libraries/humla/src/test/java/se/lublin/humla/audio/RecordReleaseGateTest.java
  git commit -m "fix(humla): let the record thread release AudioRecord when shutdown times out"
  ```

### Task 5: App 小加固（OTA sha、單調時鐘冷卻、日誌上傳逾時與上限、換伺服器清空地圖）

**Files:**
- Modify: `app/src/main/java/se/lublin/mumla/update/OtaClient.java:137-151`（`handleInfo`）、`:185-191`（`startDownload`）
- Modify: `app/src/main/java/se/lublin/mumla/map/LocationSubscription.java:73-78`、`app/src/main/java/se/lublin/mumla/map/MapState.java:25-27`
- Modify: `app/src/main/java/se/lublin/mumla/service/GpsBeaconManager.java:146`、`:697-711`
- Modify: `app/src/main/java/se/lublin/mumla/util/LogUploadClient.java`（整個佇列邏輯）
- Modify: `app/src/main/java/se/lublin/mumla/map/LocationBook.java`
- Modify: `app/src/main/java/se/lublin/mumla/service/MumlaService.java:620-624`（建構 LogUploadClient）、`:700`（換伺服器）
- Test: `app/src/test/java/se/lublin/mumla/update/OtaClientTest.java`、`map/LocationSubscriptionTest.java`、`map/LocationBookTest.java`、`util/LogUploadClientTest.java`；Create: `app/src/test/java/se/lublin/mumla/service/GpsBeaconXtraCooldownTest.java`

**Interfaces:**
- `OtaClient`：`static boolean isValidSha256(String lowerHex)`，規則 `^[0-9a-f]{64}$`（在 `toLowerCase(Locale.US)` 之後檢查）。
  - `handleInfo`：sha 不是空字串但不合法 → `mListener.onFailed(FAIL_BAD_SHA256)`，不呼叫 `onInfo`，不碰任何檔案。空 sha 照舊（表示沒有更新）。
  - `startDownload`：在 `mkdirs` 之前檢查，不合法 → `onFailed(FAIL_BAD_SHA256)`。
- `LocationSubscription.cooldownRemainingMs()`：結果夾在 `[0, LOCATE_COOLDOWN_MS]`。`MapState` 改傳 `SystemClock::elapsedRealtime`。
- `GpsBeaconManager`：`static boolean isXtraInjectionDue(long nowElapsedMs, long lastInjectionElapsedMs)`：`last == NEVER` 時 true，否則 `now - last >= XTRA_INJECTION_INTERVAL_MS`。`mLastXtraInjectionMs` 初值改成 `NEVER`（否則開機後 6 小時內都不會注入），`maybeInjectXtra` 改用 `SystemClock.elapsedRealtime()` 與這個函式。
- `LogUploadClient`：
  - `public interface TimeoutScheduler { void schedule(Runnable task, long delayMs); }`
  - 建構子改成 `LogUploadClient(@NonNull Sender sender, @NonNull TimeoutScheduler scheduler)`（移除單參數版本）；`MumlaService` 傳 `(task, ms) -> AppExecutors.scheduled().schedule(task, ms, TimeUnit.MILLISECONDS)`。
  - 常數：`ACK_TIMEOUT_MS = 60_000L`、`MAX_ATTEMPTS = 3`、`MAX_QUEUED = 16`、`ERR_TIMEOUT = "timeout"`、`ERR_QUEUE_FULL = "queue full"`。
  - `Item` 加 `int attempts`。`pump` 每次送出成功：`attempts++`，排一個 `ACK_TIMEOUT_MS` 後的逾時工作，只在 `mInFlight == item && item.attempts == 排程當時的 attempts` 時生效。
  - 逾時：清掉 in-flight；`attempts < MAX_ATTEMPTS` 就 `addFirst` 放回佇列並 `pump`（重送）；否則 callback `ERR_TIMEOUT` 後 `pump` 下一筆。
  - `upload` 時佇列（不含 in-flight）已有 `MAX_QUEUED` 筆：踢掉最舊的非 crash 項目（callback `ERR_QUEUE_FULL`）；全部都是 crash 時，新項目不是 crash 就直接以 `ERR_QUEUE_FULL` 拒絕，是 crash 就踢掉最舊的 crash。crash 判斷用 `RemoteLogUploader.REASON_CRASH`。
- `LocationBook`：`public synchronized boolean setServer(String serverKey)`：與上次記下的 key 不同（包括第一次）時清空所有項目並記下新 key，有清掉東西才回 true。
- `MapState`：`public void onServerConnected(String serverKey)`：在既有的單執行緒 executor 上呼叫 `book.setServer`，回 true 就照 `onLocationMessage` 的方式在主執行緒通知 listeners（同一個 executor 保證舊伺服器的訊息先處理完）。
- `MumlaService.onConnectionSynchronized`：在 `MapState.get().setSender(...)` 之前，`getTargetServer()` 不是 null 時呼叫 `MapState.get().onServerConnected(host.toLowerCase(Locale.ROOT) + ":" + port)`。

- [ ] **Step 1: 寫失敗的測試**
  ```java
  // OtaClientTest
  @Test public void infoWithMalformedShaFails()       // onMessage(infoMsg(CURRENT+1, "../../x", APK_SIZE))：failures == [FAIL_BAD_SHA256]、infos 為空、sent 為空、dir 不存在
  @Test public void downloadWithMalformedShaFails()   // download(new Info(CURRENT+1, "1.2.3", "ab/../" + sha.substring(6), APK_SIZE))：同上
  @Test public void uppercaseShaStillAccepted()       // infoMsg(CURRENT+1, sha.toUpperCase(Locale.US), APK_SIZE)：infos.get(0).sha256() == sha、newer == [true]
  // LocationSubscriptionTest
  @Test public void cooldownClampedWhenClockGoesBackwards() // locateNow() 後 now -= 3_600_000 → cooldownRemainingMs() == 60_000
  // GpsBeaconXtraCooldownTest
  @Test public void neverInjectedIsDueRightAfterBoot()      // isXtraInjectionDue(5_000, NEVER) == true（NEVER 改成 package-private 給測試用）
  @Test public void withinSixHoursIsNotDue()                // (last + 6h - 1, last) == false
  @Test public void afterSixHoursIsDue()                    // (last + 6h, last) == true
  // LocationBookTest
  @Test public void serverChangeClearsBook()   // setServer("a:64738")；apply(snapshot(member("Amy")…))；setServer("b:64738") == true；people() 為空
  @Test public void sameServerKeepsBook()      // setServer("a:64738")；apply(...)；setServer("a:64738") == false；people().size() == 1
  // LogUploadClientTest（Fixture 改用 FakeScheduler：記錄 (task, delay)，測試手動觸發）
  @Test public void ackTimeoutResendsInFlight()          // upload A；scheduler 有 1 個 60_000 的工作；觸發 → sent.size() == 2、兩筆 request id 相同、callback 未被呼叫
  @Test public void ackTimeoutGivesUpAfterThreeAttempts()// A、B 依序 upload；連續觸發 A 的 3 次逾時 → A 的結果 == ERR_TIMEOUT，最後一筆 sent 是 B
  @Test public void staleTimeoutAfterAckIsIgnored()      // upload A、ack A、upload B、觸發 A 的舊逾時 → sent 數不變、B 仍在 in-flight（ack B 後 B 完成）
  @Test public void lateAckAfterResendCompletesOnce()    // request id ""：upload A、觸發逾時（重送）、ack("") 兩次 → A 的 callback 剛好一次、結果 null
  @Test public void fullQueueDropsOldestNonCrash()       // crash C0（in-flight）＋佇列 crash C1、manual M1..M15；再 upload M16 → M1 得到 ERR_QUEUE_FULL；依序 ack 後送出的 reason 不含 M1、含 C1
  @Test public void fullQueueOfCrashRejectsManual()      // in-flight＋16 筆 crash；upload manual → 立刻 ERR_QUEUE_FULL，16 筆 crash 都還在
  ```

- [ ] **Step 2: 執行，確認失敗**

  Run: `./gradlew :app:testFossDebugUnitTest --tests "se.lublin.mumla.update.OtaClientTest" --tests "se.lublin.mumla.map.*" --tests "se.lublin.mumla.util.LogUploadClientTest" --tests "se.lublin.mumla.service.GpsBeaconXtraCooldownTest"`
  Expected: 編譯失敗（`isXtraInjectionDue`、`setServer`、`TimeoutScheduler` 不存在）。

- [ ] **Step 3: 實作上面 Interfaces 所列的變更**（含 `MumlaService` 的兩處接線與 `MapState` 的時鐘）。

- [ ] **Step 4: 執行，確認通過**

  Run: `./gradlew :app:testFossDebugUnitTest :app:lintFossDebug` → 全部通過、lint 沒有新錯誤。

- [ ] **Step 5: Commit**
  ```bash
  git add app/src/main/java/se/lublin/mumla app/src/test/java/se/lublin/mumla
  git commit -m "fix(app): validate OTA sha, monotonic cooldowns, log upload ACK timeout and queue bound, clear map on server change"
  ```

### Task 6: CI 供應鏈：鎖版本、移除 keystore 快取、獨立的 OTA job

**Files:**
- Create: `tools/ota/version-info.sh`、`tools/ota/test-version-info.sh`
- Modify: `.github/workflows/build-apk.yml`（:47-48、:61-62、:72-77、:95-96、:132-149、:245-278）

**Interfaces:**
- Produces: `tools/ota/version-info.sh [<commit>]`（預設 `HEAD`，在目前目錄的 git repo 執行）印出三行，可直接附加到 `$GITHUB_OUTPUT`：
  ```
  version_code=<3070300 + git rev-list --count <commit>>
  version_name=<git describe --tags --match 'v*' --abbrev=0 <commit> 去掉開頭 v；沒有 tag 就 2.2.0>
  commit=<git rev-parse --short=7 <commit>>
  ```
  commit 解析不了時 exit 2。公式必須和 `app/build.gradle:68-100` 一致。Task 7 也用它。
- Produces: `build` job 的 `outputs.version_code` / `version_name` / `commit`（來自 `id: version` 那一步）。

- [ ] **Step 1: 寫失敗的測試** `tools/ota/test-version-info.sh`（bash，`set -euo pipefail`，在 `mktemp -d` 裡 `git init`，用 `git -c user.name=t -c user.email=t@example.invalid commit --allow-empty` 建 3 個 commit）：
  - 沒有 tag、HEAD：`version_code=3070303`、`version_name=2.2.0`、`commit=` 等於 HEAD 的前 7 碼
  - 在第 2 個 commit 打 `v1.4.0`：HEAD 的 `version_name=1.4.0`
  - 參數是第 1 個 commit：`version_code=3070301`、`version_name=2.2.0`
  - 參數是 `nope`：exit code 2
  - 全部通過印 `ok`，任何一項失敗印出差異並 exit 1

- [ ] **Step 2: 執行，確認失敗**

  Run: `bash tools/ota/test-version-info.sh`
  Expected: 失敗（`version-info.sh: No such file`）。

- [ ] **Step 3: 實作 `tools/ota/version-info.sh`**（`chmod +x`；git 記成可執行：`git update-index --chmod=+x`）。

- [ ] **Step 4: 執行，確認通過**：`bash tools/ota/test-version-info.sh` → `ok`。

- [ ] **Step 5: 修改 `build-apk.yml`**
  - 兩處 `npm install -g rust-anything` 改成 `npm install -g rust-anything@6.3.0`。
  - verify job 的 offline tiles 測試之後加一步 `bash tools/ota/test-version-info.sh`。
  - 刪掉 `Cache debug keystore` 這一步（:132-136）。
  - keystore 還原那一步：secret 為空時，`github.event_name != 'pull_request'` 就 `echo "::error::DEBUG_KEYSTORE_BASE64 is not set; refusing to sign with a new debug key (installed radios could not upgrade)"` 並 `exit 1`；PR 則印 notice，讓 Gradle 自己產生臨時 key。不印 secret 內容。
  - build job 新增 `id: version` 的步驟：`tools/ota/version-info.sh >> "$GITHUB_OUTPUT"`，並在 job 宣告 `outputs:`。
  - 從 build job 移除 OTA 推送與 `Remove OTA key material` 兩步（:245-278）。
  - 新 job `ota-push`：
    - `needs: build`；`if: github.event_name == 'push' && github.ref == 'refs/heads/master'`；`runs-on: ubuntu-latest`；`timeout-minutes: 20`；`permissions: contents: read`。
    - 步驟只有：`actions/checkout`（`sparse-checkout: tools/ota`、`fetch-depth: 1`、`persist-credentials: false`）→ `actions/download-artifact`（`name: mumla-debug-apk`、`path: dist`）→ 推送 → `if: always()` 刪除 key 檔。
    - 這兩個 action 用完整 commit SHA 鎖定（`uses: actions/checkout@<40 碼 sha> # v4`）；SHA 用 `gh api repos/actions/checkout/commits/v4 --jq .sha`（download-artifact 同理）查。
    - 推送那一步：env 只放 `OTA_SSH_KEY`、`OTA_TARGETS`、`OTA_KNOWN_HOSTS` 與 `needs.build.outputs.*`；沒有 secret 時照舊 notice 後 `exit 0`；key 檔寫法照舊（`umask 077`、`$RUNNER_TEMP`）；最後執行 `tools/ota/push-ota.sh "$APK_FILE" "$VERSION_CODE" "$VERSION_NAME" "$COMMIT"`。
    - 不跑 npm、cargo、gradle、setup-java 或 rust-toolchain。

- [ ] **Step 6: 驗證 workflow**
  - `MSYS_NO_PATHCONV=1 docker run --rm -v "$(cygpath -w "$PWD"):/repo" -w /repo rhysd/actionlint:latest` → 沒有輸出
  - `grep -c "rust-anything@6.3.0" .github/workflows/build-apk.yml` → `2`；`grep -n "actions/cache" .github/workflows/build-apk.yml` → 沒有結果
  - `grep -n "OTA_SSH_KEY\|OTA_TARGETS\|OTA_KNOWN_HOSTS" .github/workflows/build-apk.yml` → 只出現在 `ota-push` job 的範圍內
  - `bash tools/ota/test-push-ota.sh`（需要 RustPTT-Server repo 與 docker）照舊通過；環境沒有 RustPTT-Server 時在 commit message 註明「未跑」。

- [ ] **Step 7: Commit**
  ```bash
  git add tools/ota/version-info.sh tools/ota/test-version-info.sh .github/workflows/build-apk.yml
  git commit -m "ci: pin rust-anything, drop the keystore cache, push OTA from an isolated job"
  ```

### Task 7: 手動 promote 到 production 的 workflow 與文件

**Files:**
- Create: `.github/workflows/promote-ota.yml`
- Modify: `README.md:157-165`（〈方式一〉）、`AGENTS.md` 〈3. Wait for GitHub Actions Cloud Build〉一節

**Interfaces:**
- Consumes: Task 6 的 `tools/ota/version-info.sh`；既有 `tools/ota/push-ota.sh`；build-apk 的 artifact `mumla-debug-apk`（保留 30 天）。
- `promote-ota.yml`：
  - `name: Promote OTA to production`；`on: workflow_dispatch`，輸入 `run_id`（`required: false`、`default: ""`，說明「build-apk run id；留空 = 最新一次成功的 master push」）。
  - `permissions: contents: read, actions: read`；`concurrency: { group: promote-ota, cancel-in-progress: false }`。
  - 單一 job：`if: github.ref == 'refs/heads/master'`、`timeout-minutes: 20`。
  - 步驟依序：
    1. 檢查 secrets：`OTA_PROD_TARGETS` 為空 → `::error::OTA_PROD_TARGETS secret is not set (Settings → Secrets and variables → Actions); nothing was pushed` 並 exit 1；`OTA_SSH_KEY` / `OTA_KNOWN_HOSTS` 為空同理。
    2. 決定 run：`GH_TOKEN: ${{ github.token }}`；輸入空白時用 `gh run list --workflow build-apk.yml --branch master --event push --status success --limit 1 --json databaseId --jq '.[0].databaseId'`；輸入的 run id 只能是數字。接著用 `gh run view "$RUN_ID" --json event,headBranch,conclusion,headSha,path` 驗證 `event == push`、`headBranch == master`、`conclusion == success`、`path == .github/workflows/build-apk.yml`，任一不符就 `::error::` 說明哪一項並 exit 1。輸出 `run_id`、`head_sha`。
    3. `actions/checkout`（`fetch-depth: 0`、`persist-credentials: false`，用目前 master，跑腳本與算版本用）。
    4. `actions/download-artifact`（`name: mumla-debug-apk`、`path: dist`、`run-id`、`github-token: ${{ github.token }}`）；接著檢查 `dist/*.apk` 存在，否則 `::error::` 說明 artifact 可能已過 30 天。
    5. `tools/ota/version-info.sh "$HEAD_SHA" >> "$GITHUB_OUTPUT"`。
    6. 推送：key 檔寫法同 `ota-push` job；`OTA_TARGETS="$OTA_PROD_TARGETS" tools/ota/push-ota.sh "$APK" "$VERSION_CODE" "$VERSION_NAME" "$COMMIT"`；在 `$GITHUB_STEP_SUMMARY` 寫上 run id、commit、versionCode（不寫目標主機）。
    7. `if: always()` 刪除 key 檔。
  - checkout / download-artifact 用與 Task 6 相同的 SHA 鎖定。
- 文件（繁體中文，與 README 一致）：
  - master 每次 push 只自動推到 `OTA_TARGETS`（staging，NAS）；production VPS 的 `host:port` 要從 `OTA_TARGETS` 移到新的 secret `OTA_PROD_TARGETS`（`OTA_KNOWN_HOSTS` 必須含 VPS 的 host key）。
  - 手機推 production：GitHub app → RustPTT repo → Actions → 「Promote OTA to production」→ Run workflow → `run_id` 留空（= 最新成功的 master build）或填指定的 run → Run。
  - artifact 只保留 30 天；更舊的版本要重跑 build。
  - 非 PR 的 build 沒有 `DEBUG_KEYSTORE_BASE64` 會直接失敗（README :165 那段改寫成「必要」）。

- [ ] **Step 1: 寫 `promote-ota.yml`。**

- [ ] **Step 2: 驗證**：`MSYS_NO_PATHCONV=1 docker run --rm -v "$(cygpath -w "$PWD"):/repo" -w /repo rhysd/actionlint:latest` → 沒有輸出；`grep -n "OTA_PROD_TARGETS" .github/workflows/build-apk.yml` → 沒有結果（production 只在 promote workflow）。

- [ ] **Step 3: 更新 README 與 AGENTS.md**（內容見 Interfaces）。

- [ ] **Step 4: Commit**
  ```bash
  git add .github/workflows/promote-ota.yml README.md AGENTS.md
  git commit -m "ci: add a manual promote-ota workflow that pushes a verified master build to production"
  ```

- [ ] **Step 5: 合併後手動檢查（記在 PR 描述，合併前無法在預設分支外觸發）**
  - `OTA_PROD_TARGETS` 未設定時 Run workflow → 失敗，訊息就是 Step 1 那句，沒有推送。
  - 填一個 PR 的 run id → 在「決定 run」那步以 `event` 不符失敗。
  - 一次 master push 的 run 中，`ota-push` job 的 log 沒有 npm/cargo/gradle 步驟；一個 PR run 的圖上沒有 `ota-push` job。

## 最終驗證

- [ ] `cargo test --manifest-path rust/mumla-native/Cargo.toml` 與 `cargo clippy --manifest-path rust/mumla-native/Cargo.toml --all-targets -- -D warnings` 通過。
- [ ] `cargo build --release --manifest-path rust/mumla-native/Cargo.toml` 後，`./gradlew :libraries:humla:test :app:testFossDebugUnitTest :app:lintFossDebug :app:assembleFossDebug` 全部通過，`NativeAudioTest` 的新測試沒有被 skip。
- [ ] 兩個 ABI 的 `.so` 已重建（Global Constraints 的指令），APK 裝到 4G機器 與 WIFI機器：開啟、連線、PTT 雙向、斷線重連，`adb logcat -b crash -d` 為空；versionCode 比裝置上原有的大，且 `adb install -r` 沒有 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（簽章未變）。
- [ ] `bash tools/ota/test-version-info.sh` → `ok`；兩個 workflow 過 actionlint。
