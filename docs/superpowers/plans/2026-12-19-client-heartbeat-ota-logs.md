# 客戶端：定位走心跳、OTA 與日誌走 TCP、移除 hub（計畫 2）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** RustPTT APK 的定位與健康資訊改附在 Mumble TCP 心跳上；APK 更新與日誌上傳改走同一條 Mumble 連線；所有 hub 設定與 HTTP 路徑移除。

**Architecture:**
- Humla（`libraries/humla`）：
  - TCP 訊息型別改用明確編號（可收送 100/101/102）。
  - 送 `Authenticate` 時帶上裝置角色。
  - 心跳 `Ping` 透過 `RustpttPingAttacher` 附上定位點與健康資訊，並處理伺服器回的 ack。
- App（`app/`），每個功能有一個不依賴 Android、可單元測試的核心類別，再由既有的 Android 類別接線：
  - 定位：`FixQueue`、`LeadTimeEstimator`、`FixConverger`、`SamplingPolicy`，接線在 `GpsBeaconManager`。
  - OTA：`OtaClient`，接線在 `AppUpdaterManager`。
  - 日誌：`LogUploadClient`，接線在 `RemoteLogUploader`。

**Tech Stack:** Java 21、Android（minSdk 26 / targetSdk 36）、protobuf-javalite 3.25.5、JUnit 4（沒有 Robolectric 或 Mockito；`unitTests.returnDefaultValues = true`）。

**Specs:**
- `docs/superpowers/specs/2026-12-18-location-over-heartbeat-design.md`：〈協定〉〈對講機端（G393）〉兩節，以及〈手機端〉第 7 點中與連線有關的部分。
- `docs/superpowers/specs/2026-12-18-hub-into-server-design.md`：〈協定〉〈客戶端〉〈退場〉三節。

**Repo:** `C:\Users\Sam\orca\workspaces\mumla\rust`，在新分支 `feat/client-heartbeat-ota` 上開發（從目前的 `chore/monorepo-merge-humla` 開出）。

**伺服器端的權威協定：** `C:\Users\Sam\orca\workspaces\mumla\RustPTT-Server\src\Mumble.proto`。已部署在 NAS 測試虛擬機 192.168.31.7:64738。

**建置與測試：** 在本機用 `./gradlew :libraries:humla:test :app:testFossDebugUnitTest :app:lintFossDebug` 執行（與 CI 相同；lint 設了 `abortOnError`）。單一測試類別用 `--tests`。

## Global Constraints
- 協定欄位與編號一律照伺服器的 `Mumble.proto`：
  - `Authenticate.rustptt_role = 100`（0 = 未宣告、1 = 對講機、2 = 手機）
  - `Ping` 的 `rustptt_fixes = 102`、`rustptt_health = 103`、`rustptt_fix_ack = 104`
  - TCP 訊息型別 `RustpttLocation = 100`、`RustpttOta = 101`、`RustpttLog = 102`
  - 所有 `Kind` 列舉以 `KIND_UNSPECIFIED = 0` 開頭；收到 0 或不認得的值一律忽略
- 裝置角色：
  - `mumla_config.json` 的 `"deviceRole": "radio" | "phone"` 優先。
  - 沒設定時，`Build.MODEL` 在型號清單 `{"G393"}` 中就是對講機（1），否則是手機（2）。
  - 型號清單只放在 `DeviceRole` 一處。
- 定位點：
  - `time_ms` 一律是原始定位時間（`Location.getTime()`）。
  - `seq` 單調遞增，且持久化。
  - `source`：0 = GPS、1 = GPS 粗略、2 = 最後已知、3 = Wi-Fi 靜止。
  - `lat_e7` / `lon_e7` = 度 × 1e7（四捨五入）；`acc_dm` = 公尺 × 10；`alt_m` 取整數。
- 佇列：
  - 上限 **200** 點，超過丟最舊的。
  - 一次心跳最多附 **50** 點。
  - 收到 ack 就移除 seq ≤ ack 的點。
  - 連續 **3** 次附點的心跳都沒有 ack，就停止附點，直到重新連線。
  - 心跳執行緒與主執行緒只讀記憶體中的副本；SharedPreferences 的寫入在背景執行緒做。
