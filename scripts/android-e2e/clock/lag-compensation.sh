#!/usr/bin/env bash
# clock: lag compensation (originMs) on the RELEASE build (com.bnyro.clock -
# the variant that ships; the debug build type installs as a .debug twin).
#
# Run:
#   scripts/bin/android-e2e clock lag-compensation --device-class fold --release
#
# The sender's commands land on the phone seconds (sometimes minutes) after they
# are given; a timer/stopwatch anchored at the execution instant inherits that
# lag whole. These scenarios fire the v34 broadcast with `originMs` (epoch ms
# in the SERVER frame; the e2e build never syncs so SyncClock.offsetMs is 0
# and server frame == device frame) and verify the anchor math against the
# DEVICE wall clock:
#   1. timer_create 60s, origin 10s in the past -> rings ~50s after creation
#      (Room state=ringing is the ring proof; the silent "missed timer" path
#      would tombstone the row without ever ringing)
#   2. stopwatch_start, origin 15s in the past -> first read shows ~15s
#      already elapsed
#   3. the same commands without originMs behave exactly as before
# Anchored legs run unfolded; the fold posture repeats the anchored stopwatch
# and the no-origin legs. Screenshots in both postures.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

APK="${1:-${E2E_APK:?usage: run via android-e2e --device-class fold --release, or pass an apk path}}"
note() { echo "scenario(lag): $*" >&2; }
fail() { echo "scenario(lag): FAIL: $*" >&2; exit 1; }

adb_e wait-for-device
adb_e root >/dev/null 2>&1 || true   # best-effort; flaky right after boot
sleep 2
adb_e install -r "$APK" >/dev/null
# release build: exactly E2E_PKG (no suffix); sort so the unsuffixed package
# wins if a .debug twin ever lingers on the AVD
PKG="$(adb_e shell pm list packages 2>/dev/null | tr -d '\r' \
    | grep -oE "^package:${E2E_PKG}(\\.[a-z]+)?" | sort | head -1 | cut -d: -f2 || true)"
[ -n "$PKG" ] || fail "install produced no ${E2E_PKG}* package"
note "testing installed package $PKG"

adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

# fresh state: pm clear resets runtime permissions AND appops, so both grants
# come AFTER it (a pooled -read-only instance boots pristine; without the
# exact-alarm grant every timer schedule dies with a SecurityException)
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow

# The v34 front door: the launcher app BROADCASTS to the exported receiver.
# The JSON goes as ONE device-side command string, payload in single quotes:
# adb shell re-quotes arguments and bare double quotes would be stripped by
# the device shell.
fire_cmd() { # cmd JSON
    adb_e shell "am broadcast -a com.bnyro.clock.remote.COMMAND \
        -n $PKG/com.bnyro.clock.remote.RemoteCommandReceiver --es cmd '$1'" >/dev/null
    sleep 1
}

dev_now() { adb_e shell date +%s | tr -d '\r'; }   # device wall clock, seconds

# Room runs WAL: pull db + wal + shm together or the pulled main file is empty
DB_DIR=/data/user_de/0/$PKG/databases
TMPDB=""
pull_db() {
    TMPDB=$(mktemp -d)
    adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
    adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 || true
    adb_e pull "$DB_DIR/com.bnyro.clock-shm" "$TMPDB/com.bnyro.clock-shm" >/dev/null 2>&1 || true
}
db_scalar() { # SQL -> single value
    python3 - "$TMPDB/com.bnyro.clock" "$1" <<'PY'
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
rows = con.execute(sys.argv[2]).fetchall()
print(rows[0][0] if rows else "")
PY
}

# explicit-display screenshot (fold AVD exposes two; plain screencap grabs a
# stale/black display 0 while folded). /sdcard + pull: exec-out streams can
# get a text prefix glued onto the PNG.
shot() { # HWC_DISPLAY_INDEX NAME
    local hwc id out
    hwc="$1"
    id=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | tr -d '\r' \
        | grep "(HWC display $hwc)" | grep -oE 'Display [0-9]+' | head -1 | awk '{print $2}')
    [ -n "$id" ] || fail "no display id for HWC display $hwc"
    out="$E2E_OUT/$2.png"
    adb_e shell "screencap -d $id -p /sdcard/e2e_shot.png"
    adb_e pull /sdcard/e2e_shot.png "$out" >/dev/null
    adb_e shell rm -f /sdcard/e2e_shot.png
    head -c 8 "$out" | od -An -tx1 | grep -q "89 50 4e 47" || note "WARN: $out is not a PNG"
    note "screenshot: $out"
}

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
go_tab() { # TAB NAME
    e2e_launch "$PKG"
    dismiss_pager
    e2e_wait_text "Alarm" 10
    e2e_tap_text "$1"
    sleep 1
}

