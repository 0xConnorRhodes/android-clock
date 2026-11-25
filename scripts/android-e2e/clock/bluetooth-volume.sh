#!/usr/bin/env bash
# clock: "Bluetooth volume" slider + no-Bluetooth ring regression.
#
# The dual-output feature: alarms/timers play out of the speaker at full
# system alarm volume AND, when a Bluetooth headset is connected, a second
# quiet copy at the slider gain. On the AVD there is no Bluetooth, so this
# scenario verifies what CAN be verified here:
#   1. the ONE "Bluetooth volume" slider renders in Settings (alarm section),
#      defaults to 20%, is settable, and persists in clock_you.xml
#      (and across an app restart) - in BOTH fold postures, with status-bar
#      legibility checked on every screenshot.
#   2. NO-Bluetooth regression: a timer still rings (exactly ONE active
#      USAGE_ALARM player - no phantom second player), routed to the builtin
#      speaker, and ClockRinger logs the speaker-only fallback.
#   3. an alarm still rings the same way (exactly one player on the speaker).
# The real-device dual-output leg (speaker + headset both audible, routing
# guard drops) is verified by the agent on the Pixel 8a over ADB from the
# ClockRinger logcat lines - NOT here.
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

# ---------------------------------------------------------------- helpers
# Exact-text tap: the keypad digits ("0".."9") are substrings of the time
# display ("0:02"), so substring matching is unsafe.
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
    print((int(bm.group(1)) + int(bm.group(3))) // 2, (int(bm.group(2)) + int(bm.group(4))) // 2)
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

SLIDER_DESC="Bluetooth volume slider"
SLIDER_TITLE="Bluetooth volume"

# launch app, dismiss the first-run pager, land on the Settings screen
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
    e2e_wait_text "Settings" 20   # the labelled gear in the top bar
    e2e_tap_text "Settings"
    sleep 1
}

# the slider sits below the fold on the phone posture; swipe up until the
# slider node is fully visible. Start points cycle so a start that lands ON
# the slider never stalls the hunt.
scroll_slider_on_screen() {
    local h sb y1 y2 bottom i sx sy ey
    h=$(adb_e shell wm size | tr -d '\r' | grep -oE '[0-9]+x[0-9]+' | tail -1 | cut -dx -f2)
    local starts=("540 1750" "120 1200" "860 1500" "540 1000" "120 1900" "860 900")
    for i in $(seq 1 24); do
        sb=150
        bottom=$((h - 180))
        y1=""; y2=""
        read -r _ y1 _ y2 <<< "$(e2e_node_bounds "$SLIDER_DESC" 2>/dev/null || true)" || true
        if [ -n "${y2:-}" ] && [ "$y1" -gt "$sb" ] && [ "$y2" -lt "$bottom" ]; then
            return 0
        fi
        read -r sx sy <<< "${starts[$(( (i - 1) % ${#starts[@]} ))]}"
        ey=$(( sy - 800 )); [ "$ey" -lt 200 ] && ey=200
        if [ -n "${y2:-}" ] && [ "$y2" -le "$sb" ]; then
            adb_e shell input swipe "$sx" "$ey" "$sx" "$sy" 300
        else
            adb_e shell input swipe "$sx" "$sy" "$sx" "$ey" 300
        fi
        sleep 0.4
    done
    note "FAIL: could not scroll $SLIDER_TITLE on screen"
    return 1
}

# persisted pref int by key from clock_you.xml (root; device-protected storage)
pref_int() { # KEY -> int or ""
    adb_e shell "cat /data/user_de/0/$PKG/shared_prefs/clock_you.xml" 2>/dev/null | tr -d '\r' \
        | grep -oE "name=\"$1\" value=\"[0-9]+\"" | grep -oE 'value="[0-9]+"' | grep -oE '[0-9]+' | head -1
}

