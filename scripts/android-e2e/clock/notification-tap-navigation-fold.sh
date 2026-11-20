#!/usr/bin/env bash
# clock: notification-tap navigation on the Pixel Fold form factors (unfolded inner + folded
# cover display). Two warm-tap legs - stopwatch notification unfolded, timer notification
# folded - proving the tab switch + card focus on both postures. The phone scenario
# (notification-tap-navigation.sh) owns the full leg matrix (cold start, expired, second item).
#
# SHADE INTERACTION: the ticking chronometer keeps the shade's a11y tree from ever reaching
# uiautomator's idle state, so shade taps are FIXED COORDINATES per posture (single clock
# notification per leg, card body just below the QS tiles), with screenshots into $E2E_OUT.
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

# card-body tap coords per posture: the card body (title zone) sits below the QS tiles -
# tuned from the shade screenshots in $E2E_OUT (unfolded inner 2076x2152: title ≈ y 830;
# folded cover 1080x2424: title ≈ y 715)
UNFOLDED_XY="1038 830"
COVER_XY="540 715"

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

live_clock_cards() {
    adb_e shell dumpsys notification --noredact 2>/dev/null \
        | grep "pkg=$PKG user=UserHandle{0}" \
        | grep -vE "tag=ranker_group|tag=live_summary" \
        | grep -c "NotificationRecord" || true
}

wait_clock_cards() { # EXPECTED [TIMEOUT_S]
    local want="$1" timeout="${2:-15}" waited=0 n
    while true; do
        n=$(live_clock_cards)
        if [ "$n" -eq "$want" ]; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "scenario(fold): timed out waiting for $want clock notifications (have $n)" >&2
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

open_shade() { # NAME X - swipe from the top edge of the active display; verified via focus
    local i x="$2"
    for i in 1 2 3; do
        adb_e shell input swipe "$x" 30 "$x" 1200 400
        sleep 2
        if adb_e shell dumpsys window 2>/dev/null | grep -q "mCurrentFocus=.*NotificationShade"; then
            e2e_screenshot "shade-$1"
            return 0
        fi
        adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true
        sleep 1
    done
    echo "scenario(fold): shade did not open" >&2
    return 1
}

# explicit-display screenshot (fold AVD exposes two; plain screencap grabs a stale/black
# display 0). /sdcard + pull: exec-out streams can get a text prefix glued onto the PNG.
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

seed_db() { # $1 = python seed script file (db path as argv[1])
    adb_e shell am force-stop "$PKG" </dev/null
    sleep 1
    local DB_DIR=/data/user_de/0/$PKG/databases TMPDB
    TMPDB=$(mktemp -d)
    adb_e pull "$DB_DIR/com.bnyro.clock" "$TMPDB/com.bnyro.clock" >/dev/null
    adb_e pull "$DB_DIR/com.bnyro.clock-wal" "$TMPDB/com.bnyro.clock-wal" >/dev/null 2>&1 \
        || echo "scenario(fold): wal pull failed (db may be checkpointed; continuing)" >&2
    python3 "$1" "$TMPDB/com.bnyro.clock"
    adb_e push "$TMPDB/com.bnyro.clock" "$DB_DIR/com.bnyro.clock" >/dev/null
    adb_e shell rm -f "$DB_DIR/com.bnyro.clock-wal" "$DB_DIR/com.bnyro.clock-shm" </dev/null
    rm -rf "$TMPDB"
}

SEED_STOPWATCHES=$(mktemp /tmp/seedf-sw.XXXX.py)
SEED_TIMER=$(mktemp /tmp/seedf-timer.XXXX.py)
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
cat > "$SEED_TIMER" <<'PY'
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

# ---------------------------------------------------------------- unfolded inner display
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
seed_db "$SEED_STOPWATCHES"
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Alarm" 10
sleep 1
wait_clock_cards 1
open_shade unfold-unfolded 1038
shot 0 shade-unfolded
adb_e shell input tap $UNFOLDED_XY
n=0
until e2e_text_on_screen "Stop walk" || [ "$n" -ge 20 ]; do sleep 1; n=$((n + 1)); done
e2e_assert_text "Stop walk"
e2e_assert_text "stretch"
note "unfolded inner: walk notification tap -> stopwatch tab, walk focused"
shot 0 notification-tap-unfolded-inner

# ---------------------------------------------------------------- fold: timer tap on cover
adb_e emu fold >/dev/null 2>&1 || adb_e shell cmd device_state state set 1 >/dev/null 2>&1
sleep 4
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10
# clear the stopwatch notification so roast's timer card is the single clock card
e2e_tap_text "Stop walk"
sleep 1
e2e_tap_text "Stop stretch"
sleep 2
wait_clock_cards 0
seed_db "$SEED_TIMER"
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Alarm" 10
sleep 1
wait_clock_cards 1
open_shade fold-cover 500
shot 1 shade-folded-cover
adb_e shell input tap $COVER_XY
n=0
until e2e_text_on_screen "1:04:" || [ "$n" -ge 20 ]; do sleep 1; n=$((n + 1)); done
e2e_assert_text "1:04:"
e2e_assert_text "roast"
note "folded cover: roast notification tap -> timer tab, roast focused"
shot 1 notification-tap-folded-cover

note "PASS (fold form factors)"
