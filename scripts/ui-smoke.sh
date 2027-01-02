#!/usr/bin/env bash
# Automated on-device UI smoke test, screenshot capture and crash check.
#
# Works on any connected Android device/emulator (emulator CI uses an x86_64
# API 28 image; the Docker engine itself only runs on rooted ARM64 devices).
# Pass --rooted to additionally require the Docker engine to start and exercise
# container logs/shell tabs on a rooted ARM64 device.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${APK:-$ROOT/app/build/outputs/apk/release/app-release.apk}"
SHOTS_DIR="${SHOTS_DIR:-$ROOT/build/ui-smoke}"
SERIAL="${ANDROID_SERIAL:-}"
PKG="com.github.yeicor.dockerdroid"
ROOTED=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --rooted) ROOTED=1 ;;
    --apk) APK="$2"; shift ;;
    --shots) SHOTS_DIR="$2"; shift ;;
    --serial) SERIAL="$2"; shift ;;
    -h|--help)
      cat <<'EOF'
Usage: scripts/ui-smoke.sh [--rooted] [--apk PATH] [--shots DIR] [--serial SERIAL]
EOF
      exit 0
      ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

if [[ ! -f "$APK" ]]; then
  echo "error: APK not found: $APK" >&2
  exit 1
fi

ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

mkdir -p "$SHOTS_DIR"
TMP_XML="$(mktemp)"
TMP_PREFS="$(mktemp)"
TMP_BACKUP="$(mktemp)"
cleanup() {
  rm -f "$TMP_XML" "$TMP_PREFS" "$TMP_BACKUP"
  "${ADB[@]}" forward --remove tcp:18765 >/dev/null 2>&1 || true
}
trap cleanup EXIT

adb_cmd() { "${ADB[@]}" "$@"; }

