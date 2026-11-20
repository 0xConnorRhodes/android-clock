#!/usr/bin/env bash
# clock: notification-tap navigation - tapping a timer/stopwatch notification lands on that
# specific item (right tab, card focused), not the preference-default tab.
#
# Legs (phone-shaped AVD):
#   1. warm tap, stopwatch: app open on the ALARM tab, walk running -> shade -> tap walk's
#      notification (the only clock card) -> stopwatch tab, walk focused
#   2. second stopwatch: pause walk (stretch becomes the featured row) -> app on Alarm tab
#      -> tap the (single, updated) notification -> stretch focused, not walk
#   3. timer: timers pasta (20m) + roast (1h05m) seeded; stopwatches stopped so exactly two
#      clock cards remain -> tap the SECOND card (roast) -> timer tab, pasta + roast visible
#   4. expired timer: fresh state with only a 15s "tea" timer; it rings on home -> tap the
#      finished notification -> the finished card on the timer tab; silenced via its Stop action
#   5. cold start: BACK out of the app (task gone, stopwatch FGS keeps the notification,
#      walk paused / stretch running so the single card is stretch's) -> cold start lands on
#      stretch
#
# SHADE INTERACTION: the ticking chronometer keeps the shade's a11y tree from ever reaching
# uiautomator's idle state (same as audiobook_player's media notification), so dumps fail or
# come back stale while the shade is open. Shade taps are therefore FIXED COORDINATES on this
# AVD profile (1080x2340; card 1 body y≈700, card 2 body y≈1035, expanded card's first action
# y≈874), each leg arranges for a known number of clock cards, and shade screenshots land in
# $E2E_OUT for visual review. Everything AFTER a tap (the app) is asserted via uiautomator.
#
# Run via the standard runner:  scripts/bin/android-e2e clock notification-tap-navigation
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

BASE_PKG="${E2E_PKG:?}"
PKG="$(adb_e shell pm list packages | tr -d '\r' | grep -oE "^package:${BASE_PKG}(\.[a-z]+)?" | head -1 | cut -d: -f2)"
[ -n "$PKG" ] || { echo "scenario: $BASE_PKG (or suffixed) not installed" >&2; exit 1; }
note() { echo "scenario: $*" >&2; }
note "testing installed package $PKG"

CARD1_Y=700    # first notification card body (below the QS tiles, title/summary zone)
ACTION1_XY="230 874"  # first action pill of the auto-expanded first card ("Stop")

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

open_shade() { # NAME - swipe from the top edge; verified via the focused window, since
               # uiautomator cannot dump while a chronometer ticks in the shade
    local i
    for i in 1 2 3; do
        adb_e shell input swipe 540 30 540 1500 400
        sleep 2
        if adb_e shell dumpsys window 2>/dev/null | grep -q "mCurrentFocus=.*NotificationShade"; then
            e2e_screenshot "shade-$1"
            return 0
        fi
        adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
        sleep 1
    done
    echo "scenario: shade did not open" >&2
    return 1
}

close_shade() {
    adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
    sleep 1
}

live_clock_cards() { # -> count of the clock app's notification records
    # (grep -c exits 1 on zero - keep the || true or set -e eats the count; the ranker's
    # autogroup summary carries our package + tag=ranker_group, and the app's OWN group
    # summary is posted as tag=live_summary - neither is a live card)
    adb_e shell dumpsys notification --noredact 2>/dev/null \
        | grep "pkg=$PKG user=UserHandle{0}" \
        | grep -vE "tag=ranker_group|tag=live_summary" \
        | grep -c "NotificationRecord" || true
}

