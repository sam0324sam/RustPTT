# RustPTT App：技術細節

給想了解內部做法、除錯或改程式的人。使用方式與快速開始見 [README](../README.md)，伺服器見 [server.md](server.md)。

## Rust 核心與效能

將 OCB-AES128 加密、Opus/Speex 編解碼、**強風保護 DSP（`AdaptiveWindGuard`）**、**`RxMixerEngine` 多人混音／信令提示音合成與自適應 Jitter Buffer**、**原生 `UdpSocket` 收發引擎**、**雙向 `AAudio` 低延遲音訊 HAL（`perfMode=12`，Android 9 以上；Android 8.x 自動改用 `AudioRecord`／`AudioTrack`）** 與 **國際標準硬體 LED 控制器** 整合為單一原生函式庫 `libmumla_native.so`，達成端到端零 GC 語音熱路徑與待機零輪詢省電：

| 優化項目 | v1.x（改 Rust 前基線） | **目前版本（全語音 Rust + 伺服器 AI 降噪 + 硬體 LED）** | 優化幅度 |
| :--- | :--- | :--- | :--- |
| **OCB-AES128 加密效能（128 B / 512 B）** | Java JCA（`27.60 ms` / `41.16 ms`） | Rust fast-JNI 8-block（`6.17 ms` / `5.16 ms`） | **快 `1.9x–6.0x`（最高 `6.9x`）** |
| **音訊 HAL 與 UDP 熱路徑** | Java `AudioRecord`/`AudioTrack` + `DatagramSocket` | **雙向 Rust `AAudio (LOW_LATENCY)`（Android 9+）直連 `RustUdpEngine` + `RxMixerEngine`（TX 鎖內序列化防雙尾包）** | **消除每 10/20 ms JNI 拷貝與 Java 音訊執行緒** |
| **語音降噪與強風防護** | 傳統頻譜減法（Speex / 系統硬體 NS），在手機上執行 | **AI 降噪移到 [RustPTT-Server](server.md)（DPDFNet 16 kHz＋音量平衡）**；手機 TX 只做 `80 Hz HPF + AdaptiveWindGuard 強風保護 + -1 dBFS 柔性限幅 + Opus VBR/FEC`，RX 只做 `100 Hz 小喇叭保護 HPF + 柔性限幅` | **降噪更乾淨、手機更省電，所有收聽者聽到的聲音一致** |
| **TX/RX 提示音與信令機制** | Java `AudioTrack` + 180 ms 麥克風回錄尾音（易破音） | **全 Rust `RxToneGenerator` 降噪後合成 48 kHz（`900→1200 Hz` 開始／`650 Hz` 結束）＋`20 ms` 靜音間隔＋`100 ms` FIFO 排空＋`300 ms` 尾包過濾** | **零破音、零尾音洩漏、收發端一致** |
| **接收抖動延遲與待機功耗** | 固定 `70 ms` Jitter + 每 `250 ms` 空轉喚醒 + 長駐 `WakeLock` | **自適應 Jitter（`20 ms` 起跳、上限 `100 ms`、每段話開頭預緩衝 2 包）＋ Opus PLC（`0–40 ms` 補幀、`40–80 ms` 淡出）＋ `1.5 s` 斷話判定 ＋ 純 `Condvar` 待機（`0 次/小時`）＋ 按需 `WakeLock`** | **延遲降 `50ms+`、開頭不斷字、弱網不誤斷、深層休眠** |
| **硬體狀態燈號（G393）** | 原廠固定綠閃 1s/6s（斷線／接收無提示） | **Rust `hardware_led` 國際 DMR/PoC 標準（TX 恆紅、等待與快到時限紅燈 300/300ms、RX 恆綠、待機綠短閃 200/4500ms、斷線紅閃、低電量橘閃、佔線紅快閃）** | **無需 root、直覺辨識收發與連線狀態** |
| **語音熱路徑 GC 分配** | JavaCPP `Pointer`＋每包 `DatagramPacket`/`ByteBuffer`/`Result` | **TX 融合管線＋UDP 緩衝池＋原地 Varint/混音** | **通話期間核心熱路徑零 GC 分配** |
| **實機 Native Heap（Anysecu G393）** | `38,284 KB`（熱機連線） | **`31,444 KB`**（`Java Heap 6,624 KB`） | **省下約 `6.8 MB` 原生記憶體** |
| **APK 總體積（含雙 ABI `.so`）** | `10.06 MiB`（`10,544,310 B`） | **`6.59 MiB`（`6,909,369 B`）** | **縮減 `34.5%`（`-3.47 MiB`）** |
| **DEX 結構與大小** | 雙 DEX（`classes.dex` + `classes2.dex`，`10.98 MB`） | **單一 `classes.dex`（`6.21 MB`）** | **消除 Multi-DEX，縮減約 `43%`** |
| **語音提示音（94 個報時/音量/電量檔）** | 未壓縮 WAV（`2.52 MB`） | **MOP1 16 kHz Opus（`203 KB`）** | **縮減 `91.9%`** |
| **移除肥大舊依賴** | `humla-spongycastle` + `JavaCPP 0.7` + `protobuf-java` | **純 Rust `rustptt-link`（TLS 連線）/ `mumla-audio` + `protobuf-javalite`** | **單一 `libmumla_native.so` 全包** |

