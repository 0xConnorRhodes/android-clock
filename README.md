# Clock

A clock app for Android: alarms, timers, a stopwatch, and a world
clock, in Material Design 3. Kotlin and Jetpack Compose on Room.

It began as a fork of Clock You and adds features the upstream app
does not have: speaker-only ringing, sync of timers and alarms across
devices through a sync API of your own, remote commands, and optional
telemetry. See the inspired-by note at the bottom of this file and the
licence.

## Functions

- **Alarms**: one-shot and repeating alarms with a pre-alarm lead
  notification, per-alarm ringtime window, snooze, and volume-button
  behavior options. Alarms re-anchor on the pending occurrence, and
  the schedule survives reboots and app updates.
- **Timers**: multiple parallel timers with presets, pause and resume,
  vibration toggle per timer, and a "missed timer" notification if a
  timer expires while the process is dead. Timers are app-local: they
  are created, counted down, and rung entirely on the device.
- **Stopwatch**: lap times, a tap-anywhere ring start/pause surface
  with an interior glow that blooms from the tap point, and a large
  chronometer on the notification shade card.
- **World clock**: multiple time zones with sort order.
- **Speaker-only ringing**: alarms, timers, and ringtone previews are
  forced to the phone's built-in speaker with `MediaPlayer
  setPreferredDevice`, so a connected Bluetooth headset never captures
  the ring.
- **Sync (optional)**: alarms, stopwatches, presets, world clocks, and
  alarm occurrences sync through a sync API you configure, local-first
  (offline state is the truth and catches up when online;
  last-writer-wins with tombstones, one round trip per sync through
  WorkManager). Off until you configure it.
- **Remote commands (optional)**: an exported broadcast receiver
  applies timer, alarm, stopwatch, and sync commands fired by another
  app (create, pause, resume, cancel, lap, and more). The receiver is
  guarded by a signature-level permission, so only apps signed with
  the same key can deliver a command.
- **Telemetry (optional, off by default)**: app events are queued
  locally and posted in batches to a CouchDB database you configure.
  Nothing is sent until the credentials are entered.

## Server settings

Everything the app talks to is user-entered on device (Settings) and
nothing is baked into the build:

- **Sync server**: base URL and API token, entered in the Settings
  Sync entry. The token is stored Keystore-encrypted on the device;
  the URL is a plain preference. Sync runs once both are set and stays
  off until then.
- **Telemetry (CouchDB)**: server URL, database name, username, and
  password, entered in the Settings Telemetry entry. The password is
  stored Keystore-encrypted at rest. Telemetry runs once every field
  is set and stays off until then.
- **Remote commands**: no configuration; the receiver is protected by
  the signature-level permission.

Settings persist across app updates (same applicationId and signing
key).

## Build

Needs JDK 21 and an Android SDK (platforms 35 to 37, build-tools
35.0.0/36.0.0; AGP 9.x, Gradle wrapper 9.6.1). With Nix, `nix-shell`
in this repo provides the pinned JDK and SDK; otherwise point
`ANDROID_HOME` at your SDK and use your own JDK 21.

```
./gradlew :app:assembleDebug          # debug build (applicationId com.bnyro.clock.debug)
./gradlew :app:assembleRelease        # release build, debug-signed (applicationId com.bnyro.clock)
./gradlew :app:testDebugUnitTest      # JVM unit tests (Robolectric where framework bits are needed)
```

The version lives in a gitignored `version.properties`
(`versionCode=N` / `versionName=N`) read at configure time; fresh
checkouts default to version 1. The e2e scenarios under
`scripts/android-e2e/` drive the built APK on an emulator or device;
their credentials come from the environment, never from the repo.

## Licence

GPL-3.0. See [LICENSE](LICENSE).

## Inspired by

This project began as a fork of
[Clock You](https://github.com/you-apps/ClockYou) and keeps its
GPL-3.0 licence; the upstream project is well worth a look.

## Settings import over ADB

The same settings bundle the in-app import takes (Settings > Import
settings) can be applied over adb, so a script or agent can bootstrap a
fresh install without touching the screen. Two surfaces, both explicit
component only (no intent filters):

```sh
# silent path (needs the one-time grant; result bundle + logcat):
adb shell content call --uri content://.adbimport \
    --method import --arg "$(cat settings-blob.json)"

# or the approval screen (field names only, one Import tap):
adb shell am start -n /.AdbImportActivity \
    --es content "$(cat settings-blob.json)"

adb logcat -d -s AdbSettingsImport
```

(The blob is passed as one device-side command with the JSON in single
quotes; `--es path /path/on/device` also works when the file is
somewhere the app can read — its own dirs only, on modern Android.)

How it stays safe:

- Only the adb shell (or root) can reach the silent path: a provider
  call carries the sender's Binder uid, and the provider refuses every
  other caller outright, so no other app on the device can trigger an
  import, silently or with a tap.
- The silent path additionally needs the one-time grant: "Allow future
  ADB imports without asking" on the approval screen (or Allow/Revoke
  in the import section), flipped in person once. Without it the
  provider refuses with `reason=needs_grant`, and the screen always
  shows the field-names-only summary and the same one approval tap as
  the in-app import — an activity cannot verify who started it, so
  the tap is the gate there.
- Values never reach the screen or the log: summaries name fields,
  results name sections plus the raw probe outcome (OK (HTTP 200) or
  the same error the section's own Test connection button shows).
  A malformed file's error is shown raw on screen; the logcat line
  carries the reason only.
- After applying, the filled sections are probed exactly like the
  in-app import and the raw outcomes are shown; the content call
  returns `result=applied|rejected`, `reason=…`, `fields=…` (sorted),
  and `test.<section>=ok|fail`, and logcat carries `RESULT APPLIED
  fields=…`, `TEST <section> ok|fail`, and `RESULT REJECTED reason=…`
  under the `AdbSettingsImport` tag for scripts to read.

Threat model, plainly: ADB access on an unlocked, authorized device is
already game over for anything on it, so the gate is not against adb
itself — it is against every other app on the device (which can never
reach this surface) and against a rogue adb host applying settings
silently (which needs the one-time grant, granted on the screen, in
person). Rotate a token, revoke the grant, and a stale host is back to
needing the tap.

