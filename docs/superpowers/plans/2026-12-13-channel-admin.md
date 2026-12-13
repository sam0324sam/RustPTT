# Channel Admin Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Admins (SuperUser on the phone APK) can move users between channels and create/delete channels from long-press menus; every client remembers its last channel, ROOT included.

**Architecture:** Pure logic (permission gating, channel-tree flattening, name validation) lives in a new `ChannelAdmin` helper with JVM unit tests. `UserMenu` / `ChannelMenu` call it from `onMenuPrepare` and show `MaterialAlertDialogBuilder` dialogs. The ROOT fix is a one-condition change in Humla (`libraries/humla` submodule) plus `MumlaService`.

**Tech Stack:** Java, AndroidX PopupMenu, Material dialogs, JUnit 4, Humla.

**Spec:** `docs/superpowers/specs/2026-12-13-channel-admin-design.md`

## Global Constraints
- Admin items are visible only when the server-reported permission bit is set (`se.lublin.humla.net.Permissions`: `Move = 0x20`, `MakeChannel = 0x40`, `Write = 0x1`).
- New channels are permanent: `createChannel(parent, name, "", 0, false)`.
- ROOT (id 0) can never be deleted; "no saved channel" stays `-1`.
- Every new string goes in both `values/strings.xml` (en) and `values-zh-rTW/strings.xml`.
- Unit tests run with JDK 17: `JAVA_HOME=/c/Scoop/apps/temurin17-jdk/current ./gradlew :app:testFossDebugUnitTest --offline`.

## Review Focus
1. Permissions not loaded yet (`permissions == 0`) → no admin items shown; they appear after `onChannelPermissionsUpdated` re-runs `onMenuPrepare`.
2. Permission int carrying the `Cached` bit (0x8000000) → bit tests still use `(perms & X) != 0`, never equality.
3. Channel name that is blank or whitespace → create button does nothing harmful (rejected, no `createChannel` call).
4. Target user disconnects / channel is removed while the picker dialog is open → the move call is guarded against `IllegalStateException`/`HumlaDisconnectedException`, no crash.
5. Long-pressing yourself → no "Move to channel" item.

---

### Task 1: Remember ROOT as last channel (Humla + MumlaService)

**Files:**
- Modify: `libraries/humla/src/main/java/se/lublin/humla/HumlaService.java` (`moveUserToChannel`, `saveLastChannel`, `autoJoinLastChannel`)
- Modify: `app/src/main/java/se/lublin/mumla/service/MumlaService.java:277`

**Interfaces:**
- Produces: `saveLastChannel(int channelId)` stores any `channelId >= 0`; `autoJoinLastChannel()` joins when saved id `>= 0`.

- [ ] **Step 1:** In HumlaService change the three `> 0` guards (`moveUserToChannel`, `saveLastChannel`, `autoJoinLastChannel`) to `>= 0`. In MumlaService `onUserStateUpdated` change `getId() > 0` to `getId() >= 0`.
- [ ] **Step 2:** Compile: `./gradlew :app:compileFossDebugJavaWithJavac --offline` → BUILD SUCCESSFUL.
- [ ] **Step 3:** Commit in the submodule (`fix: remember ROOT channel as last channel`), push to `origin feature/anysecu-core-engine`, then in the parent commit both `MumlaService.java` and the bumped `libraries/humla` pointer (`fix(channel): remember ROOT as last channel`).

### Task 2: `ChannelAdmin` pure-logic helper

**Files:**
- Create: `app/src/main/java/se/lublin/mumla/channel/ChannelAdmin.java`
- Test: `app/src/test/java/se/lublin/mumla/channel/ChannelAdminTest.java`

**Interfaces:**
- Produces:
  - `static boolean canMoveUser(int perms, boolean isSelf)` — Move bit set and not self.
  - `static boolean canCreateChannel(int perms)` — MakeChannel bit.
  - `static boolean canDeleteChannel(int perms, int channelId)` — Write bit and `channelId != 0`.
  - `static String normalizeChannelName(String raw)` — trimmed name, or `null` if blank/null.
  - `static final class Node { final int id; final String name; final List<Node> children; Node(int id, String name, List<Node> children) }`
  - `static final class Entry { final int id; final String label; }` where `label` = two spaces per depth + name.
  - `static List<Entry> flatten(Node root, int excludeId)` — depth-first pre-order, children in given order, skips the node with `excludeId` (but still visits its children).

- [ ] **Step 1: Write failing tests**

```java
@Test public void moveRequiresMoveBitAndNotSelf() {
    assertTrue(ChannelAdmin.canMoveUser(Permissions.Move | Permissions.Cached, false));
    assertFalse(ChannelAdmin.canMoveUser(Permissions.Move, true));
    assertFalse(ChannelAdmin.canMoveUser(Permissions.Enter | Permissions.Speak, false));
    assertFalse(ChannelAdmin.canMoveUser(0, false));
}
@Test public void createRequiresMakeChannel() {
    assertTrue(ChannelAdmin.canCreateChannel(Permissions.MakeChannel));
    assertFalse(ChannelAdmin.canCreateChannel(Permissions.MakeTempChannel));
}
@Test public void deleteRequiresWriteAndNotRoot() {
    assertTrue(ChannelAdmin.canDeleteChannel(Permissions.Write, 3));
    assertFalse(ChannelAdmin.canDeleteChannel(Permissions.All, 0));
    assertFalse(ChannelAdmin.canDeleteChannel(Permissions.MakeChannel, 3));
}
@Test public void normalizeName() {
    assertEquals("A隊", ChannelAdmin.normalizeChannelName("  A隊 "));
    assertNull(ChannelAdmin.normalizeChannelName("   "));
    assertNull(ChannelAdmin.normalizeChannelName(null));
}
@Test public void flattenIndentsAndExcludes() {
    // Root(0) -> [A(1) -> [A1(3)], B(2)]
    List<ChannelAdmin.Entry> e = ChannelAdmin.flatten(tree, 1);
    // ids: [0, 3, 2]; labels: ["Root", "    A1", "  B"]
}
```