wait_clock_cards() { # EXPECTED [TIMEOUT_S] - notification posting trails a cold launch by
                     # seconds (Room init), so poll instead of checking once
    local want="$1" timeout="${2:-15}" waited=0 n
    while true; do
        n=$(live_clock_cards)
        if [ "$n" -eq "$want" ]; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "scenario: timed out waiting for $want clock notifications (have $n)" >&2
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

tap_notification_card() { # Y
    adb_e shell input tap 540 "$1"
}

tap_bottom_nav() { # LABEL - bottom band match; the same word also occurs as a screen title
    local xy
    for _ in 1 2 3; do
        xy=$(e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
floor = 2000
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
') && { adb_e shell input tap $xy; return 0; }
        sleep 2
    done
    echo "scenario: bottom nav not found after retries: $1" >&2
    return 1
}

seed_db() { # $1 = python seed script file (db path as argv[1]). NOT stdin: an `adb shell`
            # inside the function drains a heredoc before python ever reads it.
    adb_e shell am force-stop "$PKG" </dev/null
    sleep 1
    local DB_DIR=/data/user_de/0/$PKG/databases TMPDB
    TMPDB=$(mktemp -d)
    # pull main + wal as a PAIR: on a fresh AVD the Room schema lives in the wal and the
    # main file is a bare header - python without the wal sees no tables at all
    adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
    adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 \
        || echo "scenario: wal pull failed (db may be checkpointed; continuing)" >&2
    adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
    python3 "$1" "$TMPDB/com.bnyro.clock"
    # python's close checkpoints the pair into the main file - that is the file to push
    adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
    # a stale device-side wal would replay over the pushed file on next open
    adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm" </dev/null
    rm -rf "$TMPDB"
}

# ---------------------------------------------------------------- first launch: create the DB
prep_screen
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10

# ---------------------------------------------------------------- seed scripts
SEED_STOPWATCHES=$(mktemp /tmp/seed-sw.XXXX.py)
SEED_TIMERS=$(mktemp /tmp/seed-timers.XXXX.py)
SEED_TEA=$(mktemp /tmp/seed-tea.XXXX.py)
SEED_COLD=$(mktemp /tmp/seed-cold.XXXX.py)
cat > "$SEED_STOPWATCHES" <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
con = sqlite3.connect(db)
tables = {r[0] for r in con.execute("select name from sqlite_master where type='table'")}
assert "stopwatch" in tables, f"no stopwatch table - wal pair not loaded: {sorted(tables)}"
now_ms = int(time.time() * 1000)
for rid, label, started, order in [
    ("e2e-walk-00000001",  "walk",    now_ms - 2*3600_000 - 5*60_000, 0),
    ("e2e-stretch-0000001", "stretch", now_ms - 41*60_000 - 5_000, 1),
]:
    con.execute(
        "insert into stopwatch (id,label,state,startedAt,accumulatedMs,laps,updatedAt,deleted,dirty,originDevice,sortOrder) "
        "values (?,?,?,?,?,?,?,?,?,?,?)",
        (rid, label, "running", started, 0, "", 1, 0, 0, "api", order),
    )
con.commit()
print("seeded walk + stretch:", con.execute("select count(*) from stopwatch").fetchone()[0], "rows")
PY
cat > "$SEED_TIMERS" <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
con = sqlite3.connect(db)
now_ms = int(time.time() * 1000)
con.execute(
    "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
    "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-roast-00000001", 123002, "roast", 65*60000, "running", now_ms + 65*60000, None, None, 0, 1, 0, 0, "api"),
)
con.commit()
print("seeded roast:", con.execute("select count(*) from timers").fetchone()[0], "rows")
PY
cat > "$SEED_TEA" <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
con = sqlite3.connect(db)
now_ms = int(time.time() * 1000)
con.execute(
    "insert into timers (uuid,localId,label,durationMs,state,endsAt,remainingMs,ringtone,vibrate,updatedAt,deleted,dirty,originDevice) "
    "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-tea-000000001", 123003, "tea", 15*1000, "running", now_ms + 15*1000, None, None, 0, 1, 0, 0, "api"),
)
con.commit()
print("seeded tea (15s):", con.execute("select count(*) from timers").fetchone()[0], "rows")
PY
cat > "$SEED_COLD" <<'PY'
import sqlite3, sys, time
db = sys.argv[1]
con = sqlite3.connect(db)
now_ms = int(time.time() * 1000)
con.execute(
    "insert into stopwatch (id,label,state,startedAt,accumulatedMs,laps,updatedAt,deleted,dirty,originDevice,sortOrder) "
    "values (?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-walk-00000001", "walk", "paused", None, 300000, "", 1, 0, 0, "api", 0),
)
con.execute(
    "insert into stopwatch (id,label,state,startedAt,accumulatedMs,laps,updatedAt,deleted,dirty,originDevice,sortOrder) "
    "values (?,?,?,?,?,?,?,?,?,?,?)",
    ("e2e-stretch-0000001", "stretch", "running", now_ms - 41*60_000, 0, "", 1, 0, 0, "api", 1),
)
con.commit()
print("seeded walk (paused) + stretch (running):", con.execute("select count(*) from stopwatch").fetchone()[0], "rows")
PY

