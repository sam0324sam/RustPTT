# 定位走心跳：伺服器端（RustPTT-Server）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** RustPTT-Server 收下夾在 TCP 心跳裡的定位點與健康狀態並確認收下；在不拖慢語音的前提下存到定位資料目錄（VPS 上是獨立資料硬碟）；推給宣告為手機的連線；支援「馬上定位」。

**Architecture:**
- 協定：擴充 `Mumble.proto`，包括 `Ping` 的 102–104 欄位、`Authenticate.rustptt_role`，以及新訊息型別 100 `RustpttLocation`。
- `src/location.rs`：純記憶體邏輯，不碰檔案、不碰網路，包括驗證、去重、ack、軌跡、最後已知狀態、匯出與合併、`SNAPSHOT` 分批。
- `src/loc_io.rs`：檔案格式與一條獨立的寫檔執行緒（`std::thread`，不是 tokio）。負責標記檔檢查、「只存記憶體」模式、硬碟出現時合併、去抖寫 `latest.json`、清理舊檔。
- 接線：由 `src/server.rs` 負責；`src/net.rs` 的每秒 tick 處理換日、合併推送、清理。
- 部署：`install.sh --data-disk <阿里雲硬碟ID>`，加上明確的 `--format-new-disk`；只有定位資料放硬碟。

**Tech Stack:** Rust 2021、tokio、prost/protox、serde/serde_json；bash 與 systemd（部署）。

**Spec:** `docs/superpowers/specs/2026-12-18-location-over-heartbeat-design.md`（本 repo，已依 2026-12-18 審查更新）

**Repo:** 程式碼全部在 `C:\Users\Sam\orca\workspaces\mumla\RustPTT-Server`（下稱 `SRV/`）。
- 分支：從 `master` 開 `feat/location`。
- 建置與測試**只能**用 `SRV/rust/cargo-linux.sh`（Docker 容器），在 Git Bash 執行時要加 `MSYS_NO_PATHCONV=1`。
- 不要在 NAS 上編譯。

這是三份計畫中的第 1 份。第 2 份是客戶端回報，第 3 份是手機地圖，兩者都依賴本計畫 Task 1 定下的 proto。

## Global Constraints
- RustPTT 專用 proto 欄位、訊息型別編號從 100 起：`Ping.rustptt_fixes = 102`、`rustptt_health = 103`、`rustptt_fix_ack = 104`；`Authenticate.rustptt_role = 100`；TCP 訊息型別 `RustpttLocation = 100`。
- `RustpttLocation.Kind`：`KIND_UNSPECIFIED = 0`（一律忽略）、`SUBSCRIBE = 1`、`UNSUBSCRIBE = 2`、`LOCATE_NOW = 3`、`SNAPSHOT = 4`、`UPDATE = 5`、`REPORT_NOW = 6`；另有 `since_ms = 3`、`more = 4`。
- 角色：`0` = 未宣告（原版客戶端）、`1` = 對講機、`2` = 手機。只有角色 2 能 `SUBSCRIBE`、`UNSUBSCRIBE`、`LOCATE_NOW`。「回報者」= 角色 1 或 2。
- 型別 100 只送給：訂閱中的角色 2 連線（`SNAPSHOT`、`UPDATE`），以及回報者（`REPORT_NOW`）。角色 0 永遠收不到。
- 驗證：緯度在 ±90°、經度在 ±180° 內；`time_ms` 不得晚於伺服器時間 10 分鐘以上，也不得早於 7 天前；每人每 10 分鐘最多收 300 點。驗證失敗的點**丟掉但仍確認**，而且**不更新** `last_seq`、`last_time_ms`。一次只處理前 50 點，第 51 點以後**不確認**。
- 最後已知位置 = `time_ms` 最大的已收下點。軌跡與 jsonl 的日期依**點本身的** `time_ms`（UTC+8）；只有今天的點進記憶體軌跡與 `UPDATE`。
- 保存：`<loc_dir>/YYYY-MM-DD.jsonl`（append 後 fsync）與 `<loc_dir>/latest.json`（最多每 5 秒一次、SIGTERM 時立刻；暫存檔 + fsync + rename + fsync 目錄）。保留 **14 天**；每人每天最多 **2,000** 點（記憶體與 jsonl 都是）；成員最多 **200** 人。目錄 0700、檔案 0600。
- `<loc_dir>`：`RUSTPTT_LOCATION_DIR` 有設定時用它，且伺服器**絕不**自己建立標記檔 `.rustptt-locations`；沒設定時用 `<data_dir>/locations`，伺服器自己建立標記檔。
- 語音優先：tokio 執行緒上不做任何定位檔案 I/O；持有 locations 鎖時不做 I/O、不拿 world 鎖。鎖的順序固定 world → locations。定位資料目錄出任何錯都不能讓程式結束。
- `LOCATE_NOW`：全伺服器共用冷卻時間，預設 **60 秒**（`Config.locate_now_cooldown`），檢查與記錄在同一個鎖內完成，冷卻中直接忽略。同一個人的 `UPDATE` 每秒最多一則。`SNAPSHOT` 每則編碼後 ≤ **256 KiB**。
- 成員鍵值用名稱轉小寫（伺服器既有的同名判斷就不分大小寫），顯示時用最後一次登入的原始名稱。

