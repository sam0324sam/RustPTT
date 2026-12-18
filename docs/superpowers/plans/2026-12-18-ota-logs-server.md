# OTA 與遠端日誌併入伺服器（計畫 1b）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** RustPTT-Server 透過 Mumble TLS 連線提供 APK 更新（含斷線續傳）、接收日誌上傳、支援「遠端要日誌」指令；CI 用受限的 SSH key 把新 APK 推到 NAS 與 VPS。

**Architecture:**
- 協定：新增 TCP 訊息型別 101 `RustpttOta`、102 `RustpttLog`。
- 伺服器新模組：
  - `src/ota.rs`：讀取並驗證 `ota/latest.json` 與 `latest.apk`，串流送出。
  - `src/logs.rs`：存日誌、清理、請求檔（遠端要日誌）。
- 檔案 I/O 一律走 `tokio::fs` 或 `spawn_blocking`（blocking pool），不在 tokio 工作執行緒上用 `std::fs`。
- 部署：接收程式 `rustptt-ota-receive`；SSH 專用帳號 `rustptt-ota`，key 被限定只能執行這支程式。
- CI：客戶端 repo 的 `build-apk.yml` 在 push master 後推送。

**Tech Stack:** Rust 2021、tokio、prost/protox、serde_json、sha2；bash、systemd、OpenSSH；GitHub Actions。

**Spec:** `docs/superpowers/specs/2026-12-18-hub-into-server-design.md`（本 repo）

**Repos:**
- Task 1–4：`C:\Users\Sam\orca\workspaces\mumla\RustPTT-Server`（下稱 `SRV/`），分支 `feat/ota-logs`，從 master 開。
  - 建置與測試**只能**用 `SRV/rust/cargo-linux.sh`（在 Git Bash 加 `MSYS_NO_PATHCONV=1`）。
- Task 5：客戶端 repo `C:\Users\Sam\orca\workspaces\mumla\rust`（下稱 `CLI/`），目前分支 `chore/monorepo-merge-humla`。
- 不要在 NAS 上編譯。

## Global Constraints
- 訊息型別：`RustpttOta = 101`、`RustpttLog = 102`。兩者的 `Kind` 都以 `KIND_UNSPECIFIED = 0` 開頭，收到 0 或不認得的值一律忽略。prost 會去掉前綴，所以程式裡寫成 `Kind::Unspecified`。
- 只有角色 1、2 的連線送來的 OTA 和日誌訊息會被處理；伺服器也只把型別 101、102 送給角色 1、2。
- OTA：
  - `DATA` 每則 **256 KiB**（最後一則可以比較小）。
  - 一次 `GET` 從 `offset` 送到檔尾；同一條連線上的新 `GET` 會取消舊的；`GET` 的 sha256 跟目前版本不同時，回 `ERROR` 且 `error = "changed"`。
  - 送 `DATA` 時要等傳送佇列有空間（`Client::send_wait`），絕不因為佇列滿把客戶端踢掉。
- OTA 檔案：`<ota_dir>/latest.json` 含 `version_code`（u32）、`version_name`、`sha256`（64 個小寫 hex）、`size`、`commit`。
  - `ota_dir` 預設 `<data_dir>/ota`，可以用 `RUSTPTT_OTA_DIR` 覆寫。
  - 伺服器**只讀** ota 目錄。
  - `latest.apk` 的大小與 sha256 必須跟 json 一致才提供，否則 `INFO.size = 0`，並在每次內容改變時警告一次。
- 日誌：
  - 存成 `<data_dir>/logs/<小寫名稱>/<YYYY-MM-DD>/<HHMMSS>-<reason>.log.gz`（UTC+8，沿用 `location::utc8_date`）。
  - 目錄 0700、檔案 0600；`reason` 只保留 `[a-z0-9_-]`，最多 16 字元，空的就用 `unknown`。
  - 單則 `data` 上限 **900 KiB**；每人每小時最多 **12** 份；超過時回 `ACK` 並附上 `error`（`"too large"` / `"rate limited"`）。
  - 保留 **14 天**；總量上限 **500 MB**，從最舊的開始刪。
- 遠端要日誌：
  - 請求檔放在 `<data_dir>/requests/log-<request_id>.json`，內容 `{"name","request_id","created_ms"}`，`request_id` 是 16 個 hex 字元，檔案 0644。
  - 用 root 執行時，檔案 chown 給 `data_dir` 的擁有者。
  - 對方在線（角色 1、2）時送 `REQUEST` 並刪掉請求檔；不在線就保留；超過 **24 小時**刪除。