- 取點：
  - 提前開 GPS 的時間範圍 **20–75 秒**。起始值：手機或 Wi-Fi 是 **15 秒**，G393 走行動網路是 **45 秒**（起始值可以低於下限）。下一次的提前時間 = 上次定位所花時間 + 5 秒，再夾到 20–75。
  - 對齊心跳時，定位逾時約 45 秒。
  - 最短取點間隔 **60 秒**。
  - 收斂只用於 source = GPS：第一個誤差 ≤ **120 m** 的點出現後，最多再等 **8 秒**，直到 ≤ **20 m** 或連續 **3 秒**沒有變小，取最準的一點。
  - 「最後已知」的點如果和上一個送出的點時間與座標都相同，就不放進佇列。
  - 心跳**不等** GPS。
- PTT：佇列裡有未確認的點時，立刻送一個 TCP Ping，每 **60 秒**最多一次。
- `REPORT_NOW`：無視間隔與退避，立刻定位（含收斂），完成或逾時後立刻送 TCP Ping。
- XTRA 與時間注入：只在連著 Wi-Fi，或剛送完心跳或 PTT（數據機本來就醒著）時做。
- OTA：
  - 只在「已連線、已同步、已進入頻道」時能按「檢查更新」，否則顯示 **「請先進入頻道」**。
  - 登入時不自動檢查。
  - 比較 `version_code` 與 `BuildConfig.VERSION_CODE`，比較新才詢問是否下載。
  - 下載中的檔案寫到 `updates/ota-<sha256>.part`，**直接寫檔，不把整份 APK 放進記憶體**（G393 只有 391 MB RAM）。
  - 續傳時用檔案現有大小當 `offset`。
  - `DATA` 的 `offset` 不等於目前檔案大小時就丟掉。
  - 收到 `ERROR changed`：刪掉 `.part`，提示重新檢查。
  - 下載完先驗 sha256，再用既有的 FileProvider 安裝流程。
- 日誌：
  - 一份日誌就是一則 `UPLOAD`，gzip 後不超過 **900 KiB**（921 600 位元組）；超過時保留最後面的部分。
  - `reason` 用 `crash` / `manual` / `remote`；`REQUEST` 帶來的 `request_id` 要帶回。
  - 當機日誌收到沒有錯誤的 `ACK` 才刪除。
  - 沒連線時當機日誌保留，等連上再送。
- 移除：
  - `hubUrl`、`hubToken`（設定、偏好、字串、設定檔讀取）。
  - `AppUpdaterManager` 的 HTTP、`RemoteLogUploader` 的 HTTP、`GpsBeaconManager` 的 `/gps` 上傳。
  - `auto_check_update`。
  - `DialogUtils.showRosterLocationsDialog` 和它的選單入口。
  - `HttpConnectionUtils` 中跟 hub 有關的方法（`TimezoneGuardianManager` 還在用的 `drainResponseQuietly` / `disconnectQuietly` 保留）。
  - `tools/mumla-hub/` 和 CI 的 hub 單元測試步驟。
- 不改 UDP ping；不動語音、加密、心跳間隔學習的既有行為。

## Review Focus
1. **連到原版 Murmur 或舊版伺服器**：伺服器不回 ack，3 次之後停止附點，語音照常。→ Task 2 `stopsAttachingAfterThreeUnackedPings`
2. **App 被系統殺掉後重開**：`seq` 從上次接著數，佇列還在。→ Task 2 `seqAndQueueSurviveReload`
3. **室內只有最後已知位置**：同一筆不會一再用新時間重送。→ Task 2 `identicalLastKnownIsNotEnqueued`
4. **OTA 下載到一半斷線，重連後再按**：從斷點續傳；新 `GET` 之後還陸續收到舊串流留下的 `DATA`，要丟掉。→ Task 5 `resumesFromPartialFile`、`ignoresDataWithUnexpectedOffset`
5. **日誌壓縮後超過 900 KiB**：只送最後面的部分，大小在上限內。→ Task 6 `gzipTailFitsLimitAndKeepsEnd`

---

### Task 1: Protocol plumbing — message type ids, new messages, device role