## Review Focus
1. **確認遺失後重送，而且中間伺服器重啟過**：同一批點重送時不重複，`ack` 照樣回最大 seq。→ Task 2 `resend_with_same_seq_is_not_duplicated`、Task 3 `restart_keeps_dedup_state`
2. **裝置收過一個時間錯到未來的點，之後重裝、seq 從 1 重算**：錯的點被丟掉，不影響之後的點。→ Task 2 `dropped_future_point_does_not_poison_dedup`
3. **斷線很久後補送昨天的點**：寫進昨天的檔案，不進今天的軌跡和 `UPDATE`，也不蓋掉比較新的最後已知位置。→ Task 2 `backfilled_old_point_goes_to_its_own_day`、Task 3 `appends_land_in_fix_date_file`
4. **開機時資料硬碟不在，之後才出現**：語音照常；先只存記憶體，標記檔出現後合併，硬碟上原有的資料不被覆蓋。→ Task 3 `memory_mode_then_marker_appears_merges_without_loss`、Task 6 模擬情境
5. **手機斷線沒送 `UNSUBSCRIBE`，或一台客戶端狂送點**：不再推給斷線的手機；其他手機不會被佇列塞爆踢掉。→ Task 5 `abrupt_phone_disconnect_stops_pushes`、`flooding_reporter_is_rate_limited_and_coalesced`

---

### Task 1: Protocol extensions and config

**Files:**
- Modify: `SRV/src/Mumble.proto`（`Ping` 在第 49 行附近；`Authenticate`；檔尾新增訊息）
- Modify: `SRV/rust/rustptt-server/src/proto.rs`（`MsgType` 加上 `RustpttLocation = 100`；`from_u16` 加上 `100 =>`）
- Modify: `SRV/rust/rustptt-server/src/config.rs`：
  - `locate_now_cooldown: Duration`，預設 60 秒，不讀環境變數
  - `location_dir: Option<PathBuf>`，讀 `RUSTPTT_LOCATION_DIR`
- Test: `proto.rs`、`config.rs` 內的 `#[cfg(test)]`

**Interfaces:**
- Produces:
  - `mp::RustpttFix`、`mp::RustpttHealth`、`mp::RustpttLocation`、`mp::RustpttMember`、`mp::rustptt_location::Kind`
  - `MsgType::RustpttLocation`
  - `Config::locate_now_cooldown`、`Config::location_dir`

- [ ] **Step 1: Write the failing tests**

```rust
#[test]
fn rustptt_location_type_id_is_100() {
    assert_eq!(MsgType::from_u16(100), Some(MsgType::RustpttLocation));
    let f = frame(MsgType::RustpttLocation, &mp::RustpttLocation {
        kind: Some(mp::rustptt_location::Kind::LocateNow as i32), ..Default::default() });
    assert_eq!(u16::from_be_bytes([f[0], f[1]]), 100);
    assert_eq!(mp::rustptt_location::Kind::KindUnspecified as i32, 0);
    assert_eq!(mp::rustptt_location::Kind::ReportNow as i32, 6);
    let p = mp::Ping { rustptt_fix_ack: Some(7), rustptt_fixes: vec![mp::RustpttFix { seq: Some(7), ..Default::default() }], ..Default::default() };
    let back = mp::Ping::decode(prost::Message::encode_to_vec(&p).as_slice()).unwrap();
    assert_eq!((back.rustptt_fix_ack, back.rustptt_fixes[0].seq), (Some(7), Some(7)));
}
```

`config.rs` 測試：設定 `RUSTPTT_LOCATION_DIR=/mnt/loc` 時 `location_dir == Some("/mnt/loc")`；沒設定時是 `None`；`locate_now_cooldown` 預設 60 秒。寫法比照既有的 `data_dir` 測試。

- [ ] **Step 2: Run them, expect a compile failure**：`MSYS_NO_PATHCONV=1 rust/cargo-linux.sh rustptt-server test --lib`
- [ ] **Step 3: Add the proto definitions**：照設計文件〈協定〉一節原樣加入。每個欄位都附一行註解，風格比照既有的 `rustptt_probe`。
- [ ] **Step 4: Add `MsgType::RustpttLocation = 100` and the two config fields**
- [ ] **Step 5: Run all server tests, expect PASS**（現有的 15 + 13 個測試也要通過）
- [ ] **Step 6: Commit**：`feat(rs-server): proto for heartbeat location reports and RustpttLocation messages`

---

### Task 2: Location store (memory only)

**Files:**
- Create: `SRV/rust/rustptt-server/src/location.rs`（`lib.rs` 加上 `pub mod location;`）