- 檔案 I/O 只用 `tokio::fs` 或 `spawn_blocking`。持有 world 鎖時不做 I/O，鎖的順序沿用 world → 其他。
- 部署：
  - SSH 帳號 `rustptt-ota`，`authorized_keys` 的每一行都是 `restrict,command="/usr/local/bin/rustptt-ota-receive <ota_dir>" <公鑰>`。
  - 接收程式從 stdin 讀 tar，上限 **128 MiB**，裡面只能有 `latest.apk` 和 `latest.json`。驗證失敗時舊版本保持不變。
  - ota 目錄由 `rustptt-ota` 擁有，權限 0755；檔案 0644。
- CI：只在 push 到 master 時推送；secrets 用 `OTA_SSH_KEY`、`OTA_TARGETS`（每行 `host:port`）、`OTA_KNOWN_HOSTS`，沒設定就跳過；versionCode = `3070300 + git rev-list --count HEAD`，跟 `app/build.gradle` 一樣。

## Review Focus
1. **下載到一半斷線，重連後續傳**：從 offset 繼續，最後拿到的檔案和伺服器的一模一樣。→ Task 2 `get_from_offset_resumes_exactly`
2. **下載途中 CI 推了新版**：舊的串流照常送完（已開啟的檔案），之後用舊 sha256 的 `GET` 會收到 `changed`。→ Task 2 `replaced_apk_mid_stream_finishes_old_then_changed`
3. **網路慢的 4G 對講機下載 8 MB**：伺服器不會因為佇列滿把它踢掉，其他人的語音照常轉送。→ Task 2 `large_stream_does_not_disconnect`
4. **對方離線時下 `request-log`**：等他登入後才送 `REQUEST`，請求檔才刪除。→ Task 3 `request_waits_until_user_logs_in`
5. **CI 推了壞掉的或不完整的 APK**：伺服器上的舊版本保持不變。→ Task 4 接收程式的拒絕測試

---

### Task 1: Protocol, config and an awaitable send

**Files:**
- Modify: `SRV/src/Mumble.proto`（檔尾加上 `RustpttOta`、`RustpttLog`，內容照設計文件〈協定〉一節原樣）
- Modify: `SRV/rust/rustptt-server/src/proto.rs`（`MsgType::RustpttOta = 101`、`RustpttLog = 102`；`from_u16`）
- Modify: `SRV/rust/rustptt-server/src/config.rs`（`ota_dir: PathBuf`，讀 `RUSTPTT_OTA_DIR`，空字串或沒設定時用 `data_dir.join("ota")`）
- Modify: `SRV/rust/rustptt-server/src/server.rs`：`Client::send_wait(&self, frame: Bytes) -> impl Future<Output = bool>`。佇列滿時等待；連線已關閉時回傳 false。

**Interfaces:**
- Produces:
  - `mp::RustpttOta`、`mp::rustptt_ota::Kind`、`mp::RustpttLog`、`mp::rustptt_log::Kind`
  - `MsgType::{RustpttOta, RustpttLog}`
  - `Config::ota_dir`
  - `Client::send_wait`

- [ ] **Step 1: Write the failing tests**：
  - `proto.rs`：`from_u16(101)`、`from_u16(102)` 能解出正確的型別；`frame()` 的開頭兩個位元組是 101；`Kind::Unspecified as i32 == 0`；含 `data` 的 `RustpttOta` 編碼再解碼，內容不變。
  - `config.rs`：沒設定 `RUSTPTT_OTA_DIR` 時等於 `data_dir/ota`；設定時用設定值；空字串等於預設值。
- [ ] **Step 2: Run, expect compile failure**：`MSYS_NO_PATHCONV=1 rust/cargo-linux.sh rustptt-server test --lib`
- [ ] **Step 3: Implement**
- [ ] **Step 4: Full suite + clippy `--all-targets -- -D warnings`, expect PASS**
- [ ] **Step 5: Commit**：`feat(rs-server): proto for OTA and log messages, awaitable client send`

---

### Task 2: OTA — check, info, streamed download with resume

**Files:**
- Create: `SRV/rust/rustptt-server/src/ota.rs`（`lib.rs` 加上 `pub mod ota;`）
- Modify: `SRV/rust/rustptt-server/src/server.rs`
  - `handle_authed` 加上 `MsgType::RustpttOta` 分支
  - 每條連線最多一個串流：`Client` 加上 `ota_task: Mutex<Option<tokio::task::AbortHandle>>`；新的 `GET` 和 `unregister` 都會 abort 它
