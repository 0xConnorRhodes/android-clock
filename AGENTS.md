# clock

Public-only single repo (the public-only single-stage model: the
checkout IS the public repo, pushes are gated client-side by
`scripts/bin/run-checks` delegating to the estate's central gate).
Fork of Clock You pinned at upstream `c09e8d9`. Personal clock app
(alarms / timers / stopwatch / world clock). The upstream name
appears only in the README's inspired-by line; commit messages never
name it.

License: GPL v3, the same license as upstream Clock You. The LICENSE
file at the root is the upstream GPL v3 text verbatim; keep it and
the upstream copyright and license notices intact. Do not relicense
or dual-license.

## Estate context

Before starting work here, check the estate home repo
(`~/code/home`) for what it holds on this app: its learnings, the registry
entry, design notes. The registry entry for `android-clock`
records the split and the public switch in full. App learnings live
in the home repo at `apps/android/learnings/`; read them there and
record new learnings there, not in this repo.

## Fork divergences

All app audio - alarms, timers, and ringtone-picker previews - is forced to
the phone's built-in speaker, never routed to connected Bluetooth audio
devices. Central helper: `util/AudioDeviceHelper.kt`
(`MediaPlayer.setPreferredDevice` on `TYPE_BUILTIN_SPEAKER`).
Read the `force-speaker-bypass-bluetooth` learning in the home repo
before touching audio code.

### Sync + remote control (permanent divergence, no upstream rebase)

The app syncs ALARMS/STOPWATCHES/PRESETS/WORLD CLOCKS/OCCURRENCES with
the clock sync API (reads + /sync + ntfy actions only; the
mutation routes are archived). The server's base URL and the API
token are entered once in Settings (the token is stored
Keystore-encrypted); nothing is baked into the build, and sync stays
off until both are set. **Timers are app-local since v30
(2026-11-15)**: created, counted down and rung entirely in the app - no
timer docs on the sync plane, no server timer reads, no ntfy timer-done.
Remote commands (agents) are launcher broadcasts to
`remote/RemoteCommandReceiver` (an exported BroadcastReceiver; through
v32 the front door was a translucent activity) - wire contract:
the clock sync protocol doc in the API repo; design: the
local-timers and no-UI-delivery design notes.

- Offline-first: the UI only touches Room. Running timers, the stopwatch and
  timer presets live in Room; `TimerService` and `StopwatchService` project
  the tables, so a remote change behaves exactly like a local tap.
- Sync: `sync/` package (LWW by `updatedAt` + tombstones, one `/clock/sync`
  round trip via WorkManager; `SyncWorker.request` is wrapped in runCatching
  at the remote-command entry - WorkManager is uninitialized in some phone
  processes). The old UnifiedPush wake (ClockPushService) went with the
  API's trigger routes: server-side changes land on the next sync (app
  open, local change, ~15 min periodic).
- Recurrence is mirrored in Python on the server (`modules/clock_recurrence.py`)
  against shared golden vectors
  (`app/src/test/resources/recurrence-vectors.json`, checked by
  `RecurrenceVectorsTest` **and** the server pytest). Any recurrence change
  must keep both green.
- Alarm rings fan out to ntfy.sh (upcoming + priority-5 ring with
  Dismiss/Snooze buttons hitting HMAC-signed `/clock/act/<signed>` URLs -
  the kept server-side mutation surface). Timers ring app-local only; an
  expiry missed while the process was dead posts the local silent
  "missed timer" notification (no ntfy).
- One-shot alarms re-anchor on the pending occurrence
  (`AlarmHelper.getLiveRepetitionStart`): a one-shot created after its
  time had passed today used to arm on the spent run and self-disable
  silently. The re-anchor also handles "created while ringing" (snooze
  semantics; the alert stays up).
- The one-way sync plane: deletions propagate out (the server never
  writes back anything the phone deleted); the server's alarm docs are
  read-only inputs used to seed and re-anchor.

### Telemetry (divergence)

`telemetry/Telemetry.kt` batches events to the user-configured CouchDB
database (URL, database, username, password entered once in Settings;
password Keystore-encrypted). Off until configured; the e2e build tags
its device as `e2e-clock` and never syncs.

### Build-type layout (permanent divergence)

The debug build type carries a `.debug` applicationIdSuffix, so a
debug APK installs as a separate twin app. The release variant is
debug-signed (same machine keystore as every other app) and is what
ships: `bin/android-release` (in the estate home repo) builds
`:app:assembleRelease` for this app and verifies the certificate
matches the deployed APK.

## Build

JDK 21 (required: Robolectric's SDK 36 sandbox refuses JDK 17),
Gradle wrapper 9.6.1, AGP 9.x, compileSdk 37, minSdk 23.
`shell.nix` provides the pinned JDK + SDK:

    nix-shell --run './gradlew :app:assembleDebug'
    nix-shell --run './gradlew :app:testDebugUnitTest'

Fresh clones lack `version.properties` (gitignored, machine-local
build state): the build falls back to version 1, and the release flow
stamps the real number. Never pick a version number by hand; the
release script assigns the next one from the highest published
version.

Unit tests run on the JVM (Robolectric where Android framework bits
are needed). The e2e scenarios under `scripts/android-e2e/clock/`
drive the built APK on an emulator or device; their CouchDB
credentials come strictly from the environment (COUCH_URL, COUCH_DB,
COUCH_USER, COUCH_PASS), never from the repo.

## Release

Releases are built and published by the single general release
script, `bin/android-release android-clock`, from the estate home
checkout; this repo carries no release script of its own. The release
stamps `version.properties` and the changelog's top entry, verifies
package + versionCode + signing certificate, and publishes the GitHub
Release with the APK attached.