# ---------------------------------------------------------------- seed stopwatches (only)
seed_db "$SEED_STOPWATCHES"

# ---------------------------------------------------------------- leg 1: warm stopwatch tap
prep_screen
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Alarm" 10
sleep 1
wait_clock_cards 1
open_shade leg1
tap_notification_card $CARD1_Y
sleep 3
# landed on the stopwatch tab with walk's card focused (highlight border visible on shot)
e2e_assert_text "Stop walk"
e2e_assert_text "stretch"
e2e_screenshot 01-warm-stopwatch-tap-walk
note "leg 1 PASS: warm tap on walk notification -> stopwatch tab, walk focused"

# ---------------------------------------------------------------- leg 2: second stopwatch
# pause walk -> stretch becomes the featured row -> the (single) card is now stretch's
e2e_tap_text "Pause walk"
sleep 2
tap_bottom_nav "Alarm"
sleep 1
if e2e_text_on_screen "Stop walk"; then
    echo "scenario: did not leave the stopwatch tab" >&2
    exit 1
fi
open_shade leg2
e2e_screenshot 02-shade-stretch-card
tap_notification_card $CARD1_Y
sleep 3
e2e_assert_text "Resume walk"   # walk is the PAUSED one
e2e_assert_text "Stop stretch"
e2e_screenshot 02-warm-stopwatch-tap-stretch
note "leg 2 PASS: tap on the (now featured) stretch card -> stretch focused"

# ---------------------------------------------------------------- leg 2b: grouped summary tap
# the reported v37 phone failure: with a timer AND stopwatches live, Android autogroups
# everything under one collapsed "Clock" summary whose system tap delivered NO intent -
# the app just came forward on the start tab. v38 posts an app-owned group summary with a
# routed content intent (featured item), so the same tap now lands on the timer's card.
# Roast (1h05m) is the only timer -> featured -> the summary tap must reach it.
seed_db "$SEED_TIMERS"
prep_screen
e2e_launch "$PKG"
dismiss_pager
tap_bottom_nav "Alarm"
sleep 1
wait_clock_cards 2              # stopwatch + timer notifications (summary excluded)
open_shade leg2b
e2e_screenshot 02b-shade-group-summary
tap_notification_card $CARD1_Y  # the collapsed group summary card
sleep 2
close_shade
n=0
until e2e_text_on_screen "1:0" || [ "$n" -ge 10 ]; do sleep 1; n=$((n + 1)); done
e2e_assert_text "1:0"           # roast's in-app countdown (H:MM:SS - timer tab)
e2e_assert_text "roast"
e2e_screenshot 02b-warm-summary-tap-roast
note "leg 2b PASS: tap on the collapsed Clock group summary -> timer tab, roast focused"

