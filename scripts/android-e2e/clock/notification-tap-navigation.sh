#!/usr/bin/env bash
# clock: notification-tap navigation - tapping a timer/stopwatch notification lands on that
# specific item (right tab, card focused), not the preference-default tab.
#
# Legs (phone-shaped AVD):
#   1. warm tap, stopwatch: app open on the ALARM tab, walk running -> shade -> tap walk's
#      notification -> stopwatch tab, walk card focused (screenshot: highlight border)
#   2. second stopwatch: pause walk (stretch becomes the featured row) -> app back on Alarm tab
#      -> tap stretch's notification -> stretch card focused, not walk
#   3. timer: two running timers seeded with labels (pasta 20m, roast 1h05m), app open on the
#      Alarm tab -> tap roast's notification -> timer tab on roast, pasta still there
#   4. expired timer: seed a 15s timer, land on home; it rings -> tap the "Timer finished"
#      notification -> the finished card on the timer tab; silenced via that card's Stop action
#   5. cold start: BACK out of the app (task gone, stopwatch FGS keeps process + notifications)
#      -> tap the featured (stretch) notification -> cold start lands on stretch
#
# Timers/stopwatches are seeded into Room (e2e builds never sync) so notification titles are
# deterministic labels instead of identically-titled "Timer" chronometer cards.
#
# Run via the standard runner:  scripts/bin/android-e2e clock notification-tap-navigation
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
# SCHEDULE_EXACT_ALARM is an appop: without it every timer silently fails to schedule
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

SCREEN_H=$(adb_e shell wm size | tr -d '\r' | grep -oE '[0-9]+$')
(( SCREEN_H )) || SCREEN_H=2400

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

prep_screen() {
    adb_e shell input keyevent KEYCODE_WAKEUP
    adb_e shell input swipe 540 2000 540 200 100   # dismiss keyguard (no PIN set)
    adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
    sleep 1
}

open_shade() { # NAME - API 35 has no expand-notifications; slow swipe from the top edge
    adb_e shell input swipe 540 30 540 1500 400
    sleep 2
    e2e_dump > "$E2E_OUT/shade-$1.txt" 2>/dev/null || true
}

close_shade() {
    adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
    adb_e shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
    sleep 1
}

# Topmost node whose text/content-desc CONTAINS SUBSTR, as "x y". The shade's cards sit at the
# top of the screen; an app behind the shade renders lower, so topmost wins. Retries: a ticking
# chronometer can keep uiautomator from idling.
topmost_xy() { # SUBSTR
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
    echo "scenario: node not found after retries: $1" >&2
    return 1
}

tap_notification() { # SUBSTR - expand shade is the caller's job; tap the card's title text
    local xy
    xy=$(topmost_xy "$1") || return 1
    adb_e shell input tap $xy
}