**Files:**
- Modify: `libraries/humla/src/main/proto/Mumble.proto`：把伺服器 `src/Mumble.proto` 中所有 RustPTT 新增的部分原樣搬過來，包括 `Authenticate.rustptt_role`、`Ping` 的 102–104、`RustpttFix`、`RustpttHealth`、`RustpttLocation`、`RustpttMember`、`RustpttOta`、`RustpttLog`。既有的 `rustptt_probe = 100`、`rustptt_timeout_s = 101` 保留。
- Modify: `libraries/humla/src/main/java/se/lublin/humla/net/HumlaTCPMessageType.java`：每個值帶明確的 `wireId`；新增 `RustpttLocation(100)`、`RustpttOta(101)`、`RustpttLog(102)`；新增 `static HumlaTCPMessageType fromWireId(int id)`，不認得的回 `null`。
- Modify: `libraries/humla/src/main/java/se/lublin/humla/net/HumlaTCP.java`：收訊息時用 `fromWireId`（`:175-195`）；送訊息時寫 `wireId()`（`:299`）。
- Modify: `libraries/humla/src/main/java/se/lublin/humla/net/HumlaConnection.java`：`getProtobufMessage`、`broadcastTCPMessage` 加上三個新型別。
- Modify: `libraries/humla/src/main/java/se/lublin/humla/protocol/HumlaTCPMessageListener.java`：新增 `messageRustpttLocation`、`messageRustpttOta`、`messageRustpttLog`，`Stub` 也要加空實作。
- Modify: `libraries/humla/src/main/java/se/lublin/humla/HumlaService.java`：新增 `EXTRAS_RUSTPTT_ROLE = "rustptt_role"`（int，預設 0）；`onConnectionEstablished()`（`:726-743`）建 `Authenticate` 時呼叫 `setRustpttRole(role)`。
- Create: `app/src/main/java/se/lublin/mumla/service/DeviceRole.java`
- Modify:
  - `app/src/main/java/se/lublin/mumla/Settings.java`：`PREF_DEVICE_ROLE = "device_role"`，存 `""` / `"radio"` / `"phone"`。
  - `ServerConfigFileManager.syncFromConfigFile`：讀根層 `deviceRole`；匯出設定檔時也寫出這個欄位。
  - App 端組 HumlaService extras 的地方：放入 `DeviceRole.resolve(...)` 的結果。
- Test:
  - `libraries/humla/src/test/java/se/lublin/humla/net/HumlaTCPMessageTypeTest.java`
  - `app/src/test/java/se/lublin/mumla/service/DeviceRoleTest.java`

**Interfaces:**
- Produces:
  - `HumlaTCPMessageType.wireId()`、`fromWireId(int)`
  - listener 方法 `messageRustpttLocation(Mumble.RustpttLocation)`、`messageRustpttOta(Mumble.RustpttOta)`、`messageRustpttLog(Mumble.RustpttLog)`
  - `HumlaService.EXTRAS_RUSTPTT_ROLE`
  - `DeviceRole.RADIO = 1`、`DeviceRole.PHONE = 2`
  - `static int DeviceRole.resolve(String configRole, String model)`
  - `static int DeviceRole.current(Context)`
  - `static boolean DeviceRole.isRadioModel(String model)`

- [ ] **Step 1: Write the failing tests**
  - `HumlaTCPMessageTypeTest`：
    - 0–25 的 `wireId` 都等於原本的 ordinal（`Version` = 0、`Ping` = 3、`SuggestConfig` = 25）。
    - `fromWireId(100)` 是 `RustpttLocation`，101、102 對應另外兩個。
    - `fromWireId(26)` 和 `fromWireId(99)` 是 `null`。
    - 每個值都能 `fromWireId(t.wireId()) == t`。
  - `DeviceRoleTest`：
    - `resolve("radio", "Pixel 8") == 1`
    - `resolve("phone", "G393") == 2`
    - `resolve("", "G393") == 1`
    - `resolve(null, "SM-S918B") == 2`
    - `resolve("weird", "G393") == 1`（不認得的設定值視為沒設定）