- Test: `SRV/rust/rustptt-server/tests/ota.rs`（新檔）
- `sha2` 若還不是相依套件就加上

**Interfaces:**
- Produces:
  - `pub struct OtaInfo { pub version_code: u32, pub version_name: String, pub sha256: String, pub size: u64 }`
  - `pub struct OtaStore`，`OtaStore::new(dir: PathBuf)`
  - `async fn current(&self) -> Option<OtaInfo>`
    - 用 `tokio::fs` 讀 json。
    - json 的 mtime 和長度跟快取相同時，直接回快取。
    - 不同時，在 `spawn_blocking` 裡驗證 apk 的大小與 sha256；不一致回 `None`，並對這個內容只 `warn!` 一次。
  - `pub async fn stream(client: Arc<Client>, path: PathBuf, offset: u64, size: u64)`：用 `tokio::fs::File` seek 到 `offset`，每次讀 256 KiB，封成 `RustpttOta{kind: DATA, offset, data}` 並 `send_wait`。`send_wait` 回傳 false 時就結束。
- 行為：
  - `CHECK`：spawn 一個 task 呼叫 `current()`，回 `INFO`。沒有可用版本時 `size = 0`，其他欄位不填。
  - `GET{sha256, offset}`：
    - `current()` 是 None，或 sha256 不同：回 `ERROR changed`（沒有版本時是 `unavailable`）。
    - `offset > size`：回 `ERROR` 且 `error = "bad offset"`。
    - `offset == size`：不送任何東西。
    - 其他情況：先 abort 舊的串流，再 spawn `stream(...)`。
  - 角色 0 送來的一律忽略。

- [ ] **Step 1: Write the failing e2e tests**（`tests/ota.rs`；輔助函式 `write_ota(dir, bytes) -> OtaInfo`，會寫出 apk 和對應的 json）

```rust
#[tokio::test] async fn check_without_files_reports_size_zero() { /* radio role 1 CHECK → INFO size 0 */ }
#[tokio::test] async fn check_reports_current_version() { /* write_ota 1 MiB → INFO matches version_code, sha256, size */ }
#[tokio::test] async fn get_from_zero_streams_whole_file() { /* concat DATA in order → equals the file, every chunk ≤ 256 KiB, offsets contiguous */ }
#[tokio::test] async fn get_from_offset_resumes_exactly() { /* GET offset 300_000 → bytes equal file[300_000..] */ }
#[tokio::test] async fn wrong_sha_gets_changed() { /* GET with another sha → ERROR "changed" */ }
#[tokio::test] async fn mismatched_json_is_not_offered() { /* json size or sha differs from apk → INFO size 0 */ }
#[tokio::test] async fn replaced_apk_mid_stream_finishes_old_then_changed() {
    /* 4 MiB file, GET 0, read the first DATA, then atomically replace apk+json with new content;
       keep reading: the received bytes equal the OLD file; then GET with old sha → ERROR "changed" */ }
#[tokio::test] async fn large_stream_does_not_disconnect() {
    /* 8 MiB file; the client reads DATA slowly (sleep 5 ms per frame) → it receives every byte and stays connected;
       meanwhile a second client's ping is answered */ }
#[tokio::test] async fn stock_client_is_ignored() { /* role 0 CHECK/GET → no RustpttOta within 300 ms */ }
```

每個測試的斷言都照註解寫成程式碼。`tests/common` 的 `test_config` 要讓 `ota_dir` 落在 tempdir 裡。

- [ ] **Step 2: Run, expect FAIL**：`rust/cargo-linux.sh rustptt-server test --test ota`
- [ ] **Step 3: Implement**
- [ ] **Step 4: Full suite (both feature sets) + clippy, expect PASS**
- [ ] **Step 5: Commit**：`feat(rs-server): serve APK updates over the Mumble connection with resume`

---

### Task 3: Log uploads, retention and remote log requests

**Files:**
- Create: `SRV/rust/rustptt-server/src/logs.rs`（`lib.rs` 加上 `pub mod logs;`）
- Modify: `SRV/rust/rustptt-server/src/server.rs`：`handle_authed` 加上 `MsgType::RustpttLog` 分支；每人的上傳速率計數
- Modify: `SRV/rust/rustptt-server/src/net.rs`：每秒的 tick 送出遠端要日誌的請求；每小時清理一次
- Modify: `SRV/rust/rustptt-server/src/main.rs`：子命令 `request-log <name>`
- Test: `SRV/rust/rustptt-server/tests/logs.rs`（新檔），以及 `logs.rs` 內的單元測試

