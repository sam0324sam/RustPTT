# hub 全功能併入 RustPTT-Server（OTA、遠端日誌走 Mumble 連線）— 設計

## 目的
到崇禮後，對講機與手機只連張家口 VPS 上的 RustPTT-Server，不再連回台灣 NAS 的 mumla-hub。理由：
- 大陸 SIM 卡連境外要穿過防火牆，不穩定。
- 不想在 VPS 上開 HTTP（備案問題）。
- 在崇禮需要遠端修問題：使用者用手機請家中的 AI SSH 到 VPS 看日誌，修好後 push master，CI 自動把新 APK 送到 VPS，使用者在滑雪場按「檢查更新」就能拿到新版。

定位與健康狀態已改走心跳（見 `2026-12-18-location-over-heartbeat-design.md`，伺服器端已完成）。本設計處理 hub 剩下的兩件事：**OTA** 與**遠端日誌**。

## 使用者的決定
- hub 的功能全部移到伺服器端，走同一條 Mumble TLS 連線（port 64738），不走 HTTP。
- **NAS 與 VPS 用完全相同的方式**，避免有路徑沒測到。
- APK 由 CI 直接推到伺服器的指定位置（NAS 和 VPS 都一樣）。
- APK 直接傳到底，不限速、不做逐段請求；要能**斷線續傳**。傳的時候吃滿頻寬沒關係。
- **OTA 只有一個入口**：進入頻道後按「檢查更新」。登入時不檢查、App 啟動時不檢查。沒進頻道不能 OTA。
- 日誌存在伺服器上，用 SSH 看。不做網頁看日誌，也不做網頁地圖。
- 新增「遠端要日誌」：在伺服器上下指令，叫某台對講機上傳日誌。
- 移除 APK 內的 hub 設定（`hubUrl`、`hubToken`）與所有 HTTP 上傳、下載。

## 目標 / 非目標 / 反目標
- **目標**
  - 對講機只要連得上 RustPTT-Server，就能更新 APK、上傳日誌、回報定位。
  - 使用者人不在電腦前，也能透過「AI SSH 到伺服器」完成：看日誌 → 要日誌 → 修程式 → 發布新版。
- **非目標**
  - 網頁介面（日誌、地圖、健康狀態）。
  - 自動更新（伺服器推送、背景下載）。
  - 差量更新。
- **反目標**
  - 對講機為了 OTA 或日誌在背景自己喚醒 4G：只有使用者按按鈕、當機後、或伺服器要日誌時才傳。
  - 伺服器裝了簽章不對或內容不完整的 APK：檔案以 sha256 驗證，Android 另外驗證簽章。
  - 原版 Mumble 客戶端收到任何 OTA 或日誌訊息。

## 協定（兩份 `Mumble.proto` 同步修改）

### TCP 訊息型別 101：`RustpttOta`
```proto
message RustpttOta {
  enum Kind {
    KIND_UNSPECIFIED = 0; // 忽略
    CHECK = 1;            // 客戶端 → 伺服器：檢查更新
    INFO = 2;             // 伺服器 → 客戶端：目前提供的版本；沒有可用版本時 size = 0
    GET = 3;              // 客戶端 → 伺服器：從 offset 開始送 sha256 這個版本
    DATA = 4;             // 伺服器 → 客戶端：一段 APK 內容
    ERROR = 5;            // 伺服器 → 客戶端：changed（版本已換，重新 CHECK）/ unavailable
  }
  optional Kind   kind = 1;
  optional uint32 version_code = 2;
  optional string version_name = 3;
  optional string sha256 = 4;       // 小寫 hex
  optional uint64 size = 5;
  optional uint64 offset = 6;
  optional bytes  data = 7;
  optional string error = 8;
}
```
- 一次 `GET` 之後，伺服器從 `offset` 一路送 `DATA` 到檔尾，每則 256 KiB（伺服器的訊息上限是 1 MiB）。客戶端不必逐段請求。
- **續傳**：斷線重連後，客戶端用同一個 `sha256` 和已收到的位元組數再送一次 `GET`。
- `GET` 的 `sha256` 和伺服器目前的版本不同時，回 `ERROR changed`，客戶端丟掉已下載的部分，重新 `CHECK`。
- 同一條連線上的新 `GET` 會取消前一個傳送。
- 伺服器送 `DATA` 時**等待傳送佇列有空間**，不能因為佇列滿把客戶端踢掉（現有 `Client::send` 在佇列滿時會斷線，OTA 要用會等待的版本）。
- 只接受**角色 1、2**的 `CHECK` / `GET`，其他忽略（原版客戶端不受影響）。

