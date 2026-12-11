#!/usr/bin/env bash
# clock: alarms survive an app update - the 2026-10-19 6:30 AM regression.
#
# A package update clears every AlarmManager alarm. BootReceiver only listened
# to BOOT_COMPLETED, so after installing a new APK all alarms stayed dead until
# the next reboot or a manual alarm edit - the user's 6:30 alarm silently
# didn't fire (2026-10-19; clock v17 installed ~10:20 PM the night before).
#
# This scenario seeds an alarm ~110 s out directly into the app's Room
# database, reinstalls the same APK (a package update), and asserts:
#   - MY_PACKAGE_REPLACED re-arms the alarms (alarm_reschedule telemetry)
#   - the alarm actually RINGS (active USAGE_ALARM player)
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

BASE_PKG="${E2E_PKG:?}"
PKG="$(adb_e shell pm list packages | tr -d '\r' | grep -oE "^package:${BASE_PKG}(\.[a-z]+)?" | head -1 | cut -d: -f2)"
[ -n "$PKG" ] || { echo "scenario: $BASE_PKG (or suffixed) not installed" >&2; exit 1; }
note() { echo "scenario: $*" >&2; }
note "testing installed package $PKG"
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
START_TS="$(date -u +%Y-%m-%dT%H:%M:%S)"

# Telemetry assertions query CouchDB as the scoped telemetry user.
# The rig supplies COUCH_URL / COUCH_PASS in the environment (COUCH_USER
# may override the user); the same credentials are entered into the app
# itself through its Settings UI (telemetry-setup.sh).
. "$(dirname "${BASH_SOURCE[0]}")/telemetry-setup.sh"