- [ ] **Step 2: Run, expect FAIL**：`./gradlew :libraries:humla:test --tests '*HumlaTCPMessageTypeTest' :app:testFossDebugUnitTest --tests '*DeviceRoleTest'`
- [ ] **Step 3: Implement**（產生的 Java 類別要能編譯；`Mumble.RustpttOta` 等類別名稱以 protoc 產出的為準）
- [ ] **Step 4: Full test + lint, expect PASS**
- [ ] **Step 5: Commit**：`feat(humla): explicit TCP message ids, RustPTT messages 100–102 and the device role on Authenticate`

---

### Task 2: Fix queue, health snapshot and the ping attacher

**Files:**
- Create: `libraries/humla/src/main/java/se/lublin/humla/net/RustpttPingAttacher.java`
- Create: `libraries/humla/src/main/java/se/lublin/humla/net/RustpttPingPayloadProvider.java`
- Modify: `libraries/humla/src/main/java/se/lublin/humla/net/HumlaConnection.java`
  - `sendTcpPingPacket`（`:434`）透過 attacher 附資料。
  - `messagePing`（`:287`）把回覆交給 attacher。
  - 連線重建時 `reset()`。
  - 新增 `setRustpttPayloadProvider(...)`、`sendTcpPingNow()`（在心跳執行緒上立刻送一個 TCP Ping）。
  - 新增 `setHeartbeatListener(...)`：每次排定下一次 TCP 心跳時，以 `SystemClock.elapsedRealtime()` 通知預計時刻。
- Create: `app/src/main/java/se/lublin/mumla/location/FixQueue.java`
- Create: `app/src/main/java/se/lublin/mumla/location/HealthSnapshot.java`
- Test:
  - `libraries/humla/src/test/java/se/lublin/humla/net/RustpttPingAttacherTest.java`
  - `app/src/test/java/se/lublin/mumla/location/FixQueueTest.java`
  - `app/src/test/java/se/lublin/mumla/location/HealthSnapshotTest.java`

**Interfaces:**
- Consumes: Task 1 產生的 `Mumble.RustpttFix`、`Mumble.RustpttHealth`、`Mumble.Ping`
- Produces:
  - `interface RustpttPingPayloadProvider`
    - `List<Mumble.RustpttFix> pendingFixes(int max)`
    - `Mumble.RustpttHealth health()`（可為 null）
    - `void onFixAck(long ackSeq)`
  - `final class RustpttPingAttacher`
    - `RustpttPingAttacher(RustpttPingPayloadProvider p)`
    - `void attach(Mumble.Ping.Builder b)`：最多 50 點，附上 health；停止附點後只附 health。
    - `void onPong(Mumble.Ping pong)`：有 `rustptt_fix_ack` 就呼叫 `onFixAck`，並把未確認計數歸零。
    - `void reset()`
    - `boolean fixesSuspended()`
  - `interface HumlaConnection.HeartbeatListener`：`void onNextHeartbeat(long elapsedRealtimeMs, int intervalS)`
  - `final class FixQueue implements RustpttPingPayloadProvider`
    - `FixQueue(Store store, Executor io)`
    - `interface Store`：`String load(); void save(String json); long loadSeq(); void saveSeq(long seq)`
    - `boolean add(long timeMs, double lat, double lon, Float accM, Double altM, int source)`：回傳是否放進佇列。
    - `int size()`
  - `static Mumble.RustpttHealth HealthSnapshot.build(int batteryPct, boolean charging, long uptimeS, HumlaCoreMetrics m, int heartbeatS)`
  - SharedPreferences：檔案 `"mumla_gps_beacon_prefs"`，鍵 `"rustptt_fix_queue_v1"`、`"rustptt_fix_seq"`。舊的 `pending_gps_points_v2` 直接刪掉，不轉換。

