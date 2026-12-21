#!/usr/bin/env bash
# clock: speaker-only ring verification (dual-output rollback, v45).
#
# The dual-output feature (Bluetooth headset copy + "Bluetooth volume"
# slider) was REMOVED: alarm/timer audio rings ONLY out of the phone
# speaker at system alarm volume, never through a connected Bluetooth
# device. This scenario proves the restored behavior on the AVD:
#   1. the "Bluetooth volume" setting row is GONE from Settings
#      (checked in BOTH fold postures, with status-bar legibility);
#   2. a timer rings from the speaker: exactly ONE started USAGE_ALARM
#      player (folded posture);
#   3. an alarm rings from the speaker: exactly ONE started USAGE_ALARM
#      player (unfolded posture);
#   4. during rings, logcat shows NO ClockRinger lines - the headset-copy
#      player, its routing guard and its logging existed only for the
#      removed feature, so any line would mean dual-output code survived.
# The connected-headset case (media on a headset pauses; ring stays on the
# speaker) needs real Bluetooth hardware and is verified on the the test phone.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

note() { echo "scenario: $*" >&2; }

BASE_PKG="${E2E_PKG:?}"
PKG="$(adb_e shell pm list packages | tr -d '\r' | grep -oE "^package:${BASE_PKG}(\.[a-z]+)?" | head -1 | cut -d: -f2)"
[ -n "$PKG" ] || { echo "scenario: $BASE_PKG (or suffixed) not installed" >&2; exit 1; }
note "testing installed package $PKG"

# ---------------------------------------------------------------- preflight
adb_e shell pm clear "$PKG" >/dev/null
adb_e root >/dev/null 2>&1
sleep 2
adb_e wait-for-device
adb_e shell "mkdir -p /data/user_de/0/$PKG/shared_prefs"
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

adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true

logcat_clear() { adb_e logcat -c 2>/dev/null || true; }
logcat_save() { adb_e logcat -d > "$E2E_OUT/$1.log" 2>/dev/null || true; }

prep_screen() {
    adb_e shell input keyevent KEYCODE_WAKEUP
    adb_e shell input swipe 540 2000 540 200 100
    adb_e shell input keyevent KEYCODE_BACK
    sleep 1
}

# launch app, dismiss the first-run pager, land on the Settings screen.
# The settings gear is an unlabelled icon (rolled back with the dual-output
# feature): tap it by position - top bar's right edge, aligned with the tab
# title's vertical center.
open_settings() {
    prep_screen
    e2e_launch "$PKG"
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
    local W TY
    W=$(adb_e shell wm size | tr -d '\r' | grep -oE '[0-9]+x[0-9]+' | tail -1 | cut -dx -f1)
    TY=$(e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"(Alarm|Clock|Timer|Stopwatch)\"", tag)
    if not tm:
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    y1, y2 = int(bm.group(2)), int(bm.group(4))
    if y1 < 400:  # top-bar title only
        print((y1 + y2) // 2)
        break
')
    [ -n "$TY" ] || { note "FAIL: could not locate the top-bar title"; exit 1; }
    adb_e shell input tap $(( W - 70 )) "$TY"
    e2e_wait_text "Theme" 20   # first row of the Settings screen
    sleep 1
}

# Exact-text tap: keypad digits are substrings of the time display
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
    adb_e shell input tap "$xy"
    sleep 1
}

# --------------------------------------- part 1: slider is gone, both postures
note "part 1: the Bluetooth volume setting row is gone from Settings"
open_settings
# scroll THROUGH the settings screen where the slider used to live (the
# alarm section) and assert the row never appears
slider_seen=0
for i in 1 2 3 4 5 6; do
    adb_e shell uiautomator dump /sdcard/d.xml >/dev/null 2>&1
    sleep 0.5
    if adb_e shell "cat /sdcard/d.xml" | grep -q "Bluetooth volume"; then
        slider_seen=1
        break
    fi
    adb_e shell input swipe 540 1700 540 700 300
    sleep 1
done
[ "$slider_seen" = 0 ] || { note "FAIL: 'Bluetooth volume' row still present in Settings"; exit 1; }
note "no Bluetooth volume row after scrolling the settings screen"
posture_shot() { # TAG
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}
posture_shot 01-settings-folded
_e2e_unfold
open_settings
slider_seen=0
for i in 1 2 3 4 5 6; do
    adb_e shell uiautomator dump /sdcard/d.xml >/dev/null 2>&1
    sleep 0.5
    if adb_e shell "cat /sdcard/d.xml" | grep -q "Bluetooth volume"; then
        slider_seen=1
        break
    fi
    adb_e shell input swipe 1040 1600 1040 600 300
    sleep 1
done
[ "$slider_seen" = 0 ] || { note "FAIL: 'Bluetooth volume' row still present (unfolded)"; exit 1; }
posture_shot 02-settings-unfolded
_e2e_posture_reset
note "settings: slider absent in both postures, status bars legible"