# Hosted emulator runs can briefly show an ANR dialog for System UI while the
# app itself is already responding. Prefer "Wait" so the smoke test can keep
# going instead of treating the modal dialog as a missing screen.
anr_wait_coords() {
  python3 - "$TMP_XML" <<'PY'
import re
import sys
from xml.etree import ElementTree as ET

try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit(0)
texts = [node.attrib.get("text", "") for node in root.iter("node") if node.attrib.get("text")]
if not any("isn't responding" in text or "keeps stopping" in text for text in texts):
    sys.exit(0)
for node in root.iter("node"):
    text = node.attrib.get("text", "")
    resource_id = node.attrib.get("resource-id", "")
    if text != "Wait" and resource_id != "android:id/aerr_wait":
        continue
    match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
    if match:
        x1, y1, x2, y2 = map(int, match.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PY
}

dump_ui() {
  for attempt in 1 2 3 4 5; do
    if timeout 25 "${ADB[@]}" shell uiautomator dump /sdcard/dockerdroid-ui.xml >/dev/null 2>&1 &&
      timeout 10 "${ADB[@]}" exec-out cat /sdcard/dockerdroid-ui.xml >"$TMP_XML" 2>/dev/null &&
      [[ -s "$TMP_XML" ]]; then
      local coords
      coords="$(anr_wait_coords)"
      if [[ -n "$coords" ]] && ((attempt < 5)); then
        # shellcheck disable=SC2086
        adb_cmd shell input tap $coords
        sleep 2
        continue
      fi
      return 0
    fi
    sleep 1
  done
  echo "warning: failed to dump UI hierarchy" >&2
  return 1
}

# Finds a node whose text/content-desc exactly matches $1. Among matches, picks
# the bottommost one so bottom navigation labels win over page content.
find_node() {
  local target="$1" mode="${2:-exact}" pick="${3:-bottom}"
  python3 - "$TMP_XML" "$target" "$mode" "$pick" <<'PY'
import re
import sys
from xml.etree import ElementTree as ET

path, target, mode, pick = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(0)
candidates = []
for node in root.iter("node"):
    values = [node.attrib.get("text", ""), node.attrib.get("content-desc", "")]
    if mode == "contains":
        matched = any(target in v for v in values if v)
    else:
        matched = any(v == target for v in values)
    if not matched:
        continue
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
    if not m:
        continue
    x1, y1, x2, y2 = map(int, m.groups())
    if x2 <= x1 or y2 <= y1:
        continue
    candidates.append(((y1 + y2) // 2, (x1 + x2) // 2))
if candidates:
    if pick == "top":
        y, x = min(candidates)
    else:
        # Prefer bottommost node, then rightmost for bottom navigation.
        y, x = max(candidates)
    print(x, y)
PY
}

# Prints swipe coordinates inside the currently dumped popup window. Returns
# non-zero when the active window is the full-screen dialog/list behind it, so
# overflow scroll gestures never scroll the content underneath a closed menu.
menu_swipe() {
  python3 - "$TMP_XML" <<'PY'
import re
import sys
from xml.etree import ElementTree as ET

try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit(1)
first = root.find("node")
if first is None:
    sys.exit(1)
m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", first.attrib.get("bounds", ""))
if not m:
    sys.exit(1)
x1, y1, x2, y2 = map(int, m.groups())
width, height = x2 - x1, y2 - y1
if width <= 0 or height <= 0 or width >= 1000 or height >= 2200:
    sys.exit(1)
x = (x1 + x2) // 2
print(x, y2 - max(height // 5, 40), x, y1 + max(height // 5, 40))
PY
}

wait_for_text() {
  local target="$1" timeout_s="${2:-20}" mode="${3:-exact}"
  local deadline=$((SECONDS + timeout_s))
  while true; do
    if dump_ui; then
      local coords
      coords="$(find_node "$target" "$mode")"
      if [[ -n "$coords" ]]; then
        return 0
      fi
    fi
    ((SECONDS >= deadline)) && break
    sleep 1
  done
  return 1
}

wait_for_no_text() {
  local target="$1" timeout_s="${2:-10}" mode="${3:-exact}"
  local deadline=$((SECONDS + timeout_s))
  while ((SECONDS < deadline)); do
    if dump_ui; then
      local coords
      coords="$(find_node "$target" "$mode")"
      if [[ -z "$coords" ]]; then
        return 0
      fi
    fi
    sleep 1
  done
  echo "error: UI text still present: $target" >&2
  shot "failure_still_present_${target//[^A-Za-z0-9_-]/_}" || true
  exit 1
}

assert_text() {
  local target="$1" timeout_s="${2:-15}" mode="${3:-exact}"
  if ! wait_for_text "$target" "$timeout_s" "$mode"; then
    echo "error: expected UI text not found: $target" >&2
    shot "failure_missing_${target//[^A-Za-z0-9_-]/_}" || true
    exit 1
  fi
}

assert_scrolled_text() {
  local target="$1" timeout_s="${2:-15}" mode="${3:-exact}"
  local deadline=$((SECONDS + timeout_s))
  # Always inspect the hierarchy once after a swipe even if slow hosted
  # emulators push us past the deadline; otherwise the final scrolled state
  # can be captured by the failure screenshot without ever being checked.
  while true; do
    if dump_ui && [[ -n "$(find_node "$target" "$mode")" ]]; then
      return 0
    fi
    if ((SECONDS >= deadline)); then
      break
    fi
    adb_cmd shell input swipe 540 1500 540 700 300
    sleep 1
  done
  echo "error: expected scrolled UI text not found: $target" >&2
  shot "failure_missing_${target//[^A-Za-z0-9_-]/_}" || true
  exit 1
}

reveal_text() {
  local target="$1" mode="${2:-exact}"
  local attempt
  for attempt in 1 2 3 4 5; do
    if dump_ui; then
      if [[ -n "$(find_node "$target" "$mode")" ]]; then
        return 0
      fi
    fi
    adb_cmd shell input swipe 540 1900 540 500 250
    sleep 1
  done
  return 1
}

assert_reveal_text() {
  local target="$1" mode="${2:-exact}"
  if ! reveal_text "$target" "$mode"; then
    echo "error: expected UI text not found after scrolling: $target" >&2
    shot "failure_missing_${target//[^A-Za-z0-9_-]/_}" || true
    exit 1
  fi
}

tap_text() {
  local target="$1" timeout_s="${2:-15}" mode="${3:-exact}" pick="${4:-bottom}"
  local deadline=$((SECONDS + timeout_s))
  while ((SECONDS < deadline)); do
    if dump_ui; then
      local coords
      coords="$(find_node "$target" "$mode" "$pick")"
      if [[ -n "$coords" ]]; then
        # shellcheck disable=SC2086
        adb_cmd shell input tap $coords
        return 0
      fi
    fi
    sleep 1
  done
  echo "error: could not find UI element to tap: $target" >&2
  shot "failure_tap_${target//[^A-Za-z0-9_-]/_}" || true
  exit 1
}

# Taps an action whether it is shown inline or collapsed in the More/Tools
# overflow menu. ActionBar keeps as many actions inline as fit, so smoke tests
# must not assume a fixed split.
tap_action() {
  local target="$1" timeout_s="${2:-15}" pick="${3:-bottom}" only_menu="${4:-}"
  local deadline=$((SECONDS + timeout_s))
  while ((SECONDS < deadline)); do
    if dump_ui; then
      if [[ -n "$(find_node "$target" exact "$pick")" ]]; then
        tap_text "$target" "$timeout_s" exact "$pick"
        return 0
      fi
      local menu coords
      for menu in Tools More; do
        if [[ -n "$only_menu" && "$menu" != "$only_menu" ]]; then
          continue
        fi
        coords="$(find_node "$menu" contains "$pick")"
        if [[ -n "$coords" ]]; then
          # shellcheck disable=SC2086
          adb_cmd shell input tap $coords
          # Compose dropdowns can take a moment to render; poll before deciding
          # the item is missing so a slow frame does not trigger fallback swipes.
          local popup_attempt
          for popup_attempt in 1 2 3; do
            sleep 1
            if dump_ui && [[ -n "$(find_node "$target")" ]]; then
              tap_text "$target" "$timeout_s"
              return 0
            fi
          done
          # DropdownMenu content renders in its own window, so while it is open
          # the trigger label disappears from the hierarchy. If the trigger is
          # still present the tap missed; retry instead of swiping the screen
          # underneath (which would scroll the action bar out of view).
          if dump_ui && [[ -n "$(find_node "$menu" contains "$pick")" ]]; then
            sleep 1
            continue
          fi
          # Long dropdown menus are scrollable; reveal items below the fold by
          # swiping inside the popup window only.
          local swipe swipe_coords
          for swipe in 1 2 3; do
            if ! swipe_coords="$(menu_swipe)"; then
              break
            fi
            # shellcheck disable=SC2086
            adb_cmd shell input swipe $swipe_coords 250
            sleep 1
            if dump_ui && [[ -n "$(find_node "$target")" ]]; then
              tap_text "$target" "$timeout_s"
              return 0
            fi
          done
          # Close this menu before trying another overflow bar. Tap a safe
          # left margin instead of Back so a missed popup can never exit the
          # activity or navigate away from the current screen.
          adb_cmd shell input tap 20 1500
          sleep 1
          dump_ui || true
        fi
      done
    fi
    sleep 1
  done
  echo "error: action not found inline or in overflow: $target" >&2
  shot "failure_action_${target//[^A-Za-z0-9_-]/_}" || true
  exit 1
}

pref_value() {
  local key="$1"
  adb_cmd shell "run-as $PKG cat shared_prefs/dockerdroid_settings.xml" | tr -d '\r' |
    python3 -c '
import re, sys
key = sys.argv[1]
m = re.search(r"<string name=\"" + re.escape(key) + r"\">([^<]*)</string>", sys.stdin.read())
print(m.group(1) if m else "")
' "$key"
}

# Rewrites workspace paths in SharedPreferences while the app is stopped.
write_workspace_prefs() {
  local workspace="$1" opencode="$2" b64
  adb_cmd shell "run-as $PKG cat shared_prefs/dockerdroid_settings.xml" | tr -d '\r' >"$TMP_PREFS"
  b64="$(python3 - "$TMP_PREFS" "$workspace" "$opencode" <<'PY'
import base64
import re
import sys
from xml.sax.saxutils import escape

path, workspace, opencode = sys.argv[1], sys.argv[2], sys.argv[3]
xml = open(path, encoding="utf-8").read()
for key, value in (("workspace_root", workspace), ("opencode_workspace", opencode)):
    tag = f'<string name="{key}">{escape(value)}</string>'
    pattern = re.compile(r'<string name="' + re.escape(key) + r'">.*?</string>')
    if pattern.search(xml):
        xml = pattern.sub(lambda _m: tag, xml, count=1)
    else:
        xml = xml.replace("</map>", f"    {tag}\n</map>")
print(base64.b64encode(xml.encode("utf-8")).decode("ascii"))
PY
)"
  printf '%s' "$b64" | adb_cmd shell "run-as $PKG sh -c 'base64 -d > shared_prefs/dockerdroid_settings.xml'"
}

fixture_connect() {
  local engine_json port
  engine_json="$(adb_cmd shell "run-as $PKG cat files/engine-data/engine.json" | tr -d '\r')"
  FIXTURE_TOKEN="$(printf '%s' "$engine_json" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')"
  port="$(printf '%s' "$engine_json" | python3 -c 'import json,sys; print(json.load(sys.stdin)["listenAddr"].rsplit(":",1)[1])')"
  adb_cmd forward --remove tcp:18765 >/dev/null 2>&1 || true
  adb_cmd forward tcp:18765 "tcp:$port" >/dev/null
}

fixture_url() {
  printf 'http://127.0.0.1:18765%s' "$1"
}

fixture_get() {
  local path="$1"
  curl -fsS -H "Authorization: Bearer $FIXTURE_TOKEN" "$(fixture_url "$path")"
}

fixture_put() {
  local path="$1" body="$2"
  curl -fsS -X PUT -H "Authorization: Bearer $FIXTURE_TOKEN" \
    --data-binary "$body" "$(fixture_url "$path")" >/dev/null
}

fixture_delete() {
  local path="$1"
  curl -sS -X DELETE -H "Authorization: Bearer $FIXTURE_TOKEN" \
    "$(fixture_url "$path")" >/dev/null
}

fixture_auth_set() {
  local json="$1"
  curl -fsS -X POST -H "Authorization: Bearer $FIXTURE_TOKEN" \
    -H 'Content-Type: application/json' --data-binary "$json" \
    "$(fixture_url "/v1/auth")" >/dev/null
}

wait_for_engine_running() {
  if ! wait_for_text "Running" 150; then
    echo "error: Docker engine did not reach Running state" >&2
    shot "failure_engine_not_running" || true
    adb_cmd logcat -d -v threadtime | tail -200 || true
    exit 1
  fi
}

shot() {
  local name="$1"
  timeout 20 "${ADB[@]}" exec-out screencap -p >"$SHOTS_DIR/$name.png"
  if [[ ! -s "$SHOTS_DIR/$name.png" ]]; then
    echo "error: screenshot failed: $name" >&2
    return 1
  fi
  echo "captured $SHOTS_DIR/$name.png"
}

echo "==> device"
adb_cmd wait-for-device
echo "device: $(adb_cmd shell getprop ro.product.model | tr -d '\r') / $(adb_cmd shell getprop ro.build.version.release | tr -d '\r') / $(adb_cmd shell getprop ro.product.cpu.abi | tr -d '\r')"

echo "==> install $APK"
adb_cmd install -r "$APK" >/dev/null

adb_cmd logcat -c || true
adb_cmd shell am force-stop "$PKG"
adb_cmd shell am start -W -n "$PKG/.MainActivity" >/dev/null
sleep 3

echo "==> app launch"
assert_text "Engine" 30
assert_text "Resources" 10
shot 01_engine
tap_text "Settings"
assert_text "Settings" 10
assert_text "Live log" 10
tap_text "Open"
assert_text "logs · Engine" 60
assert_text "Copy all" 20
assert_text "Share" 20
shot 01b_engine_logs
tap_text "×"
assert_text "No terminal session" 10

echo "==> resources sections"
tap_text "Resources"
assert_text "Resources" 10
shot 02_resources_containers
if wait_for_text "Images" 3; then
  for section in Images Containers Compose Volumes Networks; do
    tap_text "$section"
    sleep 1
    shot "03_resources_${section,,}"
    if [[ "$section" == "Images" ]] && wait_for_text "Pull or load image" 2; then
      tap_text "Pull or load image"
      assert_text "Load tar" 10
      assert_text "ubuntu:latest" 5 contains
      if wait_for_text "Search Hub" 1 || wait_for_text "OpenCode image" 1; then
        echo "error: removed image actions should not be present" >&2
        exit 1
      fi
      shot 03b_resources_images_pull
      tap_text "Close"
      assert_text "Images" 10
    fi
  done
else
  echo "==> resource sections unavailable (engine not running); skipping"
fi

echo "==> terminal empty state and session toolbar"
tap_text "Terminal"
assert_text "Terminal" 10
assert_text "No terminal session" 10
if wait_for_text "A-" 2; then
  echo "error: font size controls should be hidden until a terminal session is active" >&2
  exit 1
fi
shot 04_terminal
tap_text "Settings"
assert_text "Settings" 10
assert_text "Live log" 10
tap_text "Open"
assert_text "logs · Engine" 60
assert_text "A-" 20
assert_text "A+" 20
tap_text "A+"
sleep 1
tap_text "A-"
sleep 1
shot 05_terminal_after_font_toggle
tap_text "×"
assert_text "No terminal session" 10

echo "==> assistant"
tap_text "Assistant"
assert_text "Assistant" 10
shot 06_assistant

echo "==> settings"
tap_text "Settings"
assert_text "Settings" 10
assert_text "Live log" 10
shot 07_settings
assert_reveal_text "Engine details" contains
tap_text "Engine details" 10 contains
if ! wait_for_text "Version" 5 contains; then
  assert_text "Start the engine to view engine details." 5 contains
fi
assert_reveal_text "Updates" contains
tap_text "Updates" 10
assert_reveal_text "Check automatically" contains
assert_reveal_text "Check now" contains
assert_reveal_text "Backup & restore" contains
tap_text "Backup & restore" 10 contains
assert_reveal_text "Include workspace" contains
assert_reveal_text "Create backup" contains
assert_reveal_text "Restore backup" contains
tap_text "Create backup"
assert_text "Create full backup?" 10
assert_text "Choose file" 5
shot 07a_settings_backup_confirm
tap_text "Cancel"
wait_for_no_text "Create full backup?" 10
assert_reveal_text "Workspace" contains

echo "==> engine"
tap_text "Engine"
assert_text "Engine" 10
shot 08_engine_final

if [[ "$ROOTED" == "1" ]]; then
  echo "==> rooted engine flow"
  if ! wait_for_text "Running" 150; then
    echo "error: Docker engine did not reach Running state" >&2
    shot 10_rooted_engine_failure || true
    adb_cmd logcat -d -v threadtime | tail -200 || true
    exit 1
  fi
  shot 10_rooted_engine_running

  # The fixture persists its virtual files and registry auth in engine data so
  # backup/restore tests can verify them. Reset to deterministic defaults in
  # case an earlier run stopped partway through.
  fixture_connect
  fixture_delete "/v1/files/content?path=/workspace/ui-fixture-restore.txt"
  fixture_delete "/v1/files/content?path=/workspace/ui-fixture-mutated.txt"
  fixture_auth_set '{"registry":"docker.io","username":"","password":""}'
  fixture_auth_set '{"registry":"ghcr.io","username":"demo-user","password":"demo-pass"}'

  # Settings registry credentials hide secrets and removal asks for confirmation.
  tap_text "Settings"
  assert_text "Settings" 10
  assert_reveal_text "Registry auth" contains
  tap_text "Registry auth" 10 contains
  assert_reveal_text "ghcr.io" contains
  assert_reveal_text "demo-user" contains
  shot 10a_rooted_registry_auth
  tap_action "Remove" 20
  assert_text "Remove registry credentials?" 10
  shot 10a2_rooted_registry_remove_confirm
  tap_text "Cancel"
  wait_for_no_text "Remove registry credentials?" 10
  assert_reveal_text "ghcr.io" contains
  tap_action "Remove" 20
  assert_text "Remove registry credentials?" 10
  tap_text "Remove"
  for _ in 1 2 3 4 5; do
    adb_cmd shell input swipe 540 700 540 1900 200
    sleep 0.5
  done
  assert_text "Removed registry credentials for ghcr.io" 15
  assert_reveal_text "None" contains
  assert_scrolled_text "No saved registry credentials." 10 contains
  tap_text "Engine"
  assert_text "Engine" 10

  # The hidden Assistant card's Logs action opens a standard live log tab in
  # Terminal.
  echo "==> assistant session logs"
  tap_text "Assistant"
  assert_text "Assistant" 10
  if ! reveal_text "Secure session" contains; then
    tap_text "Settings"
    assert_text "Settings" 10
    assert_reveal_text "About" contains
    tap_text "About" 10 contains
    sleep 1
    # Wait for the expanded About content (scrolling if needed) before moving
    # the clickable version row clear of the bottom navigation touch area.
    assert_scrolled_text "Version" 20 contains
    adb_cmd shell input swipe 540 1900 540 900 250
    sleep 1
    if dump_ui && coords="$(find_node "Version" contains)"; then
      # shellcheck disable=SC2086
      for _ in 1 2 3 4 5 6 7; do
        adb_cmd shell input tap $coords
        sleep 0.3
      done
    fi
    tap_text "Assistant"
    assert_text "Assistant" 10
    assert_reveal_text "Secure session" contains
  fi
  if ! dump_ui || [[ -z "$(find_node "Repository")" ]]; then
    tap_text "Secure session" 10 contains
    sleep 1
  fi
  assert_reveal_text "Logs"
  shot 09_secure_session
  tap_text "Logs"
  assert_text "logs · Secure session" 20
  assert_text "Copy all" 10 contains
  shot 09b_secure_session_logs
  tap_text "×"
  assert_text "No terminal session" 10
  tap_text "Engine"
  assert_text "Engine" 10

  # Recent Docker events activity card and full activity dialog.
  tap_text "Recent activity" 15 contains
  assert_text "View all" 10
  # Either loaded events ("N events" / event rows) or the empty state ("No events ...") is valid;
  # an already-running engine may have no recent start event.
  assert_text "event" 10 contains
  shot 10b_rooted_recent_activity
  tap_text "View all"
  assert_text "Activity" 10 contains
  assert_text "Window" 10
  shot 10c_rooted_activity_dialog
  tap_text "Close"
  assert_text "Engine" 10

  tap_text "Resources"
  assert_text "Resources" 10
  tap_text "Compose"
  assert_text "Resources" 10
  # Wait for the Compose project list before opening its overflow menu; during
  # slow emulator startups the previous tab can still be composed for a moment
  # and opening the wrong overflow menu then pressing Back drops to launcher.
  assert_text "demo-app" 20
  # Open the topmost (running) fixture project so the service detail exposes Kill.
  tap_action "Manage" 30 top
  assert_text "Project · demo-app" 10 contains
  # Compose details auto-monitor running project containers and aggregate stats.
  assert_text "Monitor" 10 contains
  assert_text "CPU" 10 contains
  assert_text "Containers" 10 contains
  sleep 1
  shot 11a_rooted_compose_detail
  # Project-level kill sends a selectable signal to all running project containers.
  tap_action "Kill all" 30 top
  assert_text "Kill project containers?" 10
  assert_text "Send SIGKILL" 5
  shot 11a2_rooted_compose_kill_all
  tap_text "Cancel"
  assert_text "Project · demo-app" 10 contains
  # Managed projects also expose file deletion from their detail overflow; the
  # confirmation opens over the project list, so cancel returns to the list.
  tap_action "Delete file" 30 top More
  assert_text "Delete compose file?" 10
  shot 11a4_rooted_compose_delete_file
  tap_text "Cancel"
  wait_for_no_text "Delete compose file?" 10
  assert_text "demo-app" 10
  # Compose cards expose Scale directly alongside the project detail dialog.
  tap_action "Scale" 30 top More
  assert_text "Scale service" 10
  assert_text "Replicas (0" 5 contains
  assert_text "Currently" 5 contains
  shot 11a3_rooted_compose_scale
  tap_text "Cancel"
  wait_for_no_text "Scale service" 10
  assert_text "demo-app" 10
  # Compose cards also expose project-level kill-all with the shared signal dialog.
  tap_action "Kill all" 30 top More
  assert_text "Kill project containers?" 10
  assert_text "Send SIGKILL" 5
  tap_text "Cancel"
  wait_for_no_text "Kill project containers?" 10
  assert_text "demo-app" 10
  # The expanded live monitor fills the detail viewport, so reopen the project
  # and scroll down to its service cards for per-service Kill and Remove.
  tap_action "Manage" 30 top
  assert_text "Project · demo-app" 10 contains
  assert_scrolled_text "Services" 10
  assert_scrolled_text "Pause" 10
  tap_action "Kill" 30 bottom More
  assert_text "Send signal" 10
  tap_text "Cancel"
  assert_text "Project · demo-app" 10 contains
  tap_action "Remove" 30 bottom More
  assert_text "Remove container?" 10
  tap_text "Cancel"
  assert_text "Project · demo-app" 10 contains
  tap_text "Close"
  wait_for_no_text "Project · demo-app" 10 contains
  assert_text "demo-app" 10
  tap_text "Containers"
  sleep 2
  assert_text "All (" 10 contains
  assert_text "Running (" 10 contains
  shot 11_rooted_containers

  tap_text "Running (" 10 contains
  sleep 1
  shot 11b_rooted_containers_running
  tap_text "All (" 10 contains
  sleep 1

  # Container details expose auto-tracking monitor graphs and lifecycle controls.
  tap_action "Details"
  assert_text "Tools" 10 contains
  assert_text "Logs" 10
  assert_text "Monitor" 10 contains
  assert_text "CPU" 10 contains
  assert_text "Processes (" 10 contains
  shot 11d_rooted_container_detail
  tap_action "Copy info" 20
  assert_text "Tools" 10 contains
  sleep 1
  shot 11e_rooted_container_monitor
  # Limits exposes memory reservation, swap and CPU shares alongside other limits.
  tap_action "Limits" 30 top More
  assert_text "Update container limits" 10
  assert_text "Reservation MB" 5
  assert_text "Swap MB (-1 unlimited)" 5
  assert_text "CPU shares" 5
  assert_text "CPU period µs" 5
  assert_text "CPU quota µs" 5
  assert_text "CPUs allowed" 5
  assert_scrolled_text "Block I/O weight" 15
  assert_scrolled_text "Memory swappiness" 10
  shot 11f2_rooted_container_limits
  tap_text "Cancel"
  wait_for_no_text "Update container limits" 10
  assert_text "Tools" 10 contains
  # Container details manage networks and remove the container with confirmation.
  tap_action "Manage networks" 30
  assert_text "Networks ·" 10 contains
  assert_text "Connected networks" 5
  assert_text "Connect network" 5
  shot 11f3_rooted_container_networks
  tap_text "Close"
  wait_for_no_text "Networks ·" 10 contains
  assert_text "Tools" 10 contains
  tap_action "Remove" 30
  assert_text "Remove container?" 10
  assert_text "Force remove" 5 contains
  shot 11f4_rooted_container_remove
  tap_text "Cancel"
  wait_for_no_text "Remove container?" 10
  assert_text "Tools" 10 contains
  # Published TCP ports expose a browser action when the container is running.
  if ! dump_ui || [[ -z "$(find_node "Open port")" ]]; then
    tap_text "Tools" 15 contains
    sleep 1
    if wait_for_text "Open port" 2; then
      assert_text "Open port" 5
    fi
    adb_cmd shell input keyevent 4
    sleep 1
    assert_text "Tools" 10 contains
  else
    assert_text "Open port" 10
  fi
  # Duplicating opens the create form pre-filled from container inspect.
  tap_action "Duplicate"
  assert_text "Duplicate container" 10
  assert_text "Prefilled from" 10 contains
  assert_text "db-copy" 5
  for _ in 1 2 3; do
    if dump_ui && [[ -n "$(find_node "Keep STDIN open")" ]]; then break; fi
    adb_cmd shell input swipe 540 1700 540 700 300
    sleep 1
  done
  assert_text "Keep STDIN open" 5
  shot 11g_rooted_duplicate_container
  tap_text "Cancel"
  wait_for_no_text "Duplicate container" 10
  assert_text "Resources" 10

  # Image details expose curated metadata, sized layer history and Pull latest.
  tap_text "Images"
  assert_text "Images" 10
  sleep 1
  tap_action "Details" 30 top
  assert_text "Image ·" 10 contains
  assert_text "Overview" 10
  tap_action "History" 20 top
  # History loads asynchronously after toggling; wait at the top of the dialog
  # before scrolling so a slow response cannot be skipped past.
  assert_text "Layer history" 20
  assert_scrolled_text "64.0 MiB" 15 contains
  assert_scrolled_text "apk add --no-cache ca-certificates" 5 contains
  shot 11g1_rooted_image_details_history
  tap_text "Close"
  assert_text "Images" 10
  tap_action "Details" 30 top
  assert_text "Image ·" 10 contains
  tap_action "Pull latest" 20 top
  assert_text "Pulled ghcr.io/example/web:2.4" 15
  assert_text "Images" 10

  # Build image dialog exposes buildx network, extra hosts and shared memory controls.
  tap_action "Build image" 30
  assert_text "Build image" 10
  assert_text "Target stage" 5
  assert_text "Network (optional)" 5
  assert_scrolled_text "Extra hosts (host:ip per line)" 15
  assert_scrolled_text "Shared memory MB (optional)" 15
  shot 11g2_rooted_build_image
  tap_text "Close"
  assert_text "Images" 10
  tap_text "Containers"
  assert_text "Containers" 10

  # Volume details expose backup/restore, copy info and removal.
  tap_text "Volumes"
  assert_text "Volumes" 10
  sleep 1
  tap_action "Details" 30
  assert_text "Volume ·" 10 contains
  assert_text "Copy info" 5
  tap_action "Back up" 10
  assert_text "Back up volume" 10
  assert_text "Save tar" 5
  shot 11h_rooted_volume_backup
  tap_text "Cancel"
  wait_for_no_text "Back up volume" 10
  assert_text "Volumes" 10
  tap_action "Details" 30
  assert_text "Volume ·" 10 contains
  tap_action "Restore" 10
  assert_text "Restore volume" 10
  assert_text "Choose tar" 5
  tap_text "Cancel"
  wait_for_no_text "Restore volume" 10
  assert_text "Volumes" 10
  tap_text "Containers"
  assert_text "Containers" 10

  # Network cards show connected endpoint aliases alongside addresses.
  tap_text "Networks"
  assert_text "Networks" 10
  sleep 1
  assert_scrolled_text "aliases: web, frontend" 15 contains
  shot 11h2_rooted_network_aliases
  tap_text "Containers"
  assert_text "Containers" 10

  # Open the first available container log tab, if any.
  if dump_ui && coords="$(find_node "Logs")" && [[ -n "$coords" ]]; then
    # shellcheck disable=SC2086
    adb_cmd shell input tap $coords
    assert_text "Copy all" 20 contains
    shot 12_rooted_live_logs
    assert_text "Copy all" 10 contains
    tap_text "Terminal"
    assert_text "Terminal" 10
    shot 13_rooted_terminal_logs
    # Close the tab so the shell dialog check starts from an empty terminal.
    tap_text "×"
    assert_text "No terminal session" 10
  fi

  # Open a shell from the first running container, if one is available.
  tap_text "Terminal"
  if wait_for_text "No terminal session" 5; then
    tap_text "+ Shell"
    assert_text "New shell tab" 10
    shot 14_rooted_new_shell_dialog
    if wait_for_text "Shell" 5; then
      sleep 1
      if dump_ui; then
        coords="$(python3 - "$TMP_XML" <<'PY'
import re, sys
from xml.etree import ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
for node in root.iter("node"):
    if node.attrib.get("text") == "Shell" or node.attrib.get("content-desc") == "Shell":
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            break
PY
)"
        if [[ -n "$coords" ]]; then
          # shellcheck disable=SC2086
          adb_cmd shell input tap $coords
          sleep 4
          assert_text "shell" 15 contains
          shot 15_rooted_shell
          tap_text "Keyboard"
          sleep 1
          # `input text` treats %s as a space; passing a literal space would be
          # split by the device shell into extra arguments.
          adb_cmd shell input text 'ls'
          adb_cmd shell input keyevent 66
          sleep 1
          adb_cmd shell input text 'neofetch'
          adb_cmd shell input keyevent 66
          sleep 1
          adb_cmd shell input text 'ps'
          adb_cmd shell input keyevent 66
          sleep 2
          # Hide the IME so the screenshot shows the terminal output cleanly.
          # Only send Back when the keyboard is actually visible; otherwise Back
          # would leave the app and the screenshot would capture the launcher.
          if adb_cmd shell dumpsys input_method | grep -q 'mInputShown=true'; then
            adb_cmd shell input keyevent 4
            sleep 1
          fi
          shot 16_rooted_shell_input
        fi
      fi
    else
      shot 15_rooted_no_running_containers
      adb_cmd shell input keyevent 4
    fi
  fi

  echo "==> rooted backup/restore"
  EXT_FILES="/storage/emulated/0/Android/data/$PKG/files"
  OLD_ROOT="$EXT_FILES/ui-smoke-workspaces"
  NEW_ROOT="$EXT_FILES/ui-smoke-workspaces-restored"

  # Start from deterministic workspace paths so the test never touches a
  # user's configured workspace and can verify path remapping on restore.
  adb_cmd shell am force-stop "$PKG"
  sleep 1
  adb_cmd shell "run-as $PKG sh -c 'rm -rf $OLD_ROOT $NEW_ROOT && mkdir -p $OLD_ROOT && printf workspace-backup-marker > $OLD_ROOT/ui-smoke-restore.txt'"
  write_workspace_prefs "$OLD_ROOT" "$OLD_ROOT/opencode"
  adb_cmd shell am start -W -n "$PKG/.MainActivity" >/dev/null
  sleep 3
  assert_text "Engine" 30
  wait_for_engine_running

  # Seed live fixture data and container metadata that must survive backup and
  # be restored (with workspace paths rewritten) afterwards.
  fixture_connect
  fixture_delete "/v1/files/content?path=/workspace/ui-fixture-restore.txt"
  fixture_delete "/v1/files/content?path=/workspace/ui-fixture-mutated.txt"
  fixture_put "/v1/files/content?path=/workspace/ui-fixture-restore.txt" "fixture-backup-marker"
  fixture_auth_set '{"registry":"ghcr.io","username":"demo-user","password":"demo-pass"}'
  fixture_auth_set '{"registry":"docker.io","username":"backup-user","password":"backup-pass"}'
  [[ "$(fixture_get "/v1/files/content?path=/workspace/ui-fixture-restore.txt" | tr -d '\r\n')" == "fixture-backup-marker" ]]

  RUNTIME_DIR="$(adb_cmd shell "run-as $PKG cat files/engine-data/engine.json" | tr -d '\r' |
    python3 -c 'import json,sys; print(json.load(sys.stdin)["dataDir"])')"
  cfg_b64="$(printf '{"ID":"web","MountPoints":{"/workspace":{"Source":"%s/project","Destination":"/workspace"}}}' "$OLD_ROOT" | base64 -w0)"
  host_b64="$(printf '{"Binds":["%s/project:/workspace"]}' "$OLD_ROOT" | base64 -w0)"
  adb_cmd shell "run-as $PKG sh -c 'mkdir -p files/docker-engine/data/containers/web && printf %s $cfg_b64 | base64 -d > files/docker-engine/data/containers/web/config.v2.json && printf %s $host_b64 | base64 -d > files/docker-engine/data/containers/web/hostconfig.json'"

  tap_text "Settings"
  assert_text "Settings" 10
  assert_reveal_text "Backup & restore" contains
  tap_text "Backup & restore" 10 contains
  assert_reveal_text "Include workspace" contains
  assert_reveal_text "Create backup" contains
  assert_reveal_text "Restore backup" contains
  assert_text "$OLD_ROOT" 5 contains
  tap_text "Create backup"
  assert_text "Create full backup?" 10
  assert_text "Choose file" 5
  shot 17_rooted_backup_confirm
  tap_text "Choose file"
  assert_text "SAVE" 20 contains
  sleep 1
  shot 17a_rooted_backup_save_picker
  tap_text "SAVE" 20 contains
  assert_text "Backup saved to" 180 contains
  shot 17b_rooted_backup_saved
  sleep 1

  backup_name="$(pref_value last_backup_name)"
  if [[ -z "$backup_name" ]]; then
    echo "error: backup name was not recorded in preferences" >&2
    exit 1
  fi
  backup_path="/sdcard/Download/$backup_name"
  if ! adb_cmd shell test -s "$backup_path"; then
    backup_path="$(adb_cmd shell "find /sdcard/Download /sdcard/Documents -name '$backup_name' 2>/dev/null | head -1" | tr -d '\r')"
  fi
  if [[ -z "$backup_path" ]] || ! adb_cmd shell test -s "$backup_path"; then
    echo "error: saved backup zip not found: $backup_name" >&2
    shot failure_backup_zip_missing || true
    adb_cmd shell "ls -la /sdcard/Download /sdcard/Documents" || true
    exit 1
  fi
  adb_cmd exec-out cat "$backup_path" >"$TMP_BACKUP"
  python3 - "$TMP_BACKUP" "$OLD_ROOT" "$RUNTIME_DIR" <<'PY'
import base64
import io
import json
import sys
import tarfile
import zipfile

backup_path, old_root, runtime_dir = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(backup_path) as archive:
    names = archive.namelist()
    if names[:4] != ["manifest.json", "settings.json", "workspace.tar", "engine.tar"]:
        raise SystemExit(f"unexpected backup entries: {names}")
    manifest = json.loads(archive.read("manifest.json"))
    assert manifest["workspaceRoot"] == old_root, manifest
    assert manifest["engineRuntimeDir"] == runtime_dir, manifest
    assert manifest["engineIncluded"] and manifest["workspaceIncluded"], manifest
    settings = json.loads(archive.read("settings.json"))["entries"]
    assert settings["workspace_root"]["value"] == old_root, settings.get("workspace_root")
    assert settings["opencode_workspace"]["value"] == old_root + "/opencode", settings.get("opencode_workspace")
    with tarfile.open(fileobj=io.BytesIO(archive.read("engine.tar"))) as engine:
        engine_names = engine.getnames()
        for required in (
            "fixture-state.json",
            "data/containers/web/config.v2.json",
            "data/containers/web/hostconfig.json",
        ):
            assert required in engine_names, engine_names[:20]
        state = json.load(engine.extractfile(engine.getmember("fixture-state.json")))
        marker = base64.b64decode(state["files"]["/workspace/ui-fixture-restore.txt"]["data"])
        assert marker == b"fixture-backup-marker", marker
        assert "/workspace/ui-fixture-mutated.txt" not in state["files"]
        assert state["authCreds"].get("docker.io") == "backup-user", state.get("authCreds")
        assert state["authCreds"].get("ghcr.io") == "demo-user", state.get("authCreds")
        config = json.load(engine.extractfile(engine.getmember("data/containers/web/config.v2.json")))
        assert config["MountPoints"]["/workspace"]["Source"] == old_root + "/project", config
        host_config = json.load(engine.extractfile(engine.getmember("data/containers/web/hostconfig.json")))
        assert host_config["Binds"] == [old_root + "/project:/workspace"], host_config
print("backup archive verified")
PY

  # Backup stopped and restarted the engine, so reconnect to the new fixture
  # process before mutating the live workspace/fixture state it backs up.
  fixture_connect
  fixture_delete "/v1/files/content?path=/workspace/ui-fixture-restore.txt"
  fixture_put "/v1/files/content?path=/workspace/ui-fixture-mutated.txt" "mutated-after-backup"
  fixture_auth_set '{"registry":"docker.io","username":"mutated-user","password":"mutated-pass"}'
  fixture_auth_set '{"registry":"ghcr.io","username":"","password":""}'
  [[ "$(fixture_get "/v1/files/content?path=/workspace/ui-fixture-mutated.txt" | tr -d '\r\n')" == "mutated-after-backup" ]]

  adb_cmd shell "run-as $PKG sh -c 'printf workspace-mutated > $OLD_ROOT/ui-smoke-restore.txt && printf extra-after-backup > $OLD_ROOT/ui-smoke-extra.txt'"

  # Switch to a different workspace root, leave stale files there and restart
  # the app without the in-memory preferences cache.
  adb_cmd shell am force-stop "$PKG"
  sleep 1
  adb_cmd shell "run-as $PKG sh -c 'rm -rf $NEW_ROOT && mkdir -p $NEW_ROOT && printf stale > $NEW_ROOT/ui-smoke-stale.txt'"
  write_workspace_prefs "$NEW_ROOT" "$NEW_ROOT/opencode"
  adb_cmd shell am start -W -n "$PKG/.MainActivity" >/dev/null
  sleep 3
  assert_text "Engine" 30
  wait_for_engine_running

  tap_text "Settings"
  assert_text "Settings" 10
  assert_reveal_text "Backup & restore" contains
  tap_text "Backup & restore" 10 contains
  assert_reveal_text "Include workspace" contains
  assert_reveal_text "Create backup" contains
  assert_reveal_text "Restore backup" contains
  assert_text "$NEW_ROOT" 5 contains
  tap_text "Restore backup"
  assert_text "$backup_name" 20
  tap_text "$backup_name" 20
  assert_text "Restore backup?" 30
  assert_text "workspace" 5 contains
  shot 17c_rooted_backup_restore_confirm
  tap_text "Restore"
  assert_text "Restored $backup_name" 180 contains
  shot 17d_rooted_backup_restored

  tap_text "Engine"
  assert_text "Engine" 10
  wait_for_engine_running

  marker="$(adb_cmd shell "run-as $PKG cat $NEW_ROOT/ui-smoke-restore.txt" | tr -d '\r\n')"
  if [[ "$marker" != "workspace-backup-marker" ]]; then
    echo "error: restored workspace marker mismatch: $marker" >&2
    exit 1
  fi
  if adb_cmd shell "run-as $PKG sh -c 'test -e $NEW_ROOT/ui-smoke-extra.txt'"; then
    echo "error: post-backup workspace file was not removed by restore" >&2
    exit 1
  fi
  if adb_cmd shell "run-as $PKG sh -c 'test -e $NEW_ROOT/ui-smoke-stale.txt'"; then
    echo "error: stale workspace file survived restore overwrite" >&2
    exit 1
  fi

  prefs_xml="$(adb_cmd shell "run-as $PKG cat shared_prefs/dockerdroid_settings.xml" | tr -d '\r')"
  python3 - "$NEW_ROOT" "$backup_name" "$prefs_xml" <<'PY'
import re
import sys

new_root, backup_name, xml = sys.argv[1], sys.argv[2], sys.argv[3]

def string_pref(key):
    match = re.search(r'<string name="' + re.escape(key) + r'">([^<]*)</string>', xml)
    return match.group(1) if match else None

assert string_pref("workspace_root") == new_root, string_pref("workspace_root")
assert string_pref("opencode_workspace") == new_root + "/opencode", string_pref("opencode_workspace")
assert string_pref("last_backup_name") == backup_name, string_pref("last_backup_name")
restore_match = re.search(r'<long name="last_restore_at" value="(\d+)"', xml)
assert restore_match and int(restore_match.group(1)) > 0, "last_restore_at missing"
print("restored preferences verified")
PY

  cfg_json="$(adb_cmd shell "run-as $PKG cat files/docker-engine/data/containers/web/config.v2.json" | tr -d '\r')"
  host_json="$(adb_cmd shell "run-as $PKG cat files/docker-engine/data/containers/web/hostconfig.json" | tr -d '\r')"
  python3 - "$cfg_json" "$host_json" "$NEW_ROOT" <<'PY'
import json
import sys

config = json.loads(sys.argv[1])
host_config = json.loads(sys.argv[2])
new_root = sys.argv[3]
source = config["MountPoints"]["/workspace"]["Source"]
assert source == new_root + "/project", source
assert host_config["Binds"] == [new_root + "/project:/workspace"], host_config["Binds"]
print("container metadata paths rewritten")
PY

  fixture_connect
  live_marker="$(fixture_get "/v1/files/content?path=/workspace/ui-fixture-restore.txt" | tr -d '\r\n')"
  if [[ "$live_marker" != "fixture-backup-marker" ]]; then
    echo "error: restored fixture marker mismatch: $live_marker" >&2
    exit 1
  fi
  mutated_status="$(curl -sS -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $FIXTURE_TOKEN" "$(fixture_url "/v1/files/content?path=/workspace/ui-fixture-mutated.txt")")"
  if [[ "$mutated_status" != "404" ]]; then
    echo "error: post-backup fixture file survived restore (HTTP $mutated_status)" >&2
    exit 1
  fi
  auth_json="$(fixture_get "/v1/auth")"
  python3 - "$auth_json" <<'PY'
import json
import sys

creds = {item["registry"]: item["username"] for item in json.loads(sys.argv[1])["credentials"]}
assert creds.get("docker.io") == "backup-user", creds
assert creds.get("ghcr.io") == "demo-user", creds
print("restored fixture credentials verified")
PY
  # Leave the fixture in its default credential state so the smoke test is
  # repeatable on persistent emulators.
  fixture_auth_set '{"registry":"docker.io","username":"","password":""}'
  fixture_auth_set '{"registry":"ghcr.io","username":"demo-user","password":"demo-pass"}'
fi

if ! adb_cmd shell pidof "$PKG" >/dev/null; then
  echo "error: app process is not running at end of smoke test" >&2
  exit 1
fi

LOG="$SHOTS_DIR/logcat.txt"
adb_cmd logcat -d -v threadtime >"$LOG" || true
# uiautomator's own AccessibilityNodeInfoDumper can crash while dumping a
# transient hierarchy (the script retries the dump and continues). Only fail
# for crashes/ANRs in the app process.
if grep -E "ANR in $PKG|Process: $PKG" "$LOG" >/dev/null; then
  echo "error: crash/ANR found in logcat ($LOG)" >&2
  grep -n -E "ANR in $PKG|Process: $PKG" "$LOG" | head -20 || true
  exit 1
fi

echo "UI smoke test passed. Screenshots and logcat in $SHOTS_DIR"