## 功能細節

### 1. 硬體 PTT 原生整合與商業無線電通話紀律
* **解耦硬體鍵橋接與雙路去重**（`HardwareKeyBridge` / `PttEventDebouncer` / `TalkBroadcastReceiver`）：
  * 直接監聽 `unipro.hotkey.ptt.down/up`、`android.intent.action.PTT.down/up` 系統廣播，並僅於具備 `READ_LOGS` 權限的對講機啟用 `WindowManager` logcat 監聽（採 `NORM_PRIORITY` 與 1s→30s 指數退避保護）。
  * 透過 80ms 來源去重狀態機防止廣播與 Logcat 重複觸發雙重音效或狀態競態；觸控螢幕 PTT 亦補齊 `ACTION_CANCEL` 保護防熱麥卡鍵。
  * 修復對講機頻繁按壓 PTT 時的 **ALSA 錄音裝置忙碌死鎖（capture busy deadlock）**。
* **搶 MIC 排他機制（Exclusive Floor Control）＋ BCLO 防衝突**：
  * 當頻道內已有隊友正在發話時，其他人按下 PTT 會被自動阻擋並播放「頻道忙碌拒絕音（Bonk）」，避免多人同時疊音聽不清楚。
  * 伺服器是唯一裁判（RustpttFloor，TCP 103）。每則發話權訊息同時走 TCP 與加密 UDP（UDP 類型 5，內容是同一份 protobuf）：遺失一個 TCP 封包要等約 1.6 秒重傳，而 UDP 副本不會被卡住。REQUEST 在等待回覆期間每 300 ms 重送一次 UDP 副本，RELEASE 的 UDP 副本送兩次。重複的回覆以 request_id 去重，TAKEN／IDLE／REVOKED 則以每頻道遞增的 seq 去重，所以重複副本不會造成第二聲嗶聲、忙碌音或誤送 RELEASE。
* **TOT（Time-Out Timer）60 秒發話超時保護**：
  * 單次連續發話達 60 秒前發出警示音並自動切斷發射，防止誤壓 PTT 導致整組頻道被長時間鎖死。

