# RustPTT

[![APK build](https://github.com/sam0324sam/RustPTT/actions/workflows/build-apk.yml/badge.svg)](https://github.com/sam0324sam/RustPTT/actions/workflows/build-apk.yml)
[![Server build](https://github.com/sam0324sam/RustPTT/actions/workflows/rs-server.yml/badge.svg)](https://github.com/sam0324sam/RustPTT/actions/workflows/rs-server.yml)
[![Latest release](https://img.shields.io/github/v/release/sam0324sam/RustPTT?label=app)](https://github.com/sam0324sam/RustPTT/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/app-GPL--3.0-blue)](LICENSE)
[![License: BSD-3-Clause](https://img.shields.io/badge/server-BSD--3--Clause-blue)](server/rustptt-server/LICENSE)

**RustPTT 是給 Android 網路對講機用的自架式按鍵通話（PTT）系統**，由對講機 App 和語音伺服器兩部分組成，兩者都在這個儲存庫裡。

開機自動連線，按側邊 PTT 鍵就能說話，放口袋也不怕誤觸。伺服器架在一台小雲端主機上，負責發話權仲裁、AI 降噪、定位、APK 更新與日誌收集。管理者用一般 Android 手機就能看地圖、管頻道。

* **App**：Android 8.0 以上；主力機型是 Anysecu G393，一般手機也能用。
* **伺服器**：純 Rust 單一執行檔，1 vCPU／512 MB 就夠，支援 Linux（systemd）、Windows 和 Docker。

> 📥 **下載**
> * App：[最新正式版](https://github.com/sam0324sam/RustPTT/releases/latest)，每日開發版見 [`dev-latest`](https://github.com/sam0324sam/RustPTT/releases/tag/dev-latest)
> * 伺服器：[標籤 `server-v*` 的 Release](https://github.com/sam0324sam/RustPTT/releases?q=server-v&expanded=true)
>
> 每個 Release 都附 `SHA256`。
>
> ⚠️ **伺服器 0.1.9 起，舊版 App 連不上。** 伺服器要求 App 登入時送出裝置識別碼，沒送的會被拒絕並提示更新。新版 App 可以連舊伺服器，所以升級時**先更新 App，再更新伺服器**。

---

## 目錄

* [特色](#特色)
* [適用情境](#適用情境)
* [架構](#架構)
* [快速開始](#快速開始)
* [操作速查](#操作速查)
* [從原始碼建置](#從原始碼建置)
* [儲存庫結構](#儲存庫結構)
* [文件](#文件)
* [參與開發](#參與開發)
* [授權與致謝](#授權與致謝)

## 特色

| 痛點 | RustPTT 的做法 |
| :--- | :--- |
| 商用 PoC 對講機**要月費、被平台綁住** | App 開源、伺服器自己架，定位與日誌只存在你自己的主機上 |
| 一般語音 App **不是為對講機設計** | 直接支援實體 PTT 鍵；128×160 小螢幕自動換成清晰的點陣字；開機自動連線、斷線自動重連 |
| 好幾個人**同時講，糊成一團** | 伺服器是唯一的發話權裁判，同時按下時只有一人拿到發話權，其他人聽到忙碌音。發話權訊息同時走 TCP 與 UDP，弱網下約一個 RTT 就有回應。單次發話超過 60 秒自動切斷 |
| **按了 PTT 才發現伺服器斷了** | 按下立刻向伺服器要發話權；2 秒沒回應就播斷線音並檢查連線，再 3 秒仍沒回應才重連；連線正常就不會被切斷。突然斷線時半秒內先重連一次；講話中斷線會立刻停止發話並播斷線音 |
| **風大聽不清楚** | 手機端有強風保護，伺服器再用 AI 模型（DPDFNet）降噪並拉平音量，所有人聽到同一份乾淨的聲音；上傳途中短暫掉的封包，伺服器會先補好再送出 |
| **4G 待機很耗電** | 待機走 TCP，並自動學出各家電信 NAT 能撐多久的心跳（實測從 120 秒拉長到 285 秒，心跳次數少約 58%）；對講機上不跑降噪 |
| **放口袋會誤按** | 閒置 3 分鐘自動上鎖熄屏，連按 5 下方向鍵下解鎖；鎖著照樣能按 PTT，也能聽報時、報音量。[授權一次](#快速開始)後，上鎖時按什麼鍵都不亮屏，更省電 |
| **每台都要另外取名字** | 名字可以不填，預設是 `User`；同名時伺服器自動編號（`小明_2`、`小明_3`），重連或伺服器重啟後每台仍拿回自己的名字 |
| **隊員走散找不到人** | 定位點附在心跳裡上傳；手機打開地圖就看到所有人的位置與今天的軌跡（支援離線圖磚），也能一鍵要大家立刻回報 |
| 對講機分散各地，**維護很麻煩** | App 透過同一條連線自動更新（OTA），更新下載後會自己裝完、自己連回來；當機日誌自動上傳；伺服器清單可用設定檔統一派發 |
| 便宜的搶佔式主機**會被回收** | NAS 上的看守程式 [rustptt-guard](server/rustptt-server/deploy/guard/README.md) 發現主機不見就自動重建、綁回原 IP，約 1.5–2 分鐘恢復，對講機自己連回來；伺服器更新與退版也各只要一個指令 |
| 出國、到**中國大陸**用當地 SIM | 伺服器可架在當地雲端；連不到 GitHub 時有離線安裝包 |

## 適用情境

**適合**：滑雪、登山、露營、自駕車隊、活動工作人員、社區巡守等幾人到幾十人的小團隊；手上有 Android 網路對講機（特別是 Anysecu G393）、不想付月費的人；想自己掌握資料的人。

**不適合**：

* 需要多人同時說話（全雙工）：RustPTT 是一次一個人說話的半雙工對講機。
* 不想自己架伺服器：RustPTT 只連自己的 RustPTT-Server，不相容其他 Mumble 伺服器。
* iPhone：目前只有 Android 版。
* 需要帳號註冊、權限群組或通話錄音存證的大型組織。

## 架構

<p align="center">
  <img src="docs/images/architecture.svg" alt="RustPTT 架構：App（app、humla、libmumla_native.so）透過 TLS 控制訊息與 OCB2 加密 UDP 語音連到 RustPTT-Server，兩端共用 shared/ 的 Mumble.proto 與 rustptt-wire" width="900">
</p>

* **協定**：沿用 Mumble 1.2 協定的子集（TLS 控制通道 + OCB2-AES128 加密 UDP 語音），再加上 RustPTT 自己的擴充：發話權、定位、OTA、日誌與探測連線。雙方只有一份訊息定義 [`shared/proto/Mumble.proto`](shared/proto/Mumble.proto)；封包格式與兩邊必須一致的常數在共用 crate [`shared/rustptt-wire`](shared/rustptt-wire)。Java 端無法直接引用 Rust 常數，所以由 [`java_abi.rs`](client/native/mumla-native/src/java_abi.rs) 的測試比對，兩邊不一致時 CI 直接失敗。
* **App**：Java 負責 UI、資料模型與 Android 系統整合；連線與協定核心（TLS、心跳、TCP/UDP 切換、UDP 加密）和語音熱路徑（編解碼、混音、抖動緩衝、提示音、LED）都在 Rust 原生函式庫裡，通話期間零 GC 分配。連線核心 [`rustptt-link`](client/native/rustptt-link) 不依賴 Android，整合測試直接拿它連真的伺服器跑。
* **伺服器**：單一 Rust 執行檔，不需要資料庫；`panic=abort` 搭配 systemd watchdog，卡死或當掉幾秒內就重啟。

## 快速開始

1. **架伺服器**：準備一台 Linux 主機，開放 TCP 與 UDP 64738。從 [server Release](https://github.com/sam0324sam/RustPTT/releases?q=server-v&expanded=true) 下載安裝包後執行：
   ```bash
   ./install.sh --server-password <伺服器密碼>
   ```
   Windows、Docker、中國大陸 VPS 與搶佔式主機自動重建的作法見 [docs/server.md](docs/server.md#安裝)。
2. **安裝 App**：把 APK 裝到對講機或 Android 手機。
   對講機接上電腦，用 [`install-radio.sh`](client/tools/install-radio.sh) 安裝並授權（Windows 用 Git Bash）：

   ```bash
   client/tools/install-radio.sh RustPTT.apk
   ```

   之後更新 App 不用重做，**新機或移除重裝後要再執行一次**。App 已經裝好時，也可以只授權，再重新啟動 App：

   ```bash
   adb shell pm grant se.lublin.mumla android.permission.READ_LOGS
   adb shell pm grant se.lublin.mumla android.permission.WRITE_SECURE_SETTINGS
   ```

   App 不會提示缺少授權。少了 `READ_LOGS`，靠系統紀錄讀取的按鍵（例如熄屏時的音量下鍵）會沒有反應；少了 `WRITE_SECURE_SETTINGS`，上鎖時按鍵會亮屏，10 秒後熄滅。
3. **加入伺服器**：新增伺服器，填主機位址、埠 `64738` 與伺服器密碼；名字可不填（預設 `User`），建議每台取不同名字，同名時後來的會變成 `小明_2`。之後開機會自動連線，回到上次的頻道。
   要部署很多台時，把同一份設定檔放到每台的 `/sdcard/mumla_config.json`（[欄位與範例](docs/config-file.md)），App 會把它列在「預設」伺服器清單。
4. **管理者**：伺服器啟動時設定 `MUMBLE_SUPERUSER_PASSWORD`，在自己的手機上以使用者名稱 `SuperUser` 和這組密碼登入，就會出現管理選項。`SuperUser` 只能用這組密碼登入，伺服器密碼不行。管理員帳號不要放到隊員的對講機上。
   換機或想讓別台使用某個名字時，在伺服器上用 `rustptt-server names` 查看、`rustptt-server release-name <名稱>` 釋出（[說明](docs/server.md#查名稱與釋出名稱)）。

## 操作速查

| 想做什麼 | 怎麼做 |
| :--- | :--- |
| 說話 | 按住側邊 PTT 鍵，聽到「嗶嗶」開始說，放開結束 |
| 馬上上鎖 | 長按音量下鍵約 1 秒 |
| 解除口袋鎖 | 連按 5 下方向鍵下（第 2 下起有短音，中斷時有低音） |
| 關機或重新啟動 | 先解鎖，再長按電源鍵 |
| 聽現在幾點 | 鎖定時長按音量上鍵 |
| 重播上一句 | 鎖定時長按音量下鍵：重播別人最近講的一段，斷線也能聽。有人講話或按 PTT 就停；沒有可播的會響兩聲低音 |
| 調音量並聽目前音量 | 鎖定時雙擊音量上／下鍵（0–15） |
| 電量提醒 | 電量到 80%／60%／40%／20%／10%／5% 時自動語音提醒 |

| 燈號（G393） | 意思 |
| :--- | :--- |
| 紅燈恆亮 | 正在發話，對方聽得到 |
| 紅燈一亮一滅（各 0.3 秒） | 還不能講話（等伺服器或麥克風），或再 10 秒就到 60 秒上限 |
| 綠燈恆亮 | 正在收聽 |
| 綠燈每 4.5 秒短閃 | 已連線、待機中 |
| 紅燈慢閃 | 斷線 |
| 橘燈慢閃 | 電量 ≤ 15% |
| 紅燈快閃 | 頻道忙碌被拒，或發話超時 |

| 提示音 | 意思 |
| :--- | :--- |
| 上升雙音（900→1200 Hz） | 可以說話／有人開始說話 |
| 短單音（650 Hz） | 說完了（Roger beep） |
| 忙碌拒絕音 | 有人正在說話，這次不能發話 |
| 三聲上升音 | 伺服器沒回應，正在檢查連線；幾秒後再響一次＝確定斷線，正在重新連線。沒連線時按 PTT 或說話中斷線也是這個音 |

## 從原始碼建置

需要 JDK 21、Android SDK（NDK 27）與 Rust stable。

> **注意**：Android Gradle Plugin 不接受含非 ASCII 字元的專案路徑，請把儲存庫放在純英數路徑下。

**App**

```bash
git clone https://github.com/sam0324sam/RustPTT.git
cd RustPTT

# Rust 單元測試（共用 crate 與 App 原生函式庫）
cargo test --manifest-path shared/rustptt-wire/Cargo.toml
cargo test --manifest-path client/native/rustptt-link/Cargo.toml
cargo test --manifest-path client/native/mumla-audio/Cargo.toml
cargo test --manifest-path client/native/mumla-native/Cargo.toml

# Android 單元測試、Lint 與 APK（正式版裝對講機，除錯版查問題用；Gradle 專案在 client/，Android Studio 也開這個資料夾）
cd client
./gradlew :humla:test :app:testFossDebugUnitTest :app:lintFossDebug
./gradlew :app:assembleFossRelease :app:assembleFossDebug
```

原生函式庫用 NDK 交叉編譯到 `aarch64-linux-android` 與 `armv7-linux-androideabi`，再放進 `client/app/src/main/jniLibs/`，步驟見 [`build-apk.yml`](.github/workflows/build-apk.yml)。

**伺服器**

```bash
# 在 Linux 容器內編譯與測試，產物放在固定的 Docker volume，不寫進工作目錄
server/cargo-linux.sh rustptt-server test --locked --features denoise

# VPS 安裝包（靜態 musl 執行檔，輸出到 server/dist/）與 Docker 映像檔
server/rustptt-server/deploy/vps/package.sh
docker build -f server/rustptt-server/Dockerfile -t rustptt-server-rs .
```

在 Linux 上也可以直接 `cargo build --release --features denoise`，降噪功能需要 libopus（Debian：`libopus-dev`）。

**CI 與發布**

| 觸發 | Workflow | 結果 |
| :--- | :--- | :--- |
| push 到 `master`（只改伺服器或文件時不觸發） | [`build-apk.yml`](.github/workflows/build-apk.yml) | 測試、Lint、建 APK。正式版發布到 [`dev-latest`](https://github.com/sam0324sam/RustPTT/releases/tag/dev-latest)，並用 OTA 直接推到 `OTA_TARGETS` 列出的雲端伺服器；除錯版只留在 CI 附件 `mumla-debug-apk` |
| tag `v*` | `build-apk.yml` | App 正式版 Release |
| 手動 | [`promote-ota.yml`](.github/workflows/promote-ota.yml) | 把指定的 build 直接推到 `OTA_PROD_TARGETS`（目前未設定，平常不需要） |
| push 到 `master`（改到伺服器時） | [`rs-server.yml`](.github/workflows/rs-server.yml) | Linux／Windows 測試、VPS 安裝包模擬安裝、Docker 映像檔推到 GHCR |
| tag `server-v<版本>` | [`rs-server-release.yml`](.github/workflows/rs-server-release.yml) | 伺服器 Release（Linux、Windows、Docker）；不會標成 Latest。發布後不會自動更新雲端伺服器，要在 NAS 上下一個指令：[更新伺服器](server/rustptt-server/deploy/guard/README.md#45-更新伺服器) |
| 改到 `deploy/guard` | [`guard.yml`](.github/workflows/guard.yml) | 看守程式測試與映像檔 |

非 Pull Request 的 App build 需要 Repository Secret `DEBUG_KEYSTORE_BASE64`。雲端與本機共用同一把 debug 簽名，已安裝的 APK 才能直接覆蓋升級。正式版與除錯版的簽名、版本號也相同，可以互相覆蓋，設定和授權都會留著；正式版不能用 `run-as` 讀 App 的私有檔案，上機測試需要時先蓋回同一次 CI 的除錯版，步驟見 [`AGENTS.md`](AGENTS.md)。OTA 相關的 secrets 見 [`deploy/vps/README.md`](server/rustptt-server/deploy/vps/README.md)。

## 儲存庫結構

依「誰在用」分成三塊：兩邊共用的協定、對講機 App、語音伺服器。

```
shared/                  App 與伺服器共用；改這裡等於改協定，兩邊的 CI 都會跑
  proto/Mumble.proto       唯一一份 protobuf 訊息定義
  rustptt-wire/            varint、UDP 封包格式、RustPTT 訊息編號、雙方共同遵守的時間常數
client/                  對講機 App（Gradle 專案根目錄）
  app/                     Android App：UI、PTT、口袋鎖、地圖、設定
  humla/                   App 與原生函式庫之間的 Java 層（衍生自 Humla）：資料模型、訊息分派、音訊流程
  native/                  Rust 原生函式庫
    rustptt-link/            連線與協定核心：TLS、心跳、TCP/UDP 切換、UDP 加密（純 Rust，不依賴 Android）
    mumla-native/            libmumla_native.so：JNI、音訊 HAL、LED
    mumla-audio/             語音 DSP：Opus、混音、抖動緩衝、提示音、強風保護
    ocb-aes128-rs/           OCB-AES128 加密（ocb-aes128-ref/ 是測試用的 Java 參考實作）
  tools/                   OTA 推送與離線圖磚工具
server/                  語音伺服器
  rustptt-server/          伺服器本體；deploy/ 是 VPS、Windows、OTA 與 guard 的部署腳本
  rustptt-denoise/         DPDFNet 降噪函式庫與模型
  cargo-linux.sh           在 Linux 容器內編譯伺服器
docs/                    技術文件、設計規格與計畫
```

## 文件

* [docs/client.md](docs/client.md)：App 技術細節，包括 Rust 核心與效能數據、PTT 與發話權、提示音與 LED、口袋鎖、GPS、4G 心跳、多頻道管理、支援機型
* [docs/server.md](docs/server.md)：伺服器，包括和原版 Mumble 的差別、協定擴充、名稱與裝置識別碼、降噪、安裝、設定、OTA、日誌
* [docs/config-file.md](docs/config-file.md)：統一設定檔 `mumla_config.json` 的放法、欄位與同步規則
* [server/rustptt-server/deploy/vps/README.md](server/rustptt-server/deploy/vps/README.md)：Debian VPS 部署（含中國大陸）
* [server/rustptt-server/deploy/guard/README.md](server/rustptt-server/deploy/guard/README.md)：搶佔式主機的自動重建看守程式
* [docs/superpowers/](docs/superpowers)：各功能的設計規格與實作計畫

## 參與開發

* 改到雙方都要懂的東西（訊息格式、封包格式、訊息編號、時間常數）時，只改 [`shared/proto/Mumble.proto`](shared/proto/Mumble.proto) 或 [`shared/rustptt-wire`](shared/rustptt-wire)，不要在任何一邊另寫一份。Java 端的對應常數由 `java_abi.rs` 的測試把關。
* 在分支上開發，兩台實機（一台 4G、一台 Wi-Fi）測過再合進 `master`。`master` 的每次 push 都會產生新的正式版 APK，由 CI 直接送到雲端伺服器，對講機按「立即檢查更新」即可升級。
* 開發階段不保留舊版相容：App 與伺服器一律一起更新到最新版。
* Commit 訊息使用 `type(scope): 摘要` 格式，例如 `fix(ptt): …`、`refactor(server): …`。

## 授權與致謝

* **App**（`client/`）：[GPL-3.0](LICENSE)。衍生自 [Mumla](https://gitlab.com/quite/mumla)（Daniel Lublin），其前身是 Andrew Comminos 的 [Plumble](https://github.com/acomminos/Plumble) 與 [Jumble](https://github.com/acomminos/Jumble)。
* **伺服器**（`server/`）：[BSD-3-Clause](server/rustptt-server/LICENSE)。衍生自 [Mumble](https://github.com/mumble-voip/mumble)。
* **降噪模型**：[DPDFNet](https://github.com/ceva-ip/DPDFNet)（Ceva, Inc.，Apache-2.0），見 [`LICENSE-DPDFNet`](server/rustptt-denoise/models/LICENSE-DPDFNet)；以 [tract](https://github.com/sonos/tract)（MIT／Apache-2.0）執行。
