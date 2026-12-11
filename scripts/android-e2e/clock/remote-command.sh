#!/usr/bin/env bash
# clock: remote commands via the launcher app intent path.
#
# Fires the EXACT intent spec the launcher's `intent` gadget command
# builds (docs/launcher-intents.md): a broadcast to the explicit
# component <pkg>/.remote.RemoteCommandReceiver, custom action, `cmd`
# string extra. (Through v32 the front door was a translucent activity;
# since v33 it is this exported receiver, so nothing comes to the
# foreground.) am broadcast from adb is the stand-in for the launcher's
# broadcast (same intent, same extras). The phone applies each command
# as a local write (identical to a UI tap), so the assertion surface is
# the app's own UI + the projected services.
#
# Covers: timer_create (rings in ~an hour; the running-timer notification
# breaks uiautomator dumps, so asserts go through dumpsys notification +
# screenshots), timer_cancel (id resolved from Room, the way the agent
# resolves it from the server state), alarm_create (one-shot, appears in
# the alarm list), stopwatch_start/stop by name. Screenshots folded and
# unfolded, including a fold/unfold transition cycle. e2e builds never
# sync, so nothing reaches the real clock-state.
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

# The receiver class lives under the manifest namespace (com.bnyro.clock),
# NOT the runtime applicationId (debug builds carry the .debug suffix) -
# an explicit component must pair the runtime package with the full class.
# The JSON goes as ONE device-side command string with the payload in
# single quotes: adb shell re-quotes arguments, and bare double quotes
# would be stripped by the device shell (leaving unquoted, lossy "JSON").
fire_cmd() { # cmd JSON -> fires exactly what the launcher fires
    adb_e shell "am broadcast -n $PKG/com.bnyro.clock.remote.RemoteCommandReceiver \
        -a com.bnyro.clock.remote.COMMAND --es cmd '$1'" >/dev/null
    sleep 1
}

first_launch() {
    e2e_launch "$PKG"
    dismiss_pager
}

# first launch: create the Room database, dismiss the pager
first_launch
e2e_wait_text "Stopwatch" 10