### TCP 訊息型別 102：`RustpttLog`
```proto
message RustpttLog {
  enum Kind {
    KIND_UNSPECIFIED = 0; // 忽略
    REQUEST = 1;          // 伺服器 → 客戶端：請上傳日誌（遠端要日誌）
    UPLOAD = 2;           // 客戶端 → 伺服器：一份 gzip 日誌
    ACK = 3;              // 伺服器 → 客戶端：已存好（或 error）
  }
  optional Kind   kind = 1;
  optional string reason = 2;       // crash / manual / remote
  optional bytes  data = 3;         // gzip
  optional string error = 4;
  optional string request_id = 5;   // REQUEST 帶出，UPLOAD 帶回
}
```
- 一份日誌就是一則 `UPLOAD`，`data` 不超過 **900 KiB**。客戶端的日誌超過時，只保留最後面的部分。
- 只接受角色 1、2 的 `UPLOAD`。

## 伺服器端
1. **OTA 檔案**：
   - 放在 `<data_dir>/ota/latest.apk` 與 `<data_dir>/ota/latest.json`。
   - `latest.json` 的內容：`{"version_code", "version_name", "sha256", "size", "commit"}`。
   - 伺服器在 `latest.json` 改變時（看 mtime 與大小）重新驗證：`latest.apk` 的大小與 sha256 必須跟 json 一致，不一致就不提供（回 `size = 0`）並警告。計算 sha256 不能在 tokio 執行緒上做。
   - 傳送時開啟檔案後一路讀到底。檔案中途被換掉也沒關係：已開啟的檔案仍是舊內容，而且客戶端最後會用 sha256 檢查。
   - 伺服器只讀這個目錄，從不寫入。
2. **日誌**：
   - 存成 `<data_dir>/logs/<使用者小寫名稱>/<YYYY-MM-DD>/<HHMMSS>-<reason>.log.gz`（UTC+8），目錄 0700、檔案 0600，寫檔不能在 tokio 執行緒上做。
   - 保留 **14 天**；總量上限 **500 MB**，超過時從最舊的開始刪。
   - 每人每小時最多 **12** 份，超過的回 `ACK` 加上 `error = "rate limited"`。
3. **遠端要日誌**：
   - 指令 `rustptt-server request-log <名稱>`：寫一個請求檔到 `<data_dir>/requests/`，然後結束。它不必連到執行中的伺服器，所以在 Docker（`docker exec`）和 VPS 都一樣。
   - 伺服器每秒的 tick 檢查請求：
     - 那個人在線（角色 1 或 2）：送 `REQUEST`（附 `request_id`），然後刪除請求檔。
     - 不在線：保留請求檔，等他上線再送；超過 **24 小時**就刪除。
   - 指令輸出一行說明：已排入，對方上線後會上傳；檔案會出現在哪個目錄。
4. 型別 101、102 只送給角色 1、2 的連線。

## 部署：CI 把 APK 推到伺服器（NAS 與 VPS 相同）
- **接收程式** `rustptt-ota-receive <ota目錄>`（bash，隨伺服器部署檔一起發布）：
  1. 從 stdin 讀一個 tar（上限 128 MiB），裡面只有 `latest.apk` 和 `latest.json`。
  2. 解到 `<ota目錄>/.incoming/`，檢查 json 欄位、大小與 sha256。
  3. 先把 apk rename 成 `latest.apk`，再 rename json。
  4. 失敗就清掉暫存，以非 0 結束，舊版本維持不變。
- **SSH 專用帳號**：伺服器主機上建一個帳號 `rustptt-ota`。它的 `authorized_keys` 只有一把 key，並加上 `restrict,command="/usr/local/bin/rustptt-ota-receive <ota目錄>"`：這把 key 只能換 APK，不能登入或做其他事。
  - **VPS**：`install.sh --ota-key <公鑰檔>` 建立帳號、目錄和 authorized_keys。
  - **NAS**：照 README 的步驟在 fnOS 主機上做同樣設定；ota 目錄是 `/vol2/1000/docker/rustptt-rs/data/ota`。
  - ota 目錄由 `rustptt-ota` 擁有，0755；檔案 0644（APK 不是秘密）。伺服器以唯讀方式讀取。