- [ ] **Step 1: Write the failing tests**
  - `RustpttPingAttacherTest`：
    - `attachesAtMostFiftyFixesInOrder`：provider 有 80 點，Ping 帶 50 點，seq 由小到大。
    - `ackRemovesThroughProvider`：pong 帶 ack 42，provider 收到 `onFixAck(42)`。
    - `stopsAttachingAfterThreeUnackedPings`：連續 3 次附點的心跳都沒有 ack 之後，第 4 次 `getRustpttFixesCount() == 0`，`fixesSuspended()` 為 true，health 仍然附上；`reset()` 之後恢復附點。
    - `pingWithoutFixesDoesNotCountTowardSuspension`
  - `FixQueueTest`（`Store` 用記憶體實作，`Executor` 用 `Runnable::run`）：
    - `seqIsMonotonic`
    - `seqAndQueueSurviveReload`：用同一個 Store 建新的 `FixQueue`，佇列內容和下一個 seq 都延續。
    - `capDropsOldestAt200`
    - `ackRemovesUpToSeq`
    - `identicalLastKnownIsNotEnqueued`：source 2 的點與上一個加入的點時間、座標都相同時，回傳 false。
    - `timeIsOriginalFixTime`
    - `encodesE7AndDecimetres`：(25.0330, 121.5654, acc 4.3 m, alt 12.6 m) 編成 `lat_e7 = 250330000`、`lon_e7 = 1215654000`、`acc_dm = 43`、`alt_m = 13`。
  - `HealthSnapshotTest`：各欄位對應正確，`heartbeat_s` 原樣帶入。
- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement**（`FixQueue` 的內部狀態用鎖保護；`pendingFixes` 回傳副本；`save` 一律丟到 `io` 執行）
- [ ] **Step 4: Full test + lint, expect PASS**
- [ ] **Step 5: Commit**：`feat(location): fix queue and health ride the TCP heartbeat with server ack`

---

### Task 3: Sampling policies — lead time, convergence, skip rules

**Files:**
- Create:
  - `app/src/main/java/se/lublin/mumla/location/LeadTimeEstimator.java`
  - `app/src/main/java/se/lublin/mumla/location/FixConverger.java`
  - `app/src/main/java/se/lublin/mumla/location/SamplingPolicy.java`
- Test：上面三個各一個測試類別，放在 `app/src/test/java/se/lublin/mumla/location/`

**Interfaces:**
- Produces:
  - `final class LeadTimeEstimator`
    - `LeadTimeEstimator(boolean radioOnCellular)`：起始 45 秒，否則 15 秒。
    - `int leadSeconds()`
    - `void onFixTook(int seconds)`：下次 = clamp(seconds + 5, 20, 75)。
    - `void onTimeout()`：下次 = 75。
  - `final class FixConverger`
    - `FixConverger(long startMs)`
    - `Decision offer(long nowMs, int source, float accM)`
    - `enum Decision { KEEP_WAITING, DONE }`
    - `Fix best()`
    - 規則照 Global Constraints：source ≠ GPS 直接 `DONE`；GPS 在第一個 ≤ 120 m 之後最多 8 秒；≤ 20 m 立刻 `DONE`；連續 3 秒沒有變小就 `DONE`。
  - `final class SamplingPolicy`
    - `boolean shouldSample(long nowMs, long lastSampleMs, long nextAllowedMs, boolean reportNow)`
    - `reportNow` 為 true 一律回 true；否則 `now - lastSample < 60 000` 或 `now < nextAllowedMs` 時回 false。
    - `nextAllowedMs` 由 `GpsBeaconManager` 既有的 `computeNextBeaconIntervalMs`（Wi-Fi 30 分、退避、低電量、靜止）算出，這裡不重寫那些規則。

- [ ] **Step 1: Write the failing tests**
  - `LeadTimeEstimatorTest`：
    - `startsAt45ForRadioOnCellular`、`startsAt15Otherwise`
    - `adaptsToLastFixPlusMargin`：花 30 秒 → 35
    - `clampsTo20And75`：花 2 秒 → 20；花 90 秒 → 75
    - `timeoutGoesTo75`
  - `FixConvergerTest`：
    - `lastKnownIsImmediate`
    - `gpsWaitsUntil20m`：150 m、90 m、18 m → `DONE`，`best` 是 18 m 那點。
    - `stopsAfter3sWithoutImprovement`
    - `capsAt8sAfterFirstUsable`
  - `SamplingPolicyTest`：
    - `minIntervalIs60s`
    - `reportNowBypassesEverything`
    - `respectsNextAllowed`
- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement**
- [ ] **Step 4: Full test + lint, expect PASS**
- [ ] **Step 5: Commit**：`feat(location): adaptive GPS lead, convergence and sampling policy`

