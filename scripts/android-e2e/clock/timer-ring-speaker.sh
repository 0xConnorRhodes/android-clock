#!/usr/bin/env bash
# clock: timer ring end-to-end - the "YouTube in headphones" scenario.
#
# Verifies, on a real (emulated) device:
#   1. a backgrounded timer that expires actually starts a ring:
#      an active USAGE_ALARM player exists while ringing
#      (AudioDeviceHelper.startOnSpeaker path - speaker-pinned),
#      and the service holds audio focus (what pauses headphone media).
#   2. Stop on the ringing notification ends the player.
#   3. replication of the 2026-10-18 incident: a Stop while the timer is
#      still RUNNING (before expiry) cancels the ring entirely - no
#      USAGE_ALARM player ever appears - and is visible in telemetry as
#      timer_stop_broadcast{state:running}.
# Plus telemetry assertions from CouchDB (device=e2e-clock, debug builds
# are tagged and never sync, so this run can't touch real clock state).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

BASE_PKG="${E2E_PKG:?}"
# the debug build carries an applicationIdSuffix (".debug"); resolve what is
# actually installed (exact id first, suffixed id second)
PKG="$(adb_e shell pm list packages | tr -d '\r' | grep -oE "^package:${BASE_PKG}(\.[a-z]+)?" | head -1 | cut -d: -f2)"
[ -n "$PKG" ] || { echo "scenario: $BASE_PKG (or suffixed) not installed" >&2; exit 1; }
note "testing installed package $PKG"
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
START_TS="$(date -u +%Y-%m-%dT%H:%M:%S)"


# ---------------------------------------------------------------- helpers
# Exact-text tap: the keypad digits ("0".."9") are substrings of the time
# display ("0:02") and preset chips ("10m"), so substring matching is unsafe.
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

