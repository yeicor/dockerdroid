#!/usr/bin/env bash
set -u

usage() {
  printf 'Usage: %s <wss-url> <token>\n' "${0##*/}" >&2
}

WS_URL="${1:-}"
TOKEN="${2:-}"
if [[ -z "$WS_URL" || -z "$TOKEN" ]]; then
  usage
  exit 2
fi

HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" >/dev/null 2>&1 && pwd)"
PY="$HERE/tunnel.py"
if [[ ! -f "$PY" ]]; then
  printf 'ERROR: tunnel.py was not found next to client.sh\n' >&2
  exit 1
fi

PORT="${SESSION_PORT:-18080}"
PROXY="http://127.0.0.1:${PORT}"
WORK="$HERE"
EPHEMERAL=0
[[ -f "$HERE/.ephemeral" ]] && EPHEMERAL=1

for binary in python3 curl; do
  if ! command -v "$binary" >/dev/null 2>&1; then
    printf 'ERROR: %s is required\n' "$binary" >&2
    exit 1
  fi
done

PROXY_PID=""
WATCH_PID=""
OPENCODE_CONFIGURED=0
STALE_RESET=0
OLD_HTTP_PROXY="__UNSET__"
OLD_HTTPS_PROXY="__UNSET__"
OLD_NO_PROXY="__UNSET__"
CLEANED=0

write_upstream() {
  python3 - "$HERE/upstream.json" "$WS_URL" "$TOKEN" <<'PYUP'
import json, os, sys

path, url, token = sys.argv[1], sys.argv[2], sys.argv[3]
temporary = path + ".tmp"
with open(temporary, "w", encoding="utf-8") as handle:
    json.dump({"url": url, "token": token}, handle, separators=(",", ":"))
os.chmod(temporary, 0o600)
os.replace(temporary, path)
PYUP
}

merge_no_proxy() {
  local -a items
  local result="" item
  IFS=, read -r -a items <<< "$1,$2"
  for item in "${items[@]}"; do
    [[ -n "$item" ]] || continue
    case ",$result," in
      *",$item,"*) ;;
      *) result="${result:+$result,}$item" ;;
    esac
  done
  printf '%s' "$result"
}

restore_opencode() {
  [[ "$OPENCODE_CONFIGURED" -eq 1 || "$STALE_RESET" -eq 1 ]] || return 0
  if ! command -v opencode >/dev/null 2>&1; then
    return 0
  fi
  for spec in \
    "HTTP_PROXY:$OLD_HTTP_PROXY" \
    "HTTPS_PROXY:$OLD_HTTPS_PROXY" \
    "NO_PROXY:$OLD_NO_PROXY"; do
    key="${spec%%:*}"
    value="${spec#*:}"
    if [[ "$value" == "__UNSET__" ]]; then
      opencode service unset env "$key" >/dev/null 2>&1 || true
    else
      opencode service set env "$key" "$value" >/dev/null 2>&1 || true
    fi
  done
  opencode service restart >/dev/null 2>&1 || opencode service start >/dev/null 2>&1 || true
}