**Interfaces:**
- Consumes: Task 1 的 proto 型別。
- Produces:
  - `pub fn utc8_date(time_ms: i64) -> String`：回傳 `"YYYY-MM-DD"`。
  - `pub struct LocationStore`：`LocationStore::new() -> Self`。
  - `ingest(&mut self, name: &str, fixes: &[mp::RustpttFix], health: Option<&mp::RustpttHealth>, now_ms: i64) -> Ingest`
  - `pub struct Ingest { pub ack: Option<u64>, pub accepted: Vec<mp::RustpttFix>, pub today: Vec<mp::RustpttFix>, pub changed: bool }`
    - `ack`：本次處理過的點（前 50 點）中最大的 seq，被丟掉的點也算。
    - `accepted`：所有收下的點，給寫檔用。
    - `today`：其中定位時間是今天（UTC+8）的點，給 `UPDATE` 用。
    - `changed`：有收下點、或有健康資料時為 true。
  - `roll_day(&mut self, now_ms: i64)`：日期一換，就清空所有人的今天軌跡（最後已知狀態保留）。`ingest` 開頭也會呼叫。
  - `members(&self, online: &HashMap<String, u32>, since_ms: i64) -> Vec<mp::RustpttMember>`
    - 每人一筆：最後健康狀態，加上今天 `time_ms > since_ms` 的軌跡點。
    - 今天沒有點的人，`track` 只放最後已知的那一點。
    - `online` 的鍵是小寫名稱、值是 session；沒在線的人 session 填 0。
  - `member(&self, name: &str, session: u32) -> Option<mp::RustpttMember>`：只填 name、session、last_seen_ms、health，不帶軌跡，給上線、下線的 `UPDATE` 用。
  - `pub fn snapshot_chunks(members: Vec<mp::RustpttMember>, max_bytes: usize) -> Vec<mp::RustpttLocation>`：`kind = SNAPSHOT`，每則編碼後 ≤ `max_bytes`；單一成員的軌跡太長時，拆到多則（後面幾則重複帶 name 和 session）；除了最後一則，`more = true`。
  - 匯出與合併，給 Task 3 用：
    - `export(&self) -> LatestFile`
    - `merge(&mut self, latest: LatestFile, today_rows: Vec<(String, mp::RustpttFix)>)`：同一人取 `time_ms` 較新的最後已知點；`last_seq`、`last_time_ms`、`last_seen_ms` 取較大值；今天軌跡依 `(seq, time_ms)` 去重後依 `time_ms` 排序。
    - `#[derive(Serialize, Deserialize)] pub struct LatestFile { pub version: u32, pub members: Vec<LatestMember> }`
    - `LatestMember { key, name, last_seq, last_time_ms, last_seen_ms, last_fix: Option<FixRow>, health: Option<HealthRow> }`
    - `FixRow`、`HealthRow` 是 proto 欄位的 serde 鏡像；JSON 的 key 用 proto 欄位名稱。
- 去重規則（每人記住 `last_seq`、`last_time_ms`，只有**收下**的點會更新它們）：
  - seq ≤ `last_seq` 且 `time_ms` ≤ `last_time_ms`：視為重送，略過。
  - seq ≤ `last_seq` 但 `time_ms` 比較新：視為裝置重裝，收下，並把 `last_seq` 重設成這個 seq。
  - `last_time_ms` = 已收下點中最大的 `time_ms`。
- 其他規則：
  - `last_seen_ms` = 最後一次 `ingest` 的 `now_ms`，就算這次沒有點也要更新。
  - 速率上限：每人 10 分鐘固定視窗 300 點；超過的點丟掉但確認，每個視窗記一次 `warn!`。
  - 成員已滿 200 人時，新名稱的點丟掉但確認，並記 `warn!`。
  - 記憶體中的軌跡用精簡結構（例如 `struct Pt { seq: u64, t: i64, lat: i32, lon: i32, acc: u32, alt: i32, src: u8 }`），輸出時再轉成 proto。

- [ ] **Step 1: Write the failing tests**

