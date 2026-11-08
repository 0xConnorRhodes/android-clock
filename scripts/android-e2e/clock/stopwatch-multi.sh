#!/usr/bin/env bash
# clock: multiple simultaneous named stopwatches - e2e (phone-shaped AVD).
#
# Two named stopwatches ("walk", "stretch") seeded into Room as if synced from
# the API (running, originDevice=api, dirty=0) must show AT THE SAME TIME with
# their names and correct elapsed times; stopping one must leave the others
# running; the legacy unnamed singleton must keep working from the ring UI.
#
# e2e builds never sync (BuildConfig.E2E), so seeding Room is the faithful
# stand-in for "an agent started them via the API" - same display path.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

BASE_PKG="${E2E_PKG:?}"
PKG="$(adb_e shell pm list packages | tr -d '\r' | grep -oE "^package:${BASE_PKG}(\.[a-z]+)?" | head -1 | cut -d: -f2)"
[ -n "$PKG" ] || { echo "scenario: $BASE_PKG (or suffixed) not installed" >&2; exit 1; }
note() { echo "scenario: $*" >&2; }
note "testing installed package $PKG"

# ---------------------------------------------------------------- preflight
adb_e shell pm clear "$PKG" >/dev/null
adb_e root >/dev/null 2>&1
sleep 2
adb_e wait-for-device
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

# The intro/permission pager (incl. battery optimization) reappears on every
# cold start until everything is granted - dismiss it after every launch.
dismiss_pager() {
    local i=0
    while [ "$i" -lt 20 ]; do
        if e2e_text_on_screen "Maybe later"; then
            e2e_tap_text "Maybe later"
        elif e2e_text_on_screen "Alarm"; then
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    e2e_wait_text "Alarm" 20
}

# first launch: create the Room database, dismiss the pager
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10  # bottom tab row

# ---------------------------------------------------------------- legacy singleton (unnamed)
e2e_tap_text "Stopwatch"          # bottom tab
sleep 1
# ring mode, fresh: big play button shows the Resume description
e2e_wait_text "Resume" 10
e2e_screenshot 01-ring-fresh
e2e_tap_text "Resume"             # start the unnamed singleton
e2e_wait_text "Pause" 10
note "unnamed singleton running in ring UI"
e2e_tap_text "Pause"              # leave it paused (it becomes a third card later)

# ---------------------------------------------------------------- seed two named stopwatches
# walk 2h05m ago, stretch 41m ago (running, as if created by the API via sync)
adb_e shell am force-stop "$PKG"
sleep 1
DB_DIR=/data/user_de/0/$PKG/databases
TMPDB=$(mktemp -d)
adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
python3 - "$TMPDB/com.bnyro.clock" <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
now = int(time.time() * 1000)
rows = [
    ("e2e-walk-00000001",  "walk",    "running", now - 2*3600_000 - 5*60_000, 0),
    ("e2e-stretch-0000001", "stretch", "running", now - 41*60_000 - 5_000, 1),
]
con = sqlite3.connect(db)
for rid, label, state, started, order in rows:
    con.execute(
        "insert into stopwatch (id,label,state,startedAt,accumulatedMs,laps,updatedAt,deleted,dirty,originDevice,sortOrder) "
        "values (?,?,?,?,?,?,?,?,?,?,?)",
        (rid, label, state, started, 0, "", 1, 0, 0, "api", order),
    )
con.commit()
n = con.execute("select count(*) from stopwatch").fetchone()[0]
print(f"seeded walk + stretch; stopwatch rows now: {n}")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
# sqlite3 checkpointed the pulled copy into the main file (and dropped its WAL);
# a stale device-side WAL would replay over the edit on next open - remove it
adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

# ---------------------------------------------------------------- both stopwatches visible at once
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
e2e_tap_text "Stopwatch"
sleep 1
e2e_wait_text "walk" 15
e2e_assert_text "stretch"
e2e_assert_text "05"   # walk minutes (2h05m, zero-padded with hours shown)
e2e_assert_text "41"   # stretch minutes (41m, unpadded without hours)
e2e_assert_text "Stop" # stop buttons carry the name: "Stop walk" etc.
note "walk + stretch visible together with elapsed times"
e2e_screenshot 02-two-named-running

# ---------------------------------------------------------------- stop one, the other keeps running
e2e_tap_text "Stop walk"
sleep 1
i=0
while e2e_text_on_screen "walk" && [ "$i" -lt 10 ]; do sleep 1; i=$((i + 1)); done
[ "$i" -lt 10 ] || { echo "scenario: walk card did not disappear after Stop walk" >&2; exit 1; }
e2e_assert_text "stretch"
e2e_assert_text "41"
note "walk stopped; stretch still running"
e2e_screenshot 03-after-stopping-walk

# ---------------------------------------------------------------- unnamed legacy still works
# stopping the last NAMED stopwatch leaves only the unnamed singleton -> ring mode again
e2e_tap_text "Stop stretch"
i=0
while e2e_text_on_screen "stretch" && [ "$i" -lt 10 ]; do sleep 1; i=$((i + 1)); done
[ "$i" -lt 10 ] || { echo "scenario: stretch card did not disappear" >&2; exit 1; }
# ring mode: the big play/pause button carries the exact desc "Resume" (the
# list card's would be "Resume Stopwatch"), and the list FAB text is gone
i=0
until e2e_dump | grep -q 'content-desc="Resume"' \
    && ! e2e_dump | grep -q 'text="New stopwatch"'; do
    [ "$i" -lt 10 ] || { echo "scenario: never returned to ring mode" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
e2e_screenshot 04-ring-singleton-paused
note "unnamed singleton back in ring UI (paused)"
e2e_tap_text "Resume"
e2e_wait_text "Pause" 10
e2e_assert_text "Lap"
e2e_assert_text "Stop"
note "unnamed singleton running via ring UI"
e2e_screenshot 05-ring-unnamed-running
e2e_tap_text "Stop"   # ring stop: removes the singleton -> fresh ring
i=0
until e2e_text_on_screen "Resume"; do
    [ "$i" -lt 10 ] || { echo "scenario: ring did not reset after stop" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "PASS"
