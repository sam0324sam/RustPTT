# Idle pocket lock (radio) and no lock-screen PTT (phone)

Short design, agreed in chat on 2026-12-20.

## Why
- A radio left in a channel can get its front keys pressed by accident (pocket, strap). The pocket
  lock already exists (long-press F4; unlock with 5 quick DPAD-down), but only by hand.
- On the phone the app showed over the lock screen and turned the screen on, so PTT worked on a
  locked phone and it was unclear whether the phone was locked. The user does not want that.

## Decisions
- Radio only (DeviceRole RADIO): in a channel, no key press for N minutes -> pocket lock, with the
  existing lock tone. Setting `idle_pocket_lock_minutes`: off / 1 / 3 / 5 / 10, default **3** (user).
- Activity = any key or touch in the app, PTT down/up, joining a channel, returning to the app
  (incl. unlocking). Other people talking does not count (my call, not objected to).
- The handler clock stops in deep sleep, so a SCREEN_ON broadcast re-checks against
  elapsedRealtime and locks at once when the idle time has already passed.
- Show-when-locked / turn-screen-on removed from MumlaActivity for every device (user: "直接拔掉";
  the radios have no keyguard: `mKeyguardShowing=false`, lockscreen disabled). PocketLockActivity
  keeps its own flags.

## Approaches considered
- AlarmManager wake-up for the idle timer: exact even in sleep, but wakes the CPU for nothing; the
  screen-on check gives the same result when it matters. Not used.