**Interfaces:**
- Produces:
  - `pub fn sanitize_reason(r: &str) -> String`
  - `pub fn log_path(data_dir: &Path, name: &str, now_ms: i64, reason: &str) -> PathBuf`
  - `pub async fn save_log(data_dir: &Path, name: &str, reason: &str, data: &[u8], now_ms: i64) -> anyhow::Result<PathBuf>`：用 `tokio::fs` 寫入，目錄與檔案權限照 Global Constraints；同一秒內重名時加上 `-2`、`-3`。
  - `pub async fn prune_logs(data_dir: &Path, now_ms: i64, max_total: u64)`：刪掉 14 天前的日期目錄，再依時間從最舊開始刪，直到總量 ≤ `max_total`。
  - `pub fn write_request(data_dir: &Path, name: &str, now_ms: i64) -> anyhow::Result<(String, PathBuf)>`：同步函式，給 CLI 用；回傳 `(request_id, path)`。
  - `pub async fn pending_requests(data_dir: &Path, now_ms: i64) -> Vec<Request>`：會順便刪掉超過 24 小時的請求。`pub struct Request { pub name: String, pub request_id: String, pub path: PathBuf }`
- 行為：
  - `UPLOAD`（角色 1、2）：
    - 檢查大小與速率；不合格就回 `ACK` 加 `error`。
    - 合格就 spawn task 執行 `save_log`，完成後回 `ACK`（帶回 `request_id`），失敗時 `error` 填 `"write failed"`。
    - 在 `info!` 記錄路徑與大小。
  - tick：上一輪處理完之後才 spawn 下一輪。
    - 讀 `pending_requests`。
    - 找出同名（不分大小寫）、角色 1、2 的在線連線，送 `RustpttLog{kind: REQUEST, reason: "remote", request_id}`，再用 `tokio::fs::remove_file` 刪掉請求檔。
    - 每小時呼叫一次 `prune_logs(.., 500 * 1024 * 1024)`。
  - CLI：`rustptt-server request-log <name>`：
    - 讀 `Config::from_env()`，呼叫 `write_request`。
    - 用 root 執行時，把檔案 chown 給 `data_dir` 的擁有者（`std::os::unix::fs::chown`）。
    - 印出一行：`queued log request <id> for <name>; it is sent when they are online (24 h); logs go to <data_dir>/logs/<name>/`。
    - 不啟動伺服器，結束碼 0。參數錯誤時印出用法，結束碼 2。

- [ ] **Step 1: Write the failing tests**

單元測試（`logs.rs`）：
- `sanitize_reason`：`"Crash!"` 變成 `"crash"`；空字串變成 `"unknown"`；超過 16 字元會截斷。
- `log_path`：`now = 1_797_566_400_000`（UTC+8 2026-12-18 12:00:00）、name `"Hiyoko"` → `logs/hiyoko/2026-12-18/120000-crash.log.gz`。
- `save_log`：寫兩次同一秒 → 第二個檔名有 `-2`；權限 0600、目錄 0700。
- `prune_logs`：15 天前的日期目錄被刪掉；總量超過上限時，從最舊的開始刪到 ≤ 上限。
- `write_request` + `pending_requests`：寫入後讀得到；`created_ms` 早於 24 小時前的會被刪掉，且不會回傳。

e2e（`tests/logs.rs`）：
```rust
#[tokio::test] async fn upload_is_stored_and_acked() { /* radio UPLOAD reason "crash" 10 KiB → ACK no error; file exists with same bytes */ }
#[tokio::test] async fn oversize_and_rate_limit_are_refused() { /* 901 KiB → ACK "too large"; 13th upload within the hour → ACK "rate limited" */ }
#[tokio::test] async fn request_reaches_online_user_and_upload_carries_id() {
    /* write_request for "Hiyoko" while online → REQUEST within 3 s with reason "remote"; request file gone;
       radio UPLOAD with that request_id → ACK carries the same request_id */ }
#[tokio::test] async fn request_waits_until_user_logs_in() { /* write_request, wait 1.5 s (no client) → file still there; radio logs in → REQUEST within 3 s; file gone */ }
#[tokio::test] async fn stock_client_upload_is_ignored() { /* role 0 UPLOAD → no ACK within 300 ms, no file */ }
```

- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement**（`main.rs` 的子命令要在建立 tracing 和讀 `Config` 之後、啟動伺服器之前處理）
- [ ] **Step 4: Full suite (both feature sets) + clippy, expect PASS**
- [ ] **Step 5: Commit**：`feat(rs-server): store uploaded logs and request logs from radios remotely`

---

### Task 4: Deployment — OTA receiver, SSH account, docs

**Files:**
- Create: `SRV/rust/rustptt-server/deploy/ota/rustptt-ota-receive`（bash，LF，可執行）
- Create: `SRV/rust/rustptt-server/deploy/ota/test-receive.sh`（本機測試，在 Docker 的 debian 容器裡跑）
- Modify: `SRV/rust/rustptt-server/deploy/vps/install.sh`：`--ota-key <公鑰檔>`
- Modify: `SRV/rust/rustptt-server/deploy/vps/package.sh`：把接收程式打包進去
- Modify: `SRV/rust/rustptt-server/deploy/vps/test/run-vps-sim.sh`：新增 OTA 情境
- Modify: `SRV/rust/rustptt-server/deploy/vps/README.md`、`SRV/rust/rustptt-server/deploy/rustptt/README.md`（NAS）：OTA 推送設定，以及 `request-log` 的用法（VPS 加上 `docker exec rustptt-rs rustptt-server request-log <名稱>`）

**Interfaces:**
- `rustptt-ota-receive <ota_dir>`：
  1. `head -c $((128*1024*1024+1))` 讀 stdin；超過 128 MiB 就拒絕。
  2. 在 `<ota_dir>/.incoming.XXXX`（mktemp）解 tar，用 `--no-same-owner --no-same-permissions`。
  3. 只能有 `latest.apk` 和 `latest.json` 兩個一般檔案；不能有路徑、symlink 或其他檔案。
  4. 用 `jq` 或 `python3` 檢查 json：`version_code` 是正整數，`sha256` 是 64 個小寫 hex，`size` 等於 apk 大小，`sha256` 等於 `sha256sum` 的結果。實作者選擇用 `jq` 或 `python3`，在 install.sh 中確保它已安裝。
  5. 依序 `mv` apk 再 `mv` json 到 `<ota_dir>`（兩者都 0644）。
  6. 清掉暫存，印出 `ok <version_name> <sha256>`。
  - 任何失敗都清掉暫存、以非 0 結束，舊檔不動。
- `install.sh --ota-key FILE`：
  - 建立系統帳號 `rustptt-ota`（shell `/bin/sh`，鎖住密碼）、`/var/lib/rustptt-ota`（擁有者 rustptt-ota，0755）、`~rustptt-ota/.ssh/authorized_keys`（0600）。
  - `authorized_keys` 每一行都是 Global Constraints 的格式。
  - 把 `/usr/local/bin/rustptt-ota-receive` 裝好。
  - env 檔設 `RUSTPTT_OTA_DIR=/var/lib/rustptt-ota`。
  - 重跑時不會產生重複的 key。
  - 不帶 `--ota-key` 的重跑會保留既有設定。
- 文件：
  - NAS 的步驟：在 fnOS 主機上建立同一個帳號；ota 目錄是 `/vol2/1000/docker/rustptt-rs/data/ota`（擁有者 rustptt-ota，0755）；路由器轉發一個非標準 port 到 NAS 的 sshd；sshd 只允許 key 登入；把主機的 host key 加進 `OTA_KNOWN_HOSTS`。
  - 遠端要日誌的用法。

- [ ] **Step 1: Write the failing checks**
  - `test-receive.sh`（`docker run --rm debian:trixie`，掛載 deploy 目錄）：
    - `ok`：正常 bundle 會被替換。
    - `refused-bad-sha`：sha 不符被拒絕，舊版本不變。
    - `refused-extra-file`：多一個檔案被拒絕，舊版本不變。
    - `refused-symlink`
    - `refused-oversize`：用 `head -c` 產生超過 128 MiB 的資料流。
    - `refused-bad-json`
  - sim 新增的檢查：
    - `check "ota account restricted"`：`authorized_keys` 每一行都以 `restrict,command="/usr/local/bin/rustptt-ota-receive /var/lib/rustptt-ota"` 開頭。
    - `check "ota receive works"`：以 `rustptt-ota` 身分直接執行接收程式，餵一個 bundle，之後 `latest.json` 存在。
    - `check "server offers the pushed apk"`：伺服器記錄出現 OTA 版本被接受的 `info!`；Task 2 要在 `current()` 第一次驗證成功時記錄 `ota: offering <version_name>`。
