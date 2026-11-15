#!/usr/bin/env bash
# clock: ring (circle view) tap-to-toggle on the Pixel Fold form factors.
# Run via the standard runner against the pooled fold AVD (one AVD covers
# folded AND unfolded postures via `adb emu fold`/`unfold`):
#
#   scripts/bin/android-e2e clock stopwatch-circle-tap-fold --device-class fold
#
# Or standalone against any booted pixel_9_pro_fold AVD (see the
# android-dev skill's fold section):
#
#   ANDROID_SERIAL=emulator-5577 E2E_OUT=/tmp/foldout E2E_PKG=com.bnyro.clock \
#     scripts/android-e2e/clock/stopwatch-circle-tap-fold.sh <apk-path>
#
# Unfolded inner display (2076x2152): off-center ring tap starts the stopwatch
# and it counts; center ring tap pauses and freezes; the play/pause FAB still
# works. Then fold to the cover display (1080x2424) and repeat the ring-tap
# start; then cycle fold/unfold twice more, screenshotting each final posture.
# The elapsed digits have NO accessibility nodes (per-frame ticker), so
# counting/frozen is checked by hashing a screenshot crop of the ring center.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

APK="${1:-${E2E_APK:?usage: pass an apk path, or run via android-e2e --device-class fold}}"
note() { echo "scenario(fold): $*" >&2; }

adb_e wait-for-device
adb_e root >/dev/null 2>&1 || true   # best-effort; flaky right after boot
sleep 2
adb_e install -r "$APK" >/dev/null
# the e2e-built APK carries a .debug applicationId suffix - find the actual
# installed package AFTER the install (E2E_PKG is only the prefix; same as
# the phone scenario). || true: a grep no-match must not kill via pipefail.
PKG="$(adb_e shell pm list packages 2>/dev/null | tr -d '\r' \
    | grep -oE "^package:${E2E_PKG}(\\.[a-z]+)?" | head -1 | cut -d: -f2 || true)"
[ -n "$PKG" ] || { echo "scenario(fold): install produced no ${E2E_PKG}* package" >&2; exit 1; }
adb_e shell cmd uimode night yes   # Connor's phone is dark; the white glow needs a dark surface
adb_e shell settings put system screen_off_timeout 6000000
adb_e shell svc power stayon true
adb_e shell input keyevent KEYCODE_WAKEUP
adb_e shell cmd statusbar collapse >/dev/null 2>&1 || true

# fresh state - pm clear resets runtime permissions AND appops, so both
# grants must come AFTER it (they used to sit before the clear: on a
# pooled -read-only instance every boot is a first boot, and the app then
# parks on its "Double-check!" exact-alarm screen instead of the stopwatch)
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb_e shell appops set "$PKG" SCHEDULE_EXACT_ALARM allow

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

go_ring() { # launch, clear the intro pager, open the Stopwatch tab
    e2e_launch "$PKG"
    dismiss_pager
    e2e_wait_text "Stopwatch" 10
    e2e_tap_text "Stopwatch"
    sleep 1
    e2e_wait_text "Resume" 10
}

# Ring node: the largest android.widget.ProgressBar in the dump. Prints "cx cy w h".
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

tap_ring() { # DX DY
    local dx dy cx cy
    read -r dx dy <<EOF
$1 $2
EOF
    read -r cx cy _ _ <<< "$(ring_geom)"
    adb_e shell input tap $(( cx + dx )) $(( cy + dy ))
}

# sha256 of the 340x180 px region centered on the ring's digits. CX CY PNG.
digits_sig() {
    (ffmpeg -v error -i "$3" -vf "crop=340:180:$(( $1 - 170 )):$(( $2 - 90 ))" \
        -f rawvideo -pix_fmt rgb24 - 2>/dev/null | sha256sum | cut -d' ' -f1) || true
}

