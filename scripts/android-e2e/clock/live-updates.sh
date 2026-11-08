#!/usr/bin/env bash
# clock: platform-style Live Update notifications (promoted chronometer
# + status-bar chip extras) for a running stopwatch and a counting-down
# timer, including the multi-item selection rules:
#   - several timers → the soonest remaining one is the promoted live chip
#   - several stopwatches → the top-of-list (sortOrder 0) one is promoted
#
# Visual checks (rung 4): shade screenshots of stopwatch, timer, two timers,
# two stopwatches. Live Update extras are asserted on any API. The status-bar
# chip + large promoted card need Android 16 QPR SystemUI (Connor's phone);
# the google_apis emulator posts the extras but does not draw the chip.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

BASE_PKG="${E2E_PKG:?}"
PKG="$(adb_e shell pm list packages | tr -d '\r' | grep -oE "^package:${BASE_PKG}(\.[a-z]+)?" | head -1 | cut -d: -f2)"
[ -n "$PKG" ] || { echo "scenario: $BASE_PKG (or suffixed) not installed" >&2; exit 1; }
note() { echo "scenario: $*" >&2; }
note "testing installed package $PKG"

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
    # API 36 exposes expand-notifications; swipe from y=30 misses the status
    # bar on this image and screenshots the launcher instead.
    if ! adb_e shell cmd statusbar expand-notifications >/dev/null 2>&1; then
        adb_e shell input swipe 540 1 540 1500 400
    fi
    sleep 2
}

close_shade() {
    adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
    adb_e shell input keyevent KEYCODE_BACK
    sleep 1
}

dump_notif() { # NAME
    adb_e shell dumpsys notification --noredact > "$E2E_OUT/$1.txt" 2>&1
}

# Exact-text tap: keypad digits are substrings of the time display.
e2e_tap_exact() { # TEXT
    local center
    center=$(e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1) or "", dm and dm.group(1) or ""):
        continue
    if (tm and tm.group(1) or "") != target and (dm and dm.group(1) or "") != target:
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
sys.exit(f"node not found (exact): {target}")
')
    adb_e shell input tap $center
}

assert_live() { # FILE [countdown]
    local f="$E2E_OUT/$1.txt" countdown="${2:-}"
    # dumpsys prints extras as "key=Boolean (true)", not the unit-test "key=true"
    grep -q "android.showChronometer=Boolean (true)" "$f" || {
        note "FAIL: $1 missing showChronometer"; exit 1
    }
    grep -q "android.requestPromotedOngoing=Boolean (true)" "$f" || {
        note "FAIL: $1 missing requestPromotedOngoing (Live Update not requested)"; exit 1
    }
    if [ "$countdown" = "countdown" ]; then
        grep -q "android.chronometerCountDown=Boolean (true)" "$f" || {
            note "FAIL: $1 missing chronometerCountDown"; exit 1
        }
    fi
}

e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10

# ---------------------------------------------------------------- 1. stopwatch live update
e2e_tap_text "Stopwatch"
sleep 1
e2e_wait_text "Resume" 10
e2e_tap_text "Resume"
e2e_wait_text "Pause" 10
adb_e shell input keyevent KEYCODE_HOME
sleep 1
dump_notif 01-stopwatch-running
assert_live 01-stopwatch-running
grep -q "stopwatch_live" "$E2E_OUT/01-stopwatch-running.txt" || {
    note "FAIL: stopwatch not on the live channel"; exit 1
}
# counting UP, not down
grep -q "android.chronometerCountDown=Boolean (true)" "$E2E_OUT/01-stopwatch-running.txt" && {
    note "FAIL: stopwatch notification is a countdown"; exit 1
}
e2e_screenshot 01-home-chip
open_shade
e2e_screenshot 01-shade-stopwatch
close_shade
note "stopwatch live-update extras + shade screenshot OK"

# Stopwatch chronometer keeps uiautomator from idling; seed the timer via
# Room instead of the keypad, same as the two-timer case below.
adb_e shell am force-stop "$PKG"
sleep 1

# ---------------------------------------------------------------- 2. timer live update (countdown)
DB_DIR=/data/user_de/0/$PKG/databases
TMPDB=$(mktemp -d)
adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
python3 - "$TMPDB/com.bnyro.clock" <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
now = int(time.time() * 1000)
con = sqlite3.connect(db)
con.execute("delete from stopwatch")
con.execute("delete from timers")
con.execute(
    "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,"
    "ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
    "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-timer-single001", 9000, "tea", 90_000, "running", now + 90_000, None, None, 0, 1, 0, 0, "api"),
)
con.commit()
print("seeded 90s tea timer")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Timer" 10
e2e_tap_text "Timer"
sleep 2
adb_e shell input keyevent KEYCODE_HOME
sleep 1
dump_notif 02-timer-running
assert_live 02-timer-running countdown
grep -q "timer_live" "$E2E_OUT/02-timer-running.txt" || {
    note "FAIL: timer not on the live channel"; exit 1
}
grep -q "tea" "$E2E_OUT/02-timer-running.txt" || {
    note "FAIL: timer notification does not mention tea"; exit 1
}
e2e_screenshot 02-home-chip
open_shade
e2e_screenshot 02-shade-timer
close_shade
note "timer live-update extras + shade screenshot OK"

