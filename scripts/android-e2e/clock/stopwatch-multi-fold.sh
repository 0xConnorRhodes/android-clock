#!/usr/bin/env bash
# clock: multiple stopwatches on the Pixel Fold form factors (unfolded inner
# + folded cover display). Run via the standard runner against the pooled
# fold AVD (one AVD covers both postures via `adb emu fold`):
#
#   scripts/bin/android-e2e clock stopwatch-multi-fold --device-class fold
#
# Or standalone against any booted pixel_9_pro_fold AVD (see the
# android-dev skill's fold section):
#
#   ANDROID_SERIAL=emulator-5577 E2E_OUT=/tmp/foldout E2E_PKG=com.bnyro.clock \
#     scripts/android-e2e/clock/stopwatch-multi-fold.sh <apk-path>
#
# Boots to unfolded (inner 2076x2152): seed walk + stretch via Room, assert
# both visible with names + times, screenshot the inner display; then fold,
# re-navigate, assert + screenshot the cover display.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

APK="${1:-${E2E_APK:?usage: pass an apk path, or run via android-e2e --device-class fold}}"
note() { echo "scenario(fold): $*" >&2; }

adb_e wait-for-device
adb_e root >/dev/null 2>&1 || true   # best-effort; flaky right after boot
sleep 2
adb_e install -r "$APK" >/dev/null
# the e2e-built APK carries a .debug applicationId suffix - find the actual
# installed package AFTER the install (E2E_PKG is only the prefix; same as
# the phone scenario). || true: a grep no-match must not kill via pipefail.
PKG="$(adb_e shell pm list packages 2>/dev/null | tr -d '\r' \
    | grep -oE "^package:${E2E_PKG}(\\.[a-z]+)?" | head -1 | cut -d: -f2 || true)"
[ -n "$PKG" ] || { echo "scenario(fold): install produced no ${E2E_PKG}* package" >&2; exit 1; }
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

# fresh state + DB - pm clear resets runtime permissions AND appops, so
# both grants must come AFTER it (they used to sit before the clear: on a
# pooled -read-only instance every boot is a first boot, and the app then
# parks on its "Double-check!" exact-alarm screen instead of the stopwatch)
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
e2e_launch "$PKG"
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
dismiss_pager

start_singleton() { # ring mode: start + immediately pause the unnamed singleton
    e2e_tap_text "Stopwatch"
    sleep 1
    e2e_wait_text "Resume" 10
    e2e_tap_text "Resume"
    e2e_wait_text "Pause" 10
    e2e_tap_text "Pause"
}

seed_named() { # force-stop + seed walk (2h05m) + stretch (41m) as api-started rows
    adb_e shell am force-stop "$PKG"
    sleep 1
    local DB_DIR=/data/user_de/0/$PKG/databases TMPDB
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
print(f"seeded; stopwatch rows: {con.execute('select count(*) from stopwatch').fetchone()[0]}")
PY
    adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
    # checkpointed copy replaces the pair; a stale device WAL would replay over the edit
    adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
    rm -rf "$TMPDB"
}

go_stopwatch_tab() {
    e2e_launch "$PKG"
    dismiss_pager
    e2e_wait_text "Stopwatch" 10
    e2e_tap_text "Stopwatch"
    sleep 1
}

# explicit-display screenshot (fold AVD exposes two; plain screencap grabs a
# stale/black display 0). /sdcard + pull: exec-out streams can get a text
# prefix glued onto the PNG.
shot() { # HWC_DISPLAY_INDEX NAME
    local hwc id out
    hwc="$1"
    id=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | tr -d '\r' \
        | grep "(HWC display $hwc)" | grep -oE 'Display [0-9]+' | head -1 | awk '{print $2}')
    [ -n "$id" ] || { echo "scenario(fold): no display id for HWC display $hwc" >&2; return 1; }
    out="$E2E_OUT/$2.png"
    adb_e shell "screencap -d $id -p /sdcard/e2e_shot.png"
    adb_e pull /sdcard/e2e_shot.png "$out" >/dev/null
    adb_e shell rm -f /sdcard/e2e_shot.png
    head -c 8 "$out" | od -An -tx1 | grep -q "89 50 4e 47" || note "WARN: $out is not a PNG"
    note "screenshot: $out"
}

DISPLAYS=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | tr -d '\r')
note "displays: $DISPLAYS"

start_singleton
seed_named
SEED_EPOCH=$(date +%s)
# stretch renders LIVE minutes since its seed (seeded 41m ago), so a leg
# that runs after the minute rolls over must expect the current value, not
# a literal 41 (±1: the render/dump boundary can straddle a rollover)
assert_stretch_minutes() {
    local m=$(( 41 + ( $(date +%s) - SEED_EPOCH ) / 60 ))
    e2e_assert_text "$m" || e2e_assert_text "$((m + 1))"
}
go_stopwatch_tab
e2e_wait_text "walk" 15
e2e_assert_text "stretch"
e2e_assert_text "05"
assert_stretch_minutes
note "unfolded inner display: walk + stretch visible together"
shot 0 stopwatch-multi-unfolded-inner

# fold the device: the activity recreates on the cover display
adb_e emu fold >/dev/null 2>&1 || adb_e shell cmd device_state state set 1 >/dev/null 2>&1
sleep 4
go_stopwatch_tab
e2e_wait_text "walk" 15
e2e_assert_text "stretch"
assert_stretch_minutes
note "folded cover display: walk + stretch visible together"
shot 1 stopwatch-multi-folded-cover

note "PASS (fold form factors)"