```rust
const NOW: i64 = 1_797_566_400_000; // 2026-12-18 12:00 UTC+8
fn fix(seq: u64, t: i64) -> mp::RustpttFix {
    mp::RustpttFix { seq: Some(seq), time_ms: Some(t), lat_e7: Some(409_600_000), lon_e7: Some(1_154_500_000), acc_dm: Some(80), ..Default::default() }
}
fn none() -> HashMap<String, u32> { HashMap::new() }

#[test]
fn utc8_date_boundaries() {
    assert_eq!(utc8_date(1_766_000_000_000), "2025-12-18");
    assert_eq!(utc8_date(1_797_523_200_000), "2026-12-18");
    assert_eq!(utc8_date(1_797_523_199_999), "2026-12-17");
    assert_eq!(utc8_date(0), "1970-01-01");
}

#[test]
fn ingest_acks_max_seq_and_keeps_order() {
    let mut s = LocationStore::new();
    let r = s.ingest("Hiyoko", &[fix(1, NOW - 120_000), fix(2, NOW - 60_000)], None, NOW);
    assert_eq!((r.ack, r.accepted.len(), r.today.len(), r.changed), (Some(2), 2, 2, true));
    let m = &s.members(&none(), 0)[0];
    assert_eq!((m.name(), m.session(), m.track.len()), ("Hiyoko", 0, 2));
}

#[test]
fn resend_with_same_seq_is_not_duplicated() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(1, NOW - 1000), fix(2, NOW)], None, NOW);
    let r = s.ingest("A", &[fix(1, NOW - 1000), fix(2, NOW)], None, NOW + 5);
    assert_eq!((r.ack, r.accepted.len()), (Some(2), 0));
    assert_eq!(s.members(&none(), 0)[0].track.len(), 2);
}

#[test]
fn seq_reset_with_newer_time_is_accepted() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(50, NOW - 60_000)], None, NOW);
    let r = s.ingest("a", &[fix(1, NOW)], None, NOW);
    assert_eq!((r.ack, r.accepted.len()), (Some(1), 1));
    assert_eq!(s.ingest("a", &[fix(2, NOW + 1000)], None, NOW + 1000).accepted.len(), 1);
}

#[test]
fn bad_time_and_coords_are_dropped_but_acked() {
    let mut s = LocationStore::new();
    let future = fix(1, NOW + 11 * 60_000);
    let ancient = fix(2, NOW - 8 * 86_400_000);
    let mut off_map = fix(3, NOW); off_map.lat_e7 = Some(910_000_000);
    let r = s.ingest("a", &[future, ancient, off_map], None, NOW);
    assert_eq!((r.ack, r.accepted.len()), (Some(3), 0));
}

#[test]
fn dropped_future_point_does_not_poison_dedup() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(5, NOW - 60_000), fix(6, NOW + 365 * 86_400_000)], None, NOW);
    // reinstalled device: seq restarts, times are real
    let r = s.ingest("a", &[fix(1, NOW), fix(2, NOW + 1000)], None, NOW + 1000);
    assert_eq!(r.accepted.len(), 2);
}

#[test]
fn backfilled_old_point_goes_to_its_own_day() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(10, NOW)], None, NOW);
    let yesterday = NOW - 20 * 3_600_000;
    let r = s.ingest("a", &[fix(11, yesterday)], None, NOW + 1000);
    assert_eq!((r.accepted.len(), r.today.len()), (1, 0));
    let m = &s.members(&none(), 0)[0];
    assert_eq!((m.track.len(), m.track[0].time_ms()), (1, NOW)); // latest stays the newer fix
}

#[test]
fn only_first_50_points_rate_limit_and_2000_per_day() {
    let mut s = LocationStore::new();
    let many: Vec<_> = (1..=60).map(|i| fix(i, NOW + i as i64)).collect();
    let r = s.ingest("a", &many, None, NOW + 100);
    assert_eq!((r.accepted.len(), r.ack), (50, Some(50))); // 51..60 not acked, client resends them
    // 300 per 10 min: the next 250 are accepted, the rest dropped but acked
    for b in 0..6u64 {
        let batch: Vec<_> = (0..50).map(|i| { let q = 100 + b * 50 + i; fix(q, NOW + q as i64) }).collect();
        let r = s.ingest("a", &batch, None, NOW + 200);
        assert_eq!(r.ack, Some(100 + b * 50 + 49));
    }
    assert_eq!(s.members(&none(), 0)[0].track.len(), 300);
    // 2000 per day, across windows, newest kept
    for b in 0..40u64 {
        let t0 = NOW + 600_000 * (b as i64 + 1);
        let batch: Vec<_> = (0..50).map(|i| fix(1000 + b * 50 + i, t0 + i as i64)).collect();
        s.ingest("a", &batch, None, t0 + 100);
    }
    let t = &s.members(&none(), 0)[0].track;
    assert_eq!((t.len(), t.last().unwrap().seq()), (2000, 2999));
}

#[test]
fn health_only_ping_updates_last_seen() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(1, NOW)], None, NOW);
    let h = mp::RustpttHealth { battery_pct: Some(42), heartbeat_s: Some(285), ..Default::default() };
    let r = s.ingest("a", &[], Some(&h), NOW + 300_000);
    assert!(r.changed && r.ack.is_none());
    let m = s.member("a", 9).unwrap();
    assert_eq!((m.session(), m.last_seen_ms(), m.health.unwrap().battery_pct()), (9, NOW + 300_000, 42));
}

#[test]
fn day_rollover_keeps_last_known_only() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(1, NOW - 1000), fix(2, NOW)], None, NOW);
    s.roll_day(NOW + 13 * 3_600_000); // past midnight UTC+8
    let m = &s.members(&none(), 0)[0];
    assert_eq!((m.track.len(), m.track[0].seq()), (1, 2));
}

#[test]
fn since_ms_filters_todays_track() {
    let mut s = LocationStore::new();
    s.ingest("a", &[fix(1, NOW - 2000), fix(2, NOW - 1000), fix(3, NOW)], None, NOW);
    assert_eq!(s.members(&none(), NOW - 1500)[0].track.len(), 2);
}

#[test]
fn snapshot_chunks_respect_size_and_keep_every_point() {
    let mut s = LocationStore::new();
    for u in 0..100 {
        for b in 0..40u64 {
            let t0 = NOW - 40_000_000 + 600_000 * b as i64;
            let batch: Vec<_> = (0..50).map(|i| fix(b * 50 + i + 1, t0 + i as i64)).collect();
            s.ingest(&format!("u{u}"), &batch, None, t0 + 100);
        }
    }
    let chunks = snapshot_chunks(s.members(&none(), 0), 256 * 1024);
    assert!(chunks.len() > 1);
    assert!(chunks.iter().all(|c| prost::Message::encoded_len(c) <= 256 * 1024));
    assert!(chunks[..chunks.len() - 1].iter().all(|c| c.more()) && !chunks.last().unwrap().more());
    let total: usize = chunks.iter().flat_map(|c| &c.members).map(|m| m.track.len()).sum();
    assert_eq!(total, 100 * 2000);
}

#[test]
fn export_merge_round_trip_keeps_newer_side() {
    let mut a = LocationStore::new();
    a.ingest("x", &[fix(7, NOW - 1000)], None, NOW - 1000);
    let mut b = LocationStore::new();
    b.ingest("x", &[fix(3, NOW)], None, NOW);
    b.merge(a.export(), vec![("x".into(), fix(7, NOW - 1000))]);
    let m = &b.members(&none(), 0)[0];
    assert_eq!((m.track.len(), m.track.last().unwrap().seq()), (2, 3));
    assert_eq!(b.export().members[0].last_seq, 7);
}
```

- [ ] **Step 2: Run them, expect FAIL**：`rust/cargo-linux.sh rustptt-server test --lib location`
- [ ] **Step 3: Implement `location.rs`**

`utc8_date` 不加新相依套件：把時間加上 8 小時後換算成日數，再用 Howard Hinnant 的 days-from-civil 反算出年月日。`serde` 若還不是相依套件，就加上 `serde = { version = "1", features = ["derive"] }`（`serde_json` 已經有）。

- [ ] **Step 4: Run them, expect PASS**；clippy `-D warnings` 也要通過
- [ ] **Step 5: Commit**：`feat(rs-server): in-memory location store with validation, ack, dedup and snapshot chunking`

---

### Task 3: Location files and the writer thread

**Files:**
- Create: `SRV/rust/rustptt-server/src/loc_io.rs`（`lib.rs` 加上 `pub mod loc_io;`）

