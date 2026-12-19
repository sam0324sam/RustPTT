# 伺服器清單分開管 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 伺服器清單分成「預設」（`mumla_config.json` 派發、唯讀）與「收藏」（手動），設定檔同步只動「預設」。

**Architecture:** `server` 資料表加 `source` 欄位（0 = 手動、1 = 預設）；`MumlaDatabase` 多兩個帶來源的方法，舊方法語意不變（`getServers()` 回全部、`addServer(Server)` 存成手動）。`ServerConfigFileManager` 只拿預設伺服器跟檔案比對、回傳同步報告、不再匯出範本。UI 沿用 `FavouriteServerListFragment`，用參數切換「預設／收藏」模式。

**Tech Stack:** Java（不用 Kotlin）、AndroidX Preference、SQLite、JUnit 4（純 JVM，無 Robolectric）。

**Spec:** `docs/superpowers/specs/2026-12-19-server-list-split-design.md`

## Global Constraints

- Java only；不加新依賴；minSdk 26。
- 設定檔格式不變（`servers`、`defaultServer`、`defaultChannelId`、`deviceRole`），既有對講機設定檔不用改。
- 來源常數：`MumlaDatabase.SOURCE_MANUAL = 0`、`MumlaDatabase.SOURCE_PRESET = 1`。
- DB 升版：`PRE_SERVER_SOURCE_DB_VERSION = 8`、`CURRENT_DB_VERSION = 9`；遷移 `ALTER TABLE server ADD COLUMN source INTEGER NOT NULL DEFAULT 1`（既有伺服器全部成為「預設」）；新建表的 `source` 欄位同樣 `INTEGER NOT NULL DEFAULT 1`。
- 預設清單唯讀：不能新增、編輯、刪除、分享；只能點擊連線。收藏保留現有全部操作。
- 不刪除、不覆寫任何 `source = 0` 的伺服器；`defaultServer` 只在預設清單中解析。
- 不再匯出範本檔：找不到設定檔時不寫任何檔案、不改資料庫。
- 字串同時加英文 `res/values/strings.xml` 與繁中 `res/values-zh-rTW/strings.xml`。
- 單元測試：`gradlew.bat :app:testFossDebugUnitTest --tests se.lublin.mumla.util.ServerConfigFileManagerTest`（Git Bash 用 `./gradlew`）；建置：`./gradlew :app:assembleFossDebug`。
- Commit 格式 `feat(app): …`／`fix(app): …`，結尾 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`；不 commit `.superpowers/`。

## Review Focus

1. 手動收藏和預設伺服器位址、連接埠、帳號完全相同：兩筆各自存在，同步不合併、不刪手動那筆。→ Task 1 `presetSyncLeavesIdenticalManualServerAlone`
2. 設定檔 `servers` 全部拿掉某一筆：只刪那筆預設，該伺服器的頻道釘選／token 隨之清掉（沿用 `removeServer`），手動不受影響。→ Task 1 `presetSyncRemovesDroppedPresetOnly`
3. `defaultServer` 名稱剛好等於某個手動收藏的名稱：不能選中手動那筆。→ Task 1 `defaultServerResolvesAmongPresetsOnly`
4. 設定檔不存在或 `servers` 為空：資料庫與檔案系統都不變（不匯出範本、不清空預設）。→ Task 1 `presetPlanIgnoresManualServers` 加上 review 確認 `exportCurrentDatabaseAsTemplate` 已刪除、`NO_FILE` 分支不寫檔
5. 升級前上次連線的伺服器（`lastServer` id）在遷移後仍可自動連線：遷移只加欄位、不改 id。→ Task 2 裝機驗證步驟

---

### Task 1: 資料來源欄位與只同步預設

**Files:**
- Modify: `app/src/main/java/se/lublin/mumla/db/MumlaDatabase.java`
- Modify: `app/src/main/java/se/lublin/mumla/db/MumlaSQLiteDatabase.java`（server 表 SQL、版本常數、`onUpgrade`、`getServers`／`addServer`）
- Modify: `app/src/main/java/se/lublin/mumla/util/ServerConfigFileManager.java`
- Modify: `app/src/main/java/se/lublin/mumla/app/MumlaActivity.java`（`syncFromConfigFile` 呼叫點改用報告的 `configChanged()`）
- Test: `app/src/test/java/se/lublin/mumla/util/ServerConfigFileManagerTest.java`（`InMemoryDatabase` 記錄來源）

**Interfaces:**
- Produces（Task 2 使用）：
  - `MumlaDatabase`：`int SOURCE_MANUAL = 0; int SOURCE_PRESET = 1;`、`List<Server> getServers(int source)`、`void addServer(Server server, int source)`。`getServers()` 回全部；`addServer(Server)` 等於 `addServer(server, SOURCE_MANUAL)`；`updateServer` 不動 `source`。
  - `ServerConfigFileManager.SyncReport`（`public record SyncReport(Status status, int inserted, int updated, int deleted, boolean configChanged)`，`enum Status { OK, NO_FILE, ERROR }`）。
  - `public static SyncReport syncFromConfigFile(Context, MumlaDatabase, Settings)`（原本回 boolean，改回報告）。
  - `public static ServerSyncPlan computePresetSyncPlan(MumlaDatabase db, List<Server> desired)` = `computeSyncPlan(db.getServers(SOURCE_PRESET), desired)`。
  - `@Nullable public static Server resolveDefaultServer(List<Server> presets, String defaultServerKey)`：key 空白或沒對到時回第一筆，清單空回 null；比對 name 或 host（忽略大小寫，沿用現有規則）。
  - `applySyncPlan` 新增的伺服器以 `SOURCE_PRESET` 寫入。

- [ ] **Step 1: Write the failing tests**（在 `ServerConfigFileManagerTest`；`InMemoryDatabase` 加 `Map<Long,Integer> sources`，實作兩個新介面方法，`addServer(Server)` 記 `SOURCE_MANUAL`）

```java
@Test public void presetSyncRemovesDroppedPresetOnly()      // 預設 A、B + 手動 M；desired = [A] → 剩 A(預設)、M(手動)；B 被刪
@Test public void presetSyncInsertsNewServersAsPresets()    // desired 新增 C → getServers(SOURCE_PRESET) 含 C，getServers(SOURCE_MANUAL) 不含
@Test public void presetSyncLeavesIdenticalManualServerAlone() // 手動 M(host h,port 64738,user u)；desired 同 h/64738/u → 多一筆預設，M 仍在且 id 不變
@Test public void defaultServerResolvesAmongPresetsOnly()   // presets=[P1 "home",P2 "japan"]；key "japan" → P2；key 為手動伺服器名稱 → P1；presets 空 → null
@Test public void presetPlanIgnoresManualServers()          // db 只有手動 M1、M2；computePresetSyncPlan(db, [A]) → toInsert=[A]、toDelete 空、toUpdate 空
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :app:testFossDebugUnitTest --tests se.lublin.mumla.util.ServerConfigFileManagerTest`
Expected: 編譯失敗（`getServers(int)`、`computePresetSyncPlan`、`resolveDefaultServer` 不存在）

- [ ] **Step 3: Implement**
  - DB：常數、建表 SQL 加 `source`、`onUpgrade` 加 `if (oldVersion <= PRE_SERVER_SOURCE_DB_VERSION)` 的 ALTER、`getServers(int)` 以 `source=?` 查詢、`addServer(Server,int)` 寫入 `source`。
  - `ServerConfigFileManager`：`syncFromConfigFile` 用 `computePresetSyncPlan`；`defaultServer` 與 `defaultChannelId` 種子都只用 `getServers(SOURCE_PRESET)`；找不到檔案回 `NO_FILE`；例外回 `ERROR`；刪除 `exportCurrentDatabaseAsTemplate` 與其呼叫。
  - `MumlaActivity`：`boolean changed = ServerConfigFileManager.syncFromConfigFile(...).configChanged();`

- [ ] **Step 4: Run tests to verify they pass**

Run: 同 Step 2。Expected: 全部 PASS（含既有測試）。

- [ ] **Step 5: Commit** `feat(app): config file syncs only preset servers; manual ones are never touched`

---

### Task 2: 「預設」清單、唯讀模式、重新讀取設定檔

**Files:**
- Modify: `app/src/main/java/se/lublin/mumla/app/DrawerAdapter.java`（新增 `ITEM_PRESETS = 7`，排在 `ITEM_FAVOURITES` 之前）
- Modify: `app/src/main/java/se/lublin/mumla/app/MumlaActivity.java`（`loadDrawerFragment` 新 case；所有預設落點 `ITEM_FAVOURITES` 改 `ITEM_PRESETS`，含 `onNewIntent` 的預設值；`instanceof FavouriteServerListFragment` 的刷新維持）
- Modify: `app/src/main/java/se/lublin/mumla/servers/FavouriteServerListFragment.java`（`ARG_SOURCE` 參數）
- Modify: `app/src/main/java/se/lublin/mumla/servers/FavouriteServerAdapter.java`／`ServerAdapter.java`（唯讀時隱藏「更多」按鈕）
- Modify: `app/src/main/java/se/lublin/mumla/preference/GeneralSettingsFragment.java`、`app/src/main/res/xml/settings_general.xml`
- Modify: `app/src/main/res/values/strings.xml`、`app/src/main/res/values-zh-rTW/strings.xml`

**Interfaces:**
- Consumes：Task 1 的 `MumlaDatabase.getServers(int)`、`SOURCE_*`、`ServerConfigFileManager.syncFromConfigFile` → `SyncReport`。
- Produces：`FavouriteServerListFragment.ARG_SOURCE = "source"`（int，預設 `SOURCE_MANUAL`）。

- [ ] **Step 1: 清單模式**：`FavouriteServerListFragment` 讀 `ARG_SOURCE`；`updateServers()`／`getServers()` 用 `db.getServers(source)`；預設模式 `setHasOptionsMenu(false)`（不顯示新增／快速連線）、adapter 不顯示「更多」選單、空白提示用 `no_preset_servers`。`MumlaActivity.loadDrawerFragment`：`ITEM_PRESETS` → 同一個 fragment class，`args.putInt(ARG_SOURCE, SOURCE_PRESET)`；`ITEM_FAVOURITES` → `SOURCE_MANUAL`。

- [ ] **Step 2: 選單與落點**：`DrawerAdapter` 在「伺服器」標題下先加 `ITEM_PRESETS`（字串 `drawer_presets`，圖示沿用既有 drawable），再 `ITEM_FAVOURITES`；`MumlaActivity` 原本落到 `ITEM_FAVOURITES` 的六處預設落點改 `ITEM_PRESETS`。

- [ ] **Step 3: 重新讀取設定檔**：`settings_general.xml` 在 `action_check_update_now` 後加 `<Preference android:key="action_reload_server_config" android:title="@string/pref_reload_server_config" android:summary="@string/pref_reload_server_config_sum" app:iconSpaceReserved="false" />`；`GeneralSettingsFragment` 點擊時在 `UiBackgroundExecutor` 跑 `syncFromConfigFile(appContext, MumlaSQLiteDatabase.getInstance(ctx), new Settings… 沿用本檔取得 Settings 的方式)`，主執行緒 Toast：OK → `reload_server_config_result`（新增 %1$d、更新 %2$d、移除 %3$d）、NO_FILE → `reload_server_config_no_file`、ERROR → `reload_server_config_error`。

字串（en / zh-TW）：
- `drawer_presets`：Presets ／ 預設
- `no_preset_servers`：No preset servers (they come from mumla_config.json). Servers you add yourself are under Favorites. ／ 沒有預設伺服器（由 mumla_config.json 派發）。手動新增的在「收藏」。
- `pref_reload_server_config`：Reload config file ／ 重新讀取設定檔
- `pref_reload_server_config_sum`：Update preset servers from mumla_config.json ／ 從 mumla_config.json 更新預設伺服器
- `reload_server_config_result`：Preset servers: %1$d added, %2$d updated, %3$d removed ／ 預設伺服器：新增 %1$d、更新 %2$d、移除 %3$d
- `reload_server_config_no_file`：mumla_config.json not found ／ 找不到 mumla_config.json
- `reload_server_config_error`：Could not read mumla_config.json ／ mumla_config.json 讀取失敗

- [ ] **Step 4: Build**

Run: `./gradlew :app:assembleFossDebug` 與 Task 1 的測試指令。Expected: BUILD SUCCESSFUL、測試全過。

- [ ] **Step 5: Commit** `feat(app): Presets and Favorites server lists, presets read-only, reload config from settings`

- [ ] **Step 6（controller，合併後走 OTA 實測）**：合併到 master → CI 建 APK 並推到測試伺服器 → WIFI 機器（`192.168.31.239:5555`）在設定按「檢查更新」下載安裝（OTA 路徑本身也是這次要測的；不行再退回 adb 覆蓋安裝）。裝好後：確認升級後「預設」列出原本的伺服器、自動連回同一台（Review Focus 5）、「收藏」為空；在收藏新增一台後重開 App 仍在；設定按「重新讀取設定檔」出現結果 Toast。不印出設定檔內容。