# sha256 of an off-text interior band (between digits and ring). PNG CX CY W H.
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
# Tap near the ring's edge (DX off center), then measure mean luma in small
# crops of caps landed inside the ~450ms glow window:
#   tap crop    - v30 lights this (bright spot at the finger)
#   mirror crop - mirrored across the center, 1.6 radii from the tap: v30
#                 dark; v28 would light it as much as the tap point
#   band crop   - the off-text band above the center: v30 dark (0.98 radii
#                 from the tap); v28 lit it
# The winning cap is kept as $E2E_OUT/PREFIX.png (mid-glow evidence shot).
# Leaves the watch TOGGLED; the caller undoes. Args: DX DY PREFIX DISPLAY_ID
# (empty = plain screencap).
glow_point_probe() {
    local dx="$1" dy="$2" prefix="$3" disp="$4"
    local attempt f cap t m c cx cy w h cw ch tx ty mx my by disp2
    local capcmd="screencap -p /sdcard/e2e_gpt.png"
    [ -n "$disp" ] && capcmd="screencap -d $(display_id "$disp") -p /sdcard/e2e_gpt.png"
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
    echo "scenario(fold): glow never localized to the tap point ($prefix)" >&2
    exit 1
}

display_id() { # HWC_DISPLAY_INDEX -> 64-bit id
    adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | tr -d '\r' \
        | grep "(HWC display $1)" | grep -oE 'Display [0-9]+' | head -1 | awk '{print $2}'
}

# Tap inside the ring, then take three caps immediately after touch-up (the
# display id is resolved from the HWC index first).
# input CLI completes only after injection, so these land inside the ~450ms
# glow window). The off-text interior band of at least one cap must differ
# from a settled cap taken 0.8s later (digits never reach that band, so the
# glow is the only transient there). Retries 3x, restoring the toggle state
# after each miss. Args: DX DY PREFIX DISPLAY_ID (empty = plain screencap).
glow_probe() {
    local dx="$1" dy="$2" prefix="$3" hwc="$4"
    local attempt a b cap settled cx cy w h cw ch midy x0 y0 f disp
    disp=$(display_id "$hwc")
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
    echo "scenario(fold): interior glow never caught in the mid-animation band" >&2
    exit 1
}

cap_display() { # HWC_DISPLAY_INDEX OUT - screencap of one display. exec-out
    # streams get a warning banner glued onto the PNG on multi-display AVDs;
    # write to /sdcard and pull instead (same as shot()).
    local hwc="$1" out="$2" id
    id=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | tr -d '\r' \
        | grep "(HWC display $hwc)" | grep -oE 'Display [0-9]+' | head -1 | awk '{print $2}')
    [ -n "$id" ] || { echo "scenario(fold): no display id for HWC display $hwc" >&2; return 1; }
    adb_e shell "screencap -d $id -p /sdcard/e2e_cap.png"
    adb_e pull /sdcard/e2e_cap.png "$out" >/dev/null
    adb_e shell rm -f /sdcard/e2e_cap.png
}

assert_counts() { # LABEL HWC_INDEX CX CY - two captures 3s apart must differ
    local label="$1" hwc="$2" cx="$3" cy="$4" a b png="$E2E_OUT/cnt-$RANDOM.png"
    cap_display "$hwc" "$png"
    a=$(digits_sig "$cx" "$cy" "$png")
    sleep 3
    cap_display "$hwc" "$png"
    b=$(digits_sig "$cx" "$cy" "$png")
    rm -f "$png"
    [ -n "$a" ] && [ -n "$b" ] && [ "$a" != "$b" ] \
        || { echo "scenario(fold): $label - not counting" >&2; exit 1; }
    note "$label - counting"
}

assert_frozen() { # LABEL HWC_INDEX CX CY - two captures 2s apart must be identical
    local label="$1" hwc="$2" cx="$3" cy="$4" a b png="$E2E_OUT/frz-$RANDOM.png"
    cap_display "$hwc" "$png"
    a=$(digits_sig "$cx" "$cy" "$png")
    sleep 2
    cap_display "$hwc" "$png"
    b=$(digits_sig "$cx" "$cy" "$png")
    rm -f "$png"
    [ -n "$a" ] && [ "$a" = "$b" ] \
        || { echo "scenario(fold): $label - still advancing after pause" >&2; exit 1; }
    note "$label - frozen"
}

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