**Interfaces:**
- Consumes: Task 2 的 `LocationStore`、`LatestFile`、`utc8_date`。
- Produces:
  - `pub enum LocDir { Owned(PathBuf), Guarded(PathBuf) }`
    - `Owned`：`<data_dir>/locations`，需要時自己建立目錄與標記檔。
    - `Guarded`：來自 `RUSTPTT_LOCATION_DIR`，只有標記檔 `.rustptt-locations` 已存在時才寫；絕不建立標記檔，也不建立目錄。
  - `pub fn jsonl_line(name: &str, f: &mp::RustpttFix) -> String`
  - `pub fn load(dir: &Path, now_ms: i64) -> anyhow::Result<(LatestFile, Vec<(String, mp::RustpttFix)>)>`
    - 讀 `latest.json` 與今天的 jsonl。
    - `latest.json` 解析失敗：改名成 `latest.json.corrupt-<now_ms>`，回傳空的 `LatestFile`。
    - jsonl 讀不懂的行：略過並 `warn!` 一次。
  - `pub struct LocWriter`，以及 `LocWriter::spawn(dir: LocDir, store: Arc<std::sync::Mutex<LocationStore>>) -> LocWriter`。它啟動一條 `std::thread`，用 `std::sync::mpsc` 收以下指令：
    - `LocWriter::append(&self, name: &str, fixes: &[mp::RustpttFix])`：非阻塞送出；依每點的 `utc8_date(time_ms)` 分檔 append，每批 fsync。
    - `LocWriter::mark_dirty(&self)`：`latest.json` 需要重寫；寫檔執行緒最多每 5 秒寫一次。
    - `LocWriter::prune(&self, now_ms: i64)`：刪除 14 天前的 jsonl；`latest` 裡 `last_seen_ms` 早於 14 天前的人，從 store 移除後重寫 `latest.json`。
    - `LocWriter::flush_blocking(&self, timeout: Duration)`：立刻寫 `latest.json` 並等它完成，給關機用。
    - `LocWriter::is_disk_mode(&self) -> bool`：給記錄與測試用。
  - 寫檔執行緒的模式：
    - **硬碟模式**：每次寫檔前確認標記檔還在、內容沒變（讀一個小檔，成本可忽略）。不對就切回只存記憶體並 `warn!`。
    - **只存記憶體模式**：append 的行先放進緩衝（上限 20,000 行，超過丟最舊的並警告）；每 30 秒檢查一次標記檔。標記檔出現時：
      1. `load` 硬碟上的資料。
      2. 鎖住 store 呼叫 `merge`（鎖內不做 I/O）。
      3. 依 `(key, seq, time_ms)` 跳過硬碟上已經有的行，把緩衝補寫進去。
      4. 重寫 `latest.json`，切到硬碟模式並 `info!`。
    - 啟動時就照上面的流程處理一次，所以伺服器啟動時硬碟已經在的情況也走同一條路。
  - 所有錯誤只記 `warn!`，不 panic、不結束程式。目錄 0700、檔案 0600（以 `OpenOptions::mode` 建立，不依賴 umask）。`latest.json` 寫暫存檔、fsync、rename、fsync 目錄。

- [ ] **Step 1: Write the failing tests**（`loc_io.rs` 內，用 `tempfile`；等待寫檔執行緒的地方，用 `flush_blocking` 或最多 3 秒的輪詢輔助函式，不用固定 sleep）

```rust
#[test]
fn owned_dir_creates_marker_and_restores_after_restart() { /* Owned → ingest+append+mark_dirty → flush →
    drop → load() returns the member with its last fix and today's rows; latest.json mode is 0600 */ }

#[test]
fn restart_keeps_dedup_state() { /* store A ingests seq 1..2, flush; store B = new()+merge(load()); B.ingest
    of the same two points gives accepted.len() == 0 and ack == Some(2) */ }

#[test]
fn appends_land_in_fix_date_file() { /* append one point from yesterday (UTC+8) and one from today →
    two files, one line each */ }

#[test]
fn guarded_dir_without_marker_never_writes() { /* Guarded(tempdir) with no marker → append + mark_dirty +
    flush → directory contains no files; is_disk_mode() == false */ }

#[test]
fn memory_mode_then_marker_appears_merges_without_loss() {
    /* disk already holds latest.json with member "old" and today's jsonl with 3 rows (written by load-compatible
       helper) but no marker; writer starts Guarded → memory mode; ingest 2 new points for "new" and append;
       create the marker; wait ≤ 35 s (test-only: LocWriter::spawn_with_poll(.., Duration::from_millis(50)))
       → disk mode; latest.json has both "old" and "new"; today's jsonl has 3 + 2 lines, no duplicates */
}

#[test]
fn marker_removed_while_running_switches_to_memory() { /* disk mode → delete marker → next append does not
    recreate any file in a Guarded dir; is_disk_mode() becomes false */ }

#[test]
fn corrupt_latest_is_set_aside() { /* write "{garbage" to latest.json → load() is Ok(empty) and a
    latest.json.corrupt-* file exists; a truncated last jsonl line is skipped */ }

#[test]
fn prune_drops_files_and_members_older_than_14_days() { /* files 15 days old deleted, member last seen 15
    days ago removed from latest.json, 13-day-old file kept */ }
```

每個測試的斷言都照註解寫成程式碼。輪詢間隔要能在測試中調短：加一個 `spawn_with_poll(dir, store, poll: Duration)`，`spawn` 用 30 秒呼叫它。

- [ ] **Step 2: Run them, expect FAIL**：`rust/cargo-linux.sh rustptt-server test --lib loc_io`
- [ ] **Step 3: Implement `loc_io.rs`**
- [ ] **Step 4: Run them, expect PASS**；整個 crate 的測試和 clippy 也要全過
- [ ] **Step 5: Commit**：`feat(rs-server): write locations off the voice path, survive a missing or late data disk`

