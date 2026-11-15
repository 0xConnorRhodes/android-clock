#!/usr/bin/env bash
# clock: ring (circle view) tap-to-toggle - e2e (phone-shaped AVD).
#
# Tapping anywhere in the big progress ring (interior included, not just the
# center text) must toggle the stopwatch: stopped -> starts and counts up,
# running -> pauses and freezes. The pre-existing controls must keep working:
# the play/pause FAB below the ring, lap, and stop/reset.
#
# The ring is tapped by coordinates: its bounds come from the
# android.widget.ProgressBar node in the dump (the ring itself). The elapsed
# digits have NO accessibility nodes (the per-frame ticker keeps the
# accessibility tree from idling), so counting/frozen is verified by hashing
# a cropped screenshot region around the ring center across a sleep.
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
adb_e shell cmd uimode night yes   # Connor's phone is dark; the white glow needs a dark surface
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

dismiss_pager() {
    local i=0
    while [ "$i" -lt 20 ]; do
        if e2e_text_on_screen "Maybe later"; then
            e2e_tap_text "Maybe later"
        elif e2e_text_on_screen "Wait"; then
            e2e_tap_text "Wait"    # SystemUI ANR dialog on a cold emulator
        elif e2e_text_on_screen "Alarm"; then
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    e2e_wait_text "Alarm" 20
}

