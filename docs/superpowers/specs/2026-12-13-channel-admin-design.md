# 頻道管理（多頻道分流、管理員移人、記住最後頻道）設計

## 目的
伺服器目前只有 ROOT 一個頻道，人多時無法分流。需要：
1. 可以有多個頻道讓人切換。
2. 管理員（用手機 APK、以 `SuperUser` 帳號登入）可以把使用者移到其他頻道。
3. 客戶端記住最後所在頻道，開機/重連後自動回到該頻道。

## 目標 / 非目標
- 目標：管理功能全部在手機 APK 上完成，不需要電腦。
- 非目標：不做 ACL/群組管理介面、不做獨立管理頁、不改伺服器端（Murmur）設定。
- 反目標：一般對講機使用者不能看到或誤觸任何管理選項。

## 做法比較（已選 A）
- **A. 管理功能加在現有長按選單（採用）**：改動最小，沿用頻道列表，之後加頻道也能在手機上做。
- B. 獨立「管理」頁：批次調人方便，但等於重做一份頻道列表，工作量約兩倍。
- C. 只做移人，頻道在伺服器端預先建好：之後加頻道需要電腦，不符合「管理員只用手機」。

## 設計
**權限把關**：所有管理選項依伺服器回報的 Mumble 權限顯示（`se.lublin.humla.net.Permissions`），沿用 `PermissionsPopupMenu` 的權限查詢機制。一般帳號沒有這些權限，所以選項不會出現。管理員在伺服器編輯頁填寫帳號 `SuperUser` 和 SuperUser 密碼登入（既有欄位）。

**移動使用者**（`UserMenu` / `context_user.xml`）
- 長按使用者 →「移動到頻道…」，僅在有 `Move` 權限且對象不是自己時顯示。
- 跳出頻道清單對話框（樹狀縮排、排除對象目前所在頻道），點選後呼叫 `moveUserToChannel(session, channelId)`。
- 被移動的人裝置端會透過 `onUserStateUpdated` 記住新頻道，下次開機回到該頻道（保留現有行為）。

**新增 / 刪除頻道**（`ChannelMenu` / `context_channel.xml`）
- 「新增子頻道」：該頻道有 `MakeChannel` 權限時顯示；輸入名稱後呼叫 `createChannel(parent, name, "", 0, false)`，建立永久頻道。
- 「刪除頻道」：該頻道有 `Write` 權限且不是 ROOT 時顯示；先跳確認框（顯示頻道名稱與目前人數），確認後呼叫 `removeChannel(id)`。頻道內的人由伺服器移到上層頻道。

**記住最後頻道（修漏洞）**
- 現況：只記住 ID > 0 的頻道，切回 ROOT 不會被記住，下次開機又跳回舊的子頻道。
- 修正：Humla `HumlaService.saveLastChannel` / `moveUserToChannel` 和 Mumla `MumlaService.onUserStateUpdated` 改成 ID ≥ 0 都記，`-1` 仍代表「沒有記錄」。如果記住的頻道已被刪除，伺服器會拒絕加入，使用者留在預設頻道，不另外處理。
- 這部分要改 `libraries/humla` submodule（sam0324sam/humla），需要在 humla repo commit 後再更新 submodule 指標。

**文字**：新字串同時加 `zh-rTW` 和 `en`。

## 留給實作者決定
- 對話框在 200×240 小螢幕上的排版細節（管理員主要用手機，對講機一般不會出現這些選項）。
- 測試方式：以可抽出的純邏輯（例如頻道清單的扁平化與排除）寫單元測試，其餘在裝置上用 SuperUser 實測。