---

### Task 4: GpsBeaconManager wiring — heartbeat-aligned sampling, PTT, REPORT_NOW, permissions

**Files:**
- Modify: `app/src/main/java/se/lublin/mumla/service/GpsBeaconManager.java`
  - 刪除 `flushPendingQueueSync` 與 `/gps` 上傳、舊佇列、`HttpConnectionUtils` 的使用，以及 `:282` 的 `uploadPendingCrashIfAny`。
  - 得到定位點後改 `FixQueue.add`。
  - 透過 `HeartbeatListener` 在「下一次心跳 − `leadSeconds()`」時開 GPS。定時沿用現有的主執行緒 `Handler` 與 wakelock 機制；必須在待機中確實喚醒，所以排程用 `AlarmManager.setExactAndAllowWhileIdle`，或沿用心跳現有的喚醒方式（擇一，在報告中寫明）。
  - 是否取點由 `SamplingPolicy` 決定，定位過程用 `FixConverger`，結束後呼叫 `LeadTimeEstimator.onFixTook` 或 `onTimeout`。
  - `onPttActivity`：佇列有點時呼叫 `HumlaConnection.sendTcpPingNow()`，每 60 秒最多一次；原本 PTT 喚醒 GPS 的 2 分鐘冷卻保留。
  - XTRA 與時間注入只在 Wi-Fi 連著，或剛送完心跳或 PTT 的 10 秒內做。
- Modify: `MumlaService.java`
  - 建立 `FixQueue` 並設成 `HumlaConnection` 的 payload provider；設定 `HeartbeatListener`。
  - 註冊 `messageRustpttLocation` handler：`kind == REPORT_NOW` 時呼叫 `GpsBeaconManager.reportNow()`（無視間隔與退避，含收斂；完成或逾時後 `sendTcpPingNow()`）。
- Modify: `app/src/main/AndroidManifest.xml`：前景服務類型加上 `location`，並宣告 `FOREGROUND_SERVICE_LOCATION`。
- Modify: `MumlaActivity.java:960-970`：取得前景定位權限後，Android 10 以上再請求一次 `ACCESS_BACKGROUND_LOCATION`（只問一次，記在偏好設定裡）。
- Test：`app/src/test/java/se/lublin/mumla/service/GpsBeaconNoSkyTest.java` 照新的介面更新，維持通過。

**Interfaces:**
- Consumes：Task 2 的 `FixQueue`、`HeartbeatListener`、`sendTcpPingNow()`；Task 3 的三個 policy 類別；Task 1 的 `messageRustpttLocation`、`DeviceRole`。
- Produces：`GpsBeaconManager.reportNow()`。

- [ ] **Step 1: Update `GpsBeaconNoSkyTest`，並為 PTT 節流抽出一個可測的 `static boolean shouldPingOnPtt(long nowMs, long lastPttPingMs, int queued)`，加測試 `pttPingAtMostOncePer60sAndOnlyWithQueued`**
- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement**
- [ ] **Step 4: Full test + lint, expect PASS**；`./gradlew :app:assembleFossDebug` 也要成功
- [ ] **Step 5: Commit**：`feat(location): sample GPS ahead of the heartbeat, report on PTT and on request; drop the hub GPS upload`

---

### Task 5: OTA over the Mumble connection

**Files:**
- Create: `app/src/main/java/se/lublin/mumla/update/OtaClient.java`
- Modify: `app/src/main/java/se/lublin/mumla/util/AppUpdaterManager.java`
  - 刪除全部 HTTP 程式與 `scheduleStartupTasks` 的自動檢查。清理舊更新檔的動作保留，並在每次啟動時清掉超過 7 天的 `.part` 檔。
  - 改成用 `OtaClient`；`State` 和 `UpdateListener` 保留給 UI 用。
- Modify: `MumlaActivity.java:463`：改呼叫只做清理的方法。
- Modify: `app/src/main/java/se/lublin/mumla/preference/GeneralSettingsFragment.java:44-51`：按鈕先檢查是否已連線、已同步、已進入頻道（透過 `MumlaService.getInstance()`），否則 Toast「請先進入頻道」。收到 `INFO` 且比較新時，跳出對話框，顯示版本名稱與大小，問是否下載。
- Modify: `MumlaService.java`：註冊 `messageRustpttOta`，交給 `OtaClient`；斷線時通知 `OtaClient.onDisconnected()`。
- Test: `app/src/test/java/se/lublin/mumla/update/OtaClientTest.java`