posture() { adb_e shell cmd device_state print-state 2>/dev/null | tr -d '\r' | tail -1 | sed 's/^/state: /' >&2; }

DISPLAYS=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null | tr -d '\r')
note "displays: $DISPLAYS"

# ---------------------------------------------------- unfolded inner display
posture
go_ring
shot 0 01-unfold-ring-fresh
read -r _ _ UW _ <<< "$(ring_geom)"
# v30: glow follows the tap point (unfolded), then undo back to fresh
glow_point_probe $(( UW * 40 / 100 )) 0 10-unfold-glow-at-tap 0
e2e_wait_text "Pause" 10
tap_ring 0 0
sleep 1
e2e_wait_text "Resume" 10
note "unfold: glow follows the tap point"
glow_probe 300 0 unfold-start 0     # off-center tap: starts + catches the mid-glow
e2e_wait_text "Pause" 10
read -r UX UY _ _ <<< "$(ring_geom)"
assert_counts "unfold: ring-tap start" 0 "$UX" "$UY"
shot 0 02-unfold-ring-running
glow_probe 0 0 unfold-pause 0       # center tap: pauses + catches the mid-glow
e2e_wait_text "Resume" 10
assert_frozen "unfold: ring-tap pause" 0 "$UX" "$UY"
shot 0 03-unfold-ring-paused
e2e_tap_text "Resume"               # FAB regression: starts again
e2e_wait_text "Pause" 10
sleep 1
e2e_tap_text "Pause"
e2e_wait_text "Resume" 10
note "unfold: play/pause FAB still toggles"

# ------------------------------------------------------ folded cover display
adb_e emu fold
sleep 4
posture
go_ring
read -r _ _ FW _ <<< "$(ring_geom)"
# v30: glow follows the tap point on the cover display too, then undo
glow_point_probe $(( FW * 40 / 100 )) 0 12-fold-glow-at-tap 1
e2e_wait_text "Pause" 10
tap_ring 0 0
sleep 1
e2e_wait_text "Resume" 10
note "fold: glow follows the tap point"
glow_probe 250 0 fold-start 1
e2e_wait_text "Pause" 10
read -r FX FY _ _ <<< "$(ring_geom)"
assert_counts "fold: ring-tap start" 1 "$FX" "$FY"
shot 1 04-fold-ring-running
glow_probe 0 0 fold-pause 1
e2e_wait_text "Resume" 10
assert_frozen "fold: ring-tap pause" 1 "$FX" "$FY"
shot 1 05-fold-ring-paused

# ------------------------------ FAB / Lap / Stop regressions on the cover display
e2e_tap_text "Resume"               # FAB still starts on the cover display
e2e_wait_text "Pause" 10
sleep 1
e2e_tap_text "Pause"
e2e_wait_text "Resume" 10
note "fold: play/pause FAB still toggles"
shot 1 06-fold-fab-toggled
e2e_tap_text "Resume"
e2e_wait_text "Pause" 10
e2e_tap_text "Lap"
e2e_assert_text "Overall time"
note "fold: lap button still records a lap"
shot 1 07-fold-lap-recorded
e2e_tap_text "Stop"
i=0
until e2e_text_on_screen "Resume"; do
    [ "$i" -lt 10 ] || { echo "scenario(fold): ring did not reset after stop" >&2; exit 1; }
    sleep 1; i=$((i + 1))
done
note "fold: stop button still resets to the fresh ring"
shot 1 08-fold-after-stop

# ------------------------------------- fold/unfold cycle twice, final states
adb_e emu unfold
sleep 4
posture
go_ring
e2e_wait_text "Resume" 10           # paused singleton survived the transitions
shot 0 09-unfold-after-cycle
adb_e emu fold
sleep 4
posture
go_ring
e2e_wait_text "Resume" 10
shot 1 10-fold-after-cycle
note "PASS"