---

### Task 4: Server wiring — roles, heartbeat ingest, ack reply, shutdown flush

**Files:**
- Modify: `SRV/rust/rustptt-server/src/server.rs`
  - `UserInfo` 加 `role: u32`、`subscribed: bool`
  - `authenticate` 讀 `m.rustptt_role()`
  - `handle_authed` 的 `MsgType::Ping` 分支
  - `Server` 加 `locations: Arc<std::sync::Mutex<LocationStore>>`、`loc_writer: LocWriter`
- Modify: `SRV/rust/rustptt-server/src/net.rs`
  - 建立 `Server` 時決定 `LocDir`：`cfg.location_dir` 有值時是 `Guarded`，否則是 `Owned(cfg.data_dir.join("locations"))`。
  - 每秒的 tick（`sweep_loop`）：呼叫 `roll_day(now)`；每小時呼叫一次 `loc_writer.prune(now)`。
  - 所有 loop 結束後（關機路徑），呼叫 `loc_writer.flush_blocking(Duration::from_secs(3))`。
- Modify: `SRV/rust/rustptt-server/tests/common/mod.rs`：新增 `login_as(name, password, role: u32)`，現有的 `login` 改成呼叫 `login_as(.., 0)`
- Modify: `SRV/rust/rustptt-server/deploy/vps/rustptt-server.service`：`[Unit]` 加 `StartLimitIntervalSec=0`
- Test: `SRV/rust/rustptt-server/tests/location.rs`（新檔）

**Interfaces:**
- Consumes: Task 2 的 `LocationStore`，Task 3 的 `LocWriter`、`LocDir`。
- Ping 處理：
  - `rustptt_fixes` 是空的、而且沒有 `rustptt_health` 時，完全不碰定位，回覆和現在一樣（沒有 104 欄位）。
  - 其他情況：
    1. 拿 locations 的鎖呼叫 `ingest`，放掉鎖。
    2. 若有收下點，呼叫 `loc_writer.append`。
    3. 若 `changed`，呼叫 `loc_writer.mark_dirty()`，再呼叫 `publish`。
    4. 回覆的 `Ping` 加上 `rustptt_fix_ack = ingest.ack`。
- 推送：
  - `fn publish(&self, member: mp::RustpttMember)`：送 `RustpttLocation{kind: UPDATE, members: [member]}` 給所有 `subscribed` 的連線。同一個人在 1 秒內已推送過時，先合併到 `pending_updates: Mutex<HashMap<String, mp::RustpttMember>>`（新點附加到 `track`、health 取最新），由每秒的 tick 送出。
  - `publish` 先拿 world 的鎖找出目標連線，絕不在持有 locations 鎖時呼叫。Task 5 也會用到。
- 鎖的順序：world → locations。`authenticate`、`unregister` 這類已經持有 world 的地方，可以再拿 locations；Ping 處理要先放掉 locations 才拿 world。

- [ ] **Step 1: Write the failing e2e tests**

```rust
#[tokio::test]
async fn heartbeat_fixes_are_acked_and_resends_do_not_duplicate() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let mut radio = connect_tls(srv.addr, &Identity::new()).await;
    radio.login_as("Hiyoko", "", 1).await.unwrap();
    let now = now_ms();
    let fixes = vec![fix(1, now - 60_000), fix(2, now)];
    radio.send(MsgType::Ping, &mp::Ping { timestamp: Some(5), rustptt_fixes: fixes.clone(), ..Default::default() }).await;
    let r: mp::Ping = radio.expect_msg(MsgType::Ping).await;
    assert_eq!((r.timestamp, r.rustptt_fix_ack), (Some(5), Some(2)));
    radio.send(MsgType::Ping, &mp::Ping { timestamp: Some(6), rustptt_fixes: fixes, ..Default::default() }).await;
    assert_eq!(radio.expect_msg::<mp::Ping>(MsgType::Ping).await.rustptt_fix_ack, Some(2));
    // A plain ping gets no ack field.
    radio.send(MsgType::Ping, &mp::Ping { timestamp: Some(7), ..Default::default() }).await;
    assert_eq!(radio.expect_msg::<mp::Ping>(MsgType::Ping).await.rustptt_fix_ack, None);
    srv.shutdown.cancel();
    srv.join.await.unwrap(); // shutdown flushes latest.json
    let total: usize = std::fs::read_dir(dir.path().join("locations")).unwrap()
        .filter_map(|e| e.ok()).filter(|e| e.path().extension().is_some_and(|x| x == "jsonl"))
        .map(|e| std::fs::read_to_string(e.path()).unwrap().lines().count()).sum();
    assert_eq!(total, 2); // summed over day files, so a run near UTC+8 midnight still passes
    assert!(dir.path().join("locations/latest.json").exists());
}
```

（`now_ms()` 與 `fix()` 這兩個測試輔助函式放在 `tests/location.rs` 裡。如果 `RunningServer` 沒有可等待的 `join`，就照 `net.rs` 現有的結構加一個。）

- [ ] **Step 2: Run it, expect FAIL**：`rust/cargo-linux.sh rustptt-server test --test location`
- [ ] **Step 3: Implement the wiring above**
- [ ] **Step 4: Run all server tests (with and without `--features denoise`), expect PASS；clippy `-D warnings` 也要通過**
- [ ] **Step 5: Commit**：`feat(rs-server): ingest heartbeat location reports and ack them in the ping reply`

---

### Task 5: Subscriptions, snapshot and update pushes, locate-now