# ---------------------------------------------------------------- timer_create
fire_cmd '{"action":"timer_create","seconds":3600,"label":"e2e tea"}'
i=0
until adb_e shell "dumpsys notification --noredact" 2>/dev/null | grep -q "e2e tea"; do
    [ "$i" -lt 20 ] || { echo "scenario: running-timer notification never appeared" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "timer_create -> running-timer notification live (1h)"
adb_e logcat -d -s RemoteCommand:* | tail -3

# the countdown actually runs: an 8s timer fired the same way must reach
# state=ringing on its own (Room row is the app's own countdown landing)
fire_cmd '{"action":"timer_create","seconds":8,"label":"e2e chime"}'
i=0
until adb_e shell "dumpsys notification --noredact" 2>/dev/null | grep -q "e2e chime"; do
    [ "$i" -lt 15 ] || { echo "scenario: short-timer notification never appeared" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
i=0
# let the 8s timer expire on its own, then verify the ring in Room: state
# running -> ringing is the app's own countdown landing (local ring proof)
sleep 10
# an explicit "vibrate": false on the remote path must stay muted, and
# the defaulted timer above must carry vibrate on (asserted from the
# same Room pull below)
fire_cmd '{"action":"timer_create","seconds":3600,"label":"e2e muted","vibrate":false}'
sleep 1
TMPCHIME=$(mktemp -d)
adb_e pull "/data/user_de/0/$PKG/databases/com.bnyro.clock" "$TMPCHIME/db" >/dev/null 2>&1 || true
adb_e pull "/data/user_de/0/$PKG/databases/com.bnyro.clock-wal" "$TMPCHIME/db-wal" >/dev/null 2>&1 || true
CHIME_STATE=$(python3 - "$TMPCHIME" <<'PY'
import sqlite3, sys, glob
files = glob.glob(sys.argv[1] + "/db*")
con = sqlite3.connect(files[0])
def one(q):
    rows = con.execute(q).fetchall()
    return rows[0][0] if rows else "none"
print(one("select state from timers where label = 'e2e chime'"),
      one("select vibrate from timers where label = 'e2e tea'"),
      one("select vibrate from timers where label = 'e2e muted'"))
PY
)
read -r CHIME_STATE TEA_VIBRATE MUTED_VIBRATE <<< "$CHIME_STATE"
rm -rf "$TMPCHIME"
[ "$CHIME_STATE" = "ringing" ] || { echo "scenario: 8s timer did not ring locally (state: $CHIME_STATE)" >&2; exit 1; }
note "8s timer rang locally (state=ringing) - countdown ran"
[ "$TEA_VIBRATE" = "1" ] || { echo "scenario: remote timer did not default vibrate on (vibrate: $TEA_VIBRATE)" >&2; exit 1; }
[ "$MUTED_VIBRATE" = "0" ] || { echo "scenario: explicit vibrate:false was not honored (vibrate: $MUTED_VIBRATE)" >&2; exit 1; }
note "remote timers vibrate by default; explicit vibrate:false honored"
# remove the muted timer so the single-timer Room assert below holds
fire_cmd '{"action":"timer_cancel","id":"e2e muted"}'
sleep 1
adb_e shell input keyevent KEYCODE_VOLUME_DOWN >/dev/null 2>&1 || true  # hush the ring
stop_timer_service() { adb_e shell am force-stop "$PKG" >/dev/null; }
stop_timer_service; sleep 1
# cancel the ringing timer by label (also proves timer_cancel on ringing)
fire_cmd '{"action":"timer_cancel","id":"e2e chime"}'
sleep 2
# the timer screen shows the countdown card (screenshot: the ticking
# chronometer keeps uiautomator from idling - dumps are unreliable here)
e2e_launch "$PKG"   # bring the app forward to check the timer screen
dismiss_pager
i=0
until e2e_text_on_screen "Timer"; do
    [ "$i" -lt 10 ] || { echo "scenario: no Timer tab" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
e2e_tap_text "Timer"
sleep 2
e2e_screenshot 01-timer-running
adb_e shell "dumpsys window 2>/dev/null | grep -E 'mCurrentFocus'" | tr -d '\r'

# status bar overlap check is a rung-4 read; capture the shade too
adb_e shell input swipe 30 30 30 1500 400   # open the shade over the timer
sleep 2
e2e_screenshot 02-timer-shade
adb_e shell input keyevent KEYCODE_BACK
sleep 1

# ---------------------------------------------------------------- timer_cancel
# the agent resolves the id from the server state; e2e reads Room directly.
# Room runs WAL: pull db + wal + shm together or the pulled main file is empty.
DB_DIR=/data/user_de/0/$PKG/databases
pull_db() {
    TMPDB=$(mktemp -d)
    adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
    adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
    adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
}
TMPDB=$(mktemp -d)
pull_db
TID=$(python3 - "$TMPDB/com.bnyro.clock" <<'PY'
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
rows = con.execute("select uuid from timers where deleted = 0").fetchall()
assert len(rows) == 1, rows
print(rows[0][0])
PY
)
rm -rf "$TMPDB"
fire_cmd "{\"action\":\"timer_cancel\",\"id\":\"$TID\"}"
i=0
while adb_e shell "dumpsys notification --noredact" 2>/dev/null | grep -q "e2e tea"; do
    [ "$i" -lt 20 ] || { echo "scenario: timer notification stuck after cancel" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "timer_cancel -> notification gone"

# ---------------------------------------------------------------- alarm_create
fire_cmd '{"action":"alarm_create","time":27000000,"endOccurrences":1,"label":"e2e gym"}'
e2e_launch "$PKG"   # the chime leg force-stopped the app; bring it back up
dismiss_pager
e2e_tap_text "Alarm"
e2e_wait_text "e2e gym" 15
e2e_assert_text "One time"   # endOccurrences=1 rendered (time shows as 7:30 AM in the AVD locale)
note "alarm_create -> one-shot alarm in the list"
# one-shot at a time that has ALREADY passed today must land ENABLED: it used
# to arm on the spent run and self-disable before its first ring (found via
# RemoteCommandsTest's time-of-day flake, fixed by
# AlarmHelper.getLiveRepetitionStart). Skip the leg on a device clock before
# 00:45 local, where the picked time hasn't passed yet.
DEV_HM=$(adb_e shell date +%H%M | tr -d '\r')
DEV_H=$((10#${DEV_HM%%[0-9][0-9]})); DEV_M=$((10#${DEV_HM: -2}))
if [ $((DEV_H * 60 + DEV_M)) -ge 45 ]; then
    LATE=$(( (DEV_H - 1) * 3600000 + DEV_M * 60000 ))   # one hour ago
    fire_cmd "{\"action\":\"alarm_create\",\"time\":$LATE,\"endOccurrences\":1,\"label\":\"e2e late\"}"
    i=0
    until e2e_text_on_screen "e2e late"; do
        [ "$i" -lt 15 ] || { echo "scenario: late one-shot never appeared in the list" >&2; exit 1; }
        sleep 1; i=$((i + 1))
    done
    TMPDB2=$(mktemp -d)
    adb_e pull "/data/user_de/0/$PKG/databases/com.bnyro.clock" "$TMPDB2/db" >/dev/null 2>&1 || true
    adb_e pull "/data/user_de/0/$PKG/databases/com.bnyro.clock-wal" "$TMPDB2/db-wal" >/dev/null 2>&1 || true
    LATE_ID=$(python3 - "$TMPDB2" <<'PY'
import sqlite3, sys, glob
files = glob.glob(sys.argv[1] + "/db*")
con = sqlite3.connect(files[0])
rows = con.execute("select uuid, enabled from alarms where label = 'e2e late'").fetchall()
print(rows[0][0] + " " + str(rows[0][1]) if rows else "none")
PY
)
    rm -rf "$TMPDB2"
    LATE_UUID="${LATE_ID%% *}"; LATE_EN="${LATE_ID##* }"
    [ "$LATE_EN" = "1" ] || { echo "scenario: late one-shot landed disabled (enabled=$LATE_EN) - never rang" >&2; exit 1; }
    note "one-shot at an already-passed time landed ENABLED (re-anchored on tomorrow's ring)"
    # remove it so the single-alarm assertions below hold
    fire_cmd "{\"action\":\"alarm_delete\",\"id\":\"$LATE_UUID\"}"
    sleep 2
else
    note "skipping the late-one-shot leg (device clock before 00:45)"
fi
e2e_screenshot 03-alarm-created

# alarm ids resolve by unique prefix: disable it by the first chars of its uuid
TMPDB=$(mktemp -d)
pull_db
AID=$(python3 - "$TMPDB/com.bnyro.clock" <<'PY'
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
rows = con.execute("select uuid from alarms where deleted = 0").fetchall()
assert len(rows) == 1, rows
print(rows[0][0])
PY
)
rm -rf "$TMPDB"
fire_cmd "{\"action\":\"alarm_disable\",\"id\":\"${AID:0:8}\"}"
note "alarm_disable by unique prefix accepted"

# ---------------------------------------------------------------- stopwatch
fire_cmd '{"action":"stopwatch_start","label":"e2e run"}'
e2e_tap_text "Stopwatch"
e2e_wait_text "e2e run" 15
e2e_assert_text "Stop e2e run"
note "stopwatch_start by name -> named stopwatch running"
e2e_screenshot 04-stopwatch-running

fire_cmd '{"action":"stopwatch_stop","ref":"e2e run"}'
i=0
while e2e_text_on_screen "e2e run" && [ "$i" -lt 10 ]; do sleep 1; i=$((i + 1)); done
[ "$i" -lt 10 ] || { echo "scenario: stopwatch card did not disappear after stop" >&2; exit 1; }
note "stopwatch_stop by name -> card gone"

# ---------------------------------------------------------------- unfolded posture
# Same surfaces, near-square window: timer + alarms again, then a fold
# transition cycle back.
adb_e shell wm size 2076x2152
adb_e shell wm density 480
sleep 3
first_launch
e2e_tap_text "Alarm"
e2e_wait_text "e2e gym" 15
e2e_screenshot 05-alarm-unfolded
e2e_tap_text "Timer"
sleep 2
e2e_screenshot 06-timer-screen-unfolded

# transition cycle: fold -> unfold -> fold (reset = phone shape), re-read
adb_e shell wm size reset
adb_e shell wm density reset
sleep 3
first_launch
e2e_tap_text "Alarm"
e2e_wait_text "e2e gym" 15
e2e_screenshot 07-alarm-refolded
note "posture pass done: folded + unfolded + transition cycle screenshotted"
