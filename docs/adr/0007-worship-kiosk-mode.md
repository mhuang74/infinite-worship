# Kiosk Mode: Android screen pinning with PIN exit

Kiosk Mode on Android is a kiosk surface for placing a tablet in a public place so the rendered characters can be viewed without leaving the app: leaving it requires the Kiosk PIN or the build-time admin recovery code, and the app stays in Kiosk Mode across process death and relaunch. Containment uses **Android screen pinning** (`Activity.startLockTask()` without Device Owner provisioning): the system shows a one-time pinning confirmation, and the user can unpin with the system gesture, which is acceptable for this use case. A one-time in-app warning per install explains the pinning fallback. No auto-start at boot.

The exit credential is a 4–6 digit numeric PIN stored only as a salted PBKDF2-HMAC-SHA256 hash. First Kiosk entry creates it (enter + confirm); Settings changes it after verifying the current PIN. A build-time admin recovery code (`-Piw.adminCode`, default `24681357`) in the exit dialog exits Kiosk Mode and clears the stored PIN. Kiosk Mode is never entered automatically on a normal launch; it resumes only when the persisted kiosk-active flag and a stored PIN are both present.

## Considered Options

- **Device Owner Lock Task Mode**: rejected — requires a factory-reset device with no accounts during `dpm set-device-owner`; not acceptable for this tablet. Screen pinning covers public-place display.
- **Auto-start Kiosk Mode on boot**: rejected — boot entry would lock a device that is just being rebooted for other uses; persistence across manual relaunch covers the requirement.
- **PIN attempt lockout**: rejected — no attempt lockout by decision; the PIN is local device access, backed by the admin recovery code.
- **Enforcing kiosk in the web app**: rejected — browsers cannot block OS-level app switching, notifications, or system navigation; the kiosk guarantee exists only in the Android app.

## Consequences

- No Device Owner receiver or admin policy XML; `KioskMode` only calls `startLockTask()`/`stopLockTask()`.
- `MainActivity` re-asserts lock task on `onStart`/`onResume` while Kiosk Mode is active.
- Kiosk Mode wording on the main screen is brand-only (`INFINITE WORSHIP`); Fourier/Epicycle technical labels remain confined to Control Surface and Settings.