# Bottom navigation sits in the bottom band; the same word also occurs as a screen title, so
# match only nodes in the bottom 15% of the screen.
tap_bottom_nav() { # LABEL
    local xy
    xy=$(e2e_dump | E2E_TARGET="$1" E2E_H="$SCREEN_H" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
floor = int(os.environ["E2E_H"]) * 0.85
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if not any(target in v for v in (tm and tm.group(1), dm and dm.group(1)) if v):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    if int(bm.group(2)) < floor:
        continue
    print((int(bm.group(1)) + int(bm.group(3))) // 2, (int(bm.group(2)) + int(bm.group(4))) // 2)
    break
else:
    sys.exit(f"bottom nav item not found: {target}")
') && adb_e shell input tap $xy
}

# Tap NODE_TEXT only where it sits INSIDE the notification card whose title contains CARD_TEXT.
# The card container is the nearest ancestor (depth-first XML: ancestors precede descendants);
# needed when two notifications expose the same action label ("Stop" vs "Stop stretch").
tap_inside_notification() { # CARD_TEXT NODE_TEXT
    e2e_dump | E2E_CARD="$1" E2E_NODE="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
card_t, node_t = os.environ["E2E_CARD"], os.environ["E2E_NODE"]

def bounds(tag):
    m = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    return tuple(map(int, m.groups())) if m else None

def has_text(tag, needle):
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    return any(needle in v for v in (tm and tm.group(1), dm and dm.group(1)) if v)

nodes = [(n.group(0), bounds(n.group(0))) for n in re.finditer(r"<node [^>]*>", xml)]
card_idx = None
for i, (tag, b) in enumerate(nodes):
    if b and has_text(tag, card_t):
        card_idx = i
        break
if card_idx is None:
    sys.exit(f"card not found: {card_t}")
tb = nodes[card_idx][1]
# nearest enclosing container: the LAST node before the title whose bounds contain it
card_box = None
for tag, b in reversed(nodes[:card_idx]):
    if b and b[0] <= tb[0] and b[1] <= tb[1] and b[2] >= tb[2] and b[3] >= tb[3]:
        card_box = b
        break
if card_box is None:
    sys.exit(f"no container around {card_t}")
for tag, b in nodes:
    if b and has_text(tag, node_t) \
        and card_box[0] <= b[0] and card_box[1] <= b[1] \
        and b[2] <= card_box[2] and b[3] <= card_box[3]:
        print((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
        sys.exit(0)
sys.exit(f"{node_t} not inside the {card_t} card")
'
}

seed_db() { # python script on stdin (db path as $1) - force-stop, pull, run, push, clean WAL
    adb_e shell am force-stop "$PKG"
    sleep 1
    local DB_DIR=/data/user_de/0/$PKG/databases TMPDB
    TMPDB=$(mktemp -d)
    adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
    adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
    adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
    python3 - "$TMPDB/com.bnyro.clock"
    adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
    # sqlite3 checkpointed the pulled copy; a stale device WAL would replay over the edit
    adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm"
    rm -rf "$TMPDB"
}

# ---------------------------------------------------------------- first launch: create the DB
prep_screen
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10

# ---------------------------------------------------------------- seed stopwatches + 2 timers
seed_db <<'PY'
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
for uuid, local_id, label, duration_s in [
    ("e2e-pasta-00000001", 123001, "pasta", 20 * 60),
    ("e2e-roast-00000001", 123002, "roast", 65 * 60),
]:
    con.execute(
        "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
        "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (uuid, local_id, label, duration_s * 1000, "running", now_ms + duration_s * 1000, None, None, 0, 1, 0, 0, "api"),
    )
con.commit()
print("seeded walk/stretch + pasta/roast")
PY

# ---------------------------------------------------------------- leg 1: warm stopwatch tap
prep_screen
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Alarm" 10
sleep 1
open_shade leg1
e2e_wait_text "walk" 15
e2e_screenshot 01-shade-walk-notification
tap_notification "walk"
sleep 3
# landed on the stopwatch tab with walk's card focused (highlight border visible on shot)
e2e_assert_text "Stop walk"
e2e_assert_text "stretch"
e2e_screenshot 01-warm-stopwatch-tap-walk
note "leg 1 PASS: warm tap on walk notification -> stopwatch tab, walk focused"

# ---------------------------------------------------------------- leg 2: second stopwatch
# pause walk -> stretch becomes the featured row -> its notification is the one showing
e2e_tap_text "Pause walk"
sleep 2
tap_bottom_nav "Alarm"
sleep 1
if e2e_text_on_screen "Stop walk"; then
    echo "scenario: did not leave the stopwatch tab" >&2
    exit 1
fi
open_shade leg2
e2e_wait_text "stretch" 15
e2e_screenshot 02-shade-stretch-notification
tap_notification "stretch"
sleep 3
e2e_assert_text "Resume walk"   # walk is the PAUSED one
e2e_assert_text "Stop stretch"
e2e_screenshot 02-warm-stopwatch-tap-stretch
note "leg 2 PASS: tap on the (now featured) stretch notification -> stretch focused"

# ---------------------------------------------------------------- leg 3: timer notification
tap_bottom_nav "Alarm"
sleep 1
open_shade leg3
e2e_wait_text "roast" 15
e2e_screenshot 03-shade-timer-notifications
tap_notification "roast"
sleep 3
e2e_assert_text "roast"
e2e_assert_text "pasta"
e2e_screenshot 03-warm-timer-tap-roast
note "leg 3 PASS: tap on roast's notification -> timer tab on roast"

# ---------------------------------------------------------------- leg 4: expired timer
# seed a 15s timer, land on home; it rings and posts its finished notification
seed_db <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
now_ms = int(time.time() * 1000)
con = sqlite3.connect(db)
con.execute(
    "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
    "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-tea-000000001", 123003, "tea", 15 * 1000, "running", now_ms + 15 * 1000, None, None, 0, 1, 0, 0, "api"),
)
con.commit()
print("seeded tea (15s)")
PY
prep_screen
e2e_launch "$PKG"
dismiss_pager
adb_e shell input keyevent KEYCODE_HOME
sleep 25                          # expiry + margin; the ring loops until stopped
prep_screen
open_shade leg4
e2e_wait_text "Timer finished" 15
e2e_screenshot 04-shade-finished-notification
tap_notification "Timer finished"
sleep 3
e2e_assert_text "0:00:00"         # the expired card on the timer tab
e2e_assert_text "tea"
e2e_screenshot 04-tap-finished-notification-landing
note "leg 4 PASS: expired timer notification -> that timer's card (ringing)"
# silence the ring via the finished card's own Stop action (not "Stop stretch" on the sibling)
close_shade
open_shade leg4-stop
XY=$(tap_inside_notification "Timer finished" "Stop") || exit 1
adb_e shell input tap $XY
sleep 3
e2e_text_on_screen "Timer finished" && { echo "scenario: finished notification not dismissed by Stop" >&2; exit 1; }
close_shade
note "ring silenced"

# ---------------------------------------------------------------- leg 5: cold start
# BACK out of the app (task gone; the stopwatch FGS keeps process + notifications), then tap
# the featured stopwatch notification from the dead-task state
prep_screen
e2e_launch "$PKG"
e2e_wait_text "Stopwatch" 10
adb_e shell input keyevent KEYCODE_BACK   # finish MainActivity; services keep running
sleep 2
if e2e_text_on_screen "Stopwatch"; then
    echo "scenario: BACK did not leave the app" >&2
    exit 1
fi
open_shade leg5
e2e_wait_text "stretch" 15
e2e_screenshot 05-shade-cold
tap_notification "stretch"
sleep 4
# cold start: stopwatch tab, stretch focused
e2e_assert_text "Stop stretch"
e2e_assert_text "Resume walk"
e2e_screenshot 05-cold-start-stopwatch-tap-stretch
note "leg 5 PASS: cold start from stretch notification -> stopwatch tab, stretch focused"
close_shade

note "PASS"