**Interfaces:**
- Consumes：Task 1 的 `Mumble.RustpttOta`、`messageRustpttOta`、`HumlaConnection.sendTCPMessage(msg, HumlaTCPMessageType.RustpttOta)`
- Produces:
  - `final class OtaClient`
    - `OtaClient(Sender sender, File dir, int currentVersionCode, Listener l)`
    - `interface Sender { boolean send(Mumble.RustpttOta m); }`
    - `interface Listener`：
      - `void onInfo(Info i, boolean newer)`
      - `void onProgress(long have, long size)`
      - `void onReady(File apk)`
      - `void onFailed(String reason)`
    - `void check()`
    - `void download(Info i)`：有 `ota-<sha>.part` 時從它的大小續傳。
    - `void onMessage(Mumble.RustpttOta m)`
    - `void onDisconnected()`
    - `record Info(int versionCode, String versionName, String sha256, long size)`
  - `onFailed` 的 reason 用這幾個固定字串：`"unavailable"`、`"changed"`、`"bad sha256"`、`"disconnected"`、`"io"`

- [ ] **Step 1: Write the failing tests**（在 temp dir；`Sender` 記錄送出的訊息）
  - `checkSendsCheck`
  - `newerVersionReported`：`INFO` 的 version_code 大於目前 → `onInfo(..., true)`；等於 → false。
  - `sizeZeroMeansNoUpdate`
  - `downloadsAndVerifies`：`GET` 的 offset 是 0；依序收到 `DATA` 後 `onReady`，檔案內容與 sha256 正確，`.part` 不在了。
  - `resumesFromPartialFile`：已有 300 000 位元組的 `.part` → `GET` 的 offset 是 300000，最後結果完整。
  - `ignoresDataWithUnexpectedOffset`：收到 offset 與目前大小不符的 `DATA` → 不寫入，之後收到正確的 `DATA` 照常寫入。
  - `badShaDeletesPart`
  - `changedDeletesPartAndFails`
  - `disconnectKeepsPart`：`onDisconnected` 之後 `.part` 還在，`onFailed("disconnected")`。
- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement**（寫檔用 append 模式；sha256 計算從檔案串流讀；所有 I/O 在背景執行緒做，不要在主執行緒上做）
- [ ] **Step 4: Full test + lint, expect PASS**
- [ ] **Step 5: Commit**：`feat(update): download APK updates over the Mumble connection with resume`

---

### Task 6: Log uploads over the Mumble connection

**Files:**
- Create: `app/src/main/java/se/lublin/mumla/util/LogUploadClient.java`
- Modify: `app/src/main/java/se/lublin/mumla/util/RemoteLogUploader.java`
  - 刪除 `postGzipLog` 與所有 hub 相關程式；`buildDiagnosticLog` 保留。
  - 遮蔽規則 `SENSITIVE_KV_PATTERN` 保留，但拿掉 hubToken 那一項。
- Modify: `MumlaService.java`
  - 同步完成時（`:629`）送出待送的當機日誌，收到沒有錯誤的 `ACK` 才刪檔。
  - 註冊 `messageRustpttLog`：收到 `REQUEST` 時在背景執行緒建立日誌，用 `reason = "remote"` 和收到的 `request_id` 上傳。
- Modify: `GeneralSettingsFragment.java:31-42`：手動按鈕在沒連線時 Toast「請先連線」，否則用 `reason = "manual"` 上傳；收到 `ACK` 後 Toast 成功，或顯示 error 內容。
- Test: `app/src/test/java/se/lublin/mumla/util/LogUploadClientTest.java`