# expand the collapsed notification containing TEXT so its action buttons
# become visible (newer Android hides actions behind an Expand chevron)
e2e_expand_notification() { # TEXT
    local xy
    xy=$(e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
nodes = list(re.finditer(r"<node [^>]*>", xml))
anchor = None
for i, n in enumerate(nodes):
    if target in n.group(0):
        anchor = i
if anchor is None:
    sys.exit(f"anchor not found: {target}")
for n in nodes[anchor:]:
    if "Expand" in n.group(0):
        bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", n.group(0))
        if bm:
            print((int(bm.group(1)) + int(bm.group(3))) // 2, (int(bm.group(2)) + int(bm.group(4))) // 2)
            sys.exit(0)
sys.exit("no Expand chevron after anchor")
')
    adb_e shell input tap $xy
    sleep 1
}

audio_dump() { # NAME -> file
    adb_e shell dumpsys audio > "$E2E_OUT/$1.txt" 2>&1
    echo "$E2E_OUT/$1.txt"
}

# count of active USAGE_ALARM players (the timer ring)
alarm_players() { # dumpfile
    grep 'USAGE_ALARM' "$1" | grep -c 'state:started' || true
}

wait_alarm_players() { # NAME EXPECTED TIMEOUT_S
    local name="$1" expected="$2" timeout="${3:-20}" waited=0 f n
    while true; do
        f=$(audio_dump "$name")
        n=$(alarm_players "$f")
        [ "$n" -ge "$expected" ] && return 0
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: expected >=$expected USAGE_ALARM players, saw $n (dump: $f)"
            return 1
        fi
        sleep 2
        waited=$((waited + 2))
    done
}

# focus stack entry for our package (the request that pauses headphone media).
# scoped to the stack section only: the dumpsys "Events log" below it records
# every historical request/abandon and must not count as holding focus.
has_focus() { # dumpfile
    awk 'tolower($0) ~ /audio focus stack/ {seen=1} tolower($0) ~ /events log/ {seen=0} seen && /'"$PKG"'/ {found=1} END {exit !found}' "$1"
}

# wait for a telemetry doc from THIS run (device=e2e-clock) matching type+jsonpath
wait_telemetry() { # TYPE PY_EXPR TIMEOUT_S  - PY_EXPR over doc d (payload = d["payload"])
    local type="$1" expr="$2" timeout="${3:-40}" waited=0
    while true; do
        if curl -s -m 10 -u "$COUCH_USER:$COUCH_PASS" \
            -H 'Content-Type: application/json' \
            -d '{"selector":{"device":"e2e-clock","type":"'"$type"'","ts":{"$gte":"'"$START_TS"'"}},"limit":20}' \
            https://db.example.invalid/the telemetry database/_find \
            | TYPE="$type" EXPR="$expr" python3 -c '
import os, sys, json
docs = json.load(sys.stdin).get("docs", [])
expr = os.environ["EXPR"]
for d in docs:
    try:
        if eval(expr, {}, {"d": d, "p": d.get("payload", {})}):
            print(json.dumps(d.get("payload", {}))[:200]); sys.exit(0)
    except Exception:
        pass
sys.exit(1)
'; then
            return 0
        fi
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: telemetry $type matching [$expr] not found within ${timeout}s"
            return 1
        fi
        sleep 3
        waited=$((waited + 3))
    done
}

# ---------------------------------------------------------------- preflight

# CouchDB creds for telemetry assertions. The password is no longer a
# literal in the app's build file (the build reads it from the machine's secret store),
# so fall back to the secret store when the regex finds nothing.
read -r COUCH_USER COUCH_PASS < <(python3 - "$REPO/app/build.gradle.kts" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
u = re.search(r'COUCH_USER",\s*"\\?"([^"\\]+)', t)
p = re.search(r'COUCH_PASSWORD",\s*"\\?"([^"\\]+)', t)
print((u.group(1) if u else ""), (p.group(1) if p else ""))
PY
)
if [ -z "$COUCH_PASS" ]; then
    COUCH_PASS="${COUCH_PASS:-}"
fi
[ -n "$COUCH_USER" ] && [ -n "$COUCH_PASS" ] || { echo "scenario: could not parse couch creds" >&2; exit 1; }

# deterministic state: wipe app data, then seed prefs (numpad picker, no
# example chips - "10m" contains "0" and collides with the digit buttons)
adb_e shell pm clear "$PKG" >/dev/null
adb_e root >/dev/null 2>&1
sleep 2
adb_e wait-for-device
adb_e shell "mkdir -p /data/user_de/0/$PKG/shared_prefs"
# app prefs live in the upstream ClockYou file "clock_you" (Preferences.kt),
# read from device-protected storage
adb_e shell "cat > /data/user_de/0/$PKG/shared_prefs/clock_you.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="timerUsePicker">NUMBER_PAD</string>
    <boolean name="timerShowExamples" value="false" />
</map>
XML
APP_UID="$(adb_e shell dumpsys package "$PKG" | tr -d '\r' | grep -oE '^ *uid=[0-9]+' | head -1 | grep -oE '[0-9]+')"
[ -n "$APP_UID" ] || { note "FAIL: could not resolve app uid"; exit 1; }
adb_e shell "chown -R ${APP_UID}:${APP_UID} /data/user_de/0/$PKG/shared_prefs"
adb_e shell "chmod 771 /data/user_de/0/$PKG/shared_prefs; chmod 660 /data/user_de/0/$PKG/shared_prefs/clock_you.xml"

# notifications + exact alarms + a screen that stays awake while we wait
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
# SCHEDULE_EXACT_ALARM is an appop: without it every timer silently fails
# to schedule (SecurityException in scheduleExpiry)
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true

logcat_clear() { adb_e logcat -c 2>/dev/null || true; }
logcat_save() { adb_e logcat -d > "$E2E_OUT/$1.log" 2>/dev/null || true; }

prep_screen() {
    # deterministic surface: screen awake, keyguard swiped away, shade closed
    adb_e shell input keyevent KEYCODE_WAKEUP
    adb_e shell input swipe 540 2000 540 200 100   # dismiss keyguard (no PIN set)
    adb_e shell input keyevent KEYCODE_BACK       # close any open shade
    sleep 1
}

open_shade() {
    # API 35 has no `cmd statusbar expand-notifications`; a deliberate slow
    # swipe from the top edge pulls the shade down
    adb_e shell input swipe 540 30 540 1500 400
    sleep 2
    # keep what the shade actually showed for post-mortems
    e2e_dump > "$E2E_OUT/shade-$1.txt" 2>/dev/null || true
}

close_shade() {
    adb_e shell input keyevent KEYCODE_BACK
    sleep 1
}

set_timer_20s() {
    prep_screen
    e2e_launch "$PKG"   # monkey launch: component names live in the base
                         # namespace, so pkg/.Activity would miss with a suffixed id
    # dismiss the first-run permission pager (exact alarm etc.) - every
    # "Maybe later" advances a page until the gate closes
    local i=0
    while [ "$i" -lt 6 ]; do
        if e2e_text_on_screen "Maybe later"; then
            e2e_tap_text "Maybe later"
            sleep 1
            i=$((i + 1))
        else
            break
        fi
    done
    e2e_wait_text "Timer" 30
    e2e_tap_text "Timer"          # bottom nav to the timer tab
    sleep 1
    e2e_tap_exact "2"
    e2e_tap_exact "0"
    # Overlay reachability (lib.sh): the timer picker's Start control must
    # be fully on screen with no scrolling before it is tapped.
    e2e_assert_fully_visible "Start"
    e2e_tap_exact "Start"
    sleep 2
    e2e_screenshot "$1-set"
    adb_e shell input keyevent KEYCODE_HOME
    sleep 1
}

# ============================ part 1: the ring ============================
logcat_clear
note "part 1: set 20s timer, background, expect a real ring"
set_timer_20s 01

sleep 30   # 20 s timer + margin; ring loops until stopped

# the ring is an active USAGE_ALARM player routed via AudioDeviceHelper
wait_alarm_players 01-audio-ringing 1 20 || exit 1
note "USAGE_ALARM player active while ringing"

# audio focus is held for the ring (this is what pauses headphone media)
focus_ok=0
for i in 1 2 3 4 5; do
    f=$(audio_dump 01-focus)
    if has_focus "$f"; then focus_ok=1; break; fi
    sleep 2
done
[ "$focus_ok" = 1 ] || { note "FAIL: no audio focus stack entry for $PKG (dump: $f)"; exit 1; }
note "audio focus held by the ringing service"

# ringing notification with Stop action (actions hide behind Expand)
adb_e shell input keyevent KEYCODE_WAKEUP
open_shade 01
e2e_wait_text "Timer finished" 15
e2e_expand_notification "Timer finished"
e2e_screenshot 01-ringing-notification
e2e_tap_text "Stop"
close_shade
sleep 3

# ring must be gone
f=$(audio_dump 01-audio-stopped)
n=$(alarm_players "$f")
[ "$n" -eq 0 ] || { note "FAIL: $n USAGE_ALARM players still active after Stop (dump: $f)"; exit 1; }
note "ring stopped cleanly"

# ==================== part 2: replicate the 2026-10-18 incident ============
# a Stop while the timer is still RUNNING (before expiry) must cancel the
# ring entirely: no player, no notification, and telemetry proves what
# happened. 60 s timer (long margin so nothing races the expiry).
#
# uiautomator is useless while the timer runs: the running notification's
# ticking chronometer keeps the accessibility tree from ever idling, so
# dumps come back empty. This half therefore drives the exact same stop
# path (ACTION_STOP broadcast) without the UI: root delivers it on the
# emulator (the receiver is NOT_EXPORTED, so only root/the app itself can).
logcat_clear
note "part 2: set 60s timer, stop it while running, expect NO ring"
prep_screen
e2e_launch "$PKG"
e2e_wait_text "Timer" 30
e2e_tap_text "Timer"
sleep 1
e2e_tap_exact "6"
e2e_tap_exact "0"
e2e_tap_exact "Start"
sleep 2
e2e_screenshot 02-set
adb_e shell input keyevent KEYCODE_HOME
sleep 1

sleep 6   # still ~54 s before expiry - same shape as the incident

# the running notification exists (deterministic, no uiautomator)
adb_e shell dumpsys notification --noredact > "$E2E_OUT/02-notif-running.txt" 2>&1
grep -q "timer_live" "$E2E_OUT/02-notif-running.txt" || {
    note "FAIL: running notification not found in dumpsys notification"
    exit 1
}
note "running notification posted"

# timer id straight from the app's Room table (root), then the same
# ACTION_STOP broadcast the notification's Stop button sends
DB_DIR=/data/user_de/0/$PKG/databases
TMPDB=$(mktemp -d)
adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
TIMER_ID=$(python3 -c '
import sqlite3, sys
con = sqlite3.connect("'"$TMPDB"'/com.bnyro.clock")
rows = con.execute(
    "select localId from timers where deleted = 0 and state = ?", ("running",)
).fetchall()
con.close()
if not rows:
    sys.exit("no running timer row in Room")
print(rows[0][0])
')
rm -rf "$TMPDB"
note "stopping running timer id=$TIMER_ID"
adb_e shell am broadcast -a com.bnyro.clock.UPDATE_STATE -p "$PKG" --es action stop --ei id "$TIMER_ID" >/dev/null
sleep 2

sleep 23   # a healthy uncancelled 60 s timer would STILL be running now

f=$(audio_dump 02-audio-after-stop)
n=$(alarm_players "$f")
[ "$n" -eq 0 ] || { note "FAIL: premature stop rang anyway: $n USAGE_ALARM players (dump: $f)"; exit 1; }
if has_focus "$f"; then
    note "FAIL: focus still held long after the stop (dump: $f)"
    exit 1
fi
adb_e shell dumpsys notification --noredact > "$E2E_OUT/02-notif-after-stop.txt" 2>&1
grep -q "android.requestPromotedOngoing=Boolean (true)" "$E2E_OUT/02-notif-after-stop.txt" && {
    note "FAIL: running notification survived the stop"
    exit 1
}
note "no ring after the premature stop, as designed"

# ========================= part 3: telemetry proof =========================
note "part 3: telemetry assertions (device=e2e-clock)"
wait_telemetry timer_expire 'p.get("src") == "alarm"' || exit 1
note "timer_expire src=alarm recorded"
wait_telemetry speaker_guard 'd["payload"].get("source") == "timer" and p.get("outcome") in ("speaker", "no_speaker", "unconfirmed")' || exit 1
note "speaker_guard outcome recorded for the timer ring"
wait_telemetry timer_stop_broadcast 'p.get("state") == "ringing"' || exit 1
note "timer_stop_broadcast state=ringing recorded"
wait_telemetry timer_stop_broadcast 'p.get("state") == "running" and p.get("remainingMs", 0) > 0' || exit 1
note "timer_stop_broadcast state=running recorded (the incident signature)"

logcat_save logcat
e2e_screenshot 03-final
note "ALL PASS"
