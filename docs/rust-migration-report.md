# Mumla PoC 對講機 APK — Rust 化最佳化與 `rust-anything` 遷移報告

> 目標硬體：**Anysecu G393**（Qualcomm MSM8909 / ARMv7 Cortex-A7 / Android 8.1 Go API 27 / 391 MB RAM / 128×160 螢幕，韌體顯示覆寫 200×240 @ 80dpi）
> 基準分支：`master`（`68d25d8`）→ 工作分支：`YangSamT9/rust`（主倉）、`feat/rust-ocb-aes128`（`libraries/humla` submodule）

---

## 1. 全倉 `rust-anything analyze` 評估結果

使用 `erkamyaman/rust-anything`（Windows NDK 修復版 `#82b64aba`）對專案分層執行依賴分析：

| 掃描範圍 | 檔案數 | 總行數 | 分析結論與建議策略 |
| --- | ---: | ---: | --- |
| 全倉（含 `humla-spongycastle` 等外部模組） | 2,939 | 368,981 | 由 `libraries/humla/libs/humla-spongycastle` 主導體積，適合抽離加密/憑證與編解碼依賴 |
| `app/src/main/java/**` | 81 | 13,730 | 含 4 個單元，強耦合 `android.*` / `androidx.*` / UI 與系統服務，應維持 Java/Android 框架層 |
| `libraries/humla/src/main/java/**`（排除 `protobuf`） | 70 | 8,355 | 含 3 個核心單元；識別出 `com.google.protobuf`、`org.spongycastle`、`com.googlecode.javacpp`（JavaCPP 0.7）與 `org.minidns` 等主要優化標的 |

### 為什麼選用「雙層橋接」而非單純生成 JSON Bridge？
- **`rust-anything` 的強制驗證價值**：透過 pure-Java 參考實作配合 `rust-anything record` / `diff` / `gate`，可對 348 組邊界測試（含全區段與異常輸入）進行位元級比對，確保搬遷零回歸風險。
- **語音即時熱路徑不可序列化 JSON**：對講機每秒雙向收發大量 OCB-AES128 語音封包（20ms~60ms 一幀）。若每次呼叫經過 `rust-anything` 的 JSON 或 binary wire 封裝，會造成嚴重序列化與堆積分配開銷；因此在通過 `rust-anything` 同等性檢查的同一個 Rust crate 內，額外提供零堆積配置、預展開金鑰排程的 fast-JNI 介面 [`OcbAes128Native`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/OcbAes128Native.java)。

---

## 2. Phase 1 架構與實作細節（OCB-AES128 語音加密核心）