# ---------------------------------------------------------------- 3. two timers: soonest remaining is promoted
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
con = sqlite3.connect(db)
con.execute("delete from timers")
# long = 5 min remaining, short = 45 s remaining → short must be the Live Update
rows = [
    ("e2e-timer-long0001", 9001, "long", 300_000, now + 300_000),
    ("e2e-timer-short001", 9002, "short", 45_000,  now + 45_000),
]
for uuid, local_id, label, dur, ends in rows:
    con.execute(
        "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,"
        "ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
        "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (uuid, local_id, label, dur, "running", ends, None, None, 0, 1, 0, 0, "api"),
    )
con.commit()
print("seeded long+short running timers")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Timer" 10
e2e_tap_text "Timer"
sleep 2
adb_e shell input keyevent KEYCODE_HOME
sleep 1
dump_notif 03-two-timers
promoted=$(grep -c "android.requestPromotedOngoing=Boolean (true)" "$E2E_OUT/03-two-timers.txt" || true)
[ "$promoted" -ge 1 ] || {
    note "FAIL: no timer requested Live Update promotion with two running"
    exit 1
}
chronos=$(grep -c "android.showChronometer=Boolean (true)" "$E2E_OUT/03-two-timers.txt" || true)
[ "$chronos" -ge 2 ] || {
    note "FAIL: expected two running timer chronometers, saw $chronos"
    exit 1
}
if ! python3 - "$E2E_OUT/03-two-timers.txt" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
# Split per NotificationRecord. The soonest timer is labelled "short".
blocks = re.split(r"\n\s*NotificationRecord\(", text)
promoted = [b for b in blocks if "android.requestPromotedOngoing=Boolean (true)" in b]
if not promoted:
    sys.exit(1)
if not any("short" in b for b in promoted):
    sys.exit(1)
print("soonest timer is the promoted Live Update")
PY
then
    note "FAIL: promoted live update is not the soonest (short) timer"
    exit 1
fi
e2e_screenshot 03-home-chip
open_shade
e2e_screenshot 03-shade-two-timers
close_shade
note "two timers: soonest (short) promoted, both chronometers present"

adb_e shell am force-stop "$PKG"
sleep 1

# ---------------------------------------------------------------- 4. two named stopwatches: top of list (sortOrder 0) is featured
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
now = int(time.time() * 1000)
# walk is top of list (live activity); stretch is below and older elapsed
rows = [
    ("e2e-walk-00000001",  "walk",    now - 90_000, 0),
    ("e2e-stretch-0000001", "stretch", now - 5_000, 1),
]
con = sqlite3.connect(db)
con.execute("delete from timers")
con.execute("delete from stopwatch")
for rid, label, started, order in rows:
    con.execute(
        "insert into stopwatch (id,label,state,startedAt,accumulatedMs,laps,updatedAt,deleted,dirty,originDevice,sortOrder) "
        "values (?,?,?,?,?,?,?,?,?,?,?)",
        (rid, label, "running", started, 0, "", 1, 0, 0, "api", order),
    )
con.commit()
print("seeded walk@0 + stretch@1")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
e2e_tap_text "Stopwatch"
sleep 1
e2e_wait_text "walk" 15
e2e_assert_text "stretch"
e2e_assert_text "Reorder walk"
adb_e shell input keyevent KEYCODE_HOME
sleep 1
dump_notif 04-two-stopwatches
grep -q "android.requestPromotedOngoing=Boolean (true)" "$E2E_OUT/04-two-stopwatches.txt" || {
    note "FAIL: two-stopwatch notification did not request Live Update"
    exit 1
}
# featured title is the top-of-list name
grep -q "walk" "$E2E_OUT/04-two-stopwatches.txt" || {
    note "FAIL: featured stopwatch notification does not mention walk (top of list)"
    exit 1
}
e2e_screenshot 04-home-chip
open_shade
e2e_screenshot 04-shade-two-stopwatches
close_shade
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
e2e_tap_text "Stopwatch"
sleep 1
e2e_screenshot 05-list-reorder-handles
note "two stopwatches: walk (sortOrder 0) featured in live update; drag handles visible"

# ---------------------------------------------------------------- 5. pause featured: next running takes the chip
# Pause walk (top). Stretch is still running below → it becomes the Live Update.
e2e_tap_text "Pause walk" || e2e_tap_text "Pause" || true
sleep 2
adb_e shell input keyevent KEYCODE_HOME
sleep 1
dump_notif 05-paused-featured
grep -q "android.requestPromotedOngoing=Boolean (true)" "$E2E_OUT/05-paused-featured.txt" || {
    note "FAIL: pausing the top stopwatch did not promote the next running one"
    exit 1
}
grep -q "stretch" "$E2E_OUT/05-paused-featured.txt" || {
    note "FAIL: after pausing walk, featured notification does not mention stretch"
    exit 1
}
open_shade
e2e_screenshot 05-shade-paused-walk-stretch-running
close_shade
note "paused top stopwatch yields the chip to the next running one"
note "PASS"
