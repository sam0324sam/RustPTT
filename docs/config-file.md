# 統一設定檔 `mumla_config.json`

把同一份檔案放到每台裝置，App 就會加入檔案裡的伺服器，並自動連到預設的那台。範例：[mumla_config.example.json](mumla_config.example.json)。

**這個 repo 是公開的，不要把真正的位址或密碼 commit 進來。** 設定檔放在 `/sdcard` 時，其他有儲存權限的 App 也讀得到。

## 放在哪裡

App 依序找下列位置，只用第一個讀得到的檔案，不會合併：

| 順序 | 位置 | 需要儲存權限 |
|---|---|---|
| 1 | `/sdcard/mumla_config.json` | 要 |
| 2 | `/sdcard/Download/mumla_config.json` | 要 |
| 3 | `/sdcard/Android/data/se.lublin.mumla/files/mumla_config.json` | 不用 |

App 不會主動要求儲存權限。沒授權時請用第 3 個位置；資料夾在 App 開過一次後才會建立，解除安裝時會一起刪除。Android 11 以上的手機請直接用第 3 個。

App 每次啟動都會讀檔。放好後也可以按「設定 → 重新讀取設定檔」立即套用；讀不到時會分別顯示「沒有權限」或「找不到檔案」。

## 欄位

| 欄位 | 說明 |
|---|---|
| `servers` | 伺服器清單，至少一筆 |
| `servers[].host` | 必填，位址或網域 |
| `servers[].name` | 顯示名稱，不寫就用 `host` |
| `servers[].port` | 不寫就用 64738 |
| `servers[].username` | 不寫、空白或 `Mumla_User` 都當沒填：先用 App 設定裡的「預設使用者名稱」，也沒有就用 `User`。同名由伺服器加編號 |
| `servers[].password` | 伺服器密碼。不寫或空白時保留裝置已存的密碼 |
| `defaultServer` | 預設連哪一台，填檔案內伺服器的 `name` 或 `host`；不寫就用第一筆 |
| `defaultChannelId` | 選填。還沒記住頻道的裝置先進這個頻道 |
| `deviceRole` | 選填，`radio` 或 `phone`；不寫就依機型判斷 |

## 同步規則

* 同一個位址與埠視為同一台：更新原本那筆，不會新增重複項目。
* 新加入的伺服器沒寫密碼時，會沿用裝置上同位址、同埠伺服器的密碼。管理員（`SuperUser`）的密碼不會被拿來用，管理員那筆也不會被改。
* **不會刪除任何伺服器。** 從檔案拿掉的伺服器仍留在裝置上，不要的請在 App 內刪除。
* 手動加在「收藏」的伺服器不會被改動。
* 檔案內容改變時，預設那台會成為自動連線的伺服器。之後使用者自己換到別台，下次啟動不會被改回。
* 檔案有寫密碼時以檔案為準，在 App 內改的密碼會在下次啟動時被蓋回。