### 2.1 雙層 Crate 與安全隔離設計
1. **純 Java 參考接縫** — [`OcbAes128Core.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/ocb-aes128-ref/src/main/java/se/lublin/humla/net/OcbAes128Core.java)：
   - 僅掛載於 `libraries/humla` 的 `sourceSets.test.java`（[`libraries/humla/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/build.gradle#L73)），**不進入正式 APK DEX**，避免影響正式包體積與結構。
2. **Rust Port & 批次化引擎** — [`rust/ocb-aes128-rs/`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/ocb-aes128-rs/Cargo.toml)：
   - [`src/ocb.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/ocb-aes128-rs/src/ocb.rs)：以 `#![forbid(unsafe_code)]` 實作安全 Rust OCB-AES128，支援 **8-block（128 位元組）批次加解密**（`encrypt_blocks` / `decrypt_blocks`）與 **`u128` 位移運算（`s2_u128` / `s3_u128`）**、**In-Place 加解密**，搭配 Rust `aes = "0.8"`（x86_64 自動啟用 AES-NI；32 位元 ARM Cortex-A7 使用 fixslice32 雙區塊位元切片）。
   - [`src/port.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/ocb-aes128-rs/src/port.rs)：提供 `rust-anything` 所需的無 `unsafe` Port 介面，與 `OcbAes128Core` 保持相同參數檢核語意。
   - [`src/jni_fast.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/ocb-aes128-rs/src/jni_fast.rs)：
     - 使用 `OnceLock<RwLock<Vec<Option<OcbAes128Cipher>>>>` 快取預展開的 AES-128 金鑰排程，消除每封包 AES key setup 與 `Arc::clone` 原子計數開銷，並允許收發執行緒併發持有讀鎖。
     - 對 `<= 1536` 位元組封包採用單一未初始化堆疊緩衝 `[MaybeUninit<u8>; 1536]`（消除優化前每組加解密 12 KB 的 `memset` 零填補與 `i8`/`u8` 雙重複製）。
     - 直接以 `GetByteArrayRegion` / `SetByteArrayRegion` 讀寫並檢查清除 JNI 異常，將單次加/解密呼叫減為 **4 次 JNI 呼叫**（無冗餘 `GetArrayLength`）。
3. **Android 整合與 Graceful Fallback**：
   - `minSdkVersion` 由 `21` 調升至 **`26`**（[`app/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/build.gradle)、[`libraries/humla/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/build.gradle#L95)），匹配 Android 8.1 Go（API 27）與 `rust-anything --profile android --api 26`。
   - [`CryptState.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/CryptState.java) 預設啟用 native fast-JNI（可切換 `new CryptState(false)`），支援 re-key 時釋放舊 handle 與 `close()` 自動清理；當 `.so` 不可用時自動退回 Java JCA，保持可用性。
   - [`HumlaConnection.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/HumlaConnection.java) 於斷線時呼叫 `mCryptState.close()` 釋放 native handle。
   - [`app/proguard-rules.pro`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/proguard-rules.pro#L10) 新增 `-keep class se.lublin.humla.net.OcbAes128Native { *; }` 防止 R8 裁剪 JNI 進入點。
   - [`app/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/build.gradle) 啟用 `packaging { jniLibs { useLegacyPackaging = true } }`，解決 API 23+ 預設關閉 `.so` 壓縮導致 OTA 體積暴增的問題（同時維持 `.so` 內部 16 KB ELF 對齊）。
   - [`.github/workflows/build-apk.yml`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/.github/workflows/build-apk.yml) 已加入 `verify`（host 編譯 + `rust-anything gate` + 單元測試 + Lint）與 `build`（NDK 27 + ARMv7/ARM64 `.so` 交叉編譯 + APK 產出）。

---

## 3. 驗證結果與基準效能（Optimization Before vs After）

### 3.1 完整驗證清單（全部於最後一次修改後重跑通過）
- `cargo fmt` & `cargo clippy --all-targets -- -D warnings`：0 警告通過。
- `cargo test --manifest-path rust/ocb-aes128-rs/Cargo.toml`：2/2 通過（NIST FIPS-197 AES-128 測試向量 + 含 0/1/5/15/16/17/31/32/33/64/128/129/256/512 位元組跨 8-block 邊界的 in-place 與 out-of-place 來回加解密驗證）。
- `rust-anything gate rust/ocb-aes128-rs`：**19/19 項檢查全數通過（`Gate passed`）**，**348/348 筆錄製差異案例完全一致**，17 處 `unsafe` 皆具備行前 `// SAFETY:` 註解，無無保護 panic/unwrap。
- `rust-anything build --profile android --abi armeabi-v7a --abi arm64-v8a --api 26`：雙 ABI `.so` 編譯與 3 個 JNI 符號檢查通過。
- `python -m unittest discover -s tools/mumla-hub -v`：11/11 OK。
- `./gradlew :libraries:humla:test --rerun-tasks`：**Debug 30/30、Release 30/30 測試全數通過**（其中 [`CryptStateTest`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/test/java/se/lublin/humla/test/CryptStateTest.java) 11 項含 `OcbAes128Core` / Java JCA / Rust fast-JNI 三向位元一致性與 Rust↔Java 雙向封包互通）。
- `./gradlew :app:testFossDebugUnitTest --rerun-tasks`：**7 個測試套件共 54/54 測試全數通過**。
- `./gradlew :app:lintFossDebug :app:assembleFossDebug`：Lint 與 APK 組裝皆通過。

### 3.2 `CryptStateTest` 吞吐量基準（x86_64 HotSpot JVM，2,000 次暖機後 10,000 次加密+解密配對）

| 測試負載 | 優化前 Rust (`opt-level="z"`, 單區塊, 6KB memset, Arc) | 優化後 Rust Debug (`opt-level=3` crypto, 8-block, MaybeUninit in-place) | 優化後 Rust Release |
| --- | --- | --- | --- |
| **128B**（典型短語音幀） | Java `12.52 ms` (`1251 ns`) / Rust `19.44 ms` (`1944 ns`) → **0.64x** | Java `12.31 ms` (`1230 ns`) / Rust `8.20 ms` (`820 ns`) → **1.50x** | Java `11.54 ms` (`1154 ns`) / Rust `6.37 ms` (`636 ns`) → **1.81x** |
| **512B**（長負載） | Java `29.14 ms` (`2914 ns`) / Rust `44.65 ms` (`4465 ns`) → **0.65x** | Java `35.55 ms` (`3554 ns`) / Rust `5.15 ms` (`514 ns`) → **6.90x** | Java `30.03 ms` (`3002 ns`) / Rust `5.20 ms` (`519 ns`) → **5.78x** |

> **誠實說明（硬體實測邊界）**：上述 `[CryptStateBench]` 吞吐量數據皆量測於本機 x86_64 Windows HotSpot JVM；Anysecu G393 實機目前已完成安裝、自動連線、`libocb_aes128_rs.so` 載入映射與 `dumpsys meminfo` 驗證（見第 3.3 節），但 ARMv7 Cortex-A7 上實際封包加密微基準數據與雙向通話 PTT 音質體驗仍需透過對講機實測驗證。

### 3.3 Anysecu G393 實體機驗證結果（2026-12-16 接線實測）
- **裝置資訊**：`udosmart`（型號 `G393`，Android `8.1.0` / API `27`，ABI `armeabi-v7a,armeabi`）。
- **原地升級安裝**：透過 `adb install -r` 成功由 `versionCode=3071595`（`minSdk 21`）就地升級至 `3071596`（`minSdk 26`），沿用同組 Debug 簽章（SHA-1 `08a6d354453a58905f63a72df32772750d41f641`），完整保留既有伺服器組態與憑證。
- **崩潰與連線狀態**：`adb logcat -b crash -d` 無任何崩潰紀錄；啟動後自動連線至 Mumble 伺服器 `106.104.117.28:64738`、收訖 `IN: CryptSetup`、完成認證並自動加入頻道 `0`，`logcat` 無任何 `UnsatisfiedLinkError`、`dlopen` 或加解密錯誤。
- **Rust 原生函式庫實際載入確認**：
  - 解壓縮驗證：`/data/app/se.lublin.mumla-Kt9trlw9UoHQ_-M0BYC0EQ==/lib/arm/libocb_aes128_rs.so`（`392,968 B`）已就緒。
  - 執行期映射（`run-as se.lublin.mumla cat /proc/2270/maps`）：確認 **`libocb_aes128_rs.so`** 已實際載入至 PID `2270` 位址空間（`8e240000-8e2ac000`，含 `r-xp` 可執行代碼段）。
- **`dumpsys meminfo se.lublin.mumla` 前後觀測**：
  - 安裝前背景待機基線（PID `1405`）：`TOTAL PSS = 83,749 KB`（`Java Heap 10,060 KB`、`Native Heap 2,484 KB`、已交換至 zram `SwapPss = 50,865 KB`）。
  - 安裝並自動連線執行後（PID `2270`）：`TOTAL PSS = 85,084 KB`（`Java Heap 5,888 KB`、`Native Heap 34,768 KB`、`Code 16,420 KB`、`SwapPss = 16,871 KB`）。
  - 總 PSS 約落在 `85 MB`（`Java Heap` 由待機基線 `10,060 KB` 降至 `5,888 KB`），等待對講機雙向 PTT 通話實測確認穩定度與延遲體感。

---

## 4. APK 體積解剖與壓縮優化成果

將 `minSdkVersion` 從 `21` 提升至 `26` 時，AGP 會預設將 `extractNativeLibs` 設為 `false`，造成 `.so` 以未壓縮狀態封裝。在 [`app/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/build.gradle) 補上 `useLegacyPackaging = true` 後，體積變化如下：

| 建置階段 | `mumla-foss-debug.apk` 總大小 | 與 Baseline 差異 | 說明 |
| --- | ---: | ---: | --- |
| **Baseline**（`master`，`minSdk 21`） | `10,544,310 B`（`10.056 MiB`） | `0 B` | 含 `libjniopus.so` + `libjnispeex.so`（已壓縮） |
| **優化前**（`minSdk 26`，未設 `useLegacyPackaging`） | `12,105,944 B`（`11.545 MiB`） | `+1,561,634 B`（`+1.49 MiB`） | 既有的 Opus/Speex `.so` 與新增的 Rust `.so` 皆未壓縮 |
| **優化後**（`minSdk 26` + `useLegacyPackaging = true`） | **`10,873,524 B`（`10.370 MiB`）** | **`+329,214 B`（`+321.5 KiB` / `+3.1%`）** | 較未壓縮階段縮減 **`1,232,420 B`（`1.18 MiB`）** |

### 最新 APK 主要組成（實測 `mumla-foss-debug.apk` Zip 條目）
- **`classes.dex` + `classes2.dex`**：原始 `10,980,312 B` → 壓縮 **`4,938,223 B`**（`classes.dex` `4,500,319 B` + `classes2.dex` `437,904 B`）
- **`res/`**（990 項）：原始 `5,989,723 B` → 壓縮 **`3,541,441 B`**
- **`lib/`**（6 個 `.so`，已全部壓縮）：原始 `2,663,984 B` → 壓縮 **`1,445,545 B`**
  - `lib/arm64-v8a/libocb_aes128_rs.so`：`598,632 B` → 壓縮 **`306,977 B`**
  - `lib/armeabi-v7a/libocb_aes128_rs.so`：`392,968 B` → 壓縮 **`256,338 B`**
  - `lib/arm64-v8a/libjniopus.so`：`606,040 B` → `316,393 B`；`libjnispeex.so`：`480,488 B` → `221,531 B`
  - `lib/armeabi-v7a/libjniopus.so`：`339,876 B` → `207,888 B`；`libjnispeex.so`：`245,980 B` → `136,418 B`
- **`resources.arsc`**：`691,752 B`

---

## 4.5 Phase 3 完成實況（移除 `humla-spongycastle` 與統一 `libmumla_native.so`）

### 架構與實作設計
1. **純安全 Rust 憑證引擎** — [`rust/mumla-cert/`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-cert/Cargo.toml)（`#![forbid(unsafe_code)]`）：
   - [`src/asn1.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-cert/src/asn1.rs)：支援 **DER 與 BER（含 SpongyCastle `BEROutputStream` / `BEROctetString` 不定長編碼）**，含巢狀深度上限（32 層）與尺寸保護（4 MiB）。
   - [`src/x509.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-cert/src/x509.rs)：X.509 v3 DER 憑證建置器（RFC 5280 `UTCTime` / `GeneralizedTime`、`sha256WithRSAEncryption`）。
   - [`src/pkcs12.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-cert/src/pkcs12.rs)：完整 RFC 7292 PKCS#12 解碼/編碼器，同時相容：
     - **舊版 SpongyCastle `.p12`**：BER 不定長格式、`pbeWithSHAAnd3-KeyTripleDES-CBC` / `2-KeyTripleDES`、`pbeWithSHAAnd40BitRC2-CBC` / `128BitRC2`、SHA-1/256/384/512 `MacData` 與 `wrongPKCS12Zero` 空密碼慣例。
     - **Mumble 桌面端 `.p12`**：未加密 `KeyBag`（`1.2.840.113549.1.12.10.1.1`）與 `localKeyId` 葉憑證排序。
     - **現代 PBES2 格式**：以 **PBKDF2-HMAC-SHA256 + AES-256-CBC** 加密 `pkcs8ShroudedKeyBag` / `EncryptedData` 並附帶 HMAC-SHA256 `MacData`。
2. **統一單一原生程式庫** — [`rust/mumla-native/`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-native/Cargo.toml)（`libmumla_native.so`）：
   - 將 `ocb-aes128-rs` 保持純淨以持續通過 `rust-anything gate`（19/19、348/348 案例完全一致、`1.6x`），並由 `mumla-native` 將 OCB-AES128 fast-JNI 與 [`Pkcs12CertNative`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/Pkcs12CertNative.java) 彙整進單一 `libmumla_native.so`（`OcbAes128Native` 與 `Pkcs12CertNative` 共用一次 `System.loadLibrary("mumla_native")`）。
3. **徹底抽離 SpongyCastle Java 依賴**：
   - 新增 [`Pkcs12CertStore.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/Pkcs12CertStore.java)，改寫 [`HumlaCertificateGenerator.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/HumlaCertificateGenerator.java)、[`HumlaSSLSocketFactory.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/HumlaSSLSocketFactory.java)（新增 `SingleCertX509KeyManager` 支援 RSA/EC/DSA/Ed25519 TLS 1.2 握手）、[`HumlaConnection.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/net/HumlaConnection.java)、[`MumlaActivity.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/src/main/java/se/lublin/mumla/app/MumlaActivity.java)（`formatColonHex`）與 [`CertificateImportActivity.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/src/main/java/se/lublin/mumla/preference/CertificateImportActivity.java)。
   - 從 [`libraries/humla/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/build.gradle)、[`app/proguard-rules.pro`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/proguard-rules.pro) 與 [`.github/workflows/build-apk.yml`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/.github/workflows/build-apk.yml) 移除全部 `humla-spongycastle` JAR、`com.madgag.spongycastle:core:1.51.0.0` 及 `-keep class org.spongycastle.**`。

### Phase 3 實測瘦身與驗證比較表

| 指標項目 | Baseline (`master`) | Phase 1（僅 OCB） | **Phase 3（移除 SpongyCastle + `libmumla_native.so`）** | 相較 Baseline 變化 |
| --- | ---: | ---: | ---: | ---: |
| **`mumla-foss-debug.apk` 總大小** | `10,544,310 B` (`10.056 MiB`) | `10,873,524 B` (`10.370 MiB`) | **`9,311,641 B` (`8.880 MiB`)** | **`-1,232,669 B` (`-1.18 MiB` / `-11.7%`)** |
| **DEX 檔案結構與原始大小** | `classes.dex` + `classes2.dex` (`10.64 MB` 壓縮級相近) | `10,980,312 B` 原始 (`classes.dex` + `classes2.dex`) | **單一 `classes.dex` (`7,585,984 B` 原始)** | **消除 multi-dex，`classes2.dex` 歸零（較 Phase 1 `-30.9%` / `-3.24 MiB`）** |
| **DEX 壓縮大小** | ~`4.79 MB` | `4,938,223 B` | **`3,414,855 B`** | **較 Phase 1 `-1,523,368 B` (`-1.45 MiB` / `-30.8%`)** |
| **Rust `.so`（`arm64-v8a`，16KB 對齊）** | `—` | `598,632 B` → `306,977 B` 壓縮 | **`510,456 B` → `283,063 B` 壓縮** | 含 PKCS#12/X.509 反更精簡 |
| **Rust `.so`（`armeabi-v7a`）** | `—` | `392,968 B` → `256,338 B` 壓縮 | **`383,776 B` → `255,680 B` 壓縮** | 單一 `.so` 全包 |

- **全自動驗證（全數於最後編輯後重跑通過）**：
  - `rust/mumla-cert`：`cargo fmt --check`、`clippy -D warnings`、`cargo test` **4/4** 通過。
  - `rust/ocb-aes128-rs`：`rust-anything gate` **19/19 通過**（348/348 一致）。
  - `rust/mumla-native`：`clippy -D warnings`、Host + Android `arm64-v8a`（`0x4000` 對齊）/`armeabi-v7a` 交叉編譯與 `llvm-nm` 8 個 JNI 符號驗證通過。
  - `tools/mumla-hub`：**11/11 OK**；`:libraries:humla:test --rerun-tasks`：**35/35 Debug + 35/35 Release 通過**（[`Pkcs12CertStoreTest`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/test/java/se/lublin/humla/test/Pkcs12CertStoreTest.java) 5 項含真實遺留 SpongyCastle `.p12` 黃金測試檔比對、JDK `KeyStore("PKCS12")` 互通、未加密 `KeyBag`、錯密碼 `WrongPasswordException`；`CryptStateTest` 11 項含基準 Debug **`1.89x` @ 128B / `5.72x` @ 512B**、Release **`1.78x` @ 128B / `5.36x` @ 512B**）；`:app:testFossDebugUnitTest --rerun-tasks`：**54/54 通過**；`:app:lintFossDebug` 與 `:app:assembleFossDebug` 通過。
- **Anysecu G393 實體機 Phase 3 驗證（`udosmart` / Android 8.1.0 API 27 / `versionCode=3071597`）**：
  - `adb install -r` 原地升級成功，零崩潰（`logcat -b crash -d` 為空），無 `ClassNotFoundException` / `NoClassDefFoundError` / `UnsatisfiedLinkError`。
  - 自動完成 TLS 連線至 `106.104.117.28:64738`（含 `mumla-store.bks` 自訂信賴庫）、收訖 `IN: CryptSetup`、認證並自動進入頻道 `0`。
  - `/proc/3566/maps` 確認已載入 `/data/app/.../lib/arm/libmumla_native.so`（`383,776 B`，舊 `libocb_aes128_rs.so` 已移除）。
  - `dumpsys meminfo se.lublin.mumla`（PID `3566`）：`.dex mmap = 10,634 KB`（Clean `9,404 KB`，較 Phase 1 PID `2270` `11,070 KB` / `9,864 KB` 下降）、`Code = 16,220 KB`（vs `16,420 KB`）、`Java Heap = 6,544 KB`、`Native Heap = 37,088 KB`、`TOTAL PSS = 86,229 KB`（熱機連線狀態，`SwapPss = 15,105 KB`）。

---

## 5. Phase 2 完成實況（移除 `JavaCPP 0.7` 與整合 Opus/Speex 音訊管線）

### 架構與實作設計
1. **Rust 音訊與 C 靜態封裝引擎** — [`rust/mumla-audio/`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-audio/Cargo.toml)：
   - [`build.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-audio/build.rs) 透過 `cc` crate 直接以 `-DFIXED_POINT`、`-fvisibility=hidden`、`-ffunction-sections`、`-fdata-sections` 及空白 `OPUS_EXPORT=` / `EXPORT=` 編譯既有 vendored Opus 與 Speex C 原始碼（包含 `repacketizer.c`）及 ABI 安全的非可變參數 [`csrc/audio_shim.c`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-audio/csrc/audio_shim.c)，消除跨 ABI（ARMv7 / ARM64 / Windows x64）結構與可變參數風險，並將所有內部 C 符號隱藏於靜態庫內不外洩。
   - [`src/lib.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-audio/src/lib.rs) 提供安全 RAII `Send` 包裝（`OpusEncoder`、`OpusDecoder`、`JitterBuffer`、`SpeexPreprocessor`、`SpeexResampler`、`SpeexDecoder` 及封包檢查函式），維持與 `Android.mk` `-DFIXED_POINT` 完全一致的 DSP 行為（Opus VoIP 編碼、Speex `-30 dB` 降噪/去殘響、3x 重取樣、適應性 JitterBuffer 與 PLC）。
2. **統一 Fast-JNI 音訊橋接** — [`jni_audio.rs`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/rust/mumla-native/src/jni_audio.rs) 與 [`NativeAudio.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/audio/NativeAudio.java)：
   - 以執行緒安全的 `HandleTable<T>`（`OnceLock<RwLock<Vec<Option<Arc<Mutex<T>>>>>>`，取得 instance lock 即刻釋放全域讀鎖，多發言串流互不阻塞）管理原生控制碼。
   - 正常語音幀採用堆疊暫存緩衝，在 Java 端以 `NativeAudio.jitterBufferPut` / `NativeAudio.jitterBufferGet` 單次 JNI 往返取代舊版 JavaCPP 的 `Pointer` 反射層、`IntPointer` 及 `AudioOutputSpeech` 每物件兩塊 `ByteBuffer.allocateDirect(4096)` 配置；解碼端針對帶陣列的 `ByteBuffer` 採零複製偏移存取。
3. **全面汰除 JavaCPP 0.7 與舊預編譯 `.so`**：
   - 重構 [`OpusEncoder.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/audio/encoder/OpusEncoder.java)、[`PreprocessingEncoder.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/audio/encoder/PreprocessingEncoder.java)、[`ResamplingEncoder.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/audio/encoder/ResamplingEncoder.java) 與 [`AudioOutputSpeech.java`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/main/java/se/lublin/humla/audio/AudioOutputSpeech.java)。
   - 刪除 `libraries/humla/src/main/java/se/lublin/humla/audio/javacpp/{Opus,Speex}.java` 及全部 4 個 ABI 共 8 顆舊預編譯 `libjniopus.so` / `libjnispeex.so`。
   - 從 [`libraries/humla/build.gradle`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/build.gradle) 移除 `com.googlecode.javacpp:javacpp:0.7`，更新 [`app/proguard-rules.pro`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/proguard-rules.pro) 移除 JavaCPP keep 規則並新增 `-keep class se.lublin.humla.audio.NativeAudio { *; }`，並更新 [`.github/workflows/build-apk.yml`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/.github/workflows/build-apk.yml) 加入 `mumla-audio` 驗證與 NDK C+Rust `CC_*`/`AR_*` 交叉編譯及 `--gc-sections`。

### 全四階段演進與 Phase 2 實測總比較表

| 指標項目 | Baseline (`master`) | Phase 1（僅 OCB） | Phase 3（移除 SpongyCastle） | **Phase 2（移除 JavaCPP + 全統一 `libmumla_native.so`）** | 相較 Baseline 變化 |
| --- | ---: | ---: | ---: | ---: | ---: |
| **`mumla-foss-debug.apk` 總大小** | `10,544,310 B` (`10.056 MiB`) | `10,873,524 B` (`10.370 MiB`) | `9,311,641 B` (`8.880 MiB`) | **`8,967,122 B` (`8.552 MiB`)** | **`-1,577,188 B` (`-1.50 MiB` / `-14.96%`)** |
| **DEX 檔案與原始大小** | `classes.dex` + `classes2.dex` | `10,980,312 B`（2 個 DEX） | `7,585,984 B`（單一 DEX） | **`7,372,288 B`（單一 `classes.dex`）** | **較 Phase 1 `-3,608,024 B`（`-32.9%`）** |
| **DEX 壓縮大小** | ~`4.79 MB` | `4,938,223 B` | `3,414,855 B` | **`3,313,011 B`** | **較 Phase 1 `-1,625,212 B`（`-32.9%`）** |
| **APK 內 `.so` 數量** | 4（2/ABI） | 6（3/ABI） | 6（3/ABI） | **2（每個 ABI 僅 1 顆）** | **每個 ABI 減去 `libjniopus.so` + `libjnispeex.so`** |
| **`arm64-v8a` 原生合計（壓縮後）** | `537,924 B`（2 顆） | `844,901 B`（3 顆） | `820,987 B`（3 顆） | **`618,700 B`（1 顆，原始 `1,036,600 B`，16KB 對齊）** | **較 Phase 3 `-202,287 B` 壓縮體積** |
| **`armeabi-v7a` 原生合計（壓縮後）** | `344,306 B`（2 顆） | `600,644 B`（3 顆） | `599,986 B`（3 顆） | **`570,695 B`（1 顆，原始 `876,688 B`）** | **較 Phase 3 `-29,291 B` 壓縮體積** |

- **全自動驗證（最後一次編輯後全數通過）**：
  - `rust/mumla-audio`：`cargo clippy --all-targets -- -D warnings`（0 警告）、`cargo test` **5/5**（Opus VoIP 編解碼與 PLC、JitterBuffer 重排序、Speex Preprocessor `-DFIXED_POINT` 參數配置、16k→48k Resampler、Speex UWB Decoder PLC）。
  - `rust/mumla-cert`：`clippy -D warnings` 0 警告、`cargo test` **4/4**；`rust/ocb-aes128-rs`：`rust-anything gate` **19/19 通過**（348/348 完全一致）。
  - `rust/mumla-native`：`clippy -D warnings` 0 警告、`cargo build --release` 通過；NDK 27 交叉編譯後以 `llvm-nm -D --defined-only` 驗證雙 ABI 皆僅匯出 JNI 符號（含 32 個 `NativeAudio`、4 個 `OcbAes128Native`、4 個 `Pkcs12CertNative` 與 3 個 `OcbAes128RsNative`，無外洩 `opus_*` / `speex_*` 符號），`arm64-v8a` 全數 `PT_LOAD` 段維持 `16384`（`0x4000`）對齊。
  - `tools/mumla-hub`：**11/11** OK（`6.399s`）；`:libraries:humla:test`：**39/39 Debug + 39/39 Release** 通過（含新增 [`NativeAudioTest`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/src/test/java/se/lublin/humla/test/NativeAudioTest.java) 4 項真實 `mumla_native` 測試）；`:app:testFossDebugUnitTest`：**54/54** 通過；`:app:lintFossDebug` 與 `:app:assembleFossDebug` 通過。
- **Anysecu G393 實體機 Phase 2 驗證（`udosmart` / Android 8.1.0 API 27 / `versionCode=3071598` / PID `963`）**：
  - `adb install -r` 原地升級成功，零崩潰（`adb logcat -b crash -d` 為空），無 `UnsatisfiedLinkError` / `NativeAudioException`。
  - 自動完成 TLS 連線至 `106.104.117.28:64738`（含 `mumla-store.bks`）、`IN: CryptSetup`、`IN: CodecVersion`、`IN: ServerSync`，初始化 48 kHz `AudioInput`（Hardware NoiseSuppressor）與 `AudioOutput`，自動進入頻道 `0`。
  - `/data/app/se.lublin.mumla-.../lib/arm/` 目錄內僅存單一 `libmumla_native.so`（`876,688 B`），`run-as se.lublin.mumla cat /proc/963/maps` 驗證程序空間僅載入 `libmumla_native.so`（`8e6de000-8e7b7000`，徹底移除 `libjniopus.so` 與 `libjnispeex.so`）。
  - `dumpsys meminfo se.lublin.mumla`（PID `963`）：`.so mmap = 7,217 KB`、`.dex mmap = 10,898 KB`、`Code = 16,072 KB`（較 Phase 3 `16,220 KB` `-148 KB`）、`Java Heap = 6,840 KB`、`Native Heap = 38,284 KB`、`TOTAL PSS = 87,738 KB`（`SwapPss = 15,196 KB`）；待對講機實機 PTT TX/RX 語音通話實測品質與延遲體感。

### 後續可選延伸優化（Phase 4 候選）
- `res/raw/*.wav` 提示音效轉碼為 OGG/Opus，或評估將完整版 `protobuf-java:3.11.4` 切換為 `protobuf-javalite` / Rust `prost`。

---

## 6. 實機驗證指令與 Git 注意事項

### 6.1 Anysecu G393 實機接線驗證 SOP
待對講機透過 USB OTG 或無線 ADB 連線後，可依下列指令安裝並量測實際收發效能與記憶體占用：
```bash
adb devices -l
adb install -r app/build/outputs/apk/foss/debug/mumla-foss-debug.apk
adb logcat -c
adb shell monkey -p se.lublin.mumla -c android.intent.category.LAUNCHER 1
adb logcat -d -t 500 | grep -iE "mumla|humla|mumla_native|Pkcs12Cert|AndroidRuntime|FATAL"
adb shell dumpsys meminfo se.lublin.mumla
```

### 6.2 Git Submodule 與分支狀態
- `libraries/humla` 的遠端已與主倉 [`.gitmodules`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/.gitmodules) 對齊（`origin = git@github.com:sam0324sam/humla.git`、`upstream = https://gitlab.com/quite/humla.git`），並已提交推送至特性分支 **`feat/rust-ocb-aes128`**。
- 主倉改動已提交推送至特性分支 **`YangSamT9/rust`**（目前未合併至 `master`，待實機對講機確認穩定後再決定是否合併 `master` 或接續 Phase 2 / 3）。