# Ring node: the largest android.widget.ProgressBar in the dump (the
# stopwatch's CircularProgressIndicator). Prints "cx cy w h".
ring_geom() {
    e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
cands = []
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    cm = re.search(r"class=\"([^\"]*)\"", tag)
    if not cm or cm.group(1) != "android.widget.ProgressBar":
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    cands.append(((x2 - x1) * (y2 - y1), (x1 + x2) // 2, (y1 + y2) // 2, x2 - x1, y2 - y1))
if not cands:
    sys.exit("ring_geom: no ProgressBar (ring) node in dump")
_, cx, cy, w, h = max(cands)
print(cx, cy, w, h)
'
}

tap_ring() { # DX DY - tap inside the ring, offset from its center
    local geom dx dy cx cy
    read -r dx dy <<EOF
$1 $2
EOF
    read -r cx cy _ _ <<< "$(ring_geom)"
    adb_e shell input tap $(( cx + dx )) $(( cy + dy ))
}

# sha256 of the 340x180 px region centered on the ring's digits: differs while
# the time counts, identical while paused. CX CY PNG args.
digits_sig() {
    (ffmpeg -v error -i "$3" -vf "crop=340:180:$(( $1 - 170 )):$(( $2 - 90 ))" \
        -f rawvideo -pix_fmt rgb24 - 2>/dev/null | sha256sum | cut -d' ' -f1) || true
}

# sha256 of an off-text interior band (between the digits and the ring):
# nothing but the tap glow ever animates there. PNG CX CY W H.
glow_sig() {
    local cw=$(( $4 * 24 / 100 )) ch=$(( $5 * 10 / 100 ))
    local x0=$(( $2 - cw / 2 )) y0=$(( $3 - ch / 2 ))
    (ffmpeg -v error -i "$1" -vf "crop=$cw:$ch:$x0:$y0" \
        -f rawvideo -pix_fmt rgb24 - 2>/dev/null | sha256sum | cut -d' ' -f1) || true
}

# integer mean gray (0..255) of a crop. PNG X Y W H.
mean_gray() {
    ffmpeg -v error -i "$1" -vf "crop=$4:$5:$2:$3" -f rawvideo -pix_fmt gray - 2>/dev/null \
        | python3 -c 'import sys; d=sys.stdin.buffer.read(); print(int(sum(d)/len(d)) if d else 0)'
}

# v30: the interior glow must center on the TAP POINT, not the circle center.
# Tap near the ring's edge (80% of the radius from center), then measure mean
# luma in small crops of caps landed inside the ~450ms glow window:
#   tap crop   - v30 lights this (bright spot at the finger)
#   mirror crop - mirrored across the center, 1.6 radii from the tap: v30
#                dark; v28 would light it as much as the tap point
#   band crop  - the off-text band above the center (glow_probe's band):
#                v30 dark (0.98 radii from the tap); v28 lit it
# The winning cap is kept as $E2E_OUT/PREFIX.png (mid-glow evidence shot).
# Leaves the watch TOGGLED; the caller undoes. Args: DX DY PREFIX DISPLAY_ID
# (empty = plain screencap).
glow_point_probe() {
    local dx="$1" dy="$2" prefix="$3" disp="$4"
    local attempt f cap t m c cx cy w h cw ch tx ty mx my by
    local capcmd="screencap -p /sdcard/e2e_gpt.png"
    [ -n "$disp" ] && capcmd="screencap -d $disp -p /sdcard/e2e_gpt.png"
    read -r cx cy w h <<< "$(ring_geom)"
    cw=$((w * 8 / 100)); ch=$cw
    tx=$((cx + dx)); ty=$((cy + dy))   # the tap point (near the ring's edge)
    mx=$((cx - dx)); my=$((cy - dy))   # mirrored across the circle center
    by=$((cy - h * 28 / 100))          # off-text band above the center
    for attempt in 1 2 3; do
        timeout 20 adb -s "$ANDROID_SERIAL" shell input tap "$tx" "$ty" || true
        for f in 0 1 2 3; do
            cap="$E2E_OUT/$prefix-try$attempt-$f.png"
            timeout 20 adb -s "$ANDROID_SERIAL" shell "$capcmd" >/dev/null 2>&1 || true
            timeout 20 adb -s "$ANDROID_SERIAL" pull /sdcard/e2e_gpt.png "$cap" >/dev/null 2>&1 || true
            timeout 10 adb -s "$ANDROID_SERIAL" shell rm -f /sdcard/e2e_gpt.png >/dev/null 2>&1 || true
            [ -s "$cap" ] || continue
            t=$(mean_gray "$cap" "$((tx - cw / 2))" "$((ty - ch / 2))" "$cw" "$ch")
            m=$(mean_gray "$cap" "$((mx - cw / 2))" "$((my - ch / 2))" "$cw" "$ch")
            c=$(mean_gray "$cap" "$((cx - cw / 2))" "$((by - ch / 2))" "$cw" "$ch")
            note "  tap=$t mirror=$m band=$c ($prefix attempt $attempt cap $f)"
            if [ -n "$t" ] && [ "$t" -gt $((m + 12)) ] && [ "$t" -gt $((c + 12)) ]; then
                cp "$cap" "$E2E_OUT/$prefix.png"
                note "glow bright at the tap point, dark at mirror + center band ($prefix)"
                return 0
            fi
        done
        note "tap-point probe attempt $attempt missed the glow window; undoing toggle, retrying"
        timeout 20 adb -s "$ANDROID_SERIAL" shell input tap "$tx" "$ty" || true
        sleep 0.8
    done
    echo "scenario: glow never localized to the tap point ($prefix)" >&2
    exit 1
}

# Tap inside the ring, then take three caps immediately after touch-up (the
# input CLI completes only after injection, so these land inside the ~450ms
# glow window). The off-text interior band of at least one cap must differ
# from a settled cap taken 0.8s later (digits never reach that band, so the
# glow is the only transient there). Retries 3x, restoring the toggle state
# after each miss. Args: DX DY PREFIX DISPLAY_ID (empty = plain screencap).
glow_probe() {
    local dx="$1" dy="$2" prefix="$3" disp="$4"
    local attempt a b cap settled cx cy w h cw ch midy x0 y0 f
    local capcmd="screencap -p /sdcard/e2e_glow.png"
    [ -n "$disp" ] && capcmd="screencap -d $disp -p /sdcard/e2e_glow.png"
    read -r cx cy w h <<< "$(ring_geom)"
    cw=$((w * 24 / 100)); ch=$((h * 10 / 100))
    midy=$((cy - h * 28 / 100)); x0=$((cx - cw / 2)); y0=$((midy - ch / 2))
    for attempt in 1 2 3; do
        timeout 20 adb -s "$ANDROID_SERIAL" shell input tap $(( cx + dx )) $(( cy + dy )) || true  # up starts the glow
        for f in 0 1 2 3; do
            timeout 20 adb -s "$ANDROID_SERIAL" shell "$capcmd" >/dev/null 2>&1 || true
            timeout 20 adb -s "$ANDROID_SERIAL" pull /sdcard/e2e_glow.png "$E2E_OUT/$prefix-mid-$attempt-$f.png" >/dev/null 2>&1 || true
            timeout 10 adb -s "$ANDROID_SERIAL" shell rm -f /sdcard/e2e_glow.png >/dev/null 2>&1 || true
            sleep 0.25
        done
        sleep 0.8
        timeout 20 adb -s "$ANDROID_SERIAL" shell "$capcmd" >/dev/null 2>&1 || true
        settled="$E2E_OUT/$prefix-settled-$attempt.png"
        timeout 20 adb -s "$ANDROID_SERIAL" pull /sdcard/e2e_glow.png "$settled" >/dev/null 2>&1 || true
        timeout 10 adb -s "$ANDROID_SERIAL" shell rm -f /sdcard/e2e_glow.png >/dev/null 2>&1 || true
        b=$(glow_sig "$settled" "$cx" "$midy" "$w" "$h" 2>/dev/null)
        for f in 0 1 2 3; do
            cap="$E2E_OUT/$prefix-mid-$attempt-$f.png"
            [ -s "$cap" ] || continue
            a=$(glow_sig "$cap" "$cx" "$midy" "$w" "$h" 2>/dev/null)
            if [ -n "$a" ] && [ -n "$b" ] && [ "$a" != "$b" ]; then
                note "glow visible mid-animation ($prefix: attempt $attempt cap $f)"
                return 0
            fi
        done
        note "glow attempt $attempt missed the window; restoring state, retrying"
        timeout 20 adb -s "$ANDROID_SERIAL" shell input tap $(( cx + dx )) $(( cy + dy )) || true  # undo the toggle
        sleep 0.6
    done
    echo "scenario: interior glow never caught in the mid-animation band" >&2
    exit 1
}

# ---------------------------------------------------------------- fresh ring
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10  # bottom tab row
e2e_tap_text "Stopwatch"
sleep 1
e2e_wait_text "Resume" 10
e2e_screenshot 01-ring-fresh

# ------------------------------- glow centers on the tap point (the v30 change)
read -r GX GY GW GH <<< "$(ring_geom)"
glow_point_probe $(( GW * 40 / 100 )) 0 10-glow-at-tap ""
e2e_wait_text "Pause" 10
tap_ring 0 0                      # undo the probe's start: back to fresh
sleep 1
e2e_wait_text "Resume" 10
note "glow follows the tap point on the phone AVD"

# ------------------------------------------------- off-center ring tap starts
glow_probe 250 0 02-start ""       # starts the watch; catches the mid-glow
e2e_wait_text "Pause" 10
note "started via off-center ring tap (250px right of center)"
read -r CX CY _ _ <<< "$(ring_geom)"
adb_e exec-out screencap -p > "$E2E_OUT/run-a.png" 2>/dev/null
sleep 3
adb_e exec-out screencap -p > "$E2E_OUT/run-b.png" 2>/dev/null
s1=$(digits_sig "$CX" "$CY" "$E2E_OUT/run-a.png")
s2=$(digits_sig "$CX" "$CY" "$E2E_OUT/run-b.png")
[ -n "$s1" ] && [ -n "$s2" ] && [ "$s1" != "$s2" ] \
    || { echo "scenario: digits did not advance after ring-tap start" >&2; exit 1; }
note "counting up after ring tap ($s1 -> $s2)"
e2e_screenshot 02-ring-tapped-running

# ------------------------------------------------------ center ring tap pauses
glow_probe 0 0 03-pause ""         # pauses the watch; catches the mid-glow again
e2e_wait_text "Resume" 10
note "paused via center ring tap"
adb_e exec-out screencap -p > "$E2E_OUT/pause-a.png" 2>/dev/null
sleep 2
adb_e exec-out screencap -p > "$E2E_OUT/pause-b.png" 2>/dev/null
f1=$(digits_sig "$CX" "$CY" "$E2E_OUT/pause-a.png")
f2=$(digits_sig "$CX" "$CY" "$E2E_OUT/pause-b.png")
[ -n "$f1" ] && [ "$f1" = "$f2" ] \
    || { echo "scenario: digits kept advancing after ring-tap pause" >&2; exit 1; }
note "frozen after ring tap ($f1 == $f2)"
e2e_screenshot 03-ring-tapped-paused

# ------------------------------------------- play/pause FAB below still works
e2e_tap_text "Resume"   # the big FAB: exact desc "Resume" in ring mode
e2e_wait_text "Pause" 10
sleep 1
e2e_tap_text "Pause"
e2e_wait_text "Resume" 10
note "play/pause FAB still starts and pauses"
e2e_screenshot 04-fab-toggled

# --------------------------------------------------------- lap still works
e2e_tap_text "Resume"
e2e_wait_text "Pause" 10
e2e_tap_text "Lap"
e2e_assert_text "Overall time"
note "lap button still records a lap"
e2e_screenshot 05-lap-recorded

# ------------------------------------------------------ stop/reset still works
e2e_tap_text "Stop"
i=0
until e2e_text_on_screen "Resume"; do
    [ "$i" -lt 10 ] || { echo "scenario: ring did not reset after stop" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "stop button still resets to the fresh ring"
e2e_screenshot 06-after-stop
note "PASS"