wait_pref_int() { # KEY EXPECTED TIMEOUT_S
    local key="$1" expected="$2" timeout="${3:-10}" waited=0 got
    while true; do
        got=$(pref_int "$key")
        [ -n "$got" ] && [ "$got" -eq "$expected" ] 2>/dev/null && return 0
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: pref $key='$got', expected '$expected' (clock_you.xml)"
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

# ------------------------------------------------ part 1: slider defaults
note "part 1: slider renders with the 20% default"
open_settings
scroll_slider_on_screen || exit 1
e2e_wait_text "20%" 10 || { note "FAIL: default 20% label not shown"; exit 1; }
e2e_assert_text "$SLIDER_TITLE"
e2e_screenshot 01-slider-default
e2e_assert_status_bar_legible "$E2E_OUT/01-slider-default.png" default
pref_int bluetoothVolume | grep -q . && {
    note "FAIL: bluetoothVolume pref already set on a wiped install: $(pref_int bluetoothVolume)"
    exit 1
}
note "slider visible, default label 20%, pref unset (in-memory default)"

# ------------------------------------------------- part 2: set + persist
note "part 2: set the slider near maximum, verify the pref persists"
for _try in 1 2 3 4 5 6; do
    read -r SX1 SY1 SX2 SY2 <<< "$(e2e_node_bounds "$SLIDER_DESC")"
    TY=$(( (SY1 + SY2) / 2 ))
    echo "slider try $_try: bounds $SX1,$SY1 $SX2,$SY2"
    if [ $(( _try % 2 )) -eq 1 ]; then
        adb_e shell input tap $(( SX2 - 30 )) "$TY"
    else
        adb_e shell input swipe $(( (SX1 + SX2) / 2 )) "$TY" $(( SX2 - 30 )) "$TY" 450
    fi
    sleep 1
    got=$(pref_int bluetoothVolume)
    [ -n "$got" ] && [ "$got" -ge 60 ] && break
done
got=$(pref_int bluetoothVolume)
[ -n "$got" ] && [ "$got" -ge 60 ] || { note "FAIL: pref bluetoothVolume='$got', expected >=60 after slider set"; exit 1; }
note "persisted bluetoothVolume=$got"
e2e_screenshot 02-slider-set
e2e_assert_status_bar_legible "$E2E_OUT/02-slider-set.png" set

# survives an app restart
adb_e shell am force-stop "$PKG"
sleep 1
open_settings
scroll_slider_on_screen || exit 1
wait_pref_int bluetoothVolume "$got" 5 || exit 1
e2e_screenshot 03-slider-after-restart
e2e_assert_status_bar_legible "$E2E_OUT/03-slider-after-restart.png" restart
note "pref survived the restart ($got)"

# -------------------------- part 3: both postures, fold cycle, status bar
note "part 3: folded AND unfolded postures with a fold cycle"
posture_shot() { # TAG
    e2e_assert_below_status_bar "$SLIDER_DESC" || return 1
    e2e_screenshot "$1"
    e2e_assert_status_bar_legible "$E2E_OUT/$1.png" "$1"
}
_e2e_posture_reset
open_settings; scroll_slider_on_screen || exit 1
posture_shot 04-slider-folded || exit 1
_e2e_unfold
open_settings; scroll_slider_on_screen || exit 1
posture_shot 05-slider-unfolded || exit 1
# stateful inset bug hunt: fold → unfold → fold → unfold, then re-shot
_e2e_posture_reset; sleep 1; _e2e_unfold; sleep 1
_e2e_posture_reset; sleep 1; _e2e_unfold; sleep 1
open_settings; scroll_slider_on_screen || exit 1
posture_shot 06-slider-unfolded-cycled || exit 1
_e2e_posture_reset
note "posture shots taken and status bars legible"

# ------------------- part 4: timer rings on the speaker with no Bluetooth
audio_players() { # dumpfile -> count of started USAGE_ALARM players
    grep 'USAGE_ALARM' "$1" | grep -c 'state:started' || true
}
wait_players() { # NAME EXACT TIMEOUT_S - exactly N started USAGE_ALARM players
    local name="$1" exact="$2" timeout="${3:-20}" waited=0 n
    while true; do
        adb_e shell dumpsys audio > "$E2E_OUT/$name.txt" 2>&1
        n=$(audio_players "$E2E_OUT/$name.txt")
        [ "$n" -eq "$exact" ] && return 0
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: expected exactly $exact USAGE_ALARM players, saw $n (dump: $E2E_OUT/$name.txt)"
            return 1
        fi
        sleep 2
        waited=$((waited + 2))
    done
}

note "part 4: 20s timer rings on the speaker, exactly ONE player, no BT copy"

# the started USAGE_ALARM player must be routed to the builtin speaker
# (dumpsys audio reports the routed device type as deviceId:N; 2 =
# TYPE_BUILTIN_SPEAKER)
assert_speaker_routed() { # DUMPFILE LABEL
    grep 'USAGE_ALARM' "$1" | grep 'state:started' | grep -qE 'deviceId:2( |$)' || {
        note "FAIL: $2 not routed to the builtin speaker (deviceId:2)"
        grep -m1 'state:started.*USAGE_ALARM' "$1"
        return 1
    }
}

logcat_clear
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
sleep 1
sleep 30
wait_players 04-timer-ring 1 20 || exit 1
assert_speaker_routed "$E2E_OUT/04-timer-ring.txt" "timer ring" || exit 1
adb_e logcat -d | grep -q "ClockRinger.*no bluetooth output device connected" || {
    note "FAIL: no ClockRinger speaker-only fallback log"
    adb_e logcat -d | grep ClockRinger | head -5
    exit 1
}
note "timer ring: one player on the speaker, ClockRinger logged speaker-only"

# stop via the ringing notification (actions hide behind Expand)
adb_e shell input keyevent KEYCODE_WAKEUP
# the top-edge swipe intermittently misses (known flake, same as
# timer-ring-speaker): retry until the shade actually shows the notification
shade_opened=0
for _shade_try in 1 2 3 4; do
    adb_e shell input swipe 540 30 540 1500 400
    sleep 2
    if e2e_text_on_screen "Timer finished"; then shade_opened=1; break; fi
    # maybe the ring ended on its own or the swipe landed on the app: reclose
    adb_e shell input keyevent KEYCODE_BACK
    sleep 1
done
[ "$shade_opened" = 1 ] || { note "FAIL: shade never showed the ringing notification"; exit 1; }
e2e_expand_notification "Timer finished"
e2e_tap_text "Stop"
adb_e shell input keyevent KEYCODE_BACK
sleep 3
wait_players 04-timer-stopped 0 15 || exit 1
note "timer ring stopped cleanly"

# ------------------- part 5: alarm rings on the speaker with no Bluetooth
note "part 5: seeded alarm rings on the speaker, exactly ONE player"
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
    "DAY", None, None, 0, "e2e-bt-volume-alarm", 0, 0, 0, "e2e",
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
# app open re-arms the seeded alarm; ring starts ~100 s in
wait_players 05-alarm-ring 1 180 || exit 1
assert_speaker_routed "$E2E_OUT/05-alarm-ring.txt" "alarm ring" || exit 1
note "alarm ring: one player on the speaker"
e2e_screenshot 05-alarm-ringing

# dismiss via the same broadcast the notification's Dismiss button sends
adb_e shell am broadcast -a com.bnyro.clock.ALARM_ACTION -p "$PKG" --es action DISMISS >/dev/null
sleep 3
wait_players 05-alarm-stopped 0 15 || exit 1
note "alarm ring stopped cleanly"

# ------------------- part 6: PCM decoder probes (e2e builds only)
# v41 died decoding the DEFAULT alarm sound: content://settings/system/
# alarm_alert is a Settings-provider alias that MediaExtractor's
# file-descriptor data source cannot open. The fix buffers the source via
# ContentResolver into a MediaDataSource. These probes verify the exact
# URI shapes the real device uses (App registers the receiver only in
# e2e builds): the default (alarm alias), another settings alias, and a
# media-store URI.
note "part 6: decode probes for content:// URI shapes"
prep_screen
e2e_launch "$PKG"
sleep 3   # App.onCreate registers the probe receiver

wait_probe() { # URI_TIMEOUT_S
    local timeout="${1:-30}" waited=0
    while true; do
        if adb_e logcat -d 2>/dev/null | grep -qE 'decode probe (ok|FAILED)'; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            note "FAIL: no decode probe result within ${timeout}s"
            adb_e logcat -d 2>/dev/null | grep ClockRinger | head -5
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

probe_uri() { # LABEL URI
    adb_e logcat -c 2>/dev/null || true
    adb_e shell am broadcast -a com.bnyro.clock.DECODE_PROBE -p "$PKG" --es uri "$2" >/dev/null
    if ! wait_probe 30; then note "FAIL: $1 probe produced no result"; exit 1; fi
    if adb_e logcat -d 2>/dev/null | grep -q 'decode probe FAILED'; then
        note "FAIL: $1 decode failed"
        adb_e logcat -d 2>/dev/null | grep -A8 'decode probe FAILED' | head -12
        exit 1
    fi
    adb_e logcat -d 2>/dev/null | grep 'decode probe ok' | head -1
    note "$1 decoded"
}

logcat_clear
adb_e shell am broadcast -a com.bnyro.clock.DECODE_PROBE -p "$PKG" >/dev/null
wait_probe 30 || exit 1
if adb_e logcat -d 2>/dev/null | grep -q 'decode probe FAILED'; then
    note "FAIL: default alarm alias decode failed"
    adb_e logcat -d 2>/dev/null | grep -A8 'decode probe FAILED' | head -12
    exit 1
fi
adb_e logcat -d 2>/dev/null | grep 'decode probe ok' | head -1
note "default alarm alias (content://settings/system/alarm_alert) decoded"
probe_uri "notification alias" "content://settings/system/notification_sound"

# media-store probe: the canonical ringtone URI behind the alarm setting is
# the form RingtoneManager/the picker produces (content://media/...?title=...
# &canonical=1). Arbitrary media rows are deliberately NOT probed: scoped
# storage denies apps access to non-ringtone audio, exactly as on a phone.
MEDIA_URI=$(adb_e shell settings get system alarm_alert | tr -d '\r')
if [ -n "$MEDIA_URI" ] && [ "$MEDIA_URI" != "null" ]; then
    probe_uri "media store" "$MEDIA_URI"
else
    note "no alarm_alert setting value on this AVD; skipping media-store probe"
fi

logcat_save logcat
e2e_screenshot 06-final
note "ALL PASS"