- [ ] **Step 2:** Run `./gradlew :app:testFossDebugUnitTest --offline --tests '*ChannelAdminTest'` → FAIL (class missing).
- [ ] **Step 3:** Implement `ChannelAdmin` per the Interfaces block.
- [ ] **Step 4:** Rerun → PASS.
- [ ] **Step 5:** Commit `feat(channel): add ChannelAdmin permission and tree helpers`.

### Task 3: "Move to channel…" in the user menu

**Files:**
- Modify: `app/src/main/res/menu/context_user.xml` (add `@+id/context_move_user`, title `@string/user_menu_move_to_channel`)
- Modify: `app/src/main/java/se/lublin/mumla/channel/UserMenu.java`
- Modify: `app/src/main/res/values/strings.xml`, `app/src/main/res/values-zh-rTW/strings.xml`

**Interfaces:**
- Consumes: `ChannelAdmin.canMoveUser`, `ChannelAdmin.flatten`, `Node`, `Entry`; `IHumlaSession.getRootChannel()`, `IChannel.getSubchannels()`, `moveUserToChannel(int session, int channel)`.

- [ ] **Step 1:** Strings: `user_menu_move_to_channel` = "Move to channel…" / "移動到頻道…"; `move_user_title` = "Move %1$s to" / "將 %1$s 移到".
- [ ] **Step 2:** In `onMenuPrepare` set `context_move_user` visible iff `ChannelAdmin.canMoveUser(permissions, self)`. Item hidden by default in XML (`android:visible="false"`).
- [ ] **Step 3:** On click: build a `Node` tree from `getRootChannel()` (recursive over `getSubchannels()`), `flatten(root, mUser.getChannel().getId())`, show `MaterialAlertDialogBuilder.setItems(labels)`; on pick call `HumlaSession().moveUserToChannel(mUser.getSession(), entry.id)` inside try/catch `HumlaDisconnectedException | IllegalStateException` (log, no crash). Bail out quietly if not connected.
- [ ] **Step 4:** Compile → BUILD SUCCESSFUL; run all unit tests → PASS.
- [ ] **Step 5:** Commit `feat(channel): let admins move users to another channel`.

### Task 4: "Add sub-channel" / "Delete channel" in the channel menu

**Files:**
- Modify: `app/src/main/res/menu/context_channel.xml` (add hidden `@+id/context_channel_add`, `@+id/context_channel_delete`)
- Modify: `app/src/main/java/se/lublin/mumla/channel/ChannelMenu.java`
- Modify: both `strings.xml`

**Interfaces:**
- Consumes: `ChannelAdmin.canCreateChannel`, `canDeleteChannel`, `normalizeChannelName`; `createChannel(int, String, String, int, boolean)`, `removeChannel(int)`, `IChannel.getUsers()`.

- [ ] **Step 1:** Strings: `channel_menu_add` "Add sub-channel" / "新增子頻道"; `channel_menu_delete` "Delete channel" / "刪除頻道"; `channel_add_hint` "Channel name" / "頻道名稱"; `channel_delete_confirm` "Delete \"%1$s\"? %2$d user(s) will be moved to the parent channel." / "確定刪除「%1$s」？裡面 %2$d 人會被移到上層頻道。". Reuse existing `ok`/`cancel` strings if present, else add `android.R.string.ok/cancel`.
- [ ] **Step 2:** `onMenuPrepare`: show add iff `canCreateChannel(permissions)`; delete iff `canDeleteChannel(permissions, mChannel.getId())`.
- [ ] **Step 3:** Add: dialog with single-line `EditText`; on OK `normalizeChannelName`, if null do nothing, else `createChannel(mChannel.getId(), name, "", 0, false)`. Delete: confirm dialog with name + `getUsers().size()`, on OK `removeChannel(mChannel.getId())`. Both guarded like Task 3.
- [ ] **Step 4:** Compile + unit tests → PASS.
- [ ] **Step 5:** Commit `feat(channel): let admins add and delete channels`.

### Task 5: Docs + device check

- [ ] **Step 1:** README: add a short "頻道管理" section — admin logs in with username `SuperUser` + SuperUser password; long-press user/channel for admin actions; last channel (ROOT included) is restored on reconnect.
- [ ] **Step 2:** `./gradlew :app:assembleFossDebug --offline` → BUILD SUCCESSFUL.
- [ ] **Step 3:** Commit `docs: channel admin usage`.
- [ ] **Step 4:** Review the whole branch via `/orchestration` (user request).