# ------------------------------------------------------------ leg 1: anchored
# 60s timer commanded 10s ago must ring ~50s from NOW (device wall clock).
T0=$(dev_now)
ORIGIN_MS=$(( (T0 - 10) * 1000 ))
fire_cmd "{\"action\":\"timer_create\",\"seconds\":60,\"label\":\"lag ring\",\"originMs\":$ORIGIN_MS}"
note "timer_create 60s origin=-10s fired at device epoch $T0"

RANG_AT=""
i=0
while [ "$i" -lt 35 ]; do   # ~70s of polling headroom around the 50s target
    sleep 2
    pull_db
    ST=$(db_scalar "select state from timers where label = 'lag ring' and deleted = 0")
    if [ "$ST" = "ringing" ]; then RANG_AT=$(dev_now); break; fi
    # tombstoned without ever ringing = the silent missed path
    [ -z "$ST" ] && fail "timer vanished without ringing (silent missed path took it)"
    i=$((i + 1))
done
[ -n "$RANG_AT" ] || fail "timer never reached ringing"
DELAY=$(( RANG_AT - T0 ))
note "rang ${DELAY}s after the command (target ~50: origin 10s past + 60s duration)"
[ "$DELAY" -ge 44 ] && [ "$DELAY" -le 58 ] \
    || fail "rang after ${DELAY}s, expected ~50s of compensation"
# the stored row carries the anchored end (origin + 60s), not execution + 60s
pull_db
ENDS_DELTA=$(db_scalar "select endsAt - $(( T0 * 1000 )) from timers where label = 'lag ring'")
[ "$ENDS_DELTA" -ge 44000 ] && [ "$ENDS_DELTA" -le 58000 ] \
    || fail "stored endsAt is ${ENDS_DELTA}ms past T0, expected ~50000 (anchor not persisted)"
note "Room row anchored: endsAt ≈ origin+60s, ring landed ≈50s after creation"

adb_e shell input keyevent KEYCODE_VOLUME_DOWN >/dev/null 2>&1 || true   # hush the ring
adb_e shell input swipe 30 30 30 1500 400 2>/dev/null || true   # shade over the LIVE ringing card
sleep 2
shot 0 01-timer-rang-unfolded
adb_e shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG"
sleep 1
fire_cmd '{"action":"timer_cancel","id":"lag ring"}'

# ------------------------------------------------------- leg 2: stopwatch, 15s
T0=$(dev_now)
ORIGIN_MS=$(( (T0 - 15) * 1000 ))
fire_cmd "{\"action\":\"stopwatch_start\",\"label\":\"lag walk\",\"originMs\":$ORIGIN_MS}"
pull_db
STARTED=$(db_scalar "select startedAt from stopwatch where label = 'lag walk'")
[ -n "$STARTED" ] || fail "lag walk row missing"
NOW_MS=$(( $(dev_now) * 1000 ))
ELAPSED=$(( NOW_MS - STARTED ))
[ "$ELAPSED" -ge 15000 ] && [ "$ELAPSED" -le 22000 ] \
    || fail "first read shows ${ELAPSED}ms elapsed, expected ~15000 (anchor not applied)"
note "stopwatch anchored: first read already at ${ELAPSED}ms (~15s commanded in the past)"

go_tab "Stopwatch"
e2e_wait_text "lag walk" 15
# the elapsed card renders M:SS.hh as separate Text nodes (minutes "0",
# seconds, hundreds); by dump time a few seconds have passed since the Room
# read, so compute the expected seconds node from the wall clock and accept
# ±1 for the dump/roll boundary. A dump CAN fail while the live ticker runs:
# retry a few times before giving up.
DUMP_OK=""
for try in 1 2 3 4 5; do
    SEC=$(( ( $(dev_now) * 1000 - STARTED ) / 1000 % 60 ))
    DUMP=$(e2e_dump 2>/dev/null || true)
    for c in $((SEC - 1)) $SEC $((SEC + 1)); do
        if printf '%s' "$DUMP" | grep -qE "text=\"$c\""; then DUMP_OK=1; break 2; fi
    done
    sleep 1
