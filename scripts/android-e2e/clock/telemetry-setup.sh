# Shared helper for clock scenarios that assert on telemetry: enter the
# telemetry credentials through the app's real Settings UI (the once-only
# setup a user performs - telemetry stays off until it exists).
#
# Credentials come from the environment:
#   COUCH_URL   base URL of the CouchDB server (no default: no server
#               address is baked into this repo)
#   COUCH_DB    telemetry database name (no default: no database name
#               is baked into this repo either)
#   COUCH_USER  telemetry username (the scoped telemetry user; no default)
#   COUCH_PASS  telemetry password
# Source AFTER lib.sh, with $PKG resolved and note() defined.
: "${COUCH_URL:?set COUCH_URL to the CouchDB base URL for telemetry assertions}"
: "${COUCH_USER:?set COUCH_USER to the scoped telemetry user username}"
: "${COUCH_DB:?set COUCH_DB to the telemetry database name}"
: "${COUCH_PASS:?set COUCH_PASS to the scoped telemetry user password}"

seed_telemetry_credentials() {
    # land on the home screen, dismissing the first-run permission pager
    e2e_launch "$PKG"
    local i=0
    while [ "$i" -lt 6 ]; do
        if e2e_text_on_screen "Maybe later"; then
            e2e_tap_text "Maybe later"; sleep 1; i=$((i + 1))
        else
            break
        fi
    done
    # the settings gear is an unlabelled icon at the top bar's right edge,
    # aligned with the tab title's vertical center (the same technique as
    # speaker-only.sh's open_settings)
    local W TY
    W=$(adb_e shell wm size | tr -d '\r' | grep -oE '[0-9]+x[0-9]+' | tail -1 | cut -dx -f1)
    TY=$(e2e_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    if not re.search(r"text=\"(Alarm|Clock|Timer|Stopwatch)\"", tag):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    y1, y2 = int(bm.group(2)), int(bm.group(4))
    if y1 < 400:
        print((y1 + y2) // 2)
        break
')
    [ -n "$TY" ] || { note "FAIL: could not locate the top-bar title"; return 1; }
    adb_e shell input tap $(( W - 70 )) "$TY"
    e2e_wait_text "Theme" 20   # first row of the Settings screen
    e2e_scroll_to_text "Telemetry credentials"
    e2e_tap_text "Telemetry credentials"
    e2e_wait_text "CouchDB URL" 10
    e2e_tap_text "CouchDB URL"
    adb_e shell input text "$COUCH_URL"
    adb_e shell input keyevent KEYCODE_BACK   # dismiss the IME, not the dialog
    e2e_tap_text "Username"
    adb_e shell input text "$COUCH_USER"
    adb_e shell input keyevent KEYCODE_BACK
    e2e_tap_text "Password"
    adb_e shell input text "$COUCH_PASS"
    adb_e shell input keyevent KEYCODE_BACK
    e2e_tap_text "Save"
    sleep 1
}