- **CI**（客戶端 repo 的 `build-apk.yml`）：push 到 master 建好 APK 後，對每個推送目標執行 `tar … | ssh rustptt-ota@<host> -p <port>`。
  - `latest.json` 由 CI 產生：versionCode（git commit 數 + 3070300，和 `app/build.gradle` 相同）、versionName、sha256、size、commit。
  - 需要的 GitHub secrets，由使用者自己建立：
    - `OTA_SSH_KEY`：私鑰
    - `OTA_TARGETS`：每行一個 `host:port`，NAS 和 VPS 各一行
    - `OTA_KNOWN_HOSTS`
  - 沒有設定 secrets 時跳過這一步並顯示提示；任何一個目標推送失敗時，這一步會失敗，但 APK 建置與 Release 不受影響。
  - **NAS 需要從外網連得到 SSH**：家中路由器要轉發一個非標準 port 到 NAS 的 sshd，並只允許 key 登入。這是使用者的網路設定，部署時再確認。

## 客戶端（計畫 2 實作，這裡只定行為）
- **「檢查更新」按鈕**：只有已連線、已進入頻道時才能按，否則提示「請先進入頻道」。
  - 按下後送 `CHECK`。收到 `INFO` 時，`version_code` 比自己新才詢問是否下載；有下載到一半的同版本時，從斷點續傳。
  - 下載完驗 sha256，再交給 Android 安裝。
- **日誌上傳**：當機後自動、設定裡的手動按鈕、收到 `REQUEST` 三種情況，都用 `UPLOAD`。日誌超過 900 KiB 時保留最後面的部分。
  - 沒連線時，當機日誌留著，等下次連上再送。
- **移除**：`hubUrl`、`hubToken` 的設定與讀取、`AppUpdaterManager` 的 HTTP 下載、`RemoteLogUploader` 的 HTTP 上傳、`GpsBeaconManager` 的 `/gps` 上傳、`HttpConnectionUtils`（若已無其他用途）。
- 定位走心跳（另一份設計），同一個計畫一起做。

## 退場：mumla-hub
- 所有對講機與手機都更新到新版 APK 之後，停掉 NAS 上的 mumla-hub 容器；資料先保留一陣子再刪。
- `tools/mumla-hub/` 與 CI 裡 hub 的單元測試，在客戶端計畫的最後一步刪除。

## 測試與驗收
- **伺服器**：
  - OTA：CHECK / INFO；GET 從 0 和從中間續傳；sha256 不符回 changed；json 與 apk 不一致時不提供；送 DATA 不會讓佇列滿而斷線；角色 0 被忽略。
  - 日誌：上傳存檔、權限、速率限制、900 KiB 上限、14 天清理、總量上限。
  - 遠端要日誌：在線立即送；離線等上線再送；24 小時過期。
- **部署**：
  - 接收程式：正常替換；壞 tar、sha256 不符、超過大小時拒絕，而且舊版本不變。
  - VPS 模擬：`--ota-key` 建立帳號；用該 key 只能執行接收程式。
- **實機（台灣）**：push master → CI 推到 NAS → 對講機進頻道按「檢查更新」→ 更新成功；下載中拔網路再接上，從斷點續傳；在伺服器下 `request-log`，對講機自動上傳日誌。

## 由設計者（Claude）代為決定的事項（請確認）
1. 訊息型別編號 101（OTA）、102（日誌），沿用 100 起的慣例。
2. APK 每則 256 KiB、日誌單則 900 KiB 上限，都在伺服器 1 MiB 的訊息上限內。
3. 日誌保留 14 天、總量 500 MB、每人每小時 12 份。
4. 遠端要日誌用「請求檔」：伺服器不必多開管理 port，Docker 與 VPS 用法相同。對方離線時保留 24 小時。
5. ota 目錄由 SSH 專用帳號寫入，伺服器只讀；SSH key 限定只能執行接收程式。
6. CI 只在 push 到 master 時推送（PR 不推），任何目標失敗都會讓該步驟失敗並顯示。