### 2. 全 Rust 統一 TX/RX 信令提示音與國際標準硬體 LED（`RxToneGenerator` / `hardware_led` / `PttSoundManager`）
* **全 Rust 48 kHz 提示音合成（`RxMixerEngine`）**：發話端與接收端共用同一條輸出管線合成商業無線電音效，並在喇叭保護處理之後才混入，避免破音或被壓扁：
  * **開始音（發話許可／接收開始）**：經典 Motorola / DMR 上升雙音（`900 Hz 50 ms → 1200 Hz 50 ms`），發話端附 `145 ms` 麥克風保護防止回灌。
  * **結束音（Roger Beep）**：乾淨的 `650 Hz (45 ms)` 單音；接收端在最後一幀語音後自動插入 `20 ms` 純靜音間隔、播畢追加 `100 ms` FIFO 排空尾段，並搭配 `300 ms` 遲到尾包過濾，徹底消除截斷與雙尾包雜音。
  * **忙碌拒絕音（Busy Bonk）／鎖定／5 連按解鎖／TOT 警告音**：所有操作皆有清楚的聽覺反饋。
  * **伺服器斷線音**（`950 → 1400 → 1800 Hz` 三聲上升）：每次按 PTT 都送出發話請求（TCP 與 UDP），伺服器准許才放行發話。`2 秒`內沒有回答就播斷線音、提示「對講伺服器無回應，檢查連線中」，並送一次 `3 秒`的 Ping 探測：有回應就保留原連線；沒回應才斷開並跳過退避立即重連，同時再播一次斷線音、提示「對講伺服器無回應，重新連線中」。探測期間再按 PTT 不會多送探測，也不會延後期限。講話中斷線會立刻停止發話並播一次斷線音，不播結束音；手動斷線不出聲。伺服器有回答但拒絕發話（例如頻道被佔用）只播忙碌音，不會檢查或重連。本來就沒連線時也會播同一個音。
* **國際對講機標準硬體 LED（[`client/native/mumla-native/src/hardware_led.rs`](../client/native/mumla-native/src/hardware_led.rs)）**：直接讀寫 Anysecu G393 `/sys/class/leds/{red,green}`（一般手機自動零開銷略過）：**TX 紅燈恆亮**、**RX 綠燈恆亮**、**已連線待機綠燈短閃（200/4500 ms）**、**斷線紅燈慢閃（300/1500 ms）**、**低電量（≤15%）橘燈慢閃**、**搶麥／超時紅燈快閃**。