done
[ -n "$DUMP_OK" ] || { printf '%s' "$DUMP" > "$E2E_OUT/stopwatch-dump-fail.xml" || true; \
    fail "stopwatch card shows no $((SEC - 1))-$((SEC + 1))s elapsed node"; }
note "UI read: stopwatch card live at ${SEC}s (anchored ~15s at the first view)"
shot 0 02-stopwatch-anchored-unfolded

# -------------------------------------------------- leg 3 folded: no originMs
# Fold, then prove (a) the anchored stopwatch again on the cover display and
# (b) both commands WITHOUT originMs behave exactly as before (execution anchor).
# Tab open BEFORE firing: the on-screen read shows the anchored elapsed directly.
adb_e emu fold >/dev/null 2>&1 || adb_e shell cmd device_state state set 1 >/dev/null 2>&1
sleep 4
note "folded: $(adb_e shell cmd device_state print-state | tr -d '\r')"

go_tab "Stopwatch"
FOLD_ORIGIN_MS=$(( ( $(dev_now) - 15 ) * 1000 ))
fire_cmd "{\"action\":\"stopwatch_start\",\"label\":\"lag fold\",\"originMs\":$FOLD_ORIGIN_MS}"
e2e_wait_text "lag fold" 15
pull_db
STARTED=$(db_scalar "select startedAt from stopwatch where label = 'lag fold'")
[ -n "$STARTED" ] || fail "lag fold row missing"
SEC=$(( ( $(dev_now) * 1000 - STARTED ) / 1000 % 60 ))
[ "$SEC" -ge 15 ] && [ "$SEC" -le 24 ] \
    || fail "folded anchored read shows ~${SEC}s, expected ~15s"
e2e_wait_text "lag walk" 10
shot 1 03-stopwatch-anchored-folded
note "folded: anchored stopwatch reads ~${SEC}s on the cover display"

# no originMs -> today's behavior, exactly
T0=$(dev_now)
FIRE_MS=$(( T0 * 1000 ))
fire_cmd '{"action":"timer_create","seconds":3600,"label":"no origin"}'
pull_db
NOST=$(db_scalar "select state from timers where label = 'no origin' and deleted = 0")
[ "$NOST" = "running" ] || fail "no-origin timer not running (state: $NOST)"
ENDS_DELTA=$(db_scalar "select endsAt - $FIRE_MS from timers where label = 'no origin'")
[ "$ENDS_DELTA" -ge 3590000 ] && [ "$ENDS_DELTA" -le 3615000 ] \
    || fail "no-origin endsAt is ${ENDS_DELTA}ms past fire, expected ~3600000"
note "no-origin timer: endsAt ≈ fire+60min (unchanged behavior)"

fire_cmd '{"action":"stopwatch_start","label":"no origin sw"}'
pull_db
STARTED=$(db_scalar "select startedAt from stopwatch where label = 'no origin sw'")
[ -n "$STARTED" ] || fail "no-origin stopwatch missing"
DELTA=$(( STARTED - FIRE_MS ))
[ "$DELTA" -ge -3000 ] && [ "$DELTA" -le 5000 ] \
    || fail "no-origin startedAt off fire by ${DELTA}ms, expected ~0"
note "no-origin stopwatch: startedAt ≈ execution (unchanged behavior)"

go_tab "Stopwatch"
e2e_wait_text "no origin sw" 15
shot 1 04-stopwatch-no-origin-folded
go_tab "Timer"
e2e_wait_text "no origin" 15
shot 1 05-timer-no-origin-folded
note "posture pass done: anchored + no-origin legs, screenshots both postures"

# teardown: quiet the AVD for the next run
fire_cmd '{"action":"timer_cancel","id":"no origin"}'
fire_cmd '{"action":"stopwatch_stop","ref":"lag walk"}'
fire_cmd '{"action":"stopwatch_stop","ref":"lag fold"}'
fire_cmd '{"action":"stopwatch_stop","ref":"no origin sw"}'
note "PASS (lag compensation)"