**Interfaces:**
- Produces:
  - `static byte[] LogUploadClient.gzipTail(String text, int maxBytes)`：gzip 後 ≤ maxBytes，解壓後是 text 的結尾。
  - `final class LogUploadClient`
    - `LogUploadClient(Sender s)`，`interface Sender { boolean send(Mumble.RustpttLog m); }`
    - `void upload(String reason, byte[] gz, String requestId, Callback cb)`
    - `interface Callback { void done(String errorOrNull); }`
    - `void onMessage(Mumble.RustpttLog m)`：依序配對 `ACK`；一次只有一份在等 `ACK`，其他的排隊。
    - `void onDisconnected()`：等待中的回呼收到 `"disconnected"`。
  - `MAX_GZ = 921_600`

- [ ] **Step 1: Write the failing tests**
  - `gzipTailFitsLimitAndKeepsEnd`：3 MB 的隨機文字（不易壓縮），`maxBytes = 921600` → 結果 ≤ 921600，解壓後是原文的結尾，而且長度超過 500 KB。
  - `smallLogUnchanged`
  - `uploadSendsReasonAndRequestId`
  - `ackCompletesInOrder`
  - `ackErrorIsReported`
  - `disconnectFailsPending`
- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement**（`gzipTail`：先整份壓縮，太大就丟掉前面的內容，依比例估算保留量後重試，最多 5 次）
- [ ] **Step 4: Full test + lint, expect PASS**
- [ ] **Step 5: Commit**：`feat(logs): upload crash, manual and requested logs over the Mumble connection`

---

### Task 7: Remove the hub

**Files:**
- Modify:
  - `Settings.java`：刪 `PREF_HUB_URL`、`PREF_HUB_TOKEN`、`PREF_AUTO_CHECK_UPDATE` 和對應的 getter/setter。修正 `:337-342` 的註解：伺服器 timeout 是 600 秒。
  - `app/src/main/res/xml/settings_general.xml`：刪 `hub_url`、`hub_token`、`auto_check_update`。
  - `values/strings.xml`、`values-zh-rTW/strings.xml`：刪掉對應字串，lint 不能報未使用資源。
- Modify: `ServerConfigFileManager.java`：不再讀 `hubUrl` / `hubToken`（設定檔裡還有這兩個鍵也不報錯），匯出時也不寫；`ServerConfigFileManagerTest` 跟著更新。
- Modify: `DialogUtils.java`：刪 `showRosterLocationsDialog`，以及它在 `MumlaActivity.java:749`、`ChannelChatFragment.java:216,287`、`ChannelListFragment.java:387` 的呼叫和對應的選單項目。
- Modify: `HttpConnectionUtils.java`：刪 `buildHubEndpoint`、`trimTrailingSlashes`、`applyHubToken`，保留 `drainResponseQuietly`、`disconnectQuietly`；`HttpConnectionUtilsTest` 跟著改。
- Delete: `tools/mumla-hub/`
- Modify: `.github/workflows/build-apk.yml`：刪掉 hub 單元測試的步驟，以及只供它使用的 Python setup 步驟（如果沒有別的步驟用到）。
- Modify: `README.md`、`AGENTS.md`：把提到 hub 的部分改成指向伺服器的 OTA 與日誌功能。

- [ ] **Step 1: `grep -rn -i "hub_url\|hubUrl\|hub_token\|hubToken\|mumla-hub\|buildHubEndpoint\|applyHubToken"`（排除 `docs/`），列出所有命中位置**
- [ ] **Step 2: 逐一刪除或改寫，然後重跑 Step 1 的 grep，結果應該是 0 筆**
- [ ] **Step 3: Full test + lint + `./gradlew :app:assembleFossDebug`, expect PASS**；用 actionlint（docker `rhysd/actionlint`）檢查 workflow
- [ ] **Step 4: Commit**：`refactor: retire the mumla-hub client paths and tools`

---

## 完成後（不屬於本計畫的工作）
- 在兩台 G393 上用 adb 安裝這個分支的 debug APK，連 NAS 測試虛擬機（192.168.31.7）實機驗收，依照兩份規格的〈測試與驗收〉：
  - 4G 待機 30 分鐘，喚醒次數不能比改版前多。
  - 伺服器上的 `latest.json` 出現定位點。
  - 進頻道後按「檢查更新」，下載中斷線再接上可以續傳。
  - 在伺服器下 `request-log`，日誌會自動上傳。
- 推 master 之前先問使用者。
- 計畫 3：手機地圖。
