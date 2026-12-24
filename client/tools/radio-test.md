# 對講機上機測試

把插在電腦上的對講機切到這台電腦的測試伺服器，測完切回來。**發話、被踢、密碼錯的測試一律在測試伺服器做，不要對正式伺服器做。**

- `install-radio.sh`：安裝 App 並授權
- `radio-test.sh`：切過去、切回來、模擬按鍵
- `fake-radio.py`：假對講機，只連得到本機的伺服器

需要 `adb`、Python 3 和 Bash（Windows 用 Git Bash）。只在 G393 上用過。

## 準備

設定放在 repo 外的檔案，例如 `~/rustptt-test.env`，用之前 `source` 它。這個 repo 是公開的，真實的位址、密碼和序號不要寫進來。

```bash
export TEST_HOST=<這台電腦的區網 IP>
export TEST_PORT=<測試伺服器的埠>
export TEST_PASSWORD=<測試用密碼>
export RUSTPTT_DATA_DIR=<repo 外的空資料夾>
export FAKE_RADIO_VOICE=<Opus 封包檔，可省略，省略時送靜音>
export ADB_LIBUSB=1      # 兩台對講機的 USB 序號相同時要用，設好後先 adb kill-server
```

啟動測試伺服器（在 `server/rustptt-server/`，另開一個終端機）：

```bash
cargo build --release
MUMBLE_CONFIG_PORT=$TEST_PORT MUMBLE_CONFIG_SERVERPASSWORD=$TEST_PASSWORD \
  RUSTPTT_DENOISE_ENABLED=0 target/release/rustptt-server
```

接兩台以上時，用 `adb devices -l` 看 `usb:` 那一欄，在每個指令前加上 `ANDROID_SERIAL=usb:<埠>`。

## 一輪上機

以下在 `client/tools/` 執行。除錯版和正式版 APK 要來自**同一個 commit**。

1. **切過去**：`./radio-test.sh to-test <除錯版.apk>`
   App 要先連著原本的伺服器。這一步會備份設定、開 Wi-Fi、安裝除錯版，並以 `radio-test` 這個名字連上測試伺服器。
2. **測這一輪改到的東西**，用下面的指令。以前測過的不用重測。
3. **切回來**：`./radio-test.sh back <正式版.apk>`
   還原設定並比對，把 Wi-Fi 恢復成原本的開關狀態，安裝正式版，確認連回原伺服器，最後上鎖。
4. 停掉測試伺服器。

常用指令：

| 要做的事 | 指令 |
|---|---|
| 按住 PTT 3 秒 | `./radio-test.sh key ptt 3` |
| 上鎖 | `./radio-test.sh key vol-down 1.5` |
| 解鎖 | `./radio-test.sh key ok 0.06 5` |
| 別人講 6 秒，停 2 秒，再講 3 秒 | `python fake-radio.py talk:6 wait:2 talk:3` |
| 在旁邊聽 30 秒 | `python fake-radio.py wait:30` |
| 假對講機用錯密碼 | `python fake-radio.py --password wrong` |
| 把對講機踢下線 | `python fake-radio.py --as radio-test wait:5` |
| 讓對講機遇到密碼錯 | 用另一個 `MUMBLE_CONFIG_SERVERPASSWORD` 重開測試伺服器 |

## 出錯時

- 備份在 `~/.rustptt-radio-test/`（可用 `RADIO_TEST_DIR` 改，要放在 repo 外），裡面有密碼。`back` 全部成功才會刪掉它。
- `to-test` 說備份已存在：上一輪還沒切回來，先執行 `back`。
- `to-test` 停在「備份不完整」（沒有 `complete` 檔）：這時還沒改到設定。刪掉那台的備份資料夾，再重來。
- `back` 說要先裝除錯版：用 `install-radio.sh` 裝同一個 commit 的除錯版，再執行一次 `back`。
- **不要解除安裝 App**，設定和授權都會不見。