**Files:**
- Modify: `SRV/rust/rustptt-server/src/server.rs`
  - `handle_authed` 新增 `MsgType::RustpttLocation` 分支
  - `authenticate`、`unregister` 時送上線或下線的 `UPDATE`
  - `Server` 加 `last_locate_now: Mutex<Option<Instant>>`
- Test: `SRV/rust/rustptt-server/tests/location.rs`

**Interfaces:**
- Consumes: Task 4 的 `publish`、`UserInfo.{role, subscribed}`；Task 2 的 `members`、`member`、`snapshot_chunks`。
- Produces（訊息行為）：
  - `SUBSCRIBE`（只限 role 2）：設 `subscribed = true`，依序送出 `snapshot_chunks(members(online, since_ms), 256 * 1024)` 的每一則。
  - `UNSUBSCRIBE`（只限 role 2）：設 `subscribed = false`。
  - `LOCATE_NOW`（只限 role 2）：在同一個鎖裡檢查並記錄冷卻；不在冷卻中，就對所有 role 1、2 的連線送 `REPORT_NOW`（包括按的那支手機自己）。
  - `KIND_UNSPECIFIED`、不認得的 kind、其他角色送來的以上訊息：一律靜默忽略。
  - 登入成功與 `unregister` 時，若 `member(name, session)` 存在，就 `publish` 一則 `UPDATE`；下線時 session 填 0。

- [ ] **Step 1: Write the failing e2e tests**

```rust
#[tokio::test]
async fn phone_gets_snapshot_then_updates_radio_and_stock_clients_get_nothing() {
    // radio(role 1) reports 1 fix → phone(role 2) SUBSCRIBE → SNAPSHOT (more=false) has Hiyoko with 1 point,
    // session = radio.session → radio reports fix 2 → phone gets UPDATE with exactly that point.
    // stock client (role 0) and the radio never receive MsgType::RustpttLocation (expect_none 300 ms).
}

#[tokio::test]
async fn subscribe_since_ms_sends_only_newer_points() {
    // radio reports 3 fixes at t-2000, t-1000, t → phone SUBSCRIBE since_ms = t-1500 → SNAPSHOT track has 2 points.
}

#[tokio::test]
async fn only_phones_may_subscribe_or_locate() {
    // role 1 and role 0 send SUBSCRIBE and LOCATE_NOW → no SNAPSHOT, no REPORT_NOW to anyone.
    // a phone sending kind = 0 (KIND_UNSPECIFIED) gets nothing and is not subscribed.
}

#[tokio::test]
async fn locate_now_reaches_reporters_once_per_cooldown() {
    // cfg.locate_now_cooldown = 500 ms; a role-1 radio that has never sent a fix and a role-0 stock client.
    // phone LOCATE_NOW → the radio and the phone get REPORT_NOW, the stock client gets nothing;
    // immediate second LOCATE_NOW → nothing; after 600 ms → REPORT_NOW again.
}

#[tokio::test]
async fn abrupt_phone_disconnect_stops_pushes() {
    // two phones subscribe; phone A's socket is dropped without UNSUBSCRIBE; radio reports;
    // phone B still gets the UPDATE and the server logs no outgoing-queue-full disconnect.
}

#[tokio::test]
async fn flooding_reporter_is_rate_limited_and_coalesced() {
    // phone subscribed; radio sends 40 pings × 50 new fixes back-to-back → every ping is acked;
    // phone receives ≤ 3 UPDATE messages within 2 s, their points total 300 (rate limit), and stays connected.
}

#[tokio::test]
async fn login_and_logout_push_session_changes() {
    // phone subscribed; radio that reported earlier logs out → UPDATE session 0; logs in again →
    // UPDATE session = new session.
}
```

每個測試的斷言都照註解寫成程式碼：解碼 `mp::RustpttLocation`，比對 `kind`、`more`、`members[i].name()`、`session()`、`track.len()`、`track[0].seq()`。

- [ ] **Step 2: Run them, expect FAIL**
- [ ] **Step 3: Implement the behaviour above**
- [ ] **Step 4: Run all server tests (both feature sets) and clippy, expect PASS**
- [ ] **Step 5: Commit**：`feat(rs-server): push locations to subscribed phones and fan out locate-now`

---

### Task 6: Separate location data disk on the VPS

**Files:**
- Modify: `SRV/rust/rustptt-server/deploy/vps/install.sh`：新增 `--data-disk ID_OR_DEV` 與 `--format-new-disk`；`--help` 用的 `sed -n '2,18p'` 範圍跟著更新
- Create: `SRV/rust/rustptt-server/deploy/vps/rustptt-server-datadisk.conf`：systemd drop-in 範本
- Modify: `SRV/rust/rustptt-server/deploy/vps/package.sh`：新檔案也要打包進去
- Modify: `SRV/rust/rustptt-server/deploy/vps/README.md`：資料硬碟與阿里雲步驟
- Modify: `SRV/rust/rustptt-server/deploy/vps/test/run-vps-sim.sh`：新增資料硬碟情境

