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

## 5. Phase 2 / Phase 3 後續優化路線圖（針對 391 MB RAM 與 APK 瘦身）

目前 Phase 1 由於同時保留了 `rust-anything` JSON/wire 符號與既有 `JavaCPP`、`SpongyCastle` 相依，APK 淨增 `321.5 KiB`。真正決定 **391 MB RAM 存活率** 與 **MB 等級瘦身** 的主要來源在 Phase 2 與 Phase 3：

### Phase 2：移除 `JavaCPP 0.7` 與整合原生音訊管線（降延遲 / 降記憶體碎片）
- 檢索顯示 `com.googlecode.javacpp` 僅使用於 [`libraries/humla`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/libraries/humla/build.gradle#L45) 內的 5 個檔案（`AudioOutputSpeech.java`、`OpusEncoder.java`、`PreprocessingEncoder.java`、`Opus.java`、`Speex.java`）。
- 可分步將 `PacketBuffer`（抖動緩衝與封包重排序）與 Opus/Speex C 編解碼器的 JNI 封裝統一整合進單一 Rust `.so`（或先以獨立 Rust crate 經 `rust-anything` 驗證後合併為單一 `cdylib`），直接淘汰舊版 `javacpp:0.7`、`Pointer` 反射層與重複載入的標準函式庫，同時減少兩組 `.so` 之間的 JNI 來回穿梭。

### Phase 3：以 Rust 取代 `humla-spongycastle` 並最佳化靜態資源（估計減重 2–4 MB DEX 與顯著降低冷啟動 RAM）
- 目前 [`app/proguard-rules.pro`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/app/proguard-rules.pro#L23) 必須強制 `-keep class org.spongycastle.** { *; }`，使大量未使用的密碼學類別常駐於 `classes.dex` 與 ART 記憶體映像中；然而全倉僅 **4 個檔案** 實際引用 `spongycastle`（`MumlaActivity.java`、`CertificateImportActivity.java`、`HumlaCertificateGenerator.java`、`HumlaConnection.java`），主要用於自簽憑證生成與 PKCS#12 無密碼匯入/讀寫。
- 若將自簽憑證產生與 PKCS#12 / X.509 處理改寫至 Rust crate（例如基於 `rcgen` / `x509-cert` / PKCS#12 解析，並視需求評估 TLS 以 `rustls` 或保留 Android API 26+ 原生 `SSLSocket`），即可完整移除 `core:1.51.0.0` 與 `humla-spongycastle` JAR 及 `-keep class org.spongycastle.**` 規則（預估可大幅縮減 `classes.dex` 約 2–4 MB 級距並降低啟動記憶體占用，確切幅度以移除後 R8 實測為準）。
- 額外可評估項目：`res/` 內的音效（`res/raw/*.wav`）轉碼為 OGG/Opus，以及將完整版 `protobuf-java:3.11.4` 切換為 `protobuf-javalite` 或交由 Rust `prost` 處理核心封包。

---

## 6. 實機驗證指令與 Git 注意事項

### 6.1 Anysecu G393 實機接線驗證 SOP
待對講機透過 USB OTG 或無線 ADB 連線後，可依下列指令安裝並量測實際收發效能與記憶體占用：
```bash
adb devices -l
adb install -r app/build/outputs/apk/foss/debug/mumla-foss-debug.apk
adb logcat -c
adb shell monkey -p se.lublin.mumla -c android.intent.category.LAUNCHER 1
adb logcat -d -t 500 | grep -iE "mumla|humla|ocb_aes128|AndroidRuntime|FATAL"
adb shell dumpsys meminfo se.lublin.mumla
```

### 6.2 Git Submodule 與分支狀態
- `libraries/humla` 的遠端已與主倉 [`.gitmodules`](file:///C:/Users/Sam/orca/workspaces/mumla/rust/.gitmodules) 對齊（`origin = git@github.com:sam0324sam/humla.git`、`upstream = https://gitlab.com/quite/humla.git`），並已提交推送至特性分支 **`feat/rust-ocb-aes128`**。
- 主倉改動已提交推送至特性分支 **`YangSamT9/rust`**（目前未合併至 `master`，待實機對講機確認穩定後再決定是否合併 `master` 或接續 Phase 2 / 3）。