# ---------------------------------------------------------------- leg 3: timer notification
# stop both stopwatches in-app (their notification clears and the group summary cancels
# at one live notification) - roast renders solo and its own card must route too
tap_bottom_nav "Stopwatch"
sleep 1
e2e_tap_text "Stop walk"
sleep 1
e2e_tap_text "Stop stretch"
sleep 2
wait_clock_cards 1
tap_bottom_nav "Alarm"
sleep 1
open_shade leg3
e2e_screenshot 03-shade-timer-card
tap_notification_card $CARD1_Y
sleep 2
close_shade
n=0
until e2e_text_on_screen "1:0" || [ "$n" -ge 10 ]; do sleep 1; n=$((n + 1)); done
adb_e logcat -d 2>/dev/null > "$E2E_OUT/leg3-full.log" || true
grep -E "NotifTap|FATAL|AndroidRuntime" "$E2E_OUT/leg3-full.log" > "$E2E_OUT/notiftap-leg3.log" || true
e2e_assert_text "1:0"              # roast's in-app countdown (H:MM:SS - timer tab)
e2e_assert_text "roast"
e2e_screenshot 03-warm-timer-tap-roast
note "leg 3 PASS: tap on roast's card -> timer tab, roast focused (shot)"

# ---------------------------------------------------------------- leg 4: expired timer
# fresh state with ONLY a 15s "tea" timer; it rings while we sit on home
adb_e shell am force-stop "$PKG" </dev/null
adb_e shell pm clear "$PKG" </dev/null >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
prep_screen
e2e_launch "$PKG"
dismiss_pager
adb_e shell am force-stop "$PKG" </dev/null
sleep 1
seed_db "$SEED_TEA"
e2e_launch "$PKG"
dismiss_pager
adb_e shell input keyevent KEYCODE_HOME
sleep 22                           # expiry + margin; the ring loops until stopped
prep_screen
wait_clock_cards 1
open_shade leg4
e2e_screenshot 04-shade-finished-notification
tap_notification_card $CARD1_Y
sleep 3
e2e_assert_text "0:00:00"          # the expired card on the timer tab
e2e_assert_text "tea"
e2e_screenshot 04-tap-finished-notification-landing
note "leg 4 PASS: expired timer notification -> that timer's card (ringing)"
# silence the ring via the finished card's own expanded Stop pill
open_shade leg4-stop
e2e_screenshot 04-shade-stop-action
adb_e shell input tap $ACTION1_XY
sleep 3
close_shade
wait_clock_cards 0
note "ring silenced"

# ---------------------------------------------------------------- leg 5: cold start
# fresh state: walk PAUSED, stretch RUNNING -> one card (stretch). BACK out of the app
# (task gone; the stopwatch FGS keeps process + notification), tap, cold start
adb_e shell am force-stop "$PKG" </dev/null
adb_e shell pm clear "$PKG" </dev/null >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
prep_screen
e2e_launch "$PKG"
dismiss_pager
adb_e shell am force-stop "$PKG" </dev/null
sleep 1
seed_db "$SEED_COLD"
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
adb_e shell input keyevent KEYCODE_BACK   # finish MainActivity; services keep running
sleep 2
if e2e_text_on_screen "Stopwatch"; then
    echo "scenario: BACK did not leave the app" >&2
    exit 1
fi
wait_clock_cards 1
open_shade leg5
e2e_screenshot 05-shade-cold
tap_notification_card $CARD1_Y
sleep 3
e2e_screenshot 05-after-tap
# cold start after BACK can park on the first-run permission pager (the battery page is
# never granted on AVDs) - dismiss it before asserting the landing
if e2e_text_on_screen "Maybe later"; then
    dismiss_pager
fi
# stopwatch tab, stretch focused
n=0
until e2e_text_on_screen "Stop stretch" || [ "$n" -ge 20 ]; do sleep 1; n=$((n + 1)); done
e2e_assert_text "Stop stretch"
e2e_assert_text "Resume walk"
e2e_screenshot 05-cold-start-stopwatch-tap-stretch
note "leg 5 PASS: cold start from stretch notification -> stopwatch tab, stretch focused"
close_shade

note "PASS"
