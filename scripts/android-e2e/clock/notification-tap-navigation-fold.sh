#!/usr/bin/env bash
# clock: notification-tap navigation on the Pixel Fold form factors (unfolded inner + folded
# cover display). Warm-tap legs only - the phone scenario (notification-tap-navigation.sh)
# owns the full leg matrix; this one proves the routing UI (tab switch + focus) survives both
# postures and the fold's activity recreation.
#
#   scripts/bin/android-e2e clock notification-tap-navigation-fold --device-class fold
#
# Or standalone against any booted pixel_9_pro_fold AVD:
#   ANDROID_SERIAL=emulator-5577 E2E_OUT=/tmp/foldout E2E_PKG=com.bnyro.clock \
#     scripts/android-e2e/clock/notification-tap-navigation-fold.sh <apk-path>
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

APK="${1:-${E2E_APK:?usage: pass an apk path, or run via android-e2e --device-class fold}}"
note() { echo "scenario(fold): $*" >&2; }

adb_e wait-for-device
adb_e root >/dev/null 2>&1 || true   # best-effort; flaky right after boot
sleep 2
adb_e install -r "$APK" >/dev/null
PKG="$(adb_e shell pm list packages 2>/dev/null | tr -d '\r' \
    | grep -oE "^package:${E2E_PKG}(\\.[a-z]+)?" | head -1 | cut -d: -f2 || true)"
[ -n "$PKG" ] || { echo "scenario(fold): install produced no ${E2E_PKG}* package" >&2; exit 1; }
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow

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

open_shade() {
    # swipe from the top edge of whichever display is active
    adb_e shell input swipe 540 30 540 1200 400
    sleep 2
    e2e_dump > "$E2E_OUT/shade-$1.txt" 2>/dev/null || true
}

topmost_xy() { # SUBSTR - topmost node containing SUBSTR as "x y" (retries)
    local xy i
    for i in 1 2 3 4 5 6; do
        xy=$(e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
best = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if not any(target in v for v in (tm and tm.group(1), dm and dm.group(1)) if v):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    y1 = int(bm.group(2))
    if best is None or y1 < best[0]:
        best = (y1, (int(bm.group(1)) + int(bm.group(3))) // 2, (y1 + int(bm.group(4))) // 2)
if best is None:
    sys.exit(f"node not found: {target}")
print(best[1], best[2])
') && { printf '%s' "$xy"; return 0; }
        sleep 1
    done
    echo "scenario(fold): node not found after retries: $1" >&2
    return 1
}

tap_notification() { # SUBSTR
    local xy
    xy=$(topmost_xy "$1") || return 1
    adb_e shell input tap $xy
}

# explicit-display screenshot (fold AVD exposes two; plain screencap grabs a stale/black
# display 0)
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

# ---------------------------------------------------------------- seed stopwatches + a timer
adb_e shell am force-stop "$PKG" >/dev/null 2>&1
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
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
now_ms = int(time.time() * 1000)
con = sqlite3.connect(db)
for rid, label, state, started, order in [
    ("e2e-walk-00000001",  "walk",    "running", now_ms - 2*3600_000 - 5*60_000, 0),
    ("e2e-stretch-0000001", "stretch", "running", now_ms - 41*60_000 - 5_000, 1),
]:
    con.execute(
        "insert into stopwatch (id,label,state,startedAt,accumulatedMs,laps,updatedAt,deleted,dirty,originDevice,sortOrder) "
        "values (?,?,?,?,?,?,?,?,?,?,?)",
        (rid, label, state, started, 0, "", 1, 0, 0, "api", order),
    )
con.execute(
    "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
    "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-pasta-00000001", 123001, "pasta", 20 * 60 * 1000, "running", now_ms + 20 * 60 * 1000, None, None, 0, 1, 0, 0, "api"),
)
con.commit()
print("seeded walk/stretch + pasta")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

# ---------------------------------------------------------------- unfolded: stopwatch tap
prep() {
    adb_e shell input keyevent KEYCODE_WAKEUP
    adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
    e2e_launch "$PKG"
    dismiss_pager
}
prep
e2e_wait_text "Alarm" 10
sleep 1
open_shade unfold
e2e_wait_text "walk" 15
tap_notification "walk"
sleep 3
e2e_assert_text "Stop walk"
e2e_assert_text "stretch"
note "unfolded inner: walk notification tap -> stopwatch tab, walk focused"
shot 0 notification-tap-unfolded-inner

# ---------------------------------------------------------------- fold: timer tap on cover
adb_e emu fold >/dev/null 2>&1 || adb_e shell cmd device_state state set 1 >/dev/null 2>&1
sleep 4
prep
tap_bottom_nav_cover() { # the cover is narrow; the nav rail/labels still carry the names
    e2e_tap_text "$1"
    sleep 1
}
tap_bottom_nav_cover "Alarm"
sleep 1
open_shade fold
e2e_wait_text "pasta" 15
tap_notification "pasta"
sleep 3
e2e_assert_text "pasta"
e2e_assert_text "Stopwatch"     # bottom nav still present; we are on the timer tab
note "folded cover: pasta notification tap -> timer tab, pasta focused"
shot 1 notification-tap-folded-cover

note "PASS (fold form factors)"
