# RustPTT — 基於 Mumla 重構的 Rust 核心 PoC 對講機

> **RustPTT** 是一個基於開源 Android Mumble 客戶端 [Mumla](https://gitlab.com/quite/mumla)（與 [sam0324sam/humla](https://github.com/sam0324sam/humla)）深度重構的獨立衍生專案，依 **GPLv3** 授權開源發布（保留原專案版權聲明與來源致謝）。

專為 **Android 實體按鍵 PoC 網路對講機**打造，將原版純 Java 加密、憑證與音訊層改為 **Rust 原生引擎＋通話零 GC 管線**，AI 降噪交給配套的 **[RustPTT-Server](https://github.com/sam0324sam/RustPTT-Server)**（伺服器端 DeepFilterNet3）；OTA 更新、日誌上傳與定位回報都直接走 Mumble 連線，由 RustPTT-Server 處理。

目標是把原本面向一般觸控手機的語音聊天 App，轉化成一台**「開機自動連線、放口袋盲操不誤觸、具商業無線電通話紀律、AI 即時降噪與零 GC 語音引擎、可遠端追蹤 GPS 軌跡與健康遙測，且可 OTA 自動更新」**的專業對講機系統。

> 📥 **v2.2.0 正式版 APK 下載**：前往 [Releases (Latest)](https://github.com/sam0324sam/RustPTT/releases/latest) 下載對應版本 APK（如 `RustPTT-v2.2.0.apk`，含完整更新日誌與 `SHA256` 校驗值）；日常開發版位於 [Pre-release (`dev-latest`)](https://github.com/sam0324sam/RustPTT/releases/tag/dev-latest)（`RustPTT-latest-debug.apk`）。

---

## Rust 核心化效能與瘦身一覽

將 OCB-AES128 加密、PKCS#12/X.509 憑證、Opus/Speex 編解碼、**強風保護 DSP（`AdaptiveWindGuard`）**、**`RxMixerEngine` 多人混音／信令提示音合成與自適應 Jitter Buffer**、**原生 `UdpSocket` 收發引擎**、**雙向 `AAudio` 低延遲音訊 HAL（`perfMode=12`，Android 9 以上；Android 8.x 自動改用 `AudioRecord`／`AudioTrack`）** 與 **國際標準硬體 LED 控制器** 整合為單一原生函式庫 `libmumla_native.so`，達成端到端零 GC 語音熱路徑與待機零輪詢省電：

| 優化項目 | v1.x（改 Rust 前基線） | **目前版本（全語音 Rust + 伺服器 AI 降噪 + 硬體 LED）** | 優化幅度 |
| :--- | :--- | :--- | :--- |
| **OCB-AES128 加密效能（128 B / 512 B）** | Java JCA（`27.60 ms` / `41.16 ms`） | Rust fast-JNI 8-block（`6.17 ms` / `5.16 ms`） | **快 `1.9x–6.0x`（最高 `6.9x`）** |
| **音訊 HAL 與 UDP 熱路徑** | Java `AudioRecord`/`AudioTrack` + `DatagramSocket` | **雙向 Rust `AAudio (LOW_LATENCY)`（Android 9+）直連 `RustUdpEngine` + `RxMixerEngine`（TX 鎖內序列化防雙尾包）** | **消除每 10/20 ms JNI 拷貝與 Java 音訊執行緒** |
| **語音降噪與強風防護** | 傳統頻譜減法（Speex / 系統硬體 NS），在手機上執行 | **AI 降噪移到 [RustPTT-Server](https://github.com/sam0324sam/RustPTT-Server)（DeepFilterNet3 48 kHz＋音量平衡）**；手機 TX 只做 `80 Hz HPF + AdaptiveWindGuard 強風保護 + -1 dBFS 柔性限幅 + Opus VBR/FEC`，RX 只做 `100 Hz 小喇叭保護 HPF + 柔性限幅` | **降噪更乾淨、手機更省電，所有收聽者聽到的聲音一致** |
| **TX/RX 提示音與信令機制** | Java `AudioTrack` + 180 ms 麥克風回錄尾音（易破音） | **全 Rust `RxToneGenerator` 降噪後合成 48 kHz（`900→1200 Hz` 開始／`650 Hz` 結束）＋`20 ms` 靜音間隔＋`100 ms` FIFO 排空＋`300 ms` 尾包過濾** | **零破音、零尾音洩漏、收發端一致** |
| **接收抖動延遲與待機功耗** | 固定 `70 ms` Jitter + 每 `250 ms` 空轉喚醒 + 長駐 `WakeLock` | **自適應 Jitter（`20 ms` 起跳、上限 `100 ms`、每段話開頭預緩衝 2 包）＋ Opus PLC（`0–40 ms` 補幀、`40–80 ms` 淡出）＋ `1.5 s` 斷話判定 ＋ 純 `Condvar` 待機（`0 次/小時`）＋ 按需 `WakeLock`** | **延遲降 `50ms+`、開頭不斷字、弱網不誤斷、深層休眠** |
| **硬體狀態燈號（G393）** | 原廠固定綠閃 1s/6s（斷線／接收無提示） | **Rust `hardware_led` 國際 DMR/PoC 標準（TX 恆紅、RX 恆綠、待機綠短閃 200/4500ms、斷線紅閃、低電量橘閃、佔線紅快閃）** | **無需 root、直覺辨識收發與連線狀態** |
| **語音熱路徑 GC 分配** | JavaCPP `Pointer`＋每包 `DatagramPacket`/`ByteBuffer`/`Result` | **TX 融合管線＋UDP 緩衝池＋原地 Varint/混音** | **通話期間核心熱路徑零 GC 分配** |
| **實機 Native Heap（Anysecu G393）** | `38,284 KB`（熱機連線） | **`31,444 KB`**（`Java Heap 6,624 KB`） | **省下約 `6.8 MB` 原生記憶體** |
| **APK 總體積（含雙 ABI `.so`）** | `10.06 MiB`（`10,544,310 B`） | **`6.59 MiB`（`6,909,369 B`）** | **縮減 `34.5%`（`-3.47 MiB`）** |
| **DEX 結構與大小** | 雙 DEX（`classes.dex` + `classes2.dex`，`10.98 MB`） | **單一 `classes.dex`（`6.21 MB`）** | **消除 Multi-DEX，縮減約 `43%`** |
| **語音提示音（94 個報時/音量/電量檔）** | 未壓縮 WAV（`2.52 MB`） | **MOP1 16 kHz Opus（`203 KB`）** | **縮減 `91.9%`** |
| **移除肥大舊依賴** | `humla-spongycastle` + `JavaCPP 0.7` + `protobuf-java` | **純 Rust `mumla-cert` / `mumla-audio` + `protobuf-javalite`** | **單一 `libmumla_native.so` 全包** |

---

## 與原版 Mumla 的核心差別

| 項目 | 原版 Mumla | 本客製版（PoC 對講機專用） |
| :--- | :--- | :--- |
| **定位與對象** | 一般觸控手機語音聊天室 | 專用 Android PoC 實體按鍵對講機（開機即用） |
| **實體 PTT 整合** | 僅支援通用按鍵映射，休眠或特定機型易掉鍵 | 獨立 `HardwareKeyBridge` + `PttEventDebouncer`（80ms 雙路去重），支援廣播與 `READ_LOGS` 指數退避監聽，解決 ALSA 佔用死鎖 |
| **通話紀律（排他）** | 預設多人可同時插話（全雙工混音） | **搶 MIC 排他機制 + ALSA BCLO 防衝突 + TOT 60 秒超時切斷** |
| **提示音效與 LED** | 簡單系統音或無明確無線電反饋 | **全 Rust 48 kHz DMR 信令提示音（降噪後合成、零尾音洩漏）**＋**國際標準硬體 LED（TX 紅／RX 綠／待機綠短閃／斷線紅閃）** |
| **語音降噪** | 手機端 Speex 前處理（耗電、效果有限） | **伺服器端 DeepFilterNet3 AI 降噪（需搭配 [RustPTT-Server](https://github.com/sam0324sam/RustPTT-Server)）**；手機只保留強風保護與限幅 |
| **4G 省電連線** | 固定 UDP 心跳，4G 數據機頻繁被喚醒 | **4G 下改走 TCP 待機，按下 PTT 時自動切回 UDP 傳語音**；心跳從 120 秒起**依電信自動學習**（雙連線探測，漫遊另外記），配 RustPTT-Server（`timeout=600`）最長 285 秒 |
| **口袋防誤觸與盲操** | 無（放口袋極易誤按螢幕或方向鍵） | **純黑口袋鎖（真正熄屏休眠）**（5 連按解鎖）＋**雙擊音量鍵 16kHz 語音報音量 (0–15)**＋**長按音量上語音報時**＋**電量語音播報** |
| **隊員 GPS 與地圖** | 無 | 定位點**附在 Mumble 心跳（Ping）裡**上傳到伺服器（Wi-Fi 省電跳過、4G 動態間隔、PTT 喚醒退避），不另開 HTTP 連線 |
| **無 SIM 卡時區校準** | 依賴系統（無 SIM 卡常跳回 GMT+0） | **TimezoneGuardian** 開機、連網與每小時透過 IP 守護系統時區（支援手動鎖定） |
| **省電與穩定度** | 麥克風長駐、熱路徑 GC 高、弱網易假連線 | **放開 PTT 0.4 秒後關閉麥克風 + 動態 Ping（Wi-Fi 45 s／4G 25 s／4G TCP 待機 120 s） + TCP Ping Watchdog + UDP 滑動視窗 fallback + 斷線常駐 FGS 保活** |
| **可觀測性與維運** | 僅本地除錯，難追蹤現場異常 | **輕量 `TelemetryStore`（<32KB 環形緩衝）+ `HumlaCoreMetrics`** 隨 Mumble 心跳 Ping 上報給 RustPTT 伺服器，搭配自動 Crash 補傳與一鍵上傳 Log / OTA 更新 |
| **小螢幕顯示與選單** | 面向高解析度手機，細體字糊成灰塊、選項繁雜 | **自動低解析度清晰模式（Cubic-11 像素字型 + 純黑高對比 + Adreno 軟體渲染防花屏）＋精簡防呆 PoC 設定（鎖定安全預設值）** |
| **開機自啟與體積** | 需手動啟動、含舊編解碼與 30+ 語系 (~17.3 MB) | **開機自動啟動並自動連線**；純 Rust 核心 + 依賴瘦身 + R8 壓縮（APK 僅 **6.59 MiB**，含繁中字型與語音包） |
| **編譯與品質護欄** | 需本機 Android Studio / Gradle | **GitHub Actions 自動跑 Rust／Android 單元測試 + Lint 後雲端編譯發布** ＋手機 Termux/ADB 遠端除錯指引 |

---

## 新增功能與詳細調整

### 1. 硬體 PTT 原生整合與商業無線電通話紀律
* **解耦硬體鍵橋接與雙路去重**（`HardwareKeyBridge` / `PttEventDebouncer` / `TalkBroadcastReceiver`）：
  * 直接監聽 `unipro.hotkey.ptt.down/up`、`android.intent.action.PTT.down/up` 系統廣播，並僅於具備 `READ_LOGS` 權限的對講機啟用 `WindowManager` logcat 監聽（採 `NORM_PRIORITY` 與 1s→30s 指數退避保護）。
  * 透過 80ms 來源去重狀態機防止廣播與 Logcat 重複觸發雙重音效或狀態競態；觸控螢幕 PTT 亦補齊 `ACTION_CANCEL` 保護防熱麥卡鍵。
  * 修復對講機頻繁按壓 PTT 時的 **ALSA 錄音裝置忙碌死鎖（capture busy deadlock）**。
* **搶 MIC 排他機制（Exclusive Floor Control）＋ BCLO 防衝突**：
  * 當頻道內已有隊友正在發話時，其他人按下 PTT 會被自動阻擋並播放「頻道忙碌拒絕音（Bonk）」，避免多人同時疊音聽不清楚。
* **TOT（Time-Out Timer）60 秒發話超時保護**：
  * 單次連續發話達 60 秒前發出警示音並自動切斷發射，防止誤壓 PTT 導致整組頻道被長時間鎖死。

### 2. 全 Rust 統一 TX/RX 信令提示音與國際標準硬體 LED（`RxToneGenerator` / `hardware_led` / `PttSoundManager`）
* **全 Rust 48 kHz 提示音合成（`RxMixerEngine`）**：發話端與接收端共用同一條輸出管線合成商業無線電音效，並在喇叭保護處理之後才混入，避免破音或被壓扁：
  * **開始音（發話許可／接收開始）**：經典 Motorola / DMR 上升雙音（`900 Hz 50 ms → 1200 Hz 50 ms`），發話端附 `145 ms` 麥克風保護防止回灌。
  * **結束音（Roger Beep）**：乾淨的 `650 Hz (45 ms)` 單音；接收端在最後一幀語音後自動插入 `20 ms` 純靜音間隔、播畢追加 `100 ms` FIFO 排空尾段，並搭配 `300 ms` 遲到尾包過濾，徹底消除截斷與雙尾包雜音。
  * **忙碌拒絕音（Busy Bonk）／鎖定／5 連按解鎖／TOT 警告音**：所有操作皆有清楚的聽覺反饋。
* **國際對講機標準硬體 LED（`rust/mumla-native/src/hardware_led.rs`）**：直接讀寫 Anysecu G393 `/sys/class/leds/{red,green}`（一般手機自動零開銷略過）：**TX 紅燈恆亮**、**RX 綠燈恆亮**、**已連線待機綠燈短閃（200/4500 ms）**、**斷線紅燈慢閃（300/1500 ms）**、**低電量（≤15%）橘燈慢閃**、**搶麥／超時紅燈快閃**。

### 3. 口袋純淨防誤觸鎖定＋盲操語音助理（`PocketLockActivity` / `PocketLockKeyController`）
* **全黑防誤觸鎖定層（支援真正熄屏省電）**：
  * 進入鎖定後攔截正面按鍵（OK、返回、方向鍵、選單鍵）與誤觸，並於鎖定 2 秒後釋放螢幕喚醒鎖讓螢幕真正熄滅（`mWakefulness=Asleep`）。
  * **解鎖方式**：連續乾淨點擊 **音量下鍵／下方向鍵 5 次** 即刻解鎖並播放確認音（使用單調時鐘 `elapsedRealtime` 防牆鐘漂移與鎖定競態）。
* **盲操 16kHz 記憶體語音助理（`VoiceAnnouncementPlayer`）**：
  * **語音報時**：鎖定狀態下 **長按音量上鍵（500ms）** 直接播報目前時間（增益 `0.50f` 清晰可辨），零磁碟寫入。
  * **語音報音量**：鎖定狀態下 **雙擊音量上／下鍵** 調整並語音播報目前音量等級（`0–15`，靜音 `0` 時改走 `STREAM_ALARM` 確保仍能聽見「零」）。
  * **多段電量語音提醒（`BatteryMonitor`）**：電量到達 **80% / 60% / 40% / 20% / 10% / 5%** 時自動播報語音提醒（具備拔線後 75 秒穩壓窗口與 TX 壓降 10 秒防抖）。

### 4. 低功耗 GPS 信標（`GpsBeaconManager`）
* **已從 Mumble 註解解耦**：GPS 座標不再寫入 Mumble 伺服器文字/註解，改為把定位點附在 Mumble 心跳裡，由 RustPTT-Server 收下並保存。
* **智慧省電策略與 PTT 活動喚醒**：
  * **Wi-Fi 連線時完全跳過硬體 GPS**：連上 Wi-Fi 即暫停衛星搜尋，大幅節省室內待機電量。
  * **4G 行動網路自適應頻率**：移動中 **1 分鐘** → 戶外定點（`<30m`）**5 分鐘** → 低電量求生模式（`≤20%` 15 分鐘、`≤10%` 30 分鐘）→ 室內冷啟動失敗指數退避（上限 15 分鐘）。
  * **PTT 活動即時喚醒 GPS**：若在 4G 室內退避期間使用者操作 PTT，自動重置退避並立即嘗試定位（含 2 分鐘冷卻節流）。
  * **XTRA / 時間注入與開放天空延長**：每 6 小時自動注入星曆輔助，偵測強衛星訊號（C/N0）時動態延長鎖定窗口；斷網期間採單調序號安全佇列暫存最多 30 筆座標，復網自動補傳。

### 5. 無 SIM 卡時區守護（`TimezoneGuardianManager`）
* 解決無 SIM 卡純 Wi-Fi 對講機重開機或休眠後系統時區漂移回 `GMT+0` 的問題：開機、連網與每小時透過 `AlarmManager` 校準系統時區，或於設定頁切換為**手動鎖定時區**（例如 `Asia/Taipei`）。

### 6. 核心連線保活、音訊引擎加固與零 GC 優化
* **斷線 ForegroundService 保活與網路Watchdog**：
  * 自動重連期間保持單一常駐前景通知不呼叫 `stopForeground(true)`，避免口袋待機遭 LMK 回收或 Android 14–16 重啟麥克風 FGS 權限降級。
  * TCP 補齊 10 秒連線逾時、`TCP_NODELAY`、讀取逾時與 Ping Watchdog（連漏 2 次主動斷線重連）；UDP 異常時立即切回 TCP 並改以滑動視窗偵測中途掉線；`NetworkCallback` 切網時主動觸發 3 秒快速探測，消除 4G/Wi-Fi 切換後的「殭屍連線」與單向失聲。
* **音訊與加解密引擎加固（`libraries/humla`）**：
  * 修復 `AudioOutput` 鎖洩漏死鎖、bytes/shorts 緩衝混用延遲、lost-wakeup 及 `AudioOutputSpeech` JNI Use-After-Free SIGSEGV。
  * 移除 `SpongyCastle` 全域 Security Provider #1 搶佔，將 AES/TLS 交回原生硬體加速；消除 `CryptState` 兩處 OCB-AES128 協定錯誤與加解密/混音熱路徑 GC；TCP fallback 語音繞開主執行緒直通解碼。
  * 主動保護音訊模式：每次 `AudioHandler` 建立與關閉均強制確保處於 `MODE_NORMAL` 與喇叭路由，避免系統進入 `MODE_IN_COMMUNICATION` / 無效聽筒導致全機靜音。
* **資料層與元件安全**：
  * SQLite 統一單例 WAL 模式、補齊 Cursor `try-with-resources` 與交易保護，`ServerConfigFileManager` 改用 Upsert/Diff 同步保留既有的收藏伺服器與憑證。
  * 關閉 `MumlaService` 與 5 個憑證管理 Activity 的 `exported="true"` 暴露，並強制透過 `BaseClarityActivity` 套用低解析度防花屏渲染。

### 7. 可觀測性、Crash 自動補傳與遠端維運（`TelemetryStore`）
* **零熱路徑 GC 三層遙測**：
  * `HumlaCoreMetrics` 採無鎖計數器暴露 TCP/UDP RTT、Jitter 缺幀、加密掉包、AudioRecord/AudioTrack 異常與編解碼耗時；`TelemetryStore`（常駐 RAM `< 32 KB`）以 128 槽環形陣列記錄關鍵事件（`NET-1xx`/`AUD-2xx`/`PTT-3xx`/`SYS-4xx`/`UI-5xx`）、Dirty Exit（Native/LMK 異常退出）與前景/PTT 主執行緒卡頓偵測。
  * 健康指標隨 Mumble 心跳低開銷回報給 RustPTT-Server，由伺服器端檢視各台對講機狀態。
* **Crash 保護與安全維運**：
  * `CrashLogHandler` 脫離 SQLite 依賴（改讀記憶體快取使用者名稱），滾動保留最多 5 筆崩潰報告並於連上伺服器後自動透過 Mumble 連線補傳；`RemoteLogUploader` 具備 5 秒 logcat 逾時與敏感 Token 遮罩。
  * **OTA 與日誌都走 Mumble 連線**：進入頻道後按「檢查更新」向伺服器查詢新版 APK，下載寫檔並驗 `SHA256`，中斷後可續傳；管理員在伺服器下 `request-log` 即可讓裝置自動上傳日誌。

### 8. 小螢幕低解析度清晰模式與極簡防呆設定（`DisplayClarityHelper`）
* **低解析度自動清晰化**：針對 Anysecu G393 等實體 `128×160`（覆寫 `200×240 @ 80dpi`）超小螢幕自動套用 `Cubic-11` 點陣字型、純黑高對比深色主題、字級縮放與 Skia 軟體渲染（避開 Adreno 304 GPU 花屏）。
* **極簡 PoC 設定介面（移除誤觸地雷）**：
  * 拔除一般對講機不需要或易導致無聲/斷線的選項（降低迴音、聽筒模式、半雙工、VOX 語音感應、取樣率、前處理開關、主題切換、清晰模式開關、保持螢幕常亮、強制 TCP、訊息通知、自動重連開關）。
  * 側邊選單精簡為 **所有頻道 / 收藏 / 設定**；設定頁僅保留實戰必備項：**麥克風音量、發話按鍵與 PTT 音效/排版、編碼品質與封包幀數、語言/字數/PTT 高度、憑證管理、遠端日誌/OTA 更新與時區守護**，其餘參數於底層鎖定最佳安全預設值。
* **自架伺服器建議配置**（建議直接使用 [RustPTT-Server](https://github.com/sam0324sam/RustPTT-Server)，見下方〈配套伺服器〉）：
  * 4G TCP 待機的心跳從 120 秒起跳，伺服器 `timeout` 必須 **≥ 270**，建議 **`600`**（`MUMBLE_CONFIG_TIMEOUT=600`；RustPTT-Server 預設即為 600）。
  * **自動學習心跳**：連上 RustPTT-Server 後，App 另開一條不登入的探測連線，閒置 120、150、180……秒後測試是否還通（同時用主連線 Ping 當對照，排除網路本身斷線），找出該電信 NAT 能撐多久，主連線心跳再扣安全邊際、上限 (`timeout` − 30) / 2。結果依電信代碼保存（漫遊時記為 `<網路>/roam/<SIM>`），失敗值 3 天後重試，在已學到的心跳下斷線兩次就重新學習。實測中華電信網路上漫遊的 CMHK 卡約 30 分鐘學到 285 秒，心跳次數比 120 秒少約 58%。
  * 待機心跳與學習過程記錄在 App 私有目錄的 `files/keepalive.log`（logcat 標籤 `MumlaKeepalive`）。
  * Mumble 1.5+ 建議設定 `listenersperchannel=0` 與 `listenersperuser=0`，可消除舊協定相容警告。

### 9. 多頻道分流與手機端頻道管理（`ChannelAdmin` / `UserMenu` / `ChannelMenu`）
* **管理員登入**：在手機 APK 的伺服器設定中，使用者名稱填 `SuperUser`、密碼填伺服器的 SuperUser 密碼。一般帳號沒有對應權限，不會看到任何管理選項。
* **移動使用者**：長按使用者 →「移動到頻道…」→ 選目標頻道（需伺服器授予 `Move` 權限，不能移動自己）。
* **新增 / 刪除頻道**：長按頻道 →「新增子頻道」（需 `MakeChannel`，建立永久頻道）或「刪除頻道」（需 `Write`，ROOT 不可刪，刪除前確認；頻道內的人由伺服器移到上層頻道）。
* **記住最後頻道**：每台裝置依伺服器（host:port）記住最後所在頻道（含 ROOT 與被管理員移入的頻道），開機或重連後自動回到該頻道；若該頻道已被刪除則留在伺服器預設頻道。

---

## 配套伺服器：RustPTT-Server

[RustPTT-Server](https://github.com/sam0324sam/RustPTT-Server) 是 Mumble 伺服器的衍生版本，與本 App 一起設計：

* **伺服器端 AI 降噪**：每位發話者的語音在伺服器上經過 DeepFilterNet3（48 kHz）降噪、音量平衡後再轉發。手機不用跑神經網路，低階對講機更省電、不發燙。
* **4G 省電**：預設 `timeout=600`，支援已驗證的 UDP Ping 喚醒，以及自動學習心跳用的探測連線，配合本 App 的 4G TCP 待機模式。
* **可直接取代官方 Docker 映像檔**（`ghcr.io/sam0324sam/rustptt-server`，同樣的 `/data` 與 `MUMBLE_CONFIG_*` 設定）。

也可以連一般的 Mumble 伺服器，通話功能都正常，但**沒有 AI 降噪**（手機端已不做降噪），且伺服器 `timeout` 必須自行調到 270 秒以上，否則 4G 待機時會被反覆踢線；一般伺服器也不支援探測連線，4G 心跳固定 120 秒。

---

## 配合機型與適用硬體

* **主力適配機型**：
  * **Anysecu** 系列 Android 4G PoC 網路對講機（實測驗證機型：**Anysecu G393** / `msm8909go` Android 8.1 Go，亦相容採用高通平台、具實體側邊 PTT 鍵與 `unipro.hotkey.ptt.*` / `android.intent.action.PTT.*` 廣播的 W2Plus / W7 等同架構機種）。
* **其他相容裝置**：
  * 各類具備實體 PTT 鍵的 **Android PoC 網路對講機 / 三防手機**。
  * 一般 **Android 8.0（API 26）以上智慧型手機**：可與對講機同頻道互通並開啟 `/map` 查看全員即時位置。
* **網路模式**：
  * 支援 **4G/5G SIM 卡**，亦完整支援 **純 Wi-Fi（免插 SIM 卡）** 連手機熱點或場域 Wi-Fi 運作。

---

## 編譯與測試方式

### 方式一：GitHub Actions 雲端自動編譯與驗證（推薦）
每次推送至 `master` 或開啟 Pull Request，[.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) 會先執行完整 `verify` 關卡（`:libraries:humla:test`、`:app:testFossDebugUnitTest`、`:app:lintFossDebug`），全數通過後自動建置 `:app:assembleFossDebug` 並原子化發布至：
* Actions Artifact：`mumla-debug-apk`
* 正式版本 Release（推送 `v*` Tag）：[Releases (Latest)](https://github.com/sam0324sam/RustPTT/releases/latest)（`RustPTT-<tag>.apk`，含自動變更日誌與 `SHA256`）
* 每日 OTA Pre-release（推送 `master`）：[dev-latest](https://github.com/sam0324sam/RustPTT/releases/tag/dev-latest)（`RustPTT-latest-debug.apk`，附最近變更與 `SHA256`）

> **必要**：非 Pull Request 的 build 必須設定 Repository Secret `DEBUG_KEYSTORE_BASE64`（本機 `~/.android/debug.keystore` 的 Base64），否則直接失敗；雲端與本機共用同一把 debug 簽名，已安裝的 APK 才能無痛覆蓋安裝與 OTA 升級。

**OTA 發布流程**：
* `master` 每次 push 只會自動推到 `OTA_TARGETS`（staging，NAS）。
* production VPS 的 `host:port` 不放在 `OTA_TARGETS`，而是放在新的 Repository Secret `OTA_PROD_TARGETS`（`OTA_KNOWN_HOSTS` 必須同時包含 VPS 的 host key）。
* 在 staging 驗證後，用手機推到 production：GitHub app → RustPTT repo → Actions → 「Promote OTA to production」→ Run workflow → `run_id` 留空（= 最新一次成功的 master build）或填指定的 build run id → Run。
* Artifact 只保留 30 天；更舊的版本要重跑 build。

### 方式二：本機編譯與測試（GNU/Linux / Windows）
本專案為單一 Monorepo（已將 `libraries/humla` 與 Opus/Speex C 原始碼整併，免 Git Submodule），使用 JDK 21 與 Rust 工具鏈：

```bash
git clone https://github.com/sam0324sam/RustPTT.git
cd RustPTT

# 執行 Rust、Android 單元測試與 Lint
cargo test --manifest-path rust/mumla-audio/Cargo.toml
cargo test --manifest-path rust/mumla-cert/Cargo.toml
cargo test --manifest-path rust/mumla-native/Cargo.toml
./gradlew :libraries:humla:test :app:testFossDebugUnitTest :app:lintFossDebug

# 編譯 Debug APK
./gradlew :app:assembleFossDebug
```

---

## 原專案致謝與授權

* 上游專案：[Mumla](https://gitlab.com/quite/mumla)（由 [Daniel Lublin](https://lublin.se) 維護，分支自 Andrew Comminos 的 [Plumble](https://github.com/acomminos/Plumble) 與 [Jumble](https://github.com/acomminos/Jumble)）。
* 授權條款：沿用原專案之 **GNU General Public License v3.0**，詳見 [LICENSE](LICENSE)。
