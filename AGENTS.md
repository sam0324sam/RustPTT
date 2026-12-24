# Mumla Walkie-Talkie Mobile Debug & Deploy Guide (for AI Agents)

This repository is a customized Android **Mumla** (`se.lublin.mumla`) client used on an Android PoC walkie-talkie.
When the user runs an AI agent (such as Antigravity CLI `agy`) from **Android Termux** on their phone while outside, follow this end-to-end workflow automatically without asking the user to manually read logs or build APKs.

## Environment Assumptions
- Running in **Termux** on the user's Android phone.
- Do **NOT** run `./gradlew` locally inside Termux (too slow / NDK unsupported on Termux). Always use **GitHub Actions** for cloud builds.
- The walkie-talkie is connected via **ADB** (either USB OTG or wireless `adb connect <ip>:5555`).
- Default package name: `se.lublin.mumla` (the radios run the `fossRelease` build).

## End-to-End Bugfix Workflow

### 1. Check ADB Connection & Pull Logs
1. Check connected devices:
   ```bash
   adb devices
   ```
   If no device is listed, ask the user to connect the Type-C cable (or enable wireless ADB `adb tcpip 5555` via Bugjaeger and share the walkie-talkie IP).
2. Capture recent logs and crashes for Mumla without asking the user to inspect them:
   ```bash
   # Recent crash buffer
   adb logcat -b crash -d -t 200
   # Mumla-filtered recent logcat
   adb logcat -d -t 500 | grep -iE "mumla|humla|se\.lublin|AndroidRuntime|FATAL|ptt|gps|audio"
   ```
   If the user needs to reproduce the bug live, clear the buffer (`adb logcat -c`), ask them to trigger the bug once, then dump with `adb logcat -d`.
3. **Remote logs over the Mumble connection (no ADB needed)**: Crash logs upload automatically once the device is connected. The server can ask a device for its log with `request-log` (admin command on RustPTT-Server), and users can send one manually from Settings. Uploaded logs are stored and viewed on the server, see the RustPTT-Server docs.
   - OTA updates also run over the Mumble connection: join a channel, then use "Check for Update Now" in Settings.

### 2. Fix Code & Push to Trigger Cloud Build
1. Inspect the relevant source files in `client/app/src/main/...`, apply a minimal, clean fix.
2. Commit and push to `master`:
   ```bash
   git add -A
   git commit -m "fix: <concise summary>"
   git push origin master
   ```

### 3. Wait for GitHub Actions Cloud Build & Download APK
The workflow `.github/workflows/build-apk.yml` automatically builds `:app:assembleFossRelease` and `:app:assembleFossDebug` (Gradle project root: `client/`) on every push to `master` and publishes:
- Artifact `rustptt-release-apk`: the release build. This is what OTA sends to the radios.
- Artifact `mumla-debug-apk`: the debug build of the same commit, for troubleshooting only (see step 5)
- Rolling pre-release tag: `dev-latest` (asset: `RustPTT-latest.apk`, release build)
- Versioned release tags (`v*`): `RustPTT-<tag>.apk` (Release build, no `-debug` suffix) with changelog notes

Wait for the latest run to finish and download the APK:
```bash
# Find and watch the latest workflow run
RUN_ID=$(gh run list --workflow=build-apk.yml --branch=master --limit=1 --json databaseId --jq '.[0].databaseId')
gh run watch "$RUN_ID" --exit-status

# Download the built APK
rm -rf /tmp/mumla-apk && mkdir -p /tmp/mumla-apk
gh run download "$RUN_ID" --name rustptt-release-apk --dir /tmp/mumla-apk
```
*(Fallback: `gh release download dev-latest -p "RustPTT-latest.apk" -D /tmp/mumla-apk --clobber`)*

Staging vs production OTA: every push to `master` pushes the APK only to the staging servers (`OTA_TARGETS` secret). Production targets live in the separate `OTA_PROD_TARGETS` secret and are only reached by the manual `.github/workflows/promote-ota.yml` ("Promote OTA to production", `workflow_dispatch`). Leave `run_id` empty to promote the latest successful master build, or pass a specific build-apk run id (must be a successful `push` run on `master`). Artifacts expire after 30 days; rebuild for older versions. Non-PR builds fail without `DEBUG_KEYSTORE_BASE64`.

Server version (separate from the APK): the owner updates it on the NAS with `docker compose run --rm rustptt-guard upgrade <site> [version]`, and undoes it with `rollback <site>`. It needs a published `server-v*` release. Agents never run it: hand the owner the command. If the new server needs a newer App, update the radios first. Details: `server/rustptt-server/deploy/guard/README.md` (4.5).

### 4. Install onto the Walkie-Talkie & Verify
1. Install over the existing app (preserving user data and server config):
   ```bash
   APK=$(ls /tmp/mumla-apk/*.apk | head -n 1)
   adb install -r "$APK"
   ```
   - If `adb install -r` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, it means the existing app on the walkie-talkie was signed with a different keystore. Warn the user before uninstalling (`adb uninstall se.lublin.mumla`), because uninstalling removes saved servers/certificates.
2. Relaunch Mumla and check for immediate crashes:
   ```bash
   adb logcat -c
   adb shell monkey -p se.lublin.mumla -c android.intent.category.LAUNCHER 1
   sleep 3
   adb logcat -b crash -d
   ```
3. Report the fix summary and verification result concisely in Traditional Chinese (繁體中文).

### 5. Reading the App's Private Files (debug build only)
`adb shell run-as se.lublin.mumla ...` is refused on the release build. When a device test has to read, back up or restore private files (`shared_prefs`, databases, `keepalive.log`), put the debug build on first:
1. Install the debug APK of the **same CI run** over the release: artifact `mumla-debug-apk`, then `adb install -r <debug apk>`. Both builds share the signing key and versionCode, so app data and granted permissions (`READ_LOGS`, `WRITE_SECURE_SETTINGS`) stay. Do not uninstall. Do not use an older debug APK: Android refuses a downgrade over a non-debuggable app.
2. Run the test. The version shown in the App ends in `-debug`.
3. Install the release APK of that run again with `adb install -r`, and check that `adb shell dumpsys package se.lublin.mumla | grep -E "versionName|flags="` shows neither `-debug` nor `DEBUGGABLE`. OTA does not do this for you: it only offers a higher versionCode.

Measure start-up time and battery on the release build; the debug build is slower.

## Hardware & UI Gotchas (Anysecu G393 / msm8909go)
- **Display override quirk**: Physical panel is `128x160`, but firmware overrides it to `200x240 @ 80dpi` (`smallestScreenWidthDp` reports `400dp`). Never use `sw300dp` resource qualifiers to detect this screen; always use `DisplayClarityHelper` (`densityDpi <= 120 || shortSidePx <= 240`), and never hardcode large raw pixel heights (e.g., `150px` PTT button fills 75% of the screen).
- **Adreno 304 GPU corruption**: On overridden low-res displays, HWUI OpenGL rendering of `RecyclerView` / transparent containers causes stride misalignment & snow corruption. Every user-facing `Activity` should call `DisplayClarityHelper.applySafeRendering(this)` (forces Skia `LAYER_TYPE_SOFTWARE` on low-res hardware only) and set an opaque `?android:attr/colorBackground`.
- **Locale sync**: `client/app/build.gradle` restricts `resourceConfigurations` to `['zh-rTW', 'en']`. Keep `language_notranslate.xml` and `local_config.xml` aligned with packed locales.
- **3-Screen UI Verification SOP**: After any UI/theme change, capture and inspect all three screens via `adb screencap` before shipping: **Favourites list**, **In-room channel list**, and **Settings**.