cleanup() {
  local rc=$?
  if [[ "$CLEANED" -eq 1 ]]; then
    exit "$rc"
  fi
  CLEANED=1
  trap - EXIT INT TERM HUP

  if [[ -n "$WATCH_PID" ]] && kill -0 "$WATCH_PID" 2>/dev/null; then
    kill "$WATCH_PID" 2>/dev/null || true
    for _ in {1..20}; do
      kill -0 "$WATCH_PID" 2>/dev/null || break
      sleep 0.1
    done
    if kill -0 "$WATCH_PID" 2>/dev/null; then
      kill -9 "$WATCH_PID" 2>/dev/null || true
    fi
    wait "$WATCH_PID" 2>/dev/null || true
  fi

  if [[ -n "$PROXY_PID" ]] && kill -0 "$PROXY_PID" 2>/dev/null; then
    kill "$PROXY_PID" 2>/dev/null || true
    for _ in {1..30}; do
      kill -0 "$PROXY_PID" 2>/dev/null || break
      sleep 0.1
    done
    if kill -0 "$PROXY_PID" 2>/dev/null; then
      kill -9 "$PROXY_PID" 2>/dev/null || true
    fi
    wait "$PROXY_PID" 2>/dev/null || true
  fi

  restore_opencode

  rm -f -- "$HERE/upstream.json" 2>/dev/null || true

  if [[ "$EPHEMERAL" -eq 1 ]]; then
    (cd / && rm -rf -- "$WORK") 2>/dev/null || true
  fi
  exit "$rc"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

local_proxy_port() {
  if [[ "$1" =~ ^https?://(127\.0\.0\.1|localhost|\[::1\]):([0-9]+)$ ]]; then
    printf '%s' "${BASH_REMATCH[2]}"
  fi
}

port_open() {
  python3 - "$1" <<'PYPORT' >/dev/null 2>&1
import socket, sys
try:
    with socket.create_connection(("127.0.0.1", int(sys.argv[1])), 0.25):
        pass
except OSError:
    raise SystemExit(1)
PYPORT
}

if port_open "$PORT"; then
  printf 'ERROR: 127.0.0.1:%s is already in use. The existing proxy was left untouched; set SESSION_PORT to choose another port.\n' "$PORT" >&2
  exit 1
fi

if command -v opencode >/dev/null 2>&1; then
  if ! old_json="$(opencode service get 2>/dev/null)"; then
    printf '%s\n' "ERROR: could not read OpenCode's service settings; no changes were made." >&2
    exit 1
  fi
  if [[ -n "$old_json" ]]; then
    if ! parsed="$(printf '%s' "$old_json" | python3 -c '
import json, shlex, sys
try:
    document = json.load(sys.stdin)
except Exception:
    raise SystemExit(1)
if not isinstance(document, dict):
    raise SystemExit(1)
env = document.get("env", {})
if env is None:
    env = {}
if not isinstance(env, dict):
    raise SystemExit(1)
for key in ("HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY"):
    value = env.get(key)
    print("OLD_%s=%s" % (key, shlex.quote(value if isinstance(value, str) else "__UNSET__")))
')"; then
      printf '%s\n' "ERROR: could not parse OpenCode's service settings; no changes were made." >&2
      exit 1
    fi
    eval "$parsed"
  fi
  for key in HTTP_PROXY HTTPS_PROXY; do
    var="OLD_${key}"
    value="${!var}"
    old_port="$(local_proxy_port "$value")"
    if [[ -n "$old_port" ]] && { [[ "$PROXY" == "http://127.0.0.1:${old_port}" ]] || ! port_open "$old_port"; }; then
      printf -v "$var" '%s' "__UNSET__"
      STALE_RESET=1
    fi
  done
fi

write_upstream || {
  printf 'ERROR: could not write the local proxy state\n' >&2
  exit 1
}

tunnel_log="$HERE/tunnel.log"
tunnel_state="${XDG_STATE_HOME:-$HOME/.local/state}/opencode"
if mkdir -p "$tunnel_state" 2>/dev/null; then
  tunnel_log="$tunnel_state/secure-session-tunnel.log"
fi
if ! (umask 077; : >> "$tunnel_log") 2>/dev/null; then
  tunnel_log="$HERE/tunnel.log"
  if ! (umask 077; : >> "$tunnel_log") 2>/dev/null; then
    tunnel_log="/dev/null"
  fi
fi
chmod 600 "$tunnel_log" 2>/dev/null || true
printf 'Relay log: %s\n' "$tunnel_log"

env -u HTTP_PROXY -u HTTPS_PROXY -u ALL_PROXY \
    -u http_proxy -u https_proxy -u all_proxy \
    -u SESSION_VAULT_KEY -u SESSION_GH_TOKEN \
    SESSION_TOKEN="$TOKEN" python3 "$PY" connect --url "$WS_URL" --port "$PORT" \
    --state-file "$HERE/upstream.json" >>"$tunnel_log" 2>&1 &
PROXY_PID=$!
sleep 1
if ! kill -0 "$PROXY_PID" 2>/dev/null; then
  printf 'ERROR: the local proxy failed to start; see %s\n' "$tunnel_log" >&2
  exit 1
fi

if [[ -n "${SESSION_VAULT_KEY:-}" && -n "${SESSION_REPOSITORY:-}" && -f "$HERE/watch.py" ]]; then
  if command -v gh >/dev/null 2>&1; then
    watch_log="$HERE/watch.log"
    watch_state="${XDG_STATE_HOME:-$HOME/.local/state}/opencode"
    if mkdir -p "$watch_state" 2>/dev/null; then
      watch_log="$watch_state/secure-session-watch.log"
    fi
    env -u HTTP_PROXY -u HTTPS_PROXY -u ALL_PROXY \
        -u http_proxy -u https_proxy -u all_proxy \
        SESSION_VAULT_KEY="$SESSION_VAULT_KEY" \
        SESSION_GH_TOKEN="${SESSION_GH_TOKEN:-}" \
        SESSION_REPOSITORY="$SESSION_REPOSITORY" \
        SESSION_RUN_ID="${SESSION_RUN_ID:-}" \
        SESSION_REF="${SESSION_REF:-main}" \
        SESSION_GH_USER="${SESSION_GH_USER:-${SESSION_REPOSITORY%%/*}}" \
        SESSION_WORKFLOW="${SESSION_WORKFLOW:-session.yml}" \
        python3 "$HERE/watch.py" watch \
          --state-dir "$HERE" --proxy-port "$PORT" \
          --repository "$SESSION_REPOSITORY" \
          --workflow "${SESSION_WORKFLOW:-session.yml}" \
          --ref "${SESSION_REF:-main}" \
          --run-id "${SESSION_RUN_ID:-}" \
          --proxy "${SESSION_PROXY:-}" \
          --gh-user "${SESSION_GH_USER:-${SESSION_REPOSITORY%%/*}}" \
          --log-file "$watch_log" \
          --parent-pid "$$" &
    WATCH_PID=$!
    printf 'Automatic restarts: enabled (console and log: %s)\n' "$watch_log"
  else
    printf 'WARNING: gh is not installed; automatic restarts are disabled.\n' >&2
  fi
fi
unset SESSION_VAULT_KEY SESSION_GH_TOKEN

if command -v opencode >/dev/null 2>&1; then
  OPENCODE_CONFIGURED=1
  old_no_proxy=""
  [[ "$OLD_NO_PROXY" != "__UNSET__" ]] && old_no_proxy="$OLD_NO_PROXY"
  no_proxy_value="$(merge_no_proxy "localhost,127.0.0.1,::1" "$old_no_proxy")"
  printf "%s\n" "Configuring only OpenCode's service environment (shell proxy variables are not modified)..."
  if opencode service set env HTTP_PROXY "$PROXY" >/dev/null 2>&1 &&
     opencode service set env HTTPS_PROXY "$PROXY" >/dev/null 2>&1 &&
     opencode service set env NO_PROXY "$no_proxy_value" >/dev/null 2>&1; then
    opencode service restart >/dev/null 2>&1 || opencode service start >/dev/null 2>&1 || true
    opencode reload >/dev/null 2>&1 || true
    printf '%s\n' "OpenCode service configured; existing sessions refresh at their next step boundary."
  else
    printf '%s\n' "WARNING: could not update OpenCode's service environment; the relay is still running." >&2
  fi
else
  printf '%s\n' "OpenCode not found; the relay is running but no client configuration was changed." >&2
fi

printf 'Local proxy: %s\n' "$PROXY"
printf '%s\n' "The relay is running in the foreground. Press Ctrl+C to stop it and restore OpenCode settings."

ip="$(curl -fsS --connect-timeout 5 --max-time 15 -x "$PROXY" https://api.ipify.org 2>/dev/null || true)"
if [[ -n "$ip" ]]; then
  printf 'Proxied egress IP: %s\n' "$ip"
else
  printf '%s\n' "NOTE: the egress check failed; the relay may still be starting."
fi

wait "$PROXY_PID"
rc=$?
printf '%s\n' "The relay stopped." >&2
exit "$rc"