- [ ] **Step 2: Run, expect FAIL**：`bash rust/rustptt-server/deploy/ota/test-receive.sh`，以及 package 加 sim（指令同計畫 1 的 Task 6）
- [ ] **Step 3: Implement**
- [ ] **Step 4: Run all checks, expect ok**（包括原本的 15 項 sim 檢查）；`bash -n` 與 shellcheck 也要通過
- [ ] **Step 5: Commit**：`feat(rs-server): restricted SSH receiver for CI-pushed APK updates`

---

### Task 5: CI pushes the APK to every OTA target (client repo)

**Files:**
- Create: `CLI/tools/ota/push-ota.sh`
- Create: `CLI/tools/ota/test-push-ota.sh`
- Modify: `CLI/.github/workflows/build-apk.yml`：在 push 到 master 建好 APK 之後新增一步

**Interfaces:**
- `push-ota.sh <apk> <version_code> <version_name> <commit>`：
  1. 在暫存目錄做出 `latest.apk` 和 `latest.json`（sha256 用 `sha256sum`，size 用 `stat -c %s`），打包成 tar。
  2. 讀 `OTA_TARGETS`（每行 `host:port`，略過空行和 `#` 開頭的行）。
  3. 對每個目標執行 `ssh -i "$OTA_KEY_FILE" -o UserKnownHostsFile="$OTA_KNOWN_HOSTS_FILE" -o StrictHostKeyChecking=yes -o BatchMode=yes -o ConnectTimeout=20 -p <port> rustptt-ota@<host> < bundle.tar`。
  4. 每個目標失敗時重試 3 次，間隔 10 秒。全部做完後，只要有任何目標失敗，就以非 0 結束並列出失敗的目標。
  - `OTA_SSH_CMD` 環境變數可以取代 ssh 指令，供測試用：給一個 shell 指令，從 stdin 讀 tar。
- `test-push-ota.sh`：用 `OTA_SSH_CMD` 把 bundle 直接接到 `RustPTT-Server` repo 的 `rustptt-ota-receive`（路徑用參數或環境變數指定），在 Docker 的 debian 容器裡跑。驗證兩件事：
  - 推送後 `latest.json` 的 `version_code` 與 sha256 正確；
  - 一個目標失敗時，`push-ota.sh` 會以非 0 結束，但其他目標仍會推送。
- `build-apk.yml` 新增的步驟：
  - 條件：`github.event_name == 'push' && github.ref == 'refs/heads/master'`。
  - 如果 `secrets.OTA_SSH_KEY` 或 `secrets.OTA_TARGETS` 是空的，印出 `::notice::OTA push skipped (no secrets)` 並成功結束。
  - 否則把 key 和 known_hosts 寫到 `$RUNNER_TEMP`（權限 0600），以 versionCode = `3070300 + $(git rev-list --count HEAD)` 呼叫 `push-ota.sh`。需要 checkout 時加 `fetch-depth: 0`，計數才正確；現有設定若已經是完整 clone，就沿用。
  - versionName 照 Gradle 的現行規則；如果規則不容易取得，就用 `dev-<short sha>`，並在報告中說明。

- [ ] **Step 1: Write `test-push-ota.sh` and run it, expect FAIL**（`push-ota.sh` 還不存在）
- [ ] **Step 2: Implement `push-ota.sh` and the workflow step**
- [ ] **Step 3: Run `test-push-ota.sh`, expect PASS**；workflow 檔要通過 `actionlint`（如果能用 Docker 執行 `rhysd/actionlint`）
- [ ] **Step 4: Commit**（在 `CLI/`）：`ci(ota): push each master APK to the RustPTT servers over a restricted SSH key`

---

## 完成後（不屬於本計畫的工作）
- 是否推送 master，要另外問使用者。合併後 NAS 會在 04:00 自動更新。
- 使用者要自己完成：建立 SSH key、設定 GitHub secrets（`OTA_SSH_KEY`、`OTA_TARGETS`、`OTA_KNOWN_HOSTS`）、在 NAS 上建立 `rustptt-ota` 帳號、設定路由器 port 轉發。這些都涉及安全與外部設定，執行前要先問使用者。
- 計畫 2（客戶端）：定位走心跳、OTA 按鈕走 TCP、日誌上傳走 TCP、處理 `REQUEST`、刪掉 hub 相關程式與 `tools/mumla-hub/`。
