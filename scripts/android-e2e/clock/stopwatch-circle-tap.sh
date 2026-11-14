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

# Center of the big ring: the largest android.widget.ProgressBar node in the
# dump (the stopwatch's CircularProgressIndicator). Prints "x y".
ring_center() {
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
    cands.append(((x2 - x1) * (y2 - y1), (x1 + x2) // 2, (y1 + y2) // 2))
if not cands:
    sys.exit("ring_center: no ProgressBar (ring) node in dump")
print(max(cands)[1], max(cands)[2])
'
}

tap_ring() { # DX DY - tap inside the ring, offset from its center
    local center dx dy
    read -r dx dy <<EOF
$1 $2
EOF
    center=$(ring_center)
    adb_e shell input tap $(( ${center% *} + dx )) $(( ${center#* } + dy ))
}

# sha256 of the 340x180 px region centered on the ring's digits: differs while
# the time counts, identical while paused. CX CY PNG args.
digits_sig() {
    ffmpeg -v error -i "$3" -vf "crop=340:180:$(( $1 - 170 )):$(( $2 - 90 ))" \
        -f rawvideo -pix_fmt rgb24 - 2>/dev/null | sha256sum | cut -d' ' -f1
}

# ---------------------------------------------------------------- fresh ring
e2e_launch "$PKG"
dismiss_pager
e2e_wait_text "Stopwatch" 10  # bottom tab row
e2e_tap_text "Stopwatch"
sleep 1
e2e_wait_text "Resume" 10
e2e_screenshot 01-ring-fresh

# ------------------------------------------------- off-center ring tap starts
tap_ring 250 0
e2e_wait_text "Pause" 10
note "started via off-center ring tap (250px right of center)"
read -r CX CY <<< "$(ring_center)"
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
tap_ring 0 0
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