wait_telemetry() { # TYPE PY_EXPR TIMEOUT_S - PY_EXPR over doc d (payload = p)
    local type="$1" expr="$2" timeout="${3:-40}" waited=0
    while true; do
        if curl -s -m 10 -u "$COUCH_USER:$COUCH_PASS" \
            -H 'Content-Type: application/json' \
            -d '{"selector":{"device":"e2e-clock","type":"'"$type"'","ts":{"$gte":"'"$START_TS"'"}},"limit":20}' \
            "$COUCH_URL/the telemetry database/_find" \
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

alarm_players() { # dumpfile
    grep 'USAGE_ALARM' "$1" | grep -c 'state:started' || true
}

wait_alarm_players() { # NAME EXPECTED TIMEOUT_S
    local name="$1" expected="$2" timeout="${3:-20}" waited=0 f n
    while true; do
        adb_e shell dumpsys audio > "$E2E_OUT/$name.txt" 2>&1
        f="$E2E_OUT/$name.txt"
        n=$(alarm_players "$f")
        [ "$n" -ge "$expected" ] && return 0
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: expected >=$expected USAGE_ALARM players, saw $n (dump: $f)"
            return 1
        fi
        sleep 3
        waited=$((waited + 3))
    done
}

# ---------------------------------------------------------------- preflight
adb_e shell pm clear "$PKG" >/dev/null
adb_e root >/dev/null 2>&1
sleep 2
adb_e wait-for-device
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true

# first launch: create the Room database, dismiss the permission pager
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
e2e_launch "$PKG"
i=0
while [ "$i" -lt 6 ]; do
    if e2e_text_on_screen "Maybe later"; then
        e2e_tap_text "Maybe later"; sleep 1; i=$((i + 1))
    else
        break
    fi
done
sleep 3
# enter the telemetry credentials through the Settings UI: the once-only
# setup. They must survive the package update below without re-entry -
# that is part of what this scenario now proves.
seed_telemetry_credentials
adb_e shell am force-stop "$PKG"
sleep 1

# ------------------------------------------------- seed an alarm into Room
# ~110 s out, daily, enabled. `time` is ms-of-day in the device timezone.
DB_DIR=/data/user_de/0/$PKG/databases
TMPDB=$(mktemp -d)
adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
adb_e shell getprop persist.sys.timezone > "$TMPDB/tz"
TZ_NAME=$(tr -d '\r' < "$TMPDB/tz"); : "${TZ_NAME:=GMT}"
TARGET_EPOCH_MS=$(python3 -c 'import time; print(int(time.time()*1000)+110000)')
python3 - "$TMPDB/com.bnyro.clock" "$TARGET_EPOCH_MS" "$TZ_NAME" <<'PY'
import sqlite3, sys, datetime, zoneinfo
db, target_ms, tz = sys.argv[1], int(sys.argv[2]), sys.argv[3]
t = datetime.datetime.fromtimestamp(target_ms/1000, datetime.timezone.utc).astimezone(zoneinfo.ZoneInfo(tz))
ms_of_day = (t.hour*3600 + t.minute*60 + t.second) * 1000 + t.microsecond // 1000
epoch_day = t.date().toordinal() - datetime.date(1970, 1, 1).toordinal()
cols = """time,label,enabled,days,vibrate,soundName,soundUri,
snoozeEnabled,snoozeMinutes,soundEnabled,vibrationPattern,vibrationPatternName,
dismissedAt,startDate,repeatInterval,repeatUnit,repeatAnchor,repeatDuration,
repeatDurationUnit,endDate,endOccurrences,advanced,uuid,updatedAt,deleted,dirty,originDevice"""
vals = (
    ms_of_day, None, 1, "0,1,2,3,4,5,6", 1, None, None,
    1, 10, 1, "1000,1000,1000,1000,1000", "Default",
    None, epoch_day, 1, "WEEK", "DAY_OF_MONTH", None,
    "DAY", None, None, 0, "e2e-alarm-update-test", 0, 0, 0, "e2e",
)
assert len(cols.split(",")) == len(vals) == 27, (len(cols.split(",")), len(vals))
con = sqlite3.connect(db)
con.execute("insert into alarms (" + cols + ") values (" + ",".join("?" * 27) + ")", vals)
con.commit()
n = con.execute("select count(*) from alarms").fetchone()[0]
con.close()
print(f"seeded alarm at {t.isoformat()} (msOfDay={ms_of_day}); alarms in Room: {n}")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
APP_UID="$(adb_e shell dumpsys package "$PKG" | tr -d '\r' | grep -oE '^ *uid=[0-9]+' | head -1 | grep -oE '[0-9]+')"
adb_e shell "chown ${APP_UID}:${APP_UID} $DB_DIR/com.bnyro.clock; rm -f $DB_DIR/com.bnyro.clock-wal $DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"
note "alarm seeded ~110s out; NOT scheduled anywhere (app never saw it)"

# sanity: nothing armed yet for this package
adb_e shell dumpsys alarm > "$E2E_OUT/alarms-before-update.txt" 2>&1

# --------------------------------------------- part A: the user's real flow
# install the update, then open the app (an app in the force-stopped state gets
# no package broadcasts; on a real phone the app is never stopped, and the user
# opens the app after installing - either path must re-arm the alarms)
note "part A: reinstall the APK (package update), then open the app"
adb_e install -r "$E2E_APK" >/dev/null || { note "FAIL: adb install -r failed"; exit 1; }
sleep 2

adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell input swipe 540 2000 540 200 100   # dismiss keyguard (no PIN set)
adb_e shell input keyevent KEYCODE_BACK        # close any open shade
e2e_launch "$PKG"
i=0
while [ "$i" -lt 6 ]; do
    if e2e_text_on_screen "Maybe later"; then
        e2e_tap_text "Maybe later"; sleep 1; i=$((i + 1))
    else
        break
    fi
done
sleep 2
adb_e shell input keyevent KEYCODE_HOME
sleep 1

# the app-open reschedule (App.onCreate) must have re-armed the alarm
wait_telemetry alarm_reschedule 'p.get("source") == "app_open" and p.get("count", 0) >= 1' 60 || exit 1
note "alarm_reschedule source=app_open recorded"

# and the alarm must actually ring (a bit past its 110 s mark)
if ! wait_alarm_players 01-audio-ringing 1 150; then
    note "FAIL: the seeded alarm never rang after the update"
    exit 1
fi
note "alarm rang after the package update + app open"
e2e_screenshot 01-ringing
adb_e shell am force-stop "$PKG"   # silence the ring

# ------------------------------- part B: the update broadcast on a live app
# with the app merely cached (not force-stopped), MY_PACKAGE_REPLACED must be
# delivered and re-arm the alarms by itself
note "part B: reinstall again while the app is alive (MY_PACKAGE_REPLACED path)"
adb_e shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
sleep 4
adb_e shell input keyevent KEYCODE_HOME
sleep 2
START_TS_B="$(date -u +%Y-%m-%dT%H:%M:%S)"
adb_e install -r "$E2E_APK" >/dev/null || { note "FAIL: second adb install -r failed"; exit 1; }
if ! wait_telemetry alarm_reschedule \
        'p.get("source") == "update" and p.get("count", 0) >= 1' 90; then
    note "FAIL: MY_PACKAGE_REPLACED did not re-arm the alarms"
    exit 1
fi
note "alarm_reschedule source=update recorded - receiver fired on the update"
adb_e shell am force-stop "$PKG"

# ------------------------- part C: a snoozed alarm keeps its snooze instant
# the rescheduler must honor a live snooze: re-arm at snoozeUntil, not at the
# nominal occurrence (and never un-snooze by ringing early or late)
note "part C: snoozed occurrence survives the update"
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell input swipe 540 2000 540 200 100
adb_e shell input keyevent KEYCODE_BACK
e2e_launch "$PKG"
i=0
while [ "$i" -lt 6 ]; do
    if e2e_text_on_screen "Maybe later"; then
        e2e_tap_text "Maybe later"; sleep 1; i=$((i + 1))
    else
        break
    fi
done
sleep 2
adb_e shell am force-stop "$PKG"
sleep 1

TMPDB=$(mktemp -d)
adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
TZ_NAME=$(adb_e shell getprop persist.sys.timezone | tr -d '\r'); : "${TZ_NAME:=GMT}"
python3 - "$TMPDB/com.bnyro.clock" "$TZ_NAME" <<'PY'
import sqlite3, sys, datetime, zoneinfo
db, tz = sys.argv[1], zoneinfo.ZoneInfo(sys.argv[2])
now_ms = int(datetime.datetime.now(tz).timestamp() * 1000)
nominal_ms = now_ms + 120000          # nominal occurrence: 2 min out
snooze_ms = now_ms + 45000            # snoozed to 45 s out
t = datetime.datetime.fromtimestamp(nominal_ms / 1000, tz)
ms_of_day = (t.hour * 3600 + t.minute * 60 + t.second) * 1000
epoch_day = t.date().toordinal() - datetime.date(1970, 1, 1).toordinal()
cols = """time,label,enabled,days,vibrate,soundName,soundUri,
snoozeEnabled,snoozeMinutes,soundEnabled,vibrationPattern,vibrationPatternName,
dismissedAt,startDate,repeatInterval,repeatUnit,repeatAnchor,repeatDuration,
repeatDurationUnit,endDate,endOccurrences,advanced,uuid,updatedAt,deleted,dirty,originDevice"""
vals = (
    ms_of_day, None, 1, "0,1,2,3,4,5,6", 1, None, None,
    1, 10, 1, "1000,1000,1000,1000,1000", "Default",
    None, epoch_day, 1, "WEEK", "DAY_OF_MONTH", None,
    "DAY", None, None, 0, "e2e-snooze-test", 0, 0, 0, "e2e",
)
con = sqlite3.connect(db)
con.execute("insert into alarms (" + cols + ") values (" + ",".join("?" * 27) + ")", vals)
con.execute(
    "insert into occurrences (id,alarmId,at,status,snoozeUntil,updatedAt,deleted,dirty,originDevice)"
    " values (?,?,?,?,?,?,?,?,?)",
    ("e2e-snooze-test." + str(nominal_ms), "e2e-snooze-test", nominal_ms, "snoozed", snooze_ms, 0, 0, 0, "e2e"),
)
con.commit()
con.close()
print(f"seeded snoozed alarm: nominal +120s, snooze ring +45s (tz {tz})")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
adb_e shell "chown ${APP_UID}:${APP_UID} $DB_DIR/com.bnyro.clock; rm -f $DB_DIR/com.bnyro.clock-wal $DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

adb_e install -r "$E2E_APK" >/dev/null || { note "FAIL: part C install failed"; exit 1; }
adb_e shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
sleep 3
adb_e shell input keyevent KEYCODE_HOME
# the ring must arrive at the SNOOZE instant (~45 s after seed + install/open
# latency): well before the 2-min nominal occurrence, and no other schedule exists
if ! wait_alarm_players 02-snooze-ringing 1 90; then
    note "FAIL: snoozed alarm did not ring at its snooze instant"
    exit 1
fi
note "snoozed alarm rang at the snooze instant, not the nominal occurrence"
e2e_screenshot 02-snooze-ringing
adb_e shell am force-stop "$PKG"

note "ALL PASS"