**Interfaces:**
- `install.sh --data-disk d-xxxx [--format-new-disk]`：
  - **找裝置**：
    - `d-` 開頭：依序找 `/dev/disk/by-id/virtio-<ID 去掉 d->`、`/dev/disk/by-id/nvme-Alibaba_Cloud_Elastic_Block_Storage_<ID 去掉 d->`。
    - `/dev/` 開頭：直接使用（模擬環境）。
    - 找不到裝置：在做任何改動之前就結束。
  - **拒絕的情況**（全部在改動前檢查）：裝置已被掛載；裝置是 `/` 所在的磁碟或其上層；裝置有分割區（`lsblk -n -o NAME` 多於一行）。
  - **格式化**：只有加上 `--format-new-disk`，而且 `wipefs -n` 與 `blkid -p` 都看不到任何簽章或分割表時，才執行：
    1. `mkfs.ext4 -L rustptt-loc`
    2. 暫時掛上，寫入標記檔 `.rustptt-locations`（內容是 32 個 hex 字元的亂數），擁有者 `rustptt`，目錄 0700、標記檔 0600。
    其他情況都不格式化：
    - 有檔案系統但沒有標記檔：拒絕。
    - 沒有檔案系統又沒加 `--format-new-disk`：拒絕並提示要加這個參數。
  - **掛載**：
    - 掛載點 `/var/lib/rustptt-locations`：建立為 root 擁有、權限 0000。
    - fstab：用 `grep -v` 加 `mv` 取代同一個掛載點的舊行（比照 env 檔在第 90–94 行的做法），寫入 `UUID=<u> /var/lib/rustptt-locations ext4 defaults,nofail,x-systemd.device-timeout=5s 0 2`。
    - `systemctl daemon-reload` 後 `mount /var/lib/rustptt-locations`。
  - **服務設定**：
    - env 檔設 `RUSTPTT_LOCATION_DIR=/var/lib/rustptt-locations`。
    - 安裝 drop-in `/etc/systemd/system/rustptt-server.service.d/datadisk.conf`：`Wants=` 與 `After=var-lib-rustptt\x2dlocations.mount`，以及 `ReadWritePaths=-/var/lib/rustptt-locations`。
    - UUID 記到 `/etc/rustptt-server/datadisk.uuid`。
  - **重跑安裝**（例如 `deploy.sh` 升級）時沒帶 `--data-disk`：讀 `datadisk.uuid`，照樣保留 fstab 行、drop-in 和 env 設定。
  - **順序**：停服務 → 掛載 → 匯入 `--state`（如果有）→ 啟動。
  - **相依套件**：`mkfs.ext4` 不存在時，`apt-get install -y e2fsprogs`（比照第 56–60 行安裝 nftables 的做法）。
- **README**：
  - 單獨建立硬碟再掛載（預設不隨實例釋放）；若跟實例一起建立，要到主控台關掉「隨實例釋放」。
  - 開啟自動快照策略。
  - 方案 B 順序：建立實例（停止狀態）→ `AttachDisk` → 開機；同一可用區開不出來時，從最新快照建硬碟。
  - 拆硬碟前先停服務、`umount`。
  - 執行中才掛上的硬碟：手動 `mount /var/lib/rustptt-locations` 即可，伺服器 30 秒內接手；萬一沒接手，就重啟服務。

- [ ] **Step 1: Write the failing simulation checks**

在 `run-vps-sim.sh` 新增 `--data-disk` 情境。容器內用 loop 裝置模擬資料硬碟（需要的話容器加 `--privileged`；loop 裝置屬於 Docker Desktop 的 VM，`trap` 裡要 `losetup -d`）。模擬環境沒有 udev，這裡也不需要。步驟與檢查：
1. 建立一個空的映像檔並 `losetup`。帶 `--data-disk /dev/loopN --format-new-disk` 部署。
   - `check "data disk mounted"`：`findmnt /var/lib/rustptt-locations` 是 loop 裝置
   - `check "location dir in disk mode"`：伺服器記錄出現 disk mode 的訊息
2. 在硬碟上放一個哨兵檔 `sentinel`，記下 UUID。不帶 `--format-new-disk` 重跑一次部署，再帶 `--data-disk /dev/loopN --format-new-disk` 重跑一次。
   - `check "disk never reformatted"`：UUID 相同、哨兵檔還在、第二次帶參數的安裝以非 0 結束
3. 停服務、`umount`、`losetup -d`，再重開服務。
   - `check "voice works without disk"`：UDP ping 有回應
   - `check "memory-only mode when disk missing"`：伺服器記錄出現 memory-only 的警告；掛載點底下沒有任何新檔案
4. 重新 `losetup` 同一個映像檔，`mount /var/lib/rustptt-locations`。
   - `check "disk taken over within 35 s"`：35 秒內記錄出現 disk mode
   - `check "sentinel survived"`：哨兵檔還在

- [ ] **Step 2: Run it, expect FAIL**：`MSYS_NO_PATHCONV=1 rust/rustptt-server/deploy/vps/package.sh && MSYS_NO_PATHCONV=1 rust/rustptt-server/deploy/vps/test/run-vps-sim.sh --server-password ci-test`
- [ ] **Step 3: Implement the install options, drop-in and README**
- [ ] **Step 4: Run the simulation, expect every check `ok`**；原本的 8 個檢查也必須全部通過
- [ ] **Step 5: Commit**：`feat(rs-server): optional separate data disk for location history on the VPS`

---

## 完成後（不屬於本計畫的工作）
- 本計畫合併前，先在本機跑完全部測試、clippy、`package.sh` 和模擬安裝。是否推送 master（NAS 會在 04:00 自動更新），要另外問使用者。
- 客戶端（計畫 2）要把 `SRV/src/Mumble.proto` 的改動同步到 `libraries/humla/src/main/proto/Mumble.proto`，並把 Humla 的 TCP 訊息型別改成明確的編號對照表。
- 真實阿里雲上的資料硬碟（`AttachDisk`、RAM 權限、自動快照）等帳號審核通過後才驗證，屬於方案 B 自動恢復的工作。
- 之後可考慮：搶佔式實例回收通知（metadata `spot/termination-time`）出現時，先寫一次 `latest.json`。目前最多只會遺失 5 秒內的最後已知狀態，jsonl 每批都有 fsync。