### 3. 口袋純淨防誤觸鎖定＋盲操語音助理（`PocketLockActivity` / `PocketLockKeyController`）
* **全黑防誤觸鎖定層（支援真正熄屏省電）**：
  * **閒置自動上鎖（對講機）**：在頻道裡 3 分鐘沒有按鍵或觸控就自動上鎖；手機版上鎖時不接受 PTT。
  * **手動上鎖（對講機）**：長按音量下鍵約 1 秒，亮屏或熄屏都可以。熄屏時韌體會把短按也報成長按，所以由 App 依按下與放開的時間判斷。
  * 進入鎖定後攔截正面按鍵（OK、返回、方向鍵、選單鍵）與誤觸，10 秒沒有操作就熄屏。
  * **上鎖後按鍵不亮屏（每台要授權一次）**：需要 `WRITE_SECURE_SETTINGS`，用 [`install-radio.sh`](../client/tools/install-radio.sh) 安裝時會一併授權（指令見 [README](../README.md#快速開始)）。授權後，上鎖期間 App 會開啟系統的 `theater_mode_on`，按鍵只在暗處作用，解鎖才亮屏；沒授權的機器按鍵會亮屏，10 秒後熄滅。移除 App 再重裝要重新授權。
  * **上鎖時按電源鍵也不亮**：App 確認讀得到按鍵後立刻熄屏，背光來不及亮。關機選單要先解鎖，再長按電源鍵。
  * **畫面全黑時的退路**：App 當掉、卡住或讀不到按鍵時，按電源鍵會亮屏並由系統解除設定；重開機或重新啟動 App 也會解除。這款韌體不能用 `adb shell settings put` 解除，接電腦時先 `adb shell am force-stop se.lublin.mumla`，再 `adb shell am start -n se.lublin.mumla/.app.MumlaActivity`。
  * **解鎖連按有聲音**：第 2 下起每下一聲短音，中斷時一聲低音，成功時是解鎖音。
  * **解鎖方式**：連續乾淨點擊 **方向鍵下 5 次** 即刻解鎖並播放確認音（以按下的時間計算，使用單調時鐘 `uptimeMillis`，不受牆鐘漂移與處理延遲影響）；按到其他鍵會重新計數。
* **盲操 16kHz 記憶體語音助理（`VoiceAnnouncementPlayer`）**：
  * **語音報時**：鎖定狀態下 **長按音量上鍵（600ms）** 直接播報目前時間（增益 `0.50f` 清晰可辨），零磁碟寫入。
  * **重播上一句（`LastTalkPlayer`、[`replay.rs`](../client/native/mumla-audio/src/replay.rs)）**：鎖定狀態下 **長按音量下鍵（600ms）**，先一聲短音，再播別人最近講的一段。收話時把 Opus 封包原樣留在記憶體（只留一段、上限 `512 KB`，不寫檔），播放時才邊解邊播；暫存放在混音器外，斷線後仍可播，App 結束就沒了。有新的語音封包進來或按下 PTT 就停，不續播；別人正在講話時不會開始。沒有可播的響兩聲低音。
  * **語音報音量**：鎖定狀態下 **雙擊音量上／下鍵** 調整並語音播報目前音量等級（`0–15`，靜音 `0` 時改走 `STREAM_ALARM` 確保仍能聽見「零」）。
  * **多段電量語音提醒（`BatteryMonitor`）**：電量到達 **80% / 60% / 40% / 20% / 10% / 5%** 時自動播報語音提醒（具備拔線後 75 秒穩壓窗口與 TX 壓降 10 秒防抖）。

### 4. 低功耗 GPS 信標（`GpsBeaconManager`）
* **定位跟著心跳上傳**：定位點附在連線心跳（Ping）裡，由 RustPTT-Server 收下並保存，不另開連線。
* **智慧省電策略與 PTT 活動喚醒**：
  * **Wi-Fi 連線時完全跳過硬體 GPS**：連上 Wi-Fi 即暫停衛星搜尋，大幅節省室內待機電量。
  * **4G 行動網路自適應頻率**：移動中 **1 分鐘** → 戶外定點（`<30m`）**5 分鐘** → 低電量求生模式（`≤20%` 15 分鐘、`≤10%` 30 分鐘）→ 室內冷啟動失敗指數退避（上限 15 分鐘）。
  * **PTT 活動即時喚醒 GPS**：若在 4G 室內退避期間使用者操作 PTT，自動重置退避並立即嘗試定位（含 2 分鐘冷卻節流）。
  * **XTRA / 時間注入與開放天空延長**：每 6 小時自動注入星曆輔助，偵測強衛星訊號（C/N0）時動態延長鎖定窗口；斷網期間採單調序號安全佇列暫存最多 30 筆座標，復網自動補傳。

* **手機地圖**（手機角色）：打開地圖時向伺服器訂閱全員位置，即時顯示成員、在線狀態與今天的軌跡；支援離線圖磚；「馬上定位」要求所有人立刻回報（伺服器 60 秒冷卻）。

### 5. 無 SIM 卡時區守護（`TimezoneGuardianManager`）
* 解決無 SIM 卡純 Wi-Fi 對講機重開機或休眠後系統時區漂移回 `GMT+0` 的問題：開機、連網與每小時透過 `AlarmManager` 校準系統時區，或於設定頁切換為**手動鎖定時區**（例如 `Asia/Taipei`）。

### 6. 核心連線保活、音訊引擎加固與零 GC 優化
* **斷線 ForegroundService 保活與網路Watchdog**：
  * 自動重連期間保持單一常駐前景通知不呼叫 `stopForeground(true)`，避免口袋待機遭 LMK 回收或 Android 14–16 重啟麥克風 FGS 權限降級。
  * **發現斷線**：TLS 交握最多 10 秒，從連線到登入完成最多 15 秒。心跳送出後 10 秒沒回應就每 5 秒再試一次，共兩次，約 20 秒判定斷線。切換網路，或網路全斷後恢復時，用 3 秒探測確認舊連線還能不能用。
  * **重新連線**：突然斷線後 0.5 秒內先試一次，之後間隔 3、6、10 秒；連續失敗 10 分鐘後逐步放慢到每分鐘一次，滿 1 小時後改成每 5 分鐘一次。按 PTT 或網路恢復會立刻重試。TLS 失敗每分鐘重試一次；密碼錯誤或被踢出則停止自動重連。
  * **UDP 被拒絕**：語音立刻改走 TCP，隔 1、5、30 秒後在下次說話時再試 UDP，不會停用到下次連線。
  * **斷線視窗**：關閉視窗不會停止重連；取消重連要再確認一次，取消後按 PTT 會恢復。
* **音訊與加解密引擎加固（`client/humla`）**：
  * 修復 `AudioOutput` 鎖洩漏死鎖、bytes/shorts 緩衝混用延遲、lost-wakeup 及 `AudioOutputSpeech` JNI Use-After-Free SIGSEGV。
  * 移除 `SpongyCastle` 全域 Security Provider #1 搶佔，將 AES/TLS 交回原生硬體加速；消除 `CryptState` 兩處 OCB-AES128 協定錯誤與加解密/混音熱路徑 GC；TCP fallback 語音繞開主執行緒直通解碼。
  * 主動保護音訊模式：每次 `AudioHandler` 建立與關閉均強制確保處於 `MODE_NORMAL` 與喇叭路由，避免系統進入 `MODE_IN_COMMUNICATION` / 無效聽筒導致全機靜音。
* **資料層與元件安全**：
  * SQLite 統一單例 WAL 模式、補齊 Cursor `try-with-resources` 與交易保護，`ServerConfigFileManager` 改用 Upsert/Diff 同步，不動手動加的收藏伺服器。
  * `MumlaService` 不對外開放（`exported="false"`）；主畫面與設定頁透過 `BaseClarityActivity` 套用低解析度防花屏渲染。App 不用用戶端憑證，沒有憑證管理畫面。

### 7. 可觀測性、Crash 自動補傳與遠端維運（`TelemetryStore`）
* **零熱路徑 GC 三層遙測**：
  * `HumlaCoreMetrics` 採無鎖計數器暴露 TCP/UDP RTT、Jitter 缺幀、加密掉包、AudioRecord/AudioTrack 異常與編解碼耗時；`TelemetryStore`（常駐 RAM `< 32 KB`）以 128 槽環形陣列記錄關鍵事件（`NET-1xx`/`AUD-2xx`/`PTT-3xx`/`SYS-4xx`/`UI-5xx`）、Dirty Exit（Native/LMK 異常退出）與前景/PTT 主執行緒卡頓偵測。
  * 健康指標隨心跳低開銷回報給 RustPTT-Server，由伺服器端檢視各台對講機狀態。
* **Crash 保護與安全維運**：
  * `CrashLogHandler` 脫離 SQLite 依賴（改讀記憶體快取使用者名稱），滾動保留最多 5 筆崩潰報告並於連上伺服器後自動透過語音連線補傳；`RemoteLogUploader` 具備 5 秒 logcat 逾時與敏感 Token 遮罩。
  * **OTA 與日誌都走語音連線**：進入頻道後按「檢查更新」向伺服器查詢新版 APK，下載寫檔並驗 `SHA256`，中斷後可續傳；驗完等 5 秒沒人講話、且口袋鎖已解開，App 就自己安裝並重新啟動，系統不允許時改開系統安裝畫面；管理員在伺服器下 `request-log` 即可讓裝置自動上傳日誌。

### 8. 小螢幕低解析度清晰模式與極簡防呆設定（`DisplayClarityHelper`）
* **低解析度自動清晰化**：針對 Anysecu G393 等實體 `128×160`（覆寫 `200×240 @ 80dpi`）超小螢幕自動套用 `Cubic-11` 點陣字型、純黑高對比深色主題、字級縮放與 Skia 軟體渲染（避開 Adreno 304 GPU 花屏）。
* **極簡 PoC 設定介面（移除誤觸地雷）**：
  * 拔除一般對講機不需要或易導致無聲/斷線的選項（降低迴音、聽筒模式、半雙工、VOX 語音感應、取樣率、前處理開關、主題切換、清晰模式開關、保持螢幕常亮、強制 TCP、訊息通知、自動重連開關）。
  * 側邊選單精簡為 **所有頻道 / 預設 / 收藏 / 設定**（手機多一個 **地圖**）；設定頁僅保留實戰必備項：**預設使用者名稱、上傳日誌、檢查更新、重新載入設定檔、閒置上鎖、時區守護、麥克風音量、發話按鍵與 PTT 按鈕、編碼品質與封包幀數、語言、頻道人數顯示、PTT 按鈕高度**，其餘參數於底層鎖定最佳安全預設值。
* **伺服器清單分成兩份**：「預設」清單只由設定檔 `mumla_config.json` 派發（唯讀、可刪不可改，設定頁可重新載入）；「收藏」清單是手動加的，設定檔永遠不會動到它。
* **統一設定檔**：放法、欄位與同步規則見 [設定檔說明](config-file.md)。
* **名稱可不填**：設定檔的 `username` 也可省略，預設都是 `User`。同名時伺服器會加編號，App 只顯示伺服器給的名稱，不寫回設定，並把它寫在「已連線」通知裡。舊預設名 `Mumla_User` 視同沒填。

### 9. 4G 省電心跳（`MumlaKeepalive`）
* 4G 下待機改走 TCP，按下 PTT 時自動切回 UDP 傳語音；Wi-Fi 下心跳固定 45 秒。
* **自動學習心跳**：App 另開一條不登入的探測連線，閒置 120、150、180……秒後測試是否還通（同時用主連線 Ping 當對照，排除網路本身斷線），找出該電信 NAT 能撐多久，主連線心跳再扣安全邊際、上限 (`timeout` − 30) / 2。結果依電信代碼保存（漫遊時記為 `<網路>/roam/<SIM>`），失敗值 3 天後重試，在已學到的心跳下斷線兩次就重新學習。實測中華電信網路上漫遊的 CMHK 卡約 30 分鐘學到 285 秒，心跳次數比 120 秒少約 58%。
* 伺服器的閒置逾時要夠長（RustPTT-Server 預設 900 秒，心跳上限 435 秒；舊版預設 600 秒時上限 285 秒）。
* 待機心跳與學習過程記錄在 App 私有目錄的 `files/keepalive.log`（logcat 標籤 `MumlaKeepalive`）。

### 10. 多頻道分流與手機端頻道管理（`ChannelAdmin` / `UserMenu` / `ChannelMenu`）
* **管理員登入**：在手機 APK 的伺服器設定中，使用者名稱填 `SuperUser`、密碼填伺服器的 SuperUser 密碼（只接受這組密碼）。一般帳號沒有對應權限，不會看到任何管理選項。
* **移動使用者**：長按使用者 →「移動到頻道…」→ 選目標頻道（需伺服器授予 `Move` 權限，不能移動自己）。
* **新增 / 刪除頻道**：長按頻道 →「新增子頻道」（需 `MakeChannel`，建立永久頻道）或「刪除頻道」（需 `Write`，ROOT 不可刪，刪除前確認；頻道內的人由伺服器移到上層頻道）。
* **記住最後頻道**：每台裝置依伺服器（host:port）記住最後所在頻道（含 ROOT 與被管理員移入的頻道），開機或重連後自動回到該頻道；若該頻道已被刪除則留在伺服器預設頻道。

### 11. 裝置識別碼與使用者名稱（`DeviceId` / `LoginName`）
* App 第一次使用時產生隨機識別碼，登入時送給伺服器，用來分辨裝置；覆蓋更新會保留，清除資料或重裝會換新的。RustPTT-Server 0.1.9 起沒有識別碼就不能登入。
* 使用者名稱可以留空，預設是 `User`（舊的預設值 `Mumla_User` 視為沒填）。同名由伺服器加編號；App 顯示伺服器給的名稱，不改動已存的設定，並寫在「已連線」通知裡。規則見 [server.md](server.md#名稱與裝置識別碼)。

## 配合機型與適用硬體

* **主力適配機型**：
  * **Anysecu** 系列 Android 4G PoC 網路對講機（實測驗證機型：**Anysecu G393** / `msm8909go` Android 8.1 Go，也適用採用高通平台、具實體側邊 PTT 鍵與 `unipro.hotkey.ptt.*` / `android.intent.action.PTT.*` 廣播的 W2Plus / W7 等同架構機種）。
* **其他可用裝置**：
  * 各類具備實體 PTT 鍵的 **Android PoC 網路對講機 / 三防手機**。
  * 一般 **Android 8.0（API 26）以上智慧型手機**：和對講機在同一頻道通話，並可開地圖查看全員即時位置。
* **網路模式**：
  * 支援 **4G/5G SIM 卡**，亦完整支援 **純 Wi-Fi（免插 SIM 卡）** 連手機熱點或場域 Wi-Fi 運作。
