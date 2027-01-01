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
trap 'rm -f "$TMP_XML"' EXIT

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
          sleep 1
          if dump_ui && [[ -n "$(find_node "$target")" ]]; then
            tap_text "$target" "$timeout_s"
            return 0
          fi
          # DropdownMenu content renders in its own window, so while it is open
          # the trigger label disappears from the hierarchy. If the trigger is
          # still present the tap missed; retry instead of swiping the screen
          # underneath (which would scroll the action bar out of view).
          if dump_ui && [[ -n "$(find_node "$menu" contains "$pick")" ]]; then
            sleep 1
            continue
          fi
          # Long dropdown menus are scrollable; reveal items below the fold.
          local swipe
          for swipe in 1 2 3; do
            adb_cmd shell input swipe 880 1650 880 900 250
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
          adb_cmd shell input keyevent 4
          sleep 1
          shot 16_rooted_shell_input
        fi
      fi
    else
      shot 15_rooted_no_running_containers
      adb_cmd shell input keyevent 4
    fi
  fi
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