# ------------------- part 2: timer rings on the speaker (folded posture)
audio_started_players() { # dumpfile -> count of started USAGE_ALARM players
    grep 'USAGE_ALARM' "$1" | grep -c 'state:started' || true
}
wait_players() { # NAME EXACT TIMEOUT_S - exactly N started USAGE_ALARM players
    local name="$1" exact="$2" timeout="${3:-20}" waited=0 n
    while true; do
        adb_e shell dumpsys audio > "$E2E_OUT/$name.txt" 2>&1
        n=$(audio_started_players "$E2E_OUT/$name.txt")
        [ "$n" -eq "$exact" ] && return 0
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: expected exactly $exact started USAGE_ALARM players, saw $n (dump: $E2E_OUT/$name.txt)"
            return 1
        fi
        sleep 2
        waited=$((waited + 2))
    done
}
assert_speaker_routed() { # DUMPFILE LABEL
    grep 'USAGE_ALARM' "$1" | grep 'state:started' | grep -qE 'deviceId:2( |$)' || {
        note "FAIL: $2 not routed to the builtin speaker (deviceId:2)"
        grep -m1 'state:started.*USAGE_ALARM' "$1"
        return 1
    }
}
no_second_player_log() { # LABEL - no ClockRinger lines during the ring
    if adb_e logcat -d 2>/dev/null | grep -q "ClockRinger"; then
        note "FAIL: $2: ClockRinger lines present (headset-copy code survived)"
        adb_e logcat -d 2>/dev/null | grep ClockRinger | head -5
        return 1
    fi
}

note "part 2: 20s timer rings on the speaker (folded posture), exactly ONE player"
logcat_clear
_e2e_posture_reset
prep_screen
e2e_launch "$PKG"
e2e_wait_text "Timer" 30
e2e_tap_text "Timer"
sleep 1
e2e_tap_exact "2"
e2e_tap_exact "0"
e2e_tap_exact "Start"
sleep 2
adb_e shell input keyevent KEYCODE_HOME
sleep 30
wait_players 04-timer-ring 1 20 || exit 1
assert_speaker_routed "$E2E_OUT/04-timer-ring.txt" "timer ring" || exit 1
no_second_player_log "timer ring" || exit 1
note "timer ring: one player on the speaker, no headset-copy logging"
adb_e shell input keyevent KEYCODE_WAKEUP
# the top-edge swipe intermittently misses: retry until the shade shows it
shade_opened=0
for _shade_try in 1 2 3 4; do
    adb_e shell input swipe 540 30 540 1500 400
    sleep 2
    if e2e_text_on_screen "Timer finished"; then shade_opened=1; break; fi
    adb_e shell input keyevent KEYCODE_BACK
    sleep 1
done
[ "$shade_opened" = 1 ] || { note "FAIL: shade never showed the ringing notification"; exit 1; }
e2e_screenshot 04-timer-ringing
e2e_assert_status_bar_legible "$E2E_OUT/04-timer-ringing.png" timer-ringing
# actions hide behind an Expand chevron on newer Android
e2e_expand_notification "Timer finished" 2>/dev/null || true
nodes=$(e2e_dump)
xy=$(echo "$nodes" | E2E_TARGET="Stop" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
for node in re.finditer(r"<node [^>]*>", xml):
    if target not in node.group(0):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node.group(0))
    if bm:
        print((int(bm.group(1)) + int(bm.group(3))) // 2, (int(bm.group(2)) + int(bm.group(4))) // 2)
        break
')
adb_e shell input tap $xy
adb_e shell input keyevent KEYCODE_BACK
sleep 3
wait_players 04-timer-stopped 0 15 || exit 1
note "timer ring stopped cleanly"

# ------------------- part 3: alarm rings on the speaker (unfolded posture)
note "part 3: seeded alarm rings on the speaker (unfolded posture), exactly ONE player"
_e2e_unfold
logcat_clear
DB_DIR=/data/user_de/0/$PKG/databases
TMPDB=$(mktemp -d)
adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
adb_e shell getprop persist.sys.timezone > "$TMPDB/tz"
TZ_NAME=$(tr -d '\r' < "$TMPDB/tz"); : "${TZ_NAME:=GMT}"
TARGET_EPOCH_MS=$(python3 -c 'import time; print(int(time.time()*1000)+100000)')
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
    "DAY", None, None, 0, "e2e-speaker-only-alarm", 0, 0, 0, "e2e",
)
assert len(cols.split(",")) == len(vals) == 27, (len(cols.split(",")), len(vals))
con = sqlite3.connect(db)
con.execute("insert into alarms (" + cols + ") values (" + ",".join("?" * 27) + ")", vals)
con.commit()
con.close()
print(f"seeded alarm at {t.isoformat()}")
PY
adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
adb_e shell "chown ${APP_UID}:${APP_UID} $DB_DIR/com.bnyro.clock; rm -f $DB_DIR/com.bnyro.clock-wal $DB_DIR/com.bnyro.clock-shm"
rm -rf "$TMPDB"

adb_e shell am force-stop "$PKG"
sleep 1
prep_screen
e2e_launch "$PKG"
i=0
while [ "$i" -lt 6 ]; do
    if e2e_text_on_screen "Maybe later"; then
        e2e_tap_text "Maybe later"; sleep 1; i=$((i + 1))
    else
        break
    fi
done
adb_e shell input keyevent KEYCODE_HOME
sleep 1
wait_players 05-alarm-ring 1 180 || exit 1
assert_speaker_routed "$E2E_OUT/05-alarm-ring.txt" "alarm ring" || exit 1
no_second_player_log "alarm ring" || exit 1
note "alarm ring: one player on the speaker"
e2e_screenshot 05-alarm-ringing
e2e_assert_status_bar_legible "$E2E_OUT/05-alarm-ringing.png" alarm-ringing

adb_e shell am broadcast -a com.bnyro.clock.ALARM_ACTION -p "$PKG" --es action DISMISS >/dev/null
sleep 3
wait_players 05-alarm-stopped 0 15 || exit 1
note "alarm ring stopped cleanly"
_e2e_posture_reset

logcat_save logcat
e2e_screenshot 06-final
note "ALL PASS"
