#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import copy
import datetime
import fcntl
import hashlib
import hmac
import json
import os
import queue
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

USER_AGENT = "secure-session-watch/1"
COMMAND_FORMAT = "secure-session-command"
COMMAND_DOMAIN = b"secure-session-command-v1\x00"
ENDPOINT_FORMAT = "secure-session-endpoint"
ENDPOINT_DOMAIN = b"secure-session-endpoint-v1\x00"
ARTIFACT_NAME = "session-handshake"
WORKFLOW = "session.yml"
FAILURE_EVENTS = (
    "session.step.failed",
    "session.execution.failed",
    "session.compaction.failed",
)
EVENT_TYPES = ("session.status",) + FAILURE_EVENTS
SSE_TIMEOUT = 90
EVENT_RETRY_SECONDS = 2

LIMIT_MARKERS = (
    "Free usage limit reached",
    "provider.free-limit",
    "FreeUsageLimitError",
)
LIMIT_RE = re.compile("|".join(re.escape(marker) for marker in LIMIT_MARKERS), re.IGNORECASE)
LIMIT_ERROR_RE = re.compile(
    r"FreeUsageLimitError|provider\.free-limit|AI\.Error:\s*Free usage limit reached|"
    r"[\"'](?:message|error)[\"']\s*:\s*[\"']Free usage limit reached",
    re.IGNORECASE,
)
SESSION_RE = re.compile(r"sessionID=(ses_[A-Za-z0-9]+)")
LOG_LIMIT_MESSAGE_RE = re.compile(
    r'\bmessage="(?:Failed to drain Session|background compaction failed)"'
)
LOG_ERROR_LEVEL_RE = re.compile(r"\blevel=(?:ERROR|WARN|FATAL)\b")
RUN_URL_RE = re.compile(r"/actions/runs/([0-9]+)")
LEGACY_SESSION_ID_RE = re.compile(r"^ses_[0-9a-f]{64}$")
NATIVE_SESSION_ID_RE = re.compile(r"^ses_[0-9a-f]{12}[0-9A-Za-z]{14}$")
MESSAGE_ID_RE = re.compile(r"^msg_[A-Za-z0-9_-]+$")
SESSION_ID_RE = re.compile(r"^ses_[A-Za-z0-9_-]+$")
PROXY_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
EXPORT_HEADER_RE = re.compile(
    r"\A\s*#[^\n]*\r?\n[ \t]*\r?\n"
    r"\*\*Session ID:\*\*[ \t]*(ses_[A-Za-z0-9_-]+)[ \t]*\r?\n"
    r"\*\*Created:\*\*[^\n]*\r?\n"
    r"\*\*Updated:\*\*[^\n]*\r?\n"
)
NATIVE_ID_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
NATIVE_ID_COUNTER_MASK = 0xFFF
NATIVE_ID_TIMESTAMP_MODULUS = 1 << 36
NATIVE_ID_MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000
PRE_CREATE_PHASES = (
    "",
    "start",
    "queue_recorded",
    "suspended",
    "interrupted",
    "compacting",
    "compacted",
)

POLL_SECONDS = 1
HANDSHAKE_POLL_SECONDS = 2
COOLDOWN_SECONDS = 120
RETRY_SECONDS = 60
RELOAD_RETRY_SECONDS = 30
ARTIFACT_TIMEOUT = 240
COMMAND_TIMEOUT = 300
INSTANT_FAILURE_WINDOW = 30
INSTANT_RETRY_SECONDS = 3
MAX_INSTANT_FAILURES = 5
RESUME_MAX_AGE = 600
LIMIT_SETTLE_SECONDS = 4
LIMIT_POLL_SECONDS = 0.5
COMPACTION_TIMEOUT = 900
COMPACTION_POLL_SECONDS = 2
COMPACTION_MAX_ATTEMPTS = 3
QUEUE_RPC = "/api/rpc/opencode-queue"
RECOVERY_NAV_RPC = "/api/rpc/opencode-recovery-nav"
QUEUE_RPC_ATTEMPTS = 4
QUEUE_WAKE_TIMEOUT = 6 * 3600
QUEUE_WAKE_POLL_SECONDS = 2
QUEUE_WAKE_MAX_POLL_SECONDS = 30
SEED_DESCRIPTION = "Automatic recovery checkpoint"
LOGIN_HINT = "Run `gh auth status` or set SESSION_GH_TOKEN if needed."


class WatchError(Exception):
    pass


_LOG_HANDLE: Any = None
_LOG_LOCK = threading.Lock()
_WATCH_LOCK_HANDLE: Any = None


def log(message: str) -> None:
    stamp = datetime.datetime.now().astimezone().strftime("%Y-%m-%d %H:%M:%S")
    line = f"[watch {stamp}] {message}"
    print(line, flush=True)
    handle = _LOG_HANDLE
    if handle is not None:
        with _LOG_LOCK:
            try:
                handle.write(line + "\n")
                handle.flush()
            except OSError:
                pass


def open_log_file(path: str) -> None:
    global _LOG_HANDLE
    if not path:
        return
    try:
        _LOG_HANDLE = open(path, "a", encoding="utf-8", buffering=1)
    except OSError as exc:
        print(f"[watch] could not open {path}: {exc}", flush=True)


def process_alive(pid: int) -> bool:
    if not isinstance(pid, int) or pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False
    try:
        stat = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8")
    except OSError:
        return True
    fields = stat.rsplit(")", 1)
    if len(fields) == 2 and fields[1].split() and fields[1].split()[0] == "Z":
        return False
    return True


def process_command(pid: int) -> str:
    try:
        raw = Path(f"/proc/{pid}/cmdline").read_bytes()
    except OSError:
        return ""
    return " ".join(
        part.decode("utf-8", "replace") for part in raw.split(b"\0") if part
    )


def watch_lock_path(proxy_port: int) -> Path:
    state = os.environ.get("XDG_STATE_HOME")
    directory = (
        Path(state) / "opencode"
        if state
        else Path.home() / ".local" / "state" / "opencode"
    )
    if int(proxy_port) == 18080:
        return directory / "secure-session-watch.lock"
    return directory / f"secure-session-watch-{int(proxy_port)}.lock"


def proxy_identity(value: str, run_id: str = "") -> str:
    text = (value or "").strip()
    if PROXY_RE.fullmatch(text):
        return text
    if run_id and run_id.isdigit():
        candidate = f"r{run_id}"
        if PROXY_RE.fullmatch(candidate):
            return candidate
    return "p" + secrets.token_hex(12)


def acquire_watch_lock(proxy_port: int) -> Any:
    global _WATCH_LOCK_HANDLE
    path = watch_lock_path(proxy_port)
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        log(f"Could not create watcher lock directory {path.parent}: {exc}")
        return None
    try:
        handle = open(path, "a+", encoding="utf-8")
    except OSError as exc:
        log(f"Could not open watcher lock {path}: {exc}")
        return None
    locked = False
    try:
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
    except BlockingIOError:
        previous_pid = 0
        handle.seek(0)
        for _ in range(5):
            text = handle.read().strip()
            try:
                previous_pid = int(text.split()[0])
            except (ValueError, IndexError):
                previous_pid = 0
            if previous_pid:
                break
            time.sleep(0.2)
            handle.seek(0)
        if previous_pid and previous_pid != os.getpid() and process_alive(previous_pid):
            command = process_command(previous_pid)
            parts = command.split()
            if any(Path(part).name == "watch.py" for part in parts):
                log(f"Stopping stale session watcher PID {previous_pid}.")
                try:
                    os.kill(previous_pid, signal.SIGTERM)
                except OSError:
                    pass
                deadline = time.time() + 5
                while time.time() < deadline and process_alive(previous_pid):
                    time.sleep(0.1)
                if process_alive(previous_pid):
                    try:
                        os.kill(previous_pid, signal.SIGKILL)
                    except OSError:
                        pass
                    deadline = time.time() + 2
                    while time.time() < deadline and process_alive(previous_pid):
                        time.sleep(0.1)
                if not process_alive(previous_pid):
                    try:
                        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                        locked = True
                    except OSError:
                        locked = False
            else:
                log(
                    f"Refusing to start: watcher lock {path} is held by "
                    f"PID {previous_pid}."
                )
                handle.close()
                return None
        if not locked:
            log(f"Refusing to start: another session watcher holds {path}.")
            handle.close()
            return None
    except OSError as exc:
        log(f"Could not lock {path}: {exc}")
        handle.close()
        return None
    try:
        handle.seek(0)
        handle.truncate()
        handle.write(f"{os.getpid()} {proxy_port}\n")
        handle.flush()
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
    except OSError:
        pass
    _WATCH_LOCK_HANDLE = handle
    return handle


def start_parent_guard(parent_pid: int) -> None:
    if not isinstance(parent_pid, int) or parent_pid <= 0:
        return

    def guard() -> None:
        while True:
            if process_alive(parent_pid):
                time.sleep(1.0)
                continue
            log(f"Client process {parent_pid} exited; stopping watcher.")
            try:
                os.kill(os.getpid(), signal.SIGTERM)
            except OSError:
                pass
            time.sleep(3.0)
            os._exit(0)

    threading.Thread(target=guard, name="parent-guard", daemon=True).start()


def b64e(value: bytes) -> str:
    return base64.b64encode(value).decode("ascii")


def b64d(value: Any, label: str = "value") -> bytes:
    if not isinstance(value, str):
        raise WatchError(f"invalid {label}")
    try:
        return base64.b64decode(value, validate=True)
    except Exception as exc:
        raise WatchError(f"invalid {label}") from exc


def b64u(value: bytes) -> str:
    return base64.urlsafe_b64encode(value).decode("ascii").rstrip("=")


def b64ud(value: str) -> bytes:
    if not isinstance(value, str) or not value:
        raise WatchError("invalid key")
    padded = value + "=" * (-len(value) % 4)
    try:
        return base64.urlsafe_b64decode(padded)
    except Exception:
        try:
            return base64.b64decode(padded, validate=True)
        except Exception as exc:
            raise WatchError("invalid key") from exc


def run(
    command: list[str],
    *,
    timeout: float = 60,
    env: dict[str, str] | None = None,
    input_data: bytes | None = None,
) -> subprocess.CompletedProcess[bytes]:
    try:
        return subprocess.run(
            command,
            input=input_data,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            env=env,
            check=False,
        )
    except FileNotFoundError as exc:
        raise WatchError(f"{command[0]} was not found") from exc
    except subprocess.TimeoutExpired as exc:
        raise WatchError(f"{command[0]} timed out") from exc


def run_text(command: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
    result = run(command, **kwargs)
    return subprocess.CompletedProcess(
        result.args,
        result.returncode,
        result.stdout.decode("utf-8", "replace"),
        result.stderr.decode("utf-8", "replace"),
    )


def api(
    method: str,
    path: str,
    data: dict[str, Any] | None = None,
    timeout: float = 30,
    params: dict[str, Any] | None = None,
    directory: str | None = None,
) -> Any:
    if params:
        query_params: dict[str, str] = {}
        for key, value in params.items():
            if isinstance(value, bool):
                value = "true" if value else "false"
            query_params[str(key)] = str(value)
        separator = "&" if "?" in path else "?"
        path = f"{path}{separator}{urllib.parse.urlencode(query_params)}"
    command = ["opencode", "api", method, path]
    if directory:
        command.extend(
            [
                "--header",
                "x-opencode-directory:"
                + urllib.parse.quote(directory, safe=""),
            ]
        )
    if data is not None:
        command.extend(["--data", json.dumps(data, separators=(",", ":"))])
    result = run_text(command, timeout=timeout)
    if result.returncode != 0:
        detail = (result.stdout.strip() or result.stderr.strip())[:400]
        raise WatchError(f"opencode api {method} {path} failed: {detail}")
    text = result.stdout.strip()
    if not text:
        return None
    try:
        return json.loads(text)
    except json.JSONDecodeError as exc:
        raise WatchError(f"opencode api {method} {path} returned invalid JSON") from exc


def wait_for_server(timeout: float = 180) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            api("GET", "/api/info", timeout=10)
            return True
        except WatchError:
            time.sleep(1)
    return False


def active_sessions() -> set[str]:
    response = api("GET", "/api/session/active")
    data = response.get("data") if isinstance(response, dict) else None
    return set(data) if isinstance(data, dict) else set()


def pending_input_sessions() -> set[str]:
    pending: set[str] = set()
    for path in ("/api/permission/request", "/api/form"):
        try:
            response = api("GET", path)
        except WatchError:
            continue
        rows = response.get("data") if isinstance(response, dict) else None
        if not isinstance(rows, list):
            continue
        for row in rows:
            if isinstance(row, dict) and isinstance(row.get("sessionID"), str):
                pending.add(row["sessionID"])
    return pending


def session_info(session_id: str) -> dict[str, Any]:
    response = api("GET", f"/api/session/{session_id}")
    data = response.get("data") if isinstance(response, dict) else None
    if not isinstance(data, dict):
        raise WatchError("invalid session response")
    return data


def session_root(session_id: str) -> str:
    seen: set[str] = set()
    current = session_id
    while current and current not in seen:
        seen.add(current)
        try:
            info = session_info(current)
        except WatchError:
            return current
        parent = info.get("parentID")
        if not isinstance(parent, str) or not parent:
            return current
        current = parent
    return current


def write_json(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")
    os.chmod(temporary, 0o600)
    os.replace(temporary, path)


def read_json(path: Path, default: Any) -> Any:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return default
    return value


class SessionMissing(Exception):
    pass


class SessionDropped(Exception):
    pass


class RecoveryIncomplete(Exception):
    pass


class RecoveryLimitActive(Exception):
    pass


class ServiceError(WatchError):
    pass


def recovery_token(old_session_id: str, purpose: str) -> str:
    return hashlib.sha256(
        f"secure-session-recovery:token:{purpose}:v1\x00{old_session_id}".encode("utf-8")
    ).hexdigest()


def native_id_prefix(timestamp_ms: int, counter: int = 1) -> str:
    if not isinstance(timestamp_ms, int) or timestamp_ms < 0:
        raise WatchError("invalid native session timestamp")
    if not 0 < counter <= NATIVE_ID_COUNTER_MASK:
        raise WatchError("invalid native session counter")
    value = ~((timestamp_ms << 12) + counter)
    return f"{value & ((1 << 48) - 1):012x}"


def decode_native_session_id(session_id: Any) -> tuple[int, int] | None:
    if not isinstance(session_id, str) or not NATIVE_SESSION_ID_RE.fullmatch(session_id):
        return None
    prefix = int(session_id[4:16], 16)
    current = (~prefix) & ((1 << 48) - 1)
    return current >> 12, current & NATIVE_ID_COUNTER_MASK


def is_valid_native_session_id(session_id: Any, now_ms: int | None = None) -> bool:
    decoded = decode_native_session_id(session_id)
    if decoded is None:
        return False
    timestamp_mod, counter = decoded
    if counter < 1:
        return False
    if now_ms is None:
        now_ms = int(time.time() * 1000)
    delta = (timestamp_mod - (now_ms % NATIVE_ID_TIMESTAMP_MODULUS)) % NATIVE_ID_TIMESTAMP_MODULUS
    distance = min(delta, NATIVE_ID_TIMESTAMP_MODULUS - delta)
    return distance <= NATIVE_ID_MAX_AGE_MS


RECOVERY_NONCE_RE = re.compile(r"^[0-9a-f]{32}$")


def new_recovery_nonce() -> str:
    return secrets.token_hex(16)


def valid_recovery_nonce(value: Any) -> bool:
    return isinstance(value, str) and bool(RECOVERY_NONCE_RE.fullmatch(value))


def recovery_session_id(
    old_session_id: str,
    timestamp_ms: int | None = None,
    *,
    nonce: str | None = None,
) -> str:
    if timestamp_ms is None:
        timestamp_ms = int(time.time() * 1000)
    material = f"secure-session-recovery:session:v2\x00{old_session_id}"
    if nonce:
        material += f"\x00{nonce}"
    digest = hashlib.sha256(material.encode("utf-8")).digest()
    value = int.from_bytes(digest, "big")
    chars: list[str] = []
    for _ in range(14):
        value, remainder = divmod(value, len(NATIVE_ID_ALPHABET))
        chars.append(NATIVE_ID_ALPHABET[remainder])
    result = f"ses_{native_id_prefix(timestamp_ms)}{''.join(chars)}"
    if not is_valid_native_session_id(result, now_ms=timestamp_ms):
        raise WatchError("could not generate a native OpenCode session ID")
    return result


def recovery_message_id(
    old_session_id: str,
    purpose: str,
    attempt: int = 1,
    *,
    nonce: str | None = None,
) -> str:
    material = f"secure-session-recovery:{purpose}:v2\x00{old_session_id}"
    if nonce:
        material += f"\x00{nonce}"
    if purpose == "compaction":
        material += f"\x00{attempt}"
    digest = hashlib.sha256(material.encode("utf-8")).hexdigest()
    return f"msg_{digest}"


def reset_legacy_recovery(old_session_id: str, rec: dict[str, Any]) -> None:
    rec["recoveryNonce"] = new_recovery_nonce()
    rec["phase"] = "start"
    for key in (
        "summary",
        "newSessionID",
        "seedID",
        "compactionAttempt",
        "compactionRequestID",
        "compactionID",
        "compactionStartedAt",
        "queuePresent",
        "originalQueueStopped",
        "queueEntry",
        "queueSnapshot",
        "queueMigrated",
    ):
        rec.pop(key, None)
    log(f"Rotated legacy recovery state for {old_session_id} to a fresh generation.")


def initialize_recovery(old_session_id: str, entry: dict[str, Any]) -> dict[str, Any]:
    rec = entry.get("recovery")
    if not isinstance(rec, dict) or rec.get("version") != 1:
        rec = {"version": 1}
        entry["recovery"] = rec
    if not valid_recovery_nonce(rec.get("recoveryNonce")):
        if len(rec) <= 1:
            rec["recoveryNonce"] = new_recovery_nonce()
        else:
            reset_legacy_recovery(old_session_id, rec)
    nonce = rec["recoveryNonce"]
    new_id = rec.get("newSessionID")
    phase = rec.get("phase") if isinstance(rec.get("phase"), str) else ""
    malformed_before_creation = (
        phase in PRE_CREATE_PHASES
        and isinstance(new_id, str)
        and not is_valid_native_session_id(new_id)
    )
    if (
        not isinstance(new_id, str)
        or not SESSION_ID_RE.fullmatch(new_id)
        or malformed_before_creation
    ):
        rec["newSessionID"] = recovery_session_id(old_session_id, nonce=nonce)
    seed_id = rec.get("seedID")
    if not isinstance(seed_id, str) or not MESSAGE_ID_RE.fullmatch(seed_id):
        rec["seedID"] = recovery_message_id(old_session_id, "seed", nonce=nonce)
    attempt = rec.get("compactionAttempt")
    if not isinstance(attempt, int) or attempt < 1:
        attempt = 1
        rec["compactionAttempt"] = attempt
    request_id = recovery_message_id(
        old_session_id, "compaction", attempt, nonce=nonce
    )
    stored_request = rec.get("compactionRequestID")
    if stored_request != request_id:
        rec["compactionRequestID"] = request_id
        rec["compactionID"] = request_id
    if not isinstance(rec.get("compactionID"), str) or not MESSAGE_ID_RE.fullmatch(
        str(rec.get("compactionID"))
    ):
        rec["compactionID"] = request_id
    return rec


def advance_compaction_attempt(old_session_id: str, rec: dict[str, Any]) -> str:
    attempt = rec.get("compactionAttempt")
    if not isinstance(attempt, int) or attempt < 1:
        attempt = 1
    attempt += 1
    rec["compactionAttempt"] = attempt
    nonce = rec.get("recoveryNonce")
    request_id = recovery_message_id(
        old_session_id,
        "compaction",
        attempt,
        nonce=nonce if valid_recovery_nonce(nonce) else None,
    )
    rec["compactionRequestID"] = request_id
    rec["compactionID"] = request_id
    rec.pop("summary", None)
    return request_id


def is_not_found(message: str) -> bool:
    lower = message.lower()
    return "notfound" in lower or "not found" in lower or "http 404" in lower


def is_conflict(message: str) -> bool:
    lower = message.lower()
    return "409" in lower or "conflict" in lower


def error_text(value: Any) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    try:
        return json.dumps(value, ensure_ascii=False, sort_keys=True)
    except (TypeError, ValueError):
        return str(value)


def is_limit_error_text(value: Any) -> bool:
    text = error_text(value)
    return bool(text and LIMIT_ERROR_RE.search(text))


def normalize_model(value: Any) -> dict[str, Any] | None:
    if not isinstance(value, dict):
        return None
    provider = value.get("providerID")
    model_id = value.get("id")
    if not isinstance(provider, str) or not provider:
        return None
    if not isinstance(model_id, str) or not model_id:
        return None
    model: dict[str, Any] = {"providerID": provider, "id": model_id}
    variant = value.get("variant")
    if isinstance(variant, str) and variant:
        model["variant"] = variant
    return model


def normalize_selection(agent: Any, model: Any) -> dict[str, Any] | None:
    if not isinstance(agent, str) or not agent:
        return None
    normalized = normalize_model(model)
    if normalized is None:
        return None
    return {"agent": agent, "model": normalized}


def nonempty_title(value: Any) -> str:
    if not isinstance(value, str):
        return ""
    return value.strip()


def fallback_session_title(directory: Any) -> str:
    if isinstance(directory, str) and directory:
        name = os.path.basename(directory.rstrip(os.sep))
        if name:
            return name
    return "Recovered session"


def source_from_session(info: dict[str, Any], saved: dict[str, Any]) -> dict[str, Any]:
    location = info.get("location") if isinstance(info.get("location"), dict) else {}
    directory = location.get("directory") if isinstance(location.get("directory"), str) else ""
    if not directory:
        directory = saved.get("directory") if isinstance(saved.get("directory"), str) else ""
    title = nonempty_title(info.get("title")) or nonempty_title(saved.get("title"))
    if not title:
        title = fallback_session_title(directory)
    source: dict[str, Any] = {"title": title, "directory": directory}
    if directory:
        source["location"] = {"directory": directory}
    agent = info.get("agent")
    if isinstance(agent, str) and agent:
        source["agent"] = agent
    model = normalize_model(info.get("model"))
    if model is not None:
        source["model"] = model
    for key in ("metadata", "permissions"):
        if key in info:
            source[key] = copy.deepcopy(info.get(key))
    return source


def session_create_body(new_session_id: str, source: dict[str, Any]) -> dict[str, Any]:
    body: dict[str, Any] = {"id": new_session_id}
    title = nonempty_title(source.get("title"))
    if not title:
        title = fallback_session_title(source.get("directory"))
    body["title"] = title
    agent = source.get("agent")
    if isinstance(agent, str) and agent:
        body["agent"] = agent
    model = normalize_model(source.get("model"))
    if model is not None:
        body["model"] = model
    directory = source.get("directory")
    if isinstance(directory, str) and directory:
        body["location"] = {"directory": directory}
    for key in ("metadata", "permissions"):
        if key in source and source[key] is not None:
            body[key] = copy.deepcopy(source[key])
    return body


def seed_text(summary: str) -> str:
    return (
        "This is an automatic recovery checkpoint from an earlier session that was "
        "interrupted and compacted after the OpenCode free usage limit.\n\n"
        "<compaction_summary>\n"
        f"{summary.strip()}\n"
        "</compaction_summary>\n\n"
        "Use the compaction summary above as the context for the ongoing work and "
        "continue from where it left off."
    )


def api_with_retry(
    method: str,
    path: str,
    data: dict[str, Any] | None = None,
    *,
    timeout: float = 30,
    params: dict[str, Any] | None = None,
    directory: str | None = None,
    attempts: int = 3,
    delay: float = 2,
    label: str = "",
    retry_rpc_unavailable: bool = False,
) -> Any:
    last_error = ""
    for attempt in range(attempts):
        try:
            return api(
                method,
                path,
                data,
                timeout=timeout,
                params=params,
                directory=directory,
            )
        except WatchError as exc:
            last_error = str(exc)
            lower = last_error.lower()
            rpc_unavailable = (
                "rpc.unavailable" in lower or "rpc is unavailable" in lower
            )
            if (
                is_not_found(last_error)
                or is_limit_error_text(last_error)
                or is_conflict(last_error)
                or (rpc_unavailable and not retry_rpc_unavailable)
                or "queue.invalid" in lower
            ):
                raise
            if attempt + 1 < attempts:
                if label:
                    log(f"Retrying {label} after an error: {last_error[:200]}")
                time.sleep(delay)
    raise WatchError(last_error or f"opencode api {method} {path} failed")


def get_session_message(session_id: str, message_id: str) -> dict[str, Any] | None:
    try:
        response = api_with_retry(
            "GET",
            f"/api/session/{session_id}/message/{message_id}",
            label="session message",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            return None
        raise
    data = response.get("data") if isinstance(response, dict) else None
    if not isinstance(data, dict):
        raise WatchError("invalid session message response")
    return data


def list_directory_sessions(directory: str) -> list[dict[str, Any]]:
    results: list[dict[str, Any]] = []
    params: dict[str, Any] = {
        "directory": directory,
        "parentID": "null",
        "order": "desc",
        "limit": "50",
    }
    seen_cursors: set[str] = set()
    for _ in range(10):
        response = api_with_retry(
            "GET", "/api/session", params=params, label="list sessions"
        )
        data = response.get("data") if isinstance(response, dict) else None
        if isinstance(data, list):
            results.extend(row for row in data if isinstance(row, dict))
        cursor = response.get("cursor") if isinstance(response, dict) else None
        next_cursor = cursor.get("next") if isinstance(cursor, dict) else None
        if (
            not isinstance(next_cursor, str)
            or not next_cursor
            or next_cursor in seen_cursors
        ):
            break
        seen_cursors.add(next_cursor)
        params = dict(params, cursor=next_cursor)
    return results


def recovery_seed_old_session(session_id: str) -> tuple[str, int | None] | None:
    try:
        response = api_with_retry(
            "GET",
            f"/api/session/{session_id}/message",
            params={"type": "synthetic", "limit": "20", "order": "asc"},
            label="recovery seed lookup",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            return None
        raise
    rows = response.get("data") if isinstance(response, dict) else None
    if not isinstance(rows, list):
        return None
    for row in rows:
        if not isinstance(row, dict):
            continue
        metadata = row.get("metadata")
        if not isinstance(metadata, dict):
            continue
        if metadata.get("source") != "secure-session-recovery":
            continue
        old_session_id = metadata.get("oldSessionID")
        if isinstance(old_session_id, str) and old_session_id:
            time_info = row.get("time")
            created = time_info.get("created") if isinstance(time_info, dict) else None
            seed_created = created if isinstance(created, int) else None
            return old_session_id, seed_created
    return None


def session_has_work_after(session_id: str, timestamp_ms: int) -> bool:
    try:
        response = api_with_retry(
            "GET",
            f"/api/session/{session_id}/message",
            params={"limit": "20", "order": "desc"},
            timeout=60,
            label="session recovery origin activity",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            return False
        log(
            f"Could not check newer work in {session_id} after its recovery; "
            "recovering it instead of skipping it."
        )
        return True
    rows = response.get("data") if isinstance(response, dict) else None
    if not isinstance(rows, list):
        return True
    for row in rows:
        if not isinstance(row, dict):
            continue
        time_info = row.get("time")
        created = time_info.get("created") if isinstance(time_info, dict) else None
        if isinstance(created, int) and created >= timestamp_ms:
            return True
    return False


def exported_transcript_import(
    session_id: str,
) -> tuple[str, int | None, bool] | None:
    try:
        response = api_with_retry(
            "GET",
            f"/api/session/{session_id}/message",
            params={"type": "user", "limit": "2", "order": "asc"},
            timeout=60,
            label="session transcript lookup",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            return None
        raise
    rows = response.get("data") if isinstance(response, dict) else None
    if not isinstance(rows, list):
        return None
    first: dict[str, Any] | None = None
    for row in rows:
        if isinstance(row, dict):
            first = row
            break
    if first is None:
        return None
    text = first.get("text")
    if not isinstance(text, str) or not text:
        return None
    match = EXPORT_HEADER_RE.match(text[:2048])
    if not match:
        return None
    source = match.group(1)
    if not source or source == session_id:
        return None
    first_id = first.get("id")
    time_info = first.get("time")
    import_time = time_info.get("created") if isinstance(time_info, dict) else None
    imported_at = import_time if isinstance(import_time, int) else None
    extra_user = False
    for row in rows:
        if not isinstance(row, dict) or row is first:
            continue
        if isinstance(first_id, str) and row.get("id") == first_id:
            continue
        row_time = row.get("time")
        created = row_time.get("created") if isinstance(row_time, dict) else None
        if (
            imported_at is not None
            and isinstance(created, int)
            and created < imported_at
        ):
            continue
        extra_user = True
        break
    return source, imported_at, extra_user


def exported_transcript_source(session_id: str) -> str | None:
    origin = exported_transcript_import(session_id)
    return origin[0] if origin is not None else None


def transcript_copy_has_work(
    session_id: str,
    imported_at: int | None,
    extra_user: bool,
) -> bool:
    if extra_user:
        return True
    try:
        response = api_with_retry(
            "GET",
            f"/api/session/{session_id}/message",
            params={"type": "assistant", "limit": "1", "order": "desc"},
            timeout=60,
            label="session transcript activity",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            return False
        raise
    rows = response.get("data") if isinstance(response, dict) else None
    if not isinstance(rows, list):
        return True
    for row in rows:
        if not isinstance(row, dict):
            continue
        row_type = row.get("type")
        if isinstance(row_type, str) and row_type and row_type != "assistant":
            continue
        time_info = row.get("time")
        created = time_info.get("created") if isinstance(time_info, dict) else None
        if (
            imported_at is not None
            and isinstance(created, int)
            and created < imported_at
        ):
            continue
        return True
    return False


def prune_transcript_duplicates(
    sessions: dict[str, dict[str, Any]],
    *,
    exclude: set[str] | None = None,
) -> list[tuple[str, str]]:
    exclude = exclude or set()
    candidates = [
        session_id
        for session_id, entry in sessions.items()
        if isinstance(session_id, str)
        and isinstance(entry, dict)
        and session_id not in exclude
    ]
    if len(candidates) < 2:
        return []
    try:
        pending_ids = pending_input_sessions()
    except WatchError as exc:
        log(
            f"Could not check pending input before pruning transcript copies: "
            f"{exc}; retaining all copies."
        )
        return []
    pending = set(pending_ids)
    for pending_id in pending_ids:
        try:
            pending.add(session_root(pending_id))
        except WatchError:
            pass
    parents: dict[str, str] = {}
    for session_id in candidates:
        try:
            origin = exported_transcript_import(session_id)
        except WatchError as exc:
            log(f"Could not check transcript origin of {session_id}: {exc}")
            continue
        if origin is None:
            continue
        source, imported_at, extra_user = origin
        if (
            not isinstance(source, str)
            or not source
            or source == session_id
            or source not in sessions
            or source in exclude
        ):
            continue
        entry = sessions.get(session_id)
        source_entry = sessions.get(source)
        if not isinstance(entry, dict) or not isinstance(source_entry, dict):
            continue
        directory = entry.get("directory")
        source_directory = source_entry.get("directory")
        if (
            isinstance(directory, str)
            and directory
            and isinstance(source_directory, str)
            and source_directory
            and directory != source_directory
        ):
            continue
        if session_id in pending:
            log(
                f"Retaining transcript copy {session_id}: it has pending input."
            )
            continue
        try:
            has_work = transcript_copy_has_work(
                session_id, imported_at, extra_user
            )
        except WatchError as exc:
            log(
                f"Could not check transcript copy {session_id} for newer work: {exc}"
            )
            continue
        if has_work:
            log(
                f"Retaining transcript copy {session_id}: it has work after "
                "the transcript import."
            )
            continue
        parents[session_id] = source
    removed: list[tuple[str, str]] = []
    for session_id in candidates:
        current = session_id
        seen = {current}
        while True:
            parent = parents.get(current)
            if not isinstance(parent, str) or parent in seen:
                break
            seen.add(parent)
            current = parent
        if current == session_id:
            continue
        canonical = sessions.get(current)
        duplicate = sessions.get(session_id)
        if not isinstance(canonical, dict) or not isinstance(duplicate, dict):
            continue
        if not nonempty_title(canonical.get("title")):
            title = nonempty_title(duplicate.get("title"))
            if title:
                canonical["title"] = title
        copies = canonical.get("duplicateSessions")
        names = (
            [item for item in copies if isinstance(item, str) and item]
            if isinstance(copies, list)
            else []
        )
        if session_id not in names:
            names.append(session_id)
        canonical["duplicateSessions"] = names
        if sessions.pop(session_id, None) is not None:
            removed.append((session_id, current))
    for session_id, canonical_id in removed:
        log(
            f"Skipping transcript copy {session_id}: it duplicates "
            f"{canonical_id} in this recovery wave."
        )
    return removed


def find_recovered_descendant(
    old_session_id: str,
    directory: str,
    cache: dict[str, dict[str, list[tuple[str, int, int | None]]]],
) -> str | None:
    if directory not in cache:
        child_map: dict[str, list[tuple[str, int, int | None]]] = {}
        for row in list_directory_sessions(directory):
            session_id = row.get("id")
            if not isinstance(session_id, str) or not SESSION_ID_RE.fullmatch(
                session_id
            ):
                continue
            seed = recovery_seed_old_session(session_id)
            if not seed:
                continue
            predecessor, seed_created = seed
            time_info = row.get("time") if isinstance(row.get("time"), dict) else {}
            updated = time_info.get("updated")
            if not isinstance(updated, int):
                updated = 0
            if seed_created is None:
                created = time_info.get("created")
                if isinstance(created, int):
                    seed_created = created
            child_map.setdefault(predecessor, []).append(
                (session_id, updated, seed_created)
            )
        cache[directory] = child_map
    child_map = cache[directory]
    current = old_session_id
    visited = {current}
    while True:
        candidates = [
            item
            for item in child_map.get(current, [])
            if item[0] not in visited
        ]
        if not candidates:
            break
        candidates.sort(key=lambda item: (item[1], item[0]), reverse=True)
        child_id, _, seed_created = candidates[0]
        if seed_created is None or session_has_work_after(current, seed_created):
            if current == old_session_id:
                log(
                    f"Recovering {old_session_id} again: it has newer work "
                    f"after its earlier recovery into {child_id}."
                )
            break
        current = child_id
        visited.add(current)
    return current if current != old_session_id else None


def retire_recovered_origin(old_session_id: str, leaf_session_id: str, label: str) -> None:
    try:
        api_with_retry(
            "POST",
            f"/api/session/{old_session_id}/interrupt",
            params={"resume": "false"},
            label="interrupt already recovered session",
        )
    except WatchError as exc:
        if not is_not_found(str(exc)):
            log(f"Could not interrupt already recovered session {old_session_id}: {exc}")
    try:
        api_with_retry(
            "PATCH",
            f"/api/session/{old_session_id}",
            {"archived": True},
            label="archive already recovered session",
        )
    except WatchError as exc:
        if not is_not_found(str(exc)):
            log(f"Could not archive already recovered session {old_session_id}: {exc}")
    log(
        f"Skipping {label}: it was already recovered into {leaf_session_id}; "
        "leaving the old session interrupted and archived."
    )


def archive_recovered_origin(old_session_id: str) -> None:
    try:
        api_with_retry(
            "POST",
            f"/api/session/{old_session_id}/interrupt",
            params={"resume": "false"},
            label="interrupt recovered session",
        )
    except WatchError as exc:
        if not is_not_found(str(exc)):
            log(f"Could not interrupt recovered session {old_session_id}: {exc}")
    try:
        api_with_retry(
            "PATCH",
            f"/api/session/{old_session_id}",
            {"archived": True},
            label="archive recovered session",
        )
    except WatchError as exc:
        if not is_not_found(str(exc)):
            log(f"Could not archive recovered session {old_session_id}: {exc}")


def archive_skipped_duplicates(old_session_id: str, saved: dict[str, Any]) -> None:
    for duplicate_id in duplicate_queue_ids(saved):
        if duplicate_id == old_session_id:
            continue
        try:
            api_with_retry(
                "POST",
                f"/api/session/{duplicate_id}/interrupt",
                params={"resume": "false"},
                label="interrupt skipped transcript copy",
            )
        except WatchError as exc:
            if not is_not_found(str(exc)):
                log(
                    f"Could not interrupt skipped transcript copy "
                    f"{duplicate_id}: {exc}"
                )
        try:
            api_with_retry(
                "PATCH",
                f"/api/session/{duplicate_id}",
                {"archived": True},
                label="archive skipped transcript copy",
            )
        except WatchError as exc:
            if not is_not_found(str(exc)):
                log(
                    f"Could not archive skipped transcript copy {duplicate_id}: {exc}"
                )
        log(
            f"Interrupted and archived transcript copy {duplicate_id}: "
            f"it duplicates {old_session_id}."
        )


def queue_rpc(
    method: str,
    payload: dict[str, Any],
    *,
    directory: str | None = None,
) -> Any:
    response: Any = None
    for attempt in range(QUEUE_RPC_ATTEMPTS):
        try:
            response = api_with_retry(
                "POST",
                f"{QUEUE_RPC}/{method}",
                {"input": payload},
                directory=directory,
                label=f"queue {method}",
            )
            break
        except WatchError as exc:
            if queue_rpc_unavailable(exc) and attempt + 1 < QUEUE_RPC_ATTEMPTS:
                time.sleep(1)
                continue
            raise
    if isinstance(response, dict) and "output" in response:
        return response.get("output")
    return response


def queue_rpc_unavailable(exc: Exception) -> bool:
    text = str(exc).lower()
    if "rpc.unavailable" in text or "rpc is unavailable" in text:
        return True
    return "opencode-queue" in text and (
        "unavailable" in text or "not found" in text or "404" in text
    )


def notify_recovered_session(
    old_session_id: str,
    new_session_id: str,
    directory: str | None,
) -> bool:
    if not directory:
        log(
            f"Could not switch OpenCode UIs to {new_session_id}: "
            "the recovered session has no directory."
        )
        return False
    try:
        response = api_with_retry(
            "POST",
            f"{RECOVERY_NAV_RPC}/navigate",
            {"input": {"sessionID": new_session_id, "directory": directory}},
            timeout=15,
            directory=directory,
            attempts=10,
            delay=2,
            retry_rpc_unavailable=True,
            label="notify recovered session UI",
        )
    except WatchError as exc:
        log(
            f"Could not switch OpenCode UIs to {new_session_id} "
            f"after recovering {old_session_id}: {exc}"
        )
        return False
    output = response.get("output") if isinstance(response, dict) else None
    if isinstance(output, dict) and output.get("ok") is True:
        log(f"Asked OpenCode UIs in {directory} to show {new_session_id}.")
        return True
    log(
        f"Unexpected response while switching OpenCode UIs to "
        f"{new_session_id}: {str(response)[:200]}"
    )
    return False


def queue_snapshot(
    session_id: str, *, directory: str | None = None
) -> dict[str, Any] | None:
    try:
        value = queue_rpc("snapshot", {"sessionID": session_id}, directory=directory)
    except WatchError as exc:
        if queue_rpc_unavailable(exc):
            return None
        raise
    return value if isinstance(value, dict) else None


def queue_selection_from_snapshot(snapshot: dict[str, Any]) -> dict[str, Any] | None:
    for key in ("items", "scheduled"):
        rows = snapshot.get(key)
        if not isinstance(rows, list):
            continue
        for row in rows:
            if not isinstance(row, dict):
                continue
            selection = normalize_selection(row.get("agent"), row.get("model"))
            if selection is not None:
                return selection
            selection_data = row.get("selection")
            if isinstance(selection_data, dict):
                selection = normalize_selection(
                    selection_data.get("agent"), selection_data.get("model")
                )
                if selection is not None:
                    return selection
    return None


def queue_submit_command(
    session_id: str,
    command: str,
    selection: dict[str, Any],
    request_id: str,
    *,
    directory: str | None = None,
) -> Any:
    return queue_rpc(
        "submit",
        {
            "sessionID": session_id,
            "requestID": request_id,
            "prompt": {"text": command},
            "selection": selection,
        },
        directory=directory,
    )


def queue_store_path() -> Path:
    paths = debug_paths()
    data = paths.get("data") if isinstance(paths, dict) else None
    if isinstance(data, str) and data:
        return Path(data) / "opencode-queue" / "queues.json"
    xdg_data = os.environ.get("XDG_DATA_HOME")
    base = Path(xdg_data) if xdg_data else Path.home() / ".local" / "share"
    return base / "opencode" / "opencode-queue" / "queues.json"


def read_queue_store() -> dict[str, Any] | None:
    path = queue_store_path()
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None
    except (OSError, json.JSONDecodeError) as exc:
        raise WatchError(f"could not read opencode-queue state: {exc}") from exc
    return value if isinstance(value, dict) else None


def write_queue_store(store: dict[str, Any]) -> None:
    path = queue_store_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f"{path.name}.{secrets.token_hex(8)}.tmp")
    try:
        temporary.write_text(
            json.dumps(store, separators=(",", ":")) + "\n", encoding="utf-8"
        )
        os.chmod(temporary, 0o600)
        os.replace(temporary, path)
    except OSError as exc:
        raise WatchError(f"could not write opencode-queue state: {exc}") from exc
    finally:
        try:
            temporary.unlink()
        except OSError:
            pass


def queue_store_entry(session_id: str) -> dict[str, Any] | None:
    store = read_queue_store()
    if store is None:
        return None
    sessions = store.get("sessions")
    if not isinstance(sessions, dict):
        return None
    entry = sessions.get(session_id)
    return copy.deepcopy(entry) if isinstance(entry, dict) else None


def queue_receipt_item_id(request_id: str) -> str:
    digest = hashlib.sha256(request_id.encode("utf-8")).hexdigest()
    return f"msg_queue_{digest[:24]}"


def merge_queue_entries(
    source: dict[str, Any], destination: dict[str, Any]
) -> bool:
    changed = False
    receipts = destination.get("receipts")
    if not isinstance(receipts, dict):
        receipts = {}
        destination["receipts"] = receipts
        changed = True
    known: set[str] = {
        queue_receipt_item_id(str(request_id)) for request_id in receipts
    }
    destination_items = destination.get("items")
    if not isinstance(destination_items, list):
        destination_items = []
        destination["items"] = destination_items
        changed = True
    for item in destination_items:
        if isinstance(item, dict) and isinstance(item.get("id"), str):
            known.add(item["id"])
    destination_scheduled = destination.get("scheduled")
    if isinstance(destination_scheduled, list):
        for item in destination_scheduled:
            if isinstance(item, dict) and isinstance(item.get("id"), str):
                known.add(item["id"])

    source_receipts = source.get("receipts")
    if isinstance(source_receipts, dict):
        for request_id, fingerprint in source_receipts.items():
            if request_id not in receipts:
                receipts[request_id] = copy.deepcopy(fingerprint)
                changed = True

    source_items = source.get("items")
    if isinstance(source_items, list):
        for item in source_items:
            if not isinstance(item, dict):
                continue
            item_id = item.get("id")
            if isinstance(item_id, str) and item_id in known:
                continue
            if not isinstance(item_id, str) and item in destination_items:
                continue
            destination_items.append(copy.deepcopy(item))
            if isinstance(item_id, str):
                known.add(item_id)
            changed = True
    source_scheduled = source.get("scheduled")
    if isinstance(source_scheduled, list) and source_scheduled:
        if not isinstance(destination_scheduled, list):
            destination_scheduled = []
            destination["scheduled"] = destination_scheduled
            changed = True
        for item in source_scheduled:
            if not isinstance(item, dict):
                continue
            item_id = item.get("id")
            if isinstance(item_id, str) and item_id in known:
                continue
            if not isinstance(item_id, str) and item in destination_scheduled:
                continue
            destination_scheduled.append(copy.deepcopy(item))
            if isinstance(item_id, str):
                known.add(item_id)
            changed = True
    return changed


def queue_entry_from_snapshot(
    snapshot: dict[str, Any] | None, original_stopped: bool
) -> dict[str, Any] | None:
    if not isinstance(snapshot, dict):
        return None
    items = snapshot.get("items")
    items = copy.deepcopy(items) if isinstance(items, list) else []
    scheduled = snapshot.get("scheduled")
    scheduled = copy.deepcopy(scheduled) if isinstance(scheduled, list) else []
    if not items and not scheduled and not original_stopped:
        return None
    entry: dict[str, Any] = {
        "items": items,
        "stopped": bool(original_stopped),
        "receipts": {},
    }
    if scheduled:
        entry["scheduled"] = scheduled
    return entry


def stop_opencode_service() -> None:
    endpoint = service_endpoint()
    result = run_text(["opencode", "service", "stop"], timeout=120)
    if endpoint is not None:
        parsed = urllib.parse.urlsplit(endpoint[0])
        port = parsed.port
        if port is not None:
            deadline = time.time() + 30
            while time.time() < deadline and port_open(port):
                time.sleep(0.2)
            if port_open(port):
                detail = (result.stderr or result.stdout).strip()[:300]
                raise ServiceError(
                    "OpenCode service is still listening after stop"
                    + (f": {detail}" if detail else "")
                )
    elif result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()[:300]
        log(f"opencode service stop reported an error: {detail}")


def start_opencode_service() -> None:
    result = run_text(["opencode", "service", "start"], timeout=120)
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()[:300]
        if not wait_for_server(timeout=10):
            raise ServiceError(f"could not start OpenCode: {detail}")
        return
    if not wait_for_server():
        raise ServiceError("OpenCode did not become ready after starting")


def queue_migration_fallback(rec: dict[str, Any]) -> dict[str, Any] | None:
    entry = rec.get("queueEntry")
    if isinstance(entry, dict):
        return copy.deepcopy(entry)
    snapshot = rec.get("queueSnapshot")
    return queue_entry_from_snapshot(
        snapshot if isinstance(snapshot, dict) else None,
        bool(rec.get("originalQueueStopped")),
    )


def duplicate_queue_ids(saved: dict[str, Any]) -> list[str]:
    duplicates = saved.get("duplicateSessions")
    if not isinstance(duplicates, list):
        return []
    result: list[str] = []
    for item in duplicates:
        if isinstance(item, str) and item and item not in result:
            result.append(item)
    return result


def duplicate_queue_entries(
    saved: dict[str, Any],
    rec: dict[str, Any],
    sessions: dict[str, Any] | None,
) -> list[dict[str, Any]]:
    entries: list[dict[str, Any]] = []
    stored = rec.get("duplicateQueueEntries")
    if isinstance(stored, list):
        for entry in stored:
            if isinstance(entry, dict):
                entries.append(entry)
    if isinstance(sessions, dict):
        for duplicate_id in duplicate_queue_ids(saved):
            entry = sessions.get(duplicate_id)
            if isinstance(entry, dict):
                entries.append(entry)
    return entries


def has_duplicate_queue_state(
    saved: dict[str, Any],
    rec: dict[str, Any],
    sessions: dict[str, Any] | None,
) -> bool:
    entries = duplicate_queue_entries(saved, rec, sessions)
    live_unstopped = False
    if isinstance(sessions, dict):
        for duplicate_id in duplicate_queue_ids(saved):
            duplicate = sessions.get(duplicate_id)
            if (
                isinstance(duplicate, dict)
                and duplicate.get("stopped") is not True
            ):
                live_unstopped = True
                break
    if not entries and not live_unstopped:
        return False
    if isinstance(sessions, dict):
        new_session_id = rec.get("newSessionID")
        destination = (
            sessions.get(new_session_id)
            if isinstance(new_session_id, str)
            else None
        )
        if isinstance(destination, dict):
            probe = copy.deepcopy(destination)
            changed = False
            for entry in entries:
                if merge_queue_entries(entry, probe):
                    changed = True
            return changed or live_unstopped
    return bool(entries) or live_unstopped


def merge_duplicate_queue_state(
    saved: dict[str, Any],
    rec: dict[str, Any],
    destination: dict[str, Any],
    sessions: dict[str, Any] | None,
) -> bool:
    changed = False
    for entry in duplicate_queue_entries(saved, rec, sessions):
        if merge_queue_entries(entry, destination):
            changed = True
    if isinstance(sessions, dict):
        for duplicate_id in duplicate_queue_ids(saved):
            duplicate = sessions.get(duplicate_id)
            if isinstance(duplicate, dict) and duplicate.get("stopped") is not True:
                duplicate["stopped"] = True
                changed = True
    return changed


def migrate_queue_batch(
    items: list[tuple[str, dict[str, Any]]],
) -> tuple[
    list[tuple[str, dict[str, Any]]],
    list[tuple[str, dict[str, Any], Exception]],
]:
    successes: list[tuple[str, dict[str, Any]]] = []
    failures: list[tuple[str, dict[str, Any], Exception]] = []
    pending: list[tuple[str, dict[str, Any]]] = []
    try:
        store = read_queue_store()
    except WatchError as exc:
        return [], [(session_id, saved, exc) for session_id, saved in items]
    sessions = store.get("sessions") if isinstance(store, dict) else None
    if not isinstance(sessions, dict):
        sessions = {}
    for session_id, saved in items:
        rec = saved.get("recovery") if isinstance(saved.get("recovery"), dict) else {}
        new_session_id = rec.get("newSessionID")
        if not rec.get("queuePresent"):
            successes.append((session_id, saved))
            continue
        desired_stopped = bool(rec.get("originalQueueStopped"))
        destination_present = (
            isinstance(new_session_id, str)
            and isinstance(sessions.get(new_session_id), dict)
        )
        source_present = isinstance(sessions.get(session_id), dict)
        duplicate_merge = has_duplicate_queue_state(saved, rec, sessions)
        if (
            destination_present
            and not source_present
            and not duplicate_merge
            and bool(sessions[new_session_id].get("stopped")) == desired_stopped
        ):
            successes.append((session_id, saved))
            continue
        if (
            destination_present
            or source_present
            or queue_migration_fallback(rec) is not None
            or duplicate_merge
        ):
            pending.append((session_id, saved))
        else:
            successes.append((session_id, saved))
    if not pending:
        return successes, failures

    stop_opencode_service()
    pending_success: list[tuple[str, dict[str, Any]]] = []
    pending_failures: list[tuple[str, dict[str, Any], Exception]] = []
    try:
        fresh: dict[str, Any] | None = None
        read_error: Exception | None = None
        try:
            fresh = read_queue_store()
        except Exception as exc:
            read_error = exc
        if read_error is not None:
            pending_failures = [
                (session_id, saved, read_error) for session_id, saved in pending
            ]
        else:
            fresh_missing = fresh is None
            if fresh is None:
                fresh = {"version": 2, "sessions": {}}
            fresh.setdefault("version", 2)
            fresh_sessions = fresh.get("sessions")
            if not isinstance(fresh_sessions, dict):
                fresh_sessions = {}
                fresh["sessions"] = fresh_sessions
            changed = False
            to_write: list[tuple[str, dict[str, Any]]] = []
            for session_id, saved in pending:
                rec = saved.get("recovery") if isinstance(saved.get("recovery"), dict) else {}
                new_session_id = rec.get("newSessionID")
                if isinstance(new_session_id, str) and new_session_id in fresh_sessions:
                    destination = fresh_sessions.get(new_session_id)
                    changed_here = False
                    if isinstance(destination, dict):
                        desired_stopped = bool(rec.get("originalQueueStopped"))
                        if bool(destination.get("stopped")) != desired_stopped:
                            destination["stopped"] = desired_stopped
                            changed_here = True
                        source = fresh_sessions.get(session_id)
                        if isinstance(source, dict):
                            if source.get("stopped") is not True:
                                source["stopped"] = True
                                changed_here = True
                            if merge_queue_entries(source, destination):
                                changed_here = True
                        if merge_duplicate_queue_state(
                            saved, rec, destination, fresh_sessions
                        ):
                            changed_here = True
                    if changed_here:
                        changed = True
                        to_write.append((session_id, saved))
                    else:
                        pending_success.append((session_id, saved))
                    continue
                fallback = queue_migration_fallback(rec)
                duplicate_merge = has_duplicate_queue_state(
                    saved, rec, fresh_sessions
                )
                if fresh_missing and fallback is None and not duplicate_merge:
                    pending_failures.append(
                        (
                            session_id,
                            saved,
                            WatchError(
                                "opencode-queue state disappeared during migration"
                            ),
                        )
                    )
                    continue
                source = fresh_sessions.get(session_id)
                if not isinstance(source, dict):
                    source = fallback
                if isinstance(source, dict) and isinstance(new_session_id, str):
                    destination = copy.deepcopy(source)
                    destination["stopped"] = bool(rec.get("originalQueueStopped"))
                    source["stopped"] = True
                    merge_duplicate_queue_state(
                        saved, rec, destination, fresh_sessions
                    )
                    fresh_sessions[session_id] = source
                    fresh_sessions[new_session_id] = destination
                    changed = True
                    to_write.append((session_id, saved))
                elif isinstance(new_session_id, str) and duplicate_merge:
                    destination = {
                        "items": [],
                        "receipts": {},
                        "stopped": bool(rec.get("originalQueueStopped")),
                    }
                    merge_duplicate_queue_state(
                        saved, rec, destination, fresh_sessions
                    )
                    fresh_sessions[new_session_id] = destination
                    changed = True
                    to_write.append((session_id, saved))
                else:
                    pending_success.append((session_id, saved))
            if changed:
                try:
                    write_queue_store(fresh)
                except Exception as exc:
                    pending_failures.extend(
                        (session_id, saved, exc) for session_id, saved in to_write
                    )
                else:
                    pending_success.extend(to_write)
    finally:
        start_error: Exception | None = None
        try:
            start_opencode_service()
        except Exception as exc:
            start_error = exc
        if start_error is not None:
            raise start_error
    successes.extend(pending_success)
    failures.extend(pending_failures)
    return successes, failures


def migrate_queue_store(
    old_session_id: str,
    new_session_id: str,
    original_stopped: bool,
    fallback_snapshot: dict[str, Any] | None = None,
    fallback_entry: dict[str, Any] | None = None,
) -> bool:
    fallback = (
        copy.deepcopy(fallback_entry)
        if isinstance(fallback_entry, dict)
        else queue_entry_from_snapshot(fallback_snapshot, original_stopped)
    )
    store = read_queue_store()
    if store is None:
        if fallback is None:
            return False
        sessions = {}
    else:
        sessions = store.get("sessions")
        if not isinstance(sessions, dict):
            sessions = {}
            if fallback is None:
                return False
    if new_session_id not in sessions:
        if not isinstance(sessions.get(old_session_id), dict) and fallback is None:
            return False

    stop_opencode_service()
    failure: Exception | None = None
    migrated = False
    try:
        fresh = read_queue_store()
        if fresh is None:
            if fallback is None:
                raise WatchError("opencode-queue state disappeared during migration")
            fresh = {"version": 2, "sessions": {}}
        fresh.setdefault("version", 2)
        fresh_sessions = fresh.get("sessions")
        if not isinstance(fresh_sessions, dict):
            fresh_sessions = {}
            fresh["sessions"] = fresh_sessions
        if new_session_id in fresh_sessions:
            destination = fresh_sessions.get(new_session_id)
            changed = False
            if isinstance(destination, dict):
                desired_stopped = bool(original_stopped)
                if bool(destination.get("stopped")) != desired_stopped:
                    destination["stopped"] = desired_stopped
                    changed = True
                source = fresh_sessions.get(old_session_id)
                if isinstance(source, dict):
                    if source.get("stopped") is not True:
                        source["stopped"] = True
                        changed = True
                    if merge_queue_entries(source, destination):
                        changed = True
            if changed:
                write_queue_store(fresh)
            migrated = True
        else:
            source = fresh_sessions.get(old_session_id)
            if not isinstance(source, dict) and fallback is not None:
                source = copy.deepcopy(fallback)
            if isinstance(source, dict):
                destination = copy.deepcopy(source)
                destination["stopped"] = bool(original_stopped)
                source["stopped"] = True
                fresh_sessions[old_session_id] = source
                fresh_sessions[new_session_id] = destination
                write_queue_store(fresh)
                migrated = True
    except Exception as exc:
        failure = exc
    start_failure: Exception | None = None
    try:
        start_opencode_service()
    except Exception as exc:
        start_failure = exc
    if failure is not None:
        raise failure
    if start_failure is not None:
        raise start_failure
    return migrated


def record_queue_state(
    old_session_id: str,
    rec: dict[str, Any],
    source: dict[str, Any],
    persist: Any,
    duplicates: list[Any] | None = None,
) -> dict[str, Any] | None:
    directory = source.get("directory")
    queue_directory = directory if isinstance(directory, str) and directory else None
    snapshot = queue_snapshot(old_session_id, directory=queue_directory)
    store_entry = queue_store_entry(old_session_id)
    items = snapshot.get("items") if isinstance(snapshot, dict) else None
    scheduled = snapshot.get("scheduled") if isinstance(snapshot, dict) else None
    has_snapshot_work = bool(
        (isinstance(items, list) and items)
        or (isinstance(scheduled, list) and scheduled)
        or (isinstance(snapshot, dict) and snapshot.get("stopped") is True)
    )
    has_canonical_queue = store_entry is not None or has_snapshot_work
    duplicate_entries: list[dict[str, Any]] = []
    duplicate_stopped: list[bool] = []
    duplicate_ids: list[str] = []
    if isinstance(duplicates, list):
        for item in duplicates:
            if (
                isinstance(item, str)
                and item
                and item != old_session_id
                and item not in duplicate_ids
            ):
                duplicate_ids.append(item)
    for duplicate_id in duplicate_ids:
        duplicate_entry = queue_store_entry(duplicate_id)
        if not isinstance(duplicate_entry, dict):
            try:
                duplicate_snapshot = queue_snapshot(
                    duplicate_id, directory=queue_directory
                )
            except WatchError as exc:
                log(
                    f"Could not inspect queue state for duplicate "
                    f"{duplicate_id}: {exc}"
                )
                duplicate_snapshot = None
            if isinstance(duplicate_snapshot, dict):
                duplicate_entry = queue_entry_from_snapshot(
                    duplicate_snapshot,
                    bool(duplicate_snapshot.get("stopped")),
                )
        if not isinstance(duplicate_entry, dict):
            continue
        dup_items = duplicate_entry.get("items")
        dup_scheduled = duplicate_entry.get("scheduled")
        duplicate_work = bool(
            (isinstance(dup_items, list) and dup_items)
            or (isinstance(dup_scheduled, list) and dup_scheduled)
            or duplicate_entry.get("stopped") is True
        )
        if duplicate_work:
            duplicate_entries.append(copy.deepcopy(duplicate_entry))
            duplicate_stopped.append(bool(duplicate_entry.get("stopped")))
    present = has_canonical_queue or bool(duplicate_entries)
    if has_canonical_queue:
        if snapshot is not None:
            original_stopped = bool(snapshot.get("stopped"))
        elif store_entry is not None:
            original_stopped = bool(store_entry.get("stopped"))
        else:
            original_stopped = False
    elif duplicate_entries:
        original_stopped = all(duplicate_stopped)
    else:
        original_stopped = False
    rec["queuePresent"] = present
    rec["originalQueueStopped"] = original_stopped
    if store_entry is not None:
        rec["queueEntry"] = copy.deepcopy(store_entry)
    elif snapshot is not None:
        rec["queueSnapshot"] = copy.deepcopy(snapshot)
    if duplicate_entries:
        rec["duplicateQueueEntries"] = duplicate_entries
    else:
        rec.pop("duplicateQueueEntries", None)
    rec["phase"] = "queue_recorded"
    persist()
    return snapshot


def suspend_old_queue(
    old_session_id: str,
    rec: dict[str, Any],
    source: dict[str, Any],
    persist: Any,
) -> None:
    if not rec.get("queuePresent"):
        rec["phase"] = "suspended"
        persist()
        return
    directory = source.get("directory")
    queue_directory = directory if isinstance(directory, str) and directory else None
    snapshot = queue_snapshot(old_session_id, directory=queue_directory)
    if snapshot is None:
        rec["phase"] = "suspended"
        persist()
        return
    items = snapshot.get("items") if isinstance(snapshot.get("items"), list) else []
    scheduled = (
        snapshot.get("scheduled")
        if isinstance(snapshot.get("scheduled"), list)
        else []
    )
    selection = queue_selection_from_snapshot(snapshot)
    if selection is None:
        selection = normalize_selection(source.get("agent"), source.get("model"))
    if selection is None:
        if snapshot.get("stopped") is True:
            rec["phase"] = "suspended"
            persist()
            return
        raise RecoveryIncomplete(
            "Cannot pause the queue before compaction: no agent/model selection is available."
        )
    nonce = rec.get("recoveryNonce")
    stop_purpose = "queue-stop" + (f":{nonce}" if valid_recovery_nonce(nonce) else "")
    result = queue_submit_command(
        old_session_id,
        "/queue:stop",
        selection,
        recovery_token(old_session_id, stop_purpose),
        directory=queue_directory,
    )
    if not (isinstance(result, dict) and result.get("stopped") is True):
        after = queue_snapshot(old_session_id, directory=queue_directory)
        if after is None or after.get("stopped") is not True:
            if items or scheduled or not rec.get("originalQueueStopped"):
                raise RecoveryIncomplete("The queue did not pause before compaction.")
    else:
        after = queue_snapshot(old_session_id, directory=queue_directory)
    latest_entry = queue_store_entry(old_session_id)
    if latest_entry is not None:
        rec["queueEntry"] = latest_entry
    if isinstance(after, dict):
        rec["queueSnapshot"] = after
    rec["phase"] = "suspended"
    persist()


def interrupt_old_session(old_session_id: str, rec: dict[str, Any], persist: Any) -> None:
    try:
        api_with_retry(
            "POST",
            f"/api/session/{old_session_id}/interrupt",
            params={"resume": "false"},
            label="interrupt session",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            raise SessionDropped(old_session_id) from exc
        if is_limit_error_text(exc):
            raise RecoveryLimitActive(str(exc)) from exc
        raise
    rec["phase"] = "interrupted"
    persist()


def is_compaction_unavailable_text(value: Any) -> bool:
    text = error_text(value).lower()
    return (
        "compaction.unavailable" in text
        or "nothing to compact yet" in text
    )


def latest_completed_compaction_summary(session_id: str) -> str | None:
    try:
        response = api_with_retry(
            "GET",
            f"/api/session/{session_id}/message",
            params={"type": "compaction", "limit": "100", "order": "desc"},
            timeout=60,
            label="session compaction lookup",
        )
    except WatchError as exc:
        if is_not_found(str(exc)):
            return None
        raise
    rows = response.get("data") if isinstance(response, dict) else None
    if not isinstance(rows, list):
        return None
    for row in rows:
        if not isinstance(row, dict):
            continue
        row_type = row.get("type")
        if isinstance(row_type, str) and row_type and row_type != "compaction":
            continue
        if row.get("status") != "completed":
            continue
        summary = row.get("summary")
        if isinstance(summary, str) and summary.strip():
            return summary
    return None


def recover_unavailable_compaction(
    old_session_id: str,
    rec: dict[str, Any],
    persist: Any,
) -> bool:
    try:
        summary = latest_completed_compaction_summary(old_session_id)
    except WatchError as exc:
        log(
            f"Could not look up an earlier compaction summary for "
            f"{old_session_id}: {exc}"
        )
        summary = None
    if not isinstance(summary, str) or not summary.strip():
        return False
    rec["summary"] = summary
    rec["phase"] = "compacted"
    rec.pop("compactionStartedAt", None)
    persist()
    log(
        f"Compaction for {old_session_id} had nothing new to summarize; "
        "reusing its completed compaction summary."
    )
    return True


def handle_unavailable_compaction(
    old_session_id: str,
    rec: dict[str, Any],
    persist: Any,
    detail: str,
) -> None:
    if recover_unavailable_compaction(old_session_id, rec, persist):
        return
    advance_compaction_attempt(old_session_id, rec)
    rec["phase"] = "interrupted"
    rec.pop("compactionStartedAt", None)
    persist()
    raise RecoveryIncomplete(
        "Compaction had nothing to summarize and no completed summary is "
        f"available: {error_text(detail)[:240]}"
    )


def handle_failed_compaction(
    old_session_id: str,
    rec: dict[str, Any],
    persist: Any,
    detail: str,
    failures: int,
) -> None:
    if is_compaction_unavailable_text(detail):
        handle_unavailable_compaction(old_session_id, rec, persist, detail)
        return
    if is_limit_error_text(detail):
        advance_compaction_attempt(old_session_id, rec)
        rec["phase"] = "interrupted"
        rec.pop("compactionStartedAt", None)
        persist()
        raise RecoveryLimitActive(detail)
    advance_compaction_attempt(old_session_id, rec)
    rec["phase"] = "interrupted"
    rec.pop("compactionStartedAt", None)
    persist()
    log(
        f"Compaction attempt failed for {old_session_id} "
        f"({failures}/{COMPACTION_MAX_ATTEMPTS}): {detail[:240]}"
    )
    if failures >= COMPACTION_MAX_ATTEMPTS:
        raise RecoveryIncomplete(
            f"Compaction failed {failures} times: {detail[:240]}"
        )


def compact_session(
    old_session_id: str,
    rec: dict[str, Any],
    persist: Any,
) -> None:
    failures = 0
    while True:
        if rec.get("phase") == "interrupted":
            request_id = rec["compactionRequestID"]
            existing = get_session_message(old_session_id, request_id)
            if existing is not None:
                if existing.get("type") != "compaction":
                    raise RecoveryIncomplete(
                        f"Compaction request ID {request_id} belongs to another message."
                    )
                rec["compactionID"] = request_id
                rec["phase"] = "compacting"
                rec["compactionStartedAt"] = int(time.time())
                persist()
                continue
            try:
                response = api_with_retry(
                    "POST",
                    f"/api/session/{old_session_id}/compact",
                    {"id": request_id},
                    timeout=60,
                    label="start compaction",
                )
            except WatchError as exc:
                detail = str(exc)
                if is_not_found(detail):
                    raise SessionDropped(old_session_id) from exc
                if is_limit_error_text(detail):
                    raise RecoveryLimitActive(detail) from exc
                if is_compaction_unavailable_text(detail):
                    handle_unavailable_compaction(
                        old_session_id, rec, persist, detail
                    )
                    return
                if is_conflict(detail):
                    existing = get_session_message(old_session_id, request_id)
                    if existing is not None and existing.get("type") == "compaction":
                        rec["compactionID"] = request_id
                        rec["phase"] = "compacting"
                        rec["compactionStartedAt"] = int(time.time())
                        persist()
                        continue
                    raise RecoveryIncomplete(
                        f"Compaction request conflicted without a compaction message: {detail[:240]}"
                    ) from exc
                raise
            data = response.get("data") if isinstance(response, dict) else None
            returned_id = data.get("id") if isinstance(data, dict) else None
            if not isinstance(returned_id, str) or not MESSAGE_ID_RE.fullmatch(returned_id):
                returned_id = request_id
            rec["compactionID"] = returned_id
            rec["phase"] = "compacting"
            rec["compactionStartedAt"] = int(time.time())
            persist()
            continue

        if rec.get("phase") != "compacting":
            return

        compaction_id = rec.get("compactionID") or rec.get("compactionRequestID")
        if not isinstance(compaction_id, str) or not MESSAGE_ID_RE.fullmatch(compaction_id):
            raise RecoveryIncomplete("The compaction message ID is invalid.")
        deadline = time.time() + COMPACTION_TIMEOUT
        while True:
            message = get_session_message(old_session_id, compaction_id)
            if message is None and compaction_id != rec.get("compactionRequestID"):
                request_id = rec.get("compactionRequestID")
                if isinstance(request_id, str):
                    message = get_session_message(old_session_id, request_id)
                    if message is not None:
                        compaction_id = request_id
                        rec["compactionID"] = request_id
                        persist()
            if message is not None:
                status = message.get("status")
                if status == "completed":
                    summary = message.get("summary")
                    if isinstance(summary, str) and summary.strip():
                        rec["summary"] = summary
                        rec["phase"] = "compacted"
                        rec.pop("compactionStartedAt", None)
                        persist()
                        return
                    failures += 1
                    handle_failed_compaction(
                        old_session_id,
                        rec,
                        persist,
                        "compaction completed without a summary",
                        failures,
                    )
                    break
                if status == "failed":
                    failures += 1
                    detail = error_text(message.get("error")) or "compaction failed"
                    handle_failed_compaction(
                        old_session_id, rec, persist, detail, failures
                    )
                    time.sleep(2)
                    break
            if time.time() >= deadline:
                persist()
                raise RecoveryIncomplete(
                    f"Timed out waiting for compaction {compaction_id}."
                )
            time.sleep(COMPACTION_POLL_SECONDS)


def ensure_recovery_session(
    old_session_id: str,
    new_session_id: str,
    source: dict[str, Any],
    persist: Any,
) -> None:
    try:
        existing = session_info(new_session_id)
    except WatchError as exc:
        if not is_not_found(str(exc)):
            raise
    else:
        if existing.get("id") != new_session_id:
            raise RecoveryIncomplete(
                f"OpenCode returned an unexpected session ID {existing.get('id')!r}."
            )
        return
    body = session_create_body(new_session_id, source)
    try:
        api_with_retry("POST", "/api/session", body, label="create recovery session")
    except WatchError as exc:
        if is_not_found(str(exc)):
            raise SessionDropped(old_session_id) from exc
        if is_conflict(str(exc)):
            try:
                existing = session_info(new_session_id)
            except WatchError as inner:
                raise RecoveryIncomplete(
                    f"The replacement session {new_session_id} could not be verified: {inner}"
                ) from inner
            if existing.get("id") == new_session_id:
                return
        raise
    try:
        info = session_info(new_session_id)
    except WatchError as exc:
        if is_not_found(str(exc)):
            raise RecoveryIncomplete(
                f"The replacement session {new_session_id} was not created."
            ) from exc
        raise
    if info.get("id") != new_session_id:
        raise RecoveryIncomplete(
            f"OpenCode returned an unexpected session ID {info.get('id')!r}."
        )


def seed_recovery_session(
    old_session_id: str,
    new_session_id: str,
    rec: dict[str, Any],
    seed_id: str,
    summary: str,
    persist: Any,
) -> None:
    existing = get_session_message(new_session_id, seed_id)
    if existing is not None:
        if existing.get("type") != "synthetic":
            raise RecoveryIncomplete(
                f"Seed message {seed_id} exists with an unexpected type."
            )
        rec["phase"] = "seeded"
        persist()
        return
    body = {
        "id": seed_id,
        "text": seed_text(summary),
        "description": SEED_DESCRIPTION,
        "metadata": {
            "source": "secure-session-recovery",
            "oldSessionID": old_session_id,
            "compactionID": rec.get("compactionID"),
        },
        "resume": True,
    }
    try:
        response = api_with_retry(
            "POST",
            f"/api/session/{new_session_id}/synthetic",
            body,
            timeout=60,
            label="seed recovery session",
        )
    except WatchError as exc:
        detail = str(exc)
        if is_not_found(detail):
            raise RecoveryIncomplete(
                f"The replacement session {new_session_id} no longer exists."
            ) from exc
        if is_conflict(detail):
            existing = get_session_message(new_session_id, seed_id)
            if existing is not None and existing.get("type") == "synthetic":
                rec["phase"] = "seeded"
                persist()
                return
            raise RecoveryIncomplete(
                f"Seed message {seed_id} conflicted: {detail[:240]}"
            ) from exc
        raise
    data = response.get("data") if isinstance(response, dict) else None
    returned_id = data.get("id") if isinstance(data, dict) else None
    if isinstance(returned_id, str) and returned_id and returned_id != seed_id:
        raise RecoveryIncomplete(
            f"Seed message was assigned an unexpected ID {returned_id!r}."
        )
    rec["phase"] = "seeded"
    persist()


WATCH_LOOP_ACTIVE = False
_WAKE_LOCK = threading.Lock()
_WAKE_WORKERS: set[str] = set()
_WAKE_STATE_PATH: Path | None = None


def configure_wake_state(path: Path | None) -> None:
    global _WAKE_STATE_PATH
    with _WAKE_LOCK:
        _WAKE_STATE_PATH = path


def _read_wake_entries_locked() -> dict[str, dict[str, Any]]:
    path = _WAKE_STATE_PATH
    if path is None:
        return {}
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    except (OSError, json.JSONDecodeError) as exc:
        log(f"could not read pending queue wake-up state: {exc}")
        return {}
    entries = value.get("entries") if isinstance(value, dict) else None
    if not isinstance(entries, dict):
        return {}
    return {
        key: dict(entry)
        for key, entry in entries.items()
        if isinstance(key, str) and isinstance(entry, dict)
    }


def _write_wake_entries_locked(entries: dict[str, dict[str, Any]]) -> None:
    path = _WAKE_STATE_PATH
    if path is None:
        return
    if not entries:
        try:
            path.unlink()
        except FileNotFoundError:
            pass
        except OSError as exc:
            log(f"could not remove pending queue wake-up state: {exc}")
        return
    try:
        write_json(path, {"version": 1, "entries": entries})
    except OSError as exc:
        log(f"could not save pending queue wake-up state: {exc}")


def record_pending_wake(
    old_session_id: str,
    new_session_id: str,
    rec: dict[str, Any],
    source: dict[str, Any],
    directory: str | None,
) -> None:
    key = f"{old_session_id}:{new_session_id}"
    entry = {
        "oldSessionID": old_session_id,
        "newSessionID": new_session_id,
        "recovery": {
            "queuePresent": bool(rec.get("queuePresent")),
            "originalQueueStopped": bool(rec.get("originalQueueStopped")),
        },
        "source": copy.deepcopy(source),
        "directory": directory,
    }
    with _WAKE_LOCK:
        entries = _read_wake_entries_locked()
        if entries.get(key) == entry:
            return
        entries[key] = entry
        _write_wake_entries_locked(entries)


def clear_pending_wake(key: str) -> None:
    with _WAKE_LOCK:
        entries = _read_wake_entries_locked()
        if key not in entries:
            return
        entries.pop(key, None)
        _write_wake_entries_locked(entries)


def restore_queue_wake_workers() -> None:
    with _WAKE_LOCK:
        entries = _read_wake_entries_locked()
    for key, entry in entries.items():
        old_session_id = entry.get("oldSessionID")
        new_session_id = entry.get("newSessionID")
        rec = entry.get("recovery")
        source = entry.get("source")
        directory = entry.get("directory")
        if (
            not isinstance(old_session_id, str)
            or not isinstance(new_session_id, str)
            or not isinstance(rec, dict)
        ):
            clear_pending_wake(key)
            continue
        if not rec.get("queuePresent") or rec.get("originalQueueStopped"):
            clear_pending_wake(key)
            continue
        if not isinstance(source, dict):
            source = {}
        if not isinstance(directory, str) or not directory:
            value = source.get("directory")
            directory = value if isinstance(value, str) and value else None
        log(f"Resuming pending queue wake-up for {new_session_id}.")
        start_queue_wake_worker(
            old_session_id,
            new_session_id,
            rec,
            source,
            directory,
        )


def start_queue_wake_worker(
    old_session_id: str,
    new_session_id: str,
    rec: dict[str, Any],
    source: dict[str, Any],
    directory: str | None,
) -> None:
    key = f"{old_session_id}:{new_session_id}"
    with _WAKE_LOCK:
        if key in _WAKE_WORKERS:
            return
        _WAKE_WORKERS.add(key)
    record_pending_wake(old_session_id, new_session_id, rec, source, directory)
    rec_copy = copy.deepcopy(rec)
    source_copy = copy.deepcopy(source)

    def worker() -> None:
        deadline = time.time() + QUEUE_WAKE_TIMEOUT
        completed = False
        try:
            delay = QUEUE_WAKE_POLL_SECONDS
            while time.time() < deadline:
                status = wake_migrated_queue(
                    old_session_id,
                    new_session_id,
                    rec_copy,
                    source_copy,
                    directory,
                    quiet=True,
                )
                if status != "pending":
                    completed = True
                    return
                time.sleep(delay)
                delay = min(delay * 1.5, QUEUE_WAKE_MAX_POLL_SECONDS)
            log(
                f"Timed out waiting for the seed run of {new_session_id}; "
                "leaving its migrated queue as-is."
            )
        finally:
            if completed:
                clear_pending_wake(key)
            with _WAKE_LOCK:
                _WAKE_WORKERS.discard(key)

    threading.Thread(target=worker, name="queue-wake", daemon=True).start()


def session_under_recovery(session_id: str) -> bool:
    path = _WAKE_STATE_PATH
    if path is None:
        return False
    state = read_json(path.parent / "resume.json", {})
    sessions = state.get("sessions") if isinstance(state, dict) else None
    entry = sessions.get(session_id) if isinstance(sessions, dict) else None
    if not isinstance(entry, dict):
        return False
    rec = entry.get("recovery")
    if isinstance(rec, dict) and rec.get("phase") == "done":
        return False
    return True


def wake_migrated_queue(
    old_session_id: str,
    new_session_id: str,
    rec: dict[str, Any],
    source: dict[str, Any],
    directory: str | None = None,
    *,
    quiet: bool = False,
) -> str:
    if not rec.get("queuePresent") or rec.get("originalQueueStopped"):
        return "done"
    if not directory:
        value = source.get("directory")
        directory = value if isinstance(value, str) and value else None
    try:
        snapshot = queue_snapshot(new_session_id, directory=directory)
    except WatchError as exc:
        if not quiet:
            log(f"Could not check the migrated queue for {new_session_id}: {exc}")
        return "pending"
    if snapshot is None:
        return "pending"
    items = snapshot.get("items") if isinstance(snapshot.get("items"), list) else []
    scheduled = (
        snapshot.get("scheduled")
        if isinstance(snapshot.get("scheduled"), list)
        else []
    )
    if not items and not scheduled:
        return "done"
    if snapshot.get("busy"):
        return "pending"
    if snapshot.get("gate") == "interrupted":
        log(
            f"Left the migrated queue for {new_session_id} suspended because "
            "the recovery run did not finish successfully."
        )
        return "done"
    try:
        if new_session_id in active_sessions():
            return "pending"
    except WatchError as exc:
        if not quiet:
            log(f"Could not check whether {new_session_id} is running: {exc}")
        return "pending"
    try:
        info = session_info(new_session_id)
    except WatchError as exc:
        if not quiet:
            log(f"Could not inspect the recovery session {new_session_id}: {exc}")
        return "pending"
    outcome = info.get("outcome")
    if outcome is None:
        return "pending"
    if outcome in ("failed", "interrupted"):
        log(
            f"Left the migrated queue for {new_session_id} suspended because "
            f"the recovery run finished {outcome}."
        )
        return "done"
    if outcome != "succeeded":
        return "pending"
    if session_under_recovery(new_session_id):
        log(
            f"Left the migrated queue for {new_session_id} alone because it is "
            "being recovered again."
        )
        return "done"
    if snapshot.get("stopped") is False and snapshot.get("gate") == "ready":
        return "done"
    selection = queue_selection_from_snapshot(snapshot)
    if selection is None:
        selection = normalize_selection(source.get("agent"), source.get("model"))
    if selection is None:
        log(f"Could not release the migrated queue for {new_session_id}: no selection.")
        return "done"
    try:
        result = queue_submit_command(
            new_session_id,
            "/queue:start",
            selection,
            recovery_token(old_session_id, f"queue-start:{new_session_id}"),
            directory=directory,
        )
        stopped = result.get("stopped") if isinstance(result, dict) else None
        if stopped is None:
            after = queue_snapshot(new_session_id, directory=directory)
            stopped = after.get("stopped") if isinstance(after, dict) else None
        if stopped is False:
            log(f"Released the migrated queue for {new_session_id}.")
            return "done"
        if not quiet:
            log(f"The migrated queue for {new_session_id} did not report started.")
        return "pending"
    except WatchError as exc:
        if not quiet:
            log(f"Could not release the migrated queue for {new_session_id}: {exc}")
        return "pending"


def prepare_session(
    old_session_id: str,
    saved: dict[str, Any],
    info: dict[str, Any] | None,
    persist: Any,
) -> dict[str, Any]:
    rec = initialize_recovery(old_session_id, saved)
    if info is not None:
        source = source_from_session(info, saved)
    elif isinstance(rec.get("source"), dict):
        source = copy.deepcopy(rec["source"])
    else:
        source = {
            "title": nonempty_title(saved.get("title")),
            "directory": (
                saved.get("directory")
                if isinstance(saved.get("directory"), str)
                else ""
            ),
        }
    directory = source.get("directory")
    if not nonempty_title(source.get("title")):
        source["title"] = nonempty_title(saved.get("title")) or fallback_session_title(
            directory
        )
    rec["source"] = source
    if isinstance(directory, str) and directory and not os.path.isdir(directory):
        raise SessionMissing(old_session_id)
    phase = rec.get("phase")
    if not isinstance(phase, str) or not phase:
        phase = "start"
        rec["phase"] = phase
    persist()

    if phase == "start":
        duplicates = saved.get("duplicateSessions")
        record_queue_state(
            old_session_id,
            rec,
            source,
            persist,
            duplicates if isinstance(duplicates, list) else None,
        )
        phase = "queue_recorded"
    if phase == "queue_recorded":
        suspend_old_queue(old_session_id, rec, source, persist)
        phase = "suspended"
    if phase == "suspended":
        interrupt_old_session(old_session_id, rec, persist)
        phase = "interrupted"
    if phase in ("interrupted", "compacting"):
        compact_session(old_session_id, rec, persist)
        phase = "compacted"
    if phase == "compacted":
        summary = rec.get("summary")
        if not isinstance(summary, str) or not summary.strip():
            raise RecoveryIncomplete("The compaction summary is missing.")
        new_session_id = rec["newSessionID"]
        ensure_recovery_session(old_session_id, new_session_id, source, persist)
        rec["phase"] = "created"
        persist()
    return rec


def seed_session(
    old_session_id: str,
    saved: dict[str, Any],
    persist: Any,
) -> None:
    rec = saved.get("recovery") if isinstance(saved.get("recovery"), dict) else {}
    summary = rec.get("summary")
    if not isinstance(summary, str) or not summary.strip():
        raise RecoveryIncomplete("The compaction summary is missing.")
    seed_recovery_session(
        old_session_id,
        rec["newSessionID"],
        rec,
        rec["seedID"],
        summary,
        persist,
    )


def finish_seeded_session(
    old_session_id: str,
    saved: dict[str, Any],
    persist: Any,
) -> None:
    rec = saved.get("recovery") if isinstance(saved.get("recovery"), dict) else {}
    source = rec.get("source") if isinstance(rec.get("source"), dict) else saved
    directory = source.get("directory") if isinstance(source, dict) else None
    if not isinstance(directory, str) or not directory:
        value = saved.get("directory")
        directory = value if isinstance(value, str) and value else None
    status = wake_migrated_queue(
        old_session_id,
        rec["newSessionID"],
        rec,
        source if isinstance(source, dict) else {},
        directory,
    )
    rec["phase"] = "done"
    persist()
    archive_recovered_origin(old_session_id)
    archive_skipped_duplicates(old_session_id, saved)
    new_session_id = rec.get("newSessionID")
    if isinstance(new_session_id, str) and new_session_id:
        notify_recovered_session(old_session_id, new_session_id, directory)
    if status == "pending" and rec.get("queuePresent") and not rec.get("originalQueueStopped"):
        if WATCH_LOOP_ACTIVE:
            start_queue_wake_worker(
                old_session_id,
                rec["newSessionID"],
                rec,
                source if isinstance(source, dict) else {},
                directory,
            )
        else:
            record_pending_wake(
                old_session_id,
                rec["newSessionID"],
                rec,
                source if isinstance(source, dict) else {},
                directory,
            )


def recover_session(
    old_session_id: str,
    saved: dict[str, Any],
    info: dict[str, Any] | None,
    persist: Any,
) -> None:
    rec = prepare_session(old_session_id, saved, info, persist)
    phase = rec.get("phase")
    if phase == "created":
        successes, failures = migrate_queue_batch([(old_session_id, saved)])
        if failures:
            raise failures[0][2]
        if not any(session_id == old_session_id for session_id, _ in successes):
            raise RecoveryIncomplete("The queue was not migrated.")
        rec["queueMigrated"] = True
        rec["phase"] = "migrated"
        persist()
        phase = "migrated"
    if phase == "migrated":
        seed_session(old_session_id, saved, persist)
        phase = "seeded"
    if phase == "seeded":
        finish_seeded_session(old_session_id, saved, persist)


def snapshot_sessions(
    state_path: Path,
    limit_sessions: set[str] | None = None,
    *,
    merge: bool = False,
) -> int:
    sessions: dict[str, dict[str, Any]] = {}
    previous: dict[str, Any] = {}
    if merge:
        loaded = read_json(state_path, {})
        if isinstance(loaded, dict):
            previous = loaded
            previous_sessions = loaded.get("sessions")
            if isinstance(previous_sessions, dict):
                sessions = {
                    key: dict(value)
                    for key, value in previous_sessions.items()
                    if isinstance(key, str) and isinstance(value, dict)
                }
    limit_sessions = limit_sessions or set()
    missing = 0
    try:
        active = active_sessions()
        pending = pending_input_sessions()
    except WatchError as exc:
        log(f"could not read OpenCode sessions: {exc}")
        active = set()
        pending = set()

    active = {session_root(session_id) for session_id in active}
    pending = {session_root(session_id) for session_id in pending}
    limit_sessions = {session_root(session_id) for session_id in limit_sessions}

    for session_id in sorted(active | limit_sessions):
        if session_id in pending:
            continue
        try:
            info = session_info(session_id)
        except WatchError:
            if session_id in limit_sessions:
                sessions.setdefault(session_id, {"title": "", "directory": ""})
            continue
        if info.get("parentID"):
            continue
        location = info.get("location") if isinstance(info.get("location"), dict) else {}
        directory = location.get("directory") if isinstance(location.get("directory"), str) else ""
        if directory and not os.path.isdir(directory):
            missing += 1
            continue
        entry = dict(sessions.get(session_id, {}))
        title = info.get("title") if isinstance(info.get("title"), str) else ""
        if nonempty_title(title):
            entry["title"] = title
        elif not nonempty_title(entry.get("title")):
            entry["title"] = fallback_session_title(directory)
        entry["directory"] = directory
        sessions[session_id] = entry

    prune_transcript_duplicates(sessions)

    state: dict[str, Any] = {"created": int(time.time()), "sessions": sessions}
    for key, value in previous.items():
        if key not in state:
            state[key] = value
    write_json(state_path, state)
    log(f"Saved {len(sessions)} session(s) to recover after the reload.")
    if missing:
        log(f"Skipped {missing} session(s) whose project directories no longer exist.")
    return len(sessions)


def discard_resume(state_path: Path) -> None:
    try:
        state_path.unlink()
    except OSError:
        pass


def recovery_state_pending(state_path: Path) -> bool:
    state = read_json(state_path, {})
    if not isinstance(state, dict):
        return False
    sessions = state.get("sessions")
    if not isinstance(sessions, dict) or not sessions:
        return False
    for entry in sessions.values():
        if not isinstance(entry, dict):
            continue
        rec = entry.get("recovery")
        if isinstance(rec, dict) and rec.get("phase") != "done":
            return True
    created = state.get("created")
    return isinstance(created, int) and time.time() - created <= RESUME_MAX_AGE


def resume_sessions(state_path: Path, keep: bool = False) -> tuple[int, bool]:
    state = read_json(state_path, {})
    sessions = state.get("sessions") if isinstance(state, dict) else None
    if not isinstance(sessions, dict) or not sessions:
        return 0, False
    if not wait_for_server():
        log("OpenCode did not come back; not recovering sessions.")
        return 0, True
    try:
        active = active_sessions()
        pending = pending_input_sessions()
    except WatchError as exc:
        log(f"could not check OpenCode sessions: {exc}")
        return 0, True

    pending_roots: set[str] = set()
    for session_id in pending:
        pending_roots.add(session_id)
        try:
            pending_roots.add(session_root(session_id))
        except WatchError:
            pass

    display: dict[str, dict[str, Any]] = {
        session_id: (dict(saved) if isinstance(saved, dict) else {})
        for session_id, saved in sessions.items()
        if isinstance(session_id, str)
    }
    if not display:
        discard_resume(state_path)
        return 0, False

    def persist() -> None:
        if display:
            write_json(
                state_path,
                {"created": int(time.time()), "sessions": display},
            )
        else:
            discard_resume(state_path)

    def label_for(session_id: str, saved: dict[str, Any]) -> str:
        title = saved.get("title") if isinstance(saved.get("title"), str) else ""
        return f"{title} ({session_id})" if title else session_id

    def rec_phase(saved: dict[str, Any]) -> str | None:
        rec = saved.get("recovery")
        return rec.get("phase") if isinstance(rec, dict) else None

    recovered = 0
    incomplete = False
    missing = 0
    dropped = 0
    waiting = 0
    subagents = 0
    limit_hit = False
    recovery_chain_cache: dict[str, dict[str, list[tuple[str, int, int | None]]]] = {}

    for session_id in list(display.keys()):
        saved = display.get(session_id)
        if not isinstance(saved, dict):
            display.pop(session_id, None)
            persist()
            continue
        directory = (
            saved.get("directory")
            if isinstance(saved.get("directory"), str)
            else ""
        )
        label = label_for(session_id, saved)
        if session_id in pending_roots:
            waiting += 1
            display.pop(session_id, None)
            persist()
            continue
        if directory and not os.path.isdir(directory):
            missing += 1
            display.pop(session_id, None)
            persist()
            continue
        phase = rec_phase(saved)
        rec_entry = saved.get("recovery")
        recorded_new_id = (
            rec_entry.get("newSessionID") if isinstance(rec_entry, dict) else None
        )
        if directory and os.path.isdir(directory):
            try:
                descendant = find_recovered_descendant(
                    session_id, directory, recovery_chain_cache
                )
            except WatchError as exc:
                incomplete = True
                log(
                    f"could not check earlier recoveries for {label}: {exc}; "
                    "keeping it for the next reload."
                )
                continue
            if (
                isinstance(descendant, str)
                and descendant != session_id
                and descendant != recorded_new_id
            ):
                retire_recovered_origin(session_id, descendant, label)
                display.pop(session_id, None)
                persist()
                continue
        info: dict[str, Any] | None = None
        try:
            info = session_info(session_id)
        except WatchError as exc:
            if is_not_found(str(exc)):
                if phase in (
                    None,
                    "",
                    "start",
                    "queue_recorded",
                    "suspended",
                    "interrupted",
                    "compacting",
                ):
                    dropped += 1
                    log(f"Dropping {label}: it no longer exists.")
                    display.pop(session_id, None)
                    persist()
                    continue
            else:
                incomplete = True
                log(f"could not inspect {label}: {exc}; keeping it for the next reload.")
                continue
        if info is not None and info.get("parentID"):
            subagents += 1
            display.pop(session_id, None)
            persist()
            continue
        try:
            prepare_session(session_id, saved, info, persist)
        except SessionMissing:
            missing += 1
            display.pop(session_id, None)
            persist()
            continue
        except SessionDropped:
            dropped += 1
            log(f"Dropping {label}: it no longer exists.")
            display.pop(session_id, None)
            persist()
            continue
        except RecoveryLimitActive as exc:
            limit_hit = True
            incomplete = True
            persist()
            log(
                f"The free limit is still active while recovering {label}: "
                f"{str(exc)[:200]}; keeping it for the next reload."
            )
            break
        except RecoveryIncomplete as exc:
            incomplete = True
            persist()
            log(
                f"Could not finish recovering {label}: {exc}; "
                "keeping it for the next reload."
            )
            continue
        except ServiceError:
            persist()
            raise
        except WatchError as exc:
            incomplete = True
            persist()
            log(
                f"Could not finish recovering {label}: {exc}; "
                "keeping it for the next reload."
            )
            continue

    created_items: list[tuple[str, dict[str, Any]]] = []
    for session_id in list(display.keys()):
        saved = display.get(session_id)
        if isinstance(saved, dict) and rec_phase(saved) == "created":
            created_items.append((session_id, saved))
    if created_items:
        try:
            successes, failures = migrate_queue_batch(created_items)
        except ServiceError:
            persist()
            raise
        except Exception as exc:
            successes = []
            failures = [
                (session_id, saved, exc) for session_id, saved in created_items
            ]
        for session_id, saved in successes:
            rec = saved.get("recovery")
            if isinstance(rec, dict):
                rec["queueMigrated"] = True
                rec["phase"] = "migrated"
        persist()
        for session_id, saved, exc in failures:
            incomplete = True
            label = label_for(session_id, saved)
            persist()
            log(
                f"Could not finish recovering {label}: {exc}; "
                "keeping it for the next reload."
            )

    for session_id in list(display.keys()):
        saved = display.get(session_id)
        if not isinstance(saved, dict) or rec_phase(saved) != "migrated":
            continue
        label = label_for(session_id, saved)
        try:
            seed_session(session_id, saved, persist)
        except RecoveryLimitActive as exc:
            limit_hit = True
            incomplete = True
            persist()
            log(
                f"The free limit is still active while recovering {label}: "
                f"{str(exc)[:200]}; keeping it for the next reload."
            )
            continue
        except RecoveryIncomplete as exc:
            incomplete = True
            persist()
            log(
                f"Could not finish recovering {label}: {exc}; "
                "keeping it for the next reload."
            )
            continue
        except WatchError as exc:
            incomplete = True
            persist()
            log(
                f"Could not finish recovering {label}: {exc}; "
                "keeping it for the next reload."
            )
            continue

    for session_id in list(display.keys()):
        saved = display.get(session_id)
        if not isinstance(saved, dict):
            display.pop(session_id, None)
            persist()
            continue
        phase = rec_phase(saved)
        if phase not in ("seeded", "done"):
            continue
        label = label_for(session_id, saved)
        if phase == "seeded":
            try:
                finish_seeded_session(session_id, saved, persist)
            except WatchError as exc:
                incomplete = True
                log(
                    f"Could not finish recovering {label}: {exc}; "
                    "keeping it for the next reload."
                )
                continue
        else:
            archive_skipped_duplicates(session_id, saved)
        display.pop(session_id, None)
        persist()
        recovered += 1
        rec = saved.get("recovery")
        new_id = rec.get("newSessionID") if isinstance(rec, dict) else None
        if isinstance(new_id, str):
            log(f"Recovered {label} into {new_id}.")
        else:
            log(f"Recovered {label}.")
    persist()
    log(f"Recovered {recovered} session(s).")
    if missing:
        log(f"Skipped {missing} session(s) whose project directories no longer exist.")
    if dropped:
        log(f"Dropped {dropped} session(s) that no longer exist.")
    if waiting:
        log(f"Left {waiting} session(s) waiting for input untouched.")
    if subagents:
        log(f"Skipped {subagents} subagent session(s).")
    if limit_hit:
        log("The free limit is still active; kept the remaining sessions for the next reload.")
    if incomplete:
        log("Some sessions could not be recovered yet; keeping them for the next reload.")
    return recovered, incomplete

def handshake_url(endpoint: str, path: str, topic: str) -> str:
    query = urllib.parse.urlencode({"s": topic})
    return f"{endpoint.rstrip('/')}{path}?{query}"


def handshake_request(
    url: str,
    payload: dict[str, Any] | None = None,
    timeout: float = 20,
) -> tuple[int, dict[str, Any]]:
    data = None
    headers = {"User-Agent": USER_AGENT, "Accept": "application/json"}
    if payload is not None:
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(
        url,
        data=data,
        method="POST" if data is not None else "GET",
        headers=headers,
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read()
            status = response.status
    except urllib.error.HTTPError as exc:
        status = exc.code
        try:
            raw = exc.read()
        except Exception:
            raw = b""
    except (urllib.error.URLError, OSError) as exc:
        raise WatchError("could not reach the session handshake endpoint") from exc
    try:
        value = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise WatchError(f"session handshake endpoint returned HTTP {status}") from exc
    if not isinstance(value, dict):
        raise WatchError("session handshake endpoint returned invalid JSON")
    return status, value


def open_sealed_typed(
    key: bytes,
    payload: Any,
    *,
    fmt: str,
    domain: bytes,
    label: str,
) -> bytes:
    if not isinstance(payload, dict):
        raise WatchError(f"invalid sealed {label}")
    if payload.get("format") != fmt or payload.get("version") != 1:
        raise WatchError(f"unsupported sealed {label}")
    iv = b64d(payload.get("iv"), "IV")
    ciphertext = b64d(payload.get("ciphertext"), "ciphertext")
    tag = b64d(payload.get("tag"), "authentication tag")
    if len(iv) != 16 or not ciphertext or len(ciphertext) % 16 or len(tag) != 32:
        raise WatchError(f"malformed sealed {label}")
    mac_key = key[32:64]
    expected = hmac.new(mac_key, domain + iv + ciphertext, hashlib.sha256).digest()
    if not hmac.compare_digest(tag, expected):
        raise WatchError("the runner used a different vault key")
    aes_key = key[:32]
    result = run(
        [
            "openssl", "enc", "-aes-256-cbc", "-d", "-nosalt",
            "-K", aes_key.hex(), "-iv", iv.hex(),
        ],
        input_data=ciphertext,
        timeout=30,
    )
    if result.returncode != 0:
        raise WatchError(f"could not decrypt the {label}")
    return result.stdout


def open_sealed(key: bytes, payload: Any) -> bytes:
    return open_sealed_typed(
        key, payload,
        fmt=COMMAND_FORMAT,
        domain=COMMAND_DOMAIN,
        label="session command",
    )


def open_endpoint(key: bytes, payload: Any) -> bytes:
    return open_sealed_typed(
        key, payload,
        fmt=ENDPOINT_FORMAT,
        domain=ENDPOINT_DOMAIN,
        label="session endpoint",
    )


def parse_command(clear: bytes) -> dict[str, Any]:
    try:
        text = clear.decode("utf-8").strip()
    except UnicodeDecodeError as exc:
        raise WatchError("the session command is not UTF-8") from exc
    try:
        value = json.loads(text)
    except json.JSONDecodeError as exc:
        raise WatchError("the session command has an unexpected format") from exc
    if not isinstance(value, dict):
        raise WatchError("the session command has an unexpected format")
    if not isinstance(value.get("command"), str):
        raise WatchError("the session command is missing its command text")
    if not isinstance(value.get("ws"), str) or not value["ws"].startswith(("ws://", "wss://")):
        raise WatchError("the session command is missing its relay URL")
    if not isinstance(value.get("token"), str) or len(value["token"]) < 32:
        raise WatchError("the session command is missing its token")
    return value


def rsa_wrap(public_key: str, plaintext: bytes) -> bytes:
    der = b64ud(public_key)
    with tempfile.TemporaryDirectory(dir="/tmp") as temporary:
        path = Path(temporary) / "public.der"
        path.write_bytes(der)
        result = run(
            [
                "openssl", "pkeyutl", "-encrypt", "-pubin",
                "-inkey", str(path), "-keyform", "DER",
                "-pkeyopt", "rsa_padding_mode:oaep",
                "-pkeyopt", "rsa_oaep_md:sha256",
                "-pkeyopt", "rsa_mgf1_md:sha256",
            ],
            input_data=plaintext,
            timeout=30,
        )
    if result.returncode != 0 or not result.stdout:
        raise WatchError("could not wrap the vault key")
    return result.stdout


def gh(command: list[str], *, token: str = "", timeout: float = 90) -> subprocess.CompletedProcess[str]:
    env = os.environ.copy()
    env["GH_PROMPT_DISABLED"] = "1"
    env["GH_NO_UPDATE_NOTIFIER"] = "1"
    if token:
        env["GH_TOKEN"] = token
    return run_text(["gh", *command], timeout=timeout, env=env)


def gh_json(command: list[str], *, token: str = "", timeout: float = 90) -> Any:
    result = gh(command, token=token, timeout=timeout)
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()[:400]
        raise WatchError(f"gh {command[0]} failed: {detail}. {LOGIN_HINT}")
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError as exc:
        raise WatchError(f"gh {command[0]} returned invalid JSON") from exc


def resolve_gh_token(user: str, explicit: str = "") -> str:
    value = explicit.strip()
    if value:
        return value
    if not shutil.which("gh"):
        return ""
    log(f"Looking up GitHub credentials for {user or 'the active account'}...")
    command = ["gh", "auth", "token"]
    if user:
        command.extend(["--user", user])
    try:
        result = run_text(command, timeout=90)
    except WatchError:
        return ""
    if result.returncode == 0:
        token = result.stdout.strip()
        if token:
            return token
    detail = (result.stderr or result.stdout).strip()[:200]
    if detail:
        log(f"gh auth token failed: {detail}")
    return ""


def cancel_session_run(repository: str, workflow: str, run_id: str, token: str) -> None:
    if not run_id:
        log("No workflow run id is known; leaving other session jobs untouched.")
        return
    ids: list[str] = [run_id]
    for value in dict.fromkeys(ids):
        log(f"Cancelling workflow run {value}.")
        result = gh(["run", "cancel", value, "--repo", repository], token=token, timeout=60)
        if result.returncode != 0:
            detail = (result.stderr or result.stdout).strip()[:200]
            log(f"could not cancel run {value}: {detail}")


def github_time(value: Any) -> float:
    if not isinstance(value, str):
        return 0.0
    try:
        return datetime.datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp()
    except ValueError:
        return 0.0


def find_dispatched_run(
    repository: str,
    workflow: str,
    ref: str,
    started: float,
    token: str,
    exclude_run: str = "",
    nonce: str = "",
) -> str:
    deadline = time.time() + 60
    while time.time() < deadline:
        rows = gh_json(
            [
                "run", "list", "--repo", repository, "--workflow", workflow,
                "--event", "workflow_dispatch", "--limit", "20",
                "--json", "databaseId,createdAt,headBranch,status,displayTitle",
            ],
            token=token,
        )
        for row in rows if isinstance(rows, list) else []:
            if not isinstance(row, dict) or not row.get("databaseId"):
                continue
            run_id = str(row["databaseId"])
            if exclude_run and run_id == exclude_run:
                continue
            if row.get("status") == "completed":
                continue
            if row.get("headBranch") != ref:
                continue
            if nonce:
                title = row.get("displayTitle")
                if not isinstance(title, str) or nonce not in title:
                    continue
            created = github_time(row.get("createdAt"))
            if created and created + 60 < started:
                continue
            return run_id
        time.sleep(3)
    raise WatchError("the new workflow run did not appear")


def dispatch_session_run(
    repository: str,
    workflow: str,
    ref: str,
    topic: str,
    nonce: str,
    token: str,
    exclude_run: str = "",
    proxy: str = "",
) -> str:
    started = time.time()
    command = [
        "workflow", "run", workflow, "--repo", repository, "--ref", ref,
        "-f", f"topic={topic}", "-f", f"nonce={nonce}",
    ]
    if proxy:
        command.extend(["-f", f"proxy={proxy}"])
    result = gh(command, token=token)
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()[:400]
        raise WatchError(f"could not start the session workflow: {detail}. {LOGIN_HINT}")
    match = RUN_URL_RE.search(result.stdout)
    if match:
        return match.group(1)
    return find_dispatched_run(
        repository, workflow, ref, started, token, exclude_run, nonce=nonce
    )


def download_handshake(
    repository: str,
    run_id: str,
    nonce: str,
    topic: str,
    state_dir: Path,
    token: str,
    *,
    vault_key: bytes,
) -> dict[str, str]:
    deadline = time.time() + ARTIFACT_TIMEOUT
    attempt = 0
    while time.time() < deadline:
        attempt += 1
        destination = Path(tempfile.mkdtemp(prefix="handshake-", dir=state_dir))
        result = gh(
            [
                "run", "download", run_id, "--repo", repository,
                "-n", ARTIFACT_NAME, "-D", str(destination),
            ],
            token=token,
            timeout=120,
        )
        if result.returncode == 0:
            for path in destination.rglob("handshake.json"):
                try:
                    value = json.loads(path.read_text(encoding="utf-8"))
                except (OSError, json.JSONDecodeError):
                    continue
                if not isinstance(value, dict):
                    continue
                if (
                    value.get("nonce") != nonce
                    or value.get("topic") != topic
                    or not isinstance(value.get("public_key"), str)
                ):
                    continue
                endpoint_payload = value.get("endpoint")
                legacy_url = value.get("url")
                if not isinstance(endpoint_payload, dict) and not isinstance(legacy_url, str):
                    continue
                if isinstance(endpoint_payload, dict):
                    try:
                        clear = open_endpoint(vault_key, endpoint_payload)
                        url = clear.decode("utf-8").strip()
                    except (WatchError, UnicodeDecodeError) as exc:
                        raise WatchError(
                            "could not decrypt the session handshake endpoint"
                        ) from exc
                else:
                    url = legacy_url.rstrip("/")
                parsed = urllib.parse.urlsplit(url)
                if (
                    parsed.scheme != "https"
                    or not parsed.hostname
                    or parsed.username
                    or parsed.password
                    or parsed.path not in ("", "/")
                    or parsed.query
                    or parsed.fragment
                ):
                    continue
                public_key = value["public_key"]
                shutil.rmtree(destination, ignore_errors=True)
                return {"public_key": public_key, "url": url}
        shutil.rmtree(destination, ignore_errors=True)
        try:
            view = gh_json(["run", "view", run_id, "--repo", repository, "--json", "status,conclusion"], token=token)
        except WatchError:
            view = {}
        if isinstance(view, dict) and view.get("conclusion"):
            raise WatchError(
                f"workflow run {run_id} finished before the handshake ({view['conclusion']})"
            )
        if attempt % 6 == 0:
            log(f"Waiting for the new session handshake (run {run_id})...")
        time.sleep(5)
    raise WatchError("the new session did not publish its handshake in time")


def send_key(
    endpoint: str,
    topic: str,
    attempt_id: str,
    public_key: str,
    vault_key: bytes,
) -> None:
    wrapped = rsa_wrap(public_key, vault_key)
    payload = {"t": "key", "v": 1, "id": attempt_id, "key": b64e(wrapped)}
    url = handshake_url(endpoint, "/handshake/key", topic)
    deadline = time.time() + 60
    last_error: Exception | None = None
    while time.time() < deadline:
        try:
            status, value = handshake_request(url, payload)
        except WatchError as exc:
            last_error = exc
        else:
            if status == 200 and value.get("accepted") is True:
                return
            state = value.get("state")
            if state == "rejected":
                raise WatchError(
                    "the runner rejected the vault key; the repository passphrase changed. "
                    "Start the session manually from its page."
                )
            if state in ("locked", "timeout"):
                raise WatchError(f"the waiting session reported {state}")
            if status == 200 and state == "accepted":
                return
            detail = value.get("error") or state or "unexpected response"
            last_error = WatchError(
                f"handshake endpoint returned HTTP {status}: {detail}"
            )
        time.sleep(HANDSHAKE_POLL_SECONDS)
    raise WatchError(f"could not send the vault key to the session: {last_error}") from last_error


def wait_command(
    topic: str,
    endpoint: str,
    attempt_id: str,
    repository: str = "",
    run_id: str = "",
    gh_token: str = "",
) -> dict[str, Any]:
    url = handshake_url(endpoint, "/handshake/command", topic)
    deadline = time.time() + COMMAND_TIMEOUT
    next_run_check = time.time() + 20
    while time.time() < deadline:
        try:
            status, value = handshake_request(url)
        except WatchError:
            time.sleep(HANDSHAKE_POLL_SECONDS)
            continue
        if status == 200:
            if value.get("t") == "cmd" and isinstance(value.get("cmd"), dict):
                return value["cmd"]
            if value.get("t") == "status":
                state = value.get("state")
                if state == "rejected" and value.get("id") == attempt_id:
                    raise WatchError(
                        "the runner rejected the vault key; the repository passphrase changed. "
                        "Start the session manually from its page."
                    )
                if state in ("locked", "timeout"):
                    raise WatchError(f"the waiting session reported {state}")
        if repository and run_id and gh_token and time.time() >= next_run_check:
            next_run_check = time.time() + 20
            try:
                view = gh_json(
                    ["run", "view", run_id, "--repo", repository, "--json", "status,conclusion"],
                    token=gh_token,
                )
            except WatchError:
                view = {}
            if isinstance(view, dict) and view.get("conclusion"):
                raise WatchError(
                    f"workflow run {run_id} finished ({view['conclusion']}) "
                    "before publishing the command"
                )
        time.sleep(HANDSHAKE_POLL_SECONDS)
    raise WatchError("the new session did not publish its command in time")


def free_port(preferred: int) -> int:
    for candidate in (preferred + 1, preferred + 2, preferred + 3):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            try:
                probe.bind(("127.0.0.1", candidate))
            except OSError:
                continue
            return candidate
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return int(probe.getsockname()[1])


def port_open(port: int, timeout: float = 0.25) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", port), timeout):
            return True
    except OSError:
        return False


def clean_proxy_env() -> dict[str, str]:
    env = os.environ.copy()
    for key in (
        "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
        "http_proxy", "https_proxy", "all_proxy",
    ):
        env.pop(key, None)
    return env


def test_upstream(ws: str, token: str, proxy_port: int, timeout: float = 120) -> bool:
    tunnel = Path(__file__).with_name("tunnel.py")
    if not tunnel.is_file() or not shutil.which("curl"):
        return True
    port = free_port(proxy_port)
    env = clean_proxy_env()
    env["SESSION_TOKEN"] = token
    process = subprocess.Popen(
        [sys.executable, str(tunnel), "connect", "--url", ws, "--port", str(port)],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        env=env,
    )
    try:
        deadline = time.time() + 20
        while time.time() < deadline and not port_open(port):
            if process.poll() is not None:
                return False
            time.sleep(0.25)
        if not port_open(port):
            return False
        deadline = time.time() + timeout
        next_note = time.time() + 20
        while time.time() < deadline:
            if process.poll() is not None:
                return False
            result = run(
                [
                    "curl", "-fsS", "--connect-timeout", "15", "--max-time", "30",
                    "-x", f"http://127.0.0.1:{port}",
                    "https://opencode.ai/zen/v1/models",
                ],
                timeout=40,
                env=env,
            )
            if result.returncode == 0:
                return True
            if time.time() >= next_note:
                detail = (result.stderr or result.stdout).decode("utf-8", "replace").strip()
                if detail:
                    detail = detail.splitlines()[-1][:160]
                else:
                    detail = f"curl exit {result.returncode}"
                log(f"Relay is not ready yet ({redact_endpoint(detail, ws)}); still trying.")
                next_note = time.time() + 20
            time.sleep(2)
        return False
    finally:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def swap_upstream(state_dir: Path, ws: str, token: str) -> None:
    write_json(state_dir / "upstream.json", {"url": ws, "token": token})


def redact_endpoint(text: str, ws: str) -> str:
    parsed = urllib.parse.urlsplit(ws)
    for value in sorted((ws, parsed.netloc, parsed.hostname or ""), key=len, reverse=True):
        if value:
            text = text.replace(value, "<endpoint>")
    return text


def reload_opencode() -> None:
    result = run_text(["opencode", "service", "restart"], timeout=120)
    if result.returncode != 0:
        result = run_text(["opencode", "service", "start"], timeout=120)
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()[:300]
        raise WatchError(f"could not restart OpenCode: {detail}")
    if not wait_for_server():
        raise WatchError("OpenCode did not become ready after the restart")
    run_text(["opencode", "reload"], timeout=60)


def restart_session(
    *,
    state_dir: Path,
    relay: str,
    repository: str,
    workflow: str,
    ref: str,
    run_id: str,
    proxy: str = "",
    vault_key: bytes,
    gh_token: str,
) -> dict[str, Any]:
    topic = secrets.token_hex(16)
    nonce = secrets.token_hex(16)
    log("Requesting a fresh session...")
    cancel_session_run(repository, workflow, run_id, gh_token)
    new_run = dispatch_session_run(
        repository, workflow, ref, topic, nonce, gh_token,
        exclude_run=run_id, proxy=proxy,
    )
    log(f"Started workflow run {new_run}: https://github.com/{repository}/actions/runs/{new_run}")
    try:
        handshake = download_handshake(
            repository, new_run, nonce, topic, state_dir, gh_token,
            vault_key=vault_key,
        )
        attempt_id = secrets.token_hex(12)
        send_key(
            handshake["url"],
            topic,
            attempt_id,
            handshake["public_key"],
            vault_key,
        )
        log("Vault key sent to the new session; waiting for its command.")
        sealed = wait_command(
            topic,
            handshake["url"],
            attempt_id,
            repository=repository,
            run_id=new_run,
            gh_token=gh_token,
        )
        meta = parse_command(open_sealed(vault_key, sealed))
    except WatchError:
        cancel_session_run(repository, workflow, new_run, gh_token)
        raise
    meta.setdefault("run_id", new_run)
    meta.setdefault("topic", topic)
    if proxy and not PROXY_RE.fullmatch(str(meta.get("proxy") or "")):
        meta["proxy"] = proxy
    return meta


def read_new_lines(path: Path, state: dict[str, Any]) -> list[str]:
    try:
        status = path.stat()
    except OSError:
        return []
    if state.get("inode") != status.st_ino or status.st_size < int(state.get("position", 0)):
        state["inode"] = status.st_ino
        state["position"] = 0
        state["partial"] = ""
    if status.st_size == int(state.get("position", 0)):
        return []
    with path.open("r", encoding="utf-8", errors="replace") as handle:
        handle.seek(int(state["position"]))
        chunk = handle.read()
        state["position"] = handle.tell()
    text = str(state.get("partial", "")) + chunk
    lines = text.splitlines(keepends=True)
    if lines and not lines[-1].endswith(("\n", "\r")):
        state["partial"] = lines.pop()
    else:
        state["partial"] = ""
    return [line.rstrip("\r\n") for line in lines]


_DEBUG_PATHS: dict[str, str] | None = None


def debug_paths() -> dict[str, str]:
    global _DEBUG_PATHS
    if _DEBUG_PATHS is not None:
        return _DEBUG_PATHS
    paths: dict[str, str] = {}
    try:
        result = run_text(["opencode", "debug", "paths"], timeout=20)
    except WatchError:
        result = None
    if result is not None and result.returncode == 0:
        for line in result.stdout.splitlines():
            parts = line.split(None, 1)
            if len(parts) == 2:
                paths[parts[0].strip()] = parts[1].strip()
    _DEBUG_PATHS = paths
    return paths


def log_path() -> Path:
    paths = debug_paths()
    if paths.get("log"):
        return Path(paths["log"]) / "opencode.log"
    data = os.environ.get("XDG_DATA_HOME")
    candidates = []
    if data:
        candidates.append(Path(data) / "opencode/log/opencode.log")
    candidates.append(Path.home() / ".local/share/opencode/log/opencode.log")
    for candidate in candidates:
        if candidate.exists():
            return candidate
    return candidates[-1]


def service_endpoint() -> tuple[str, str] | None:
    candidates: list[Path] = []
    state = debug_paths().get("state")
    if state:
        candidates.append(Path(state) / "service.json")
    xdg_state = os.environ.get("XDG_STATE_HOME")
    if xdg_state:
        candidates.append(Path(xdg_state) / "opencode/service.json")
    candidates.append(Path.home() / ".local/state/opencode/service.json")
    for path in dict.fromkeys(candidates):
        try:
            value = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            continue
        if not isinstance(value, dict):
            continue
        url = value.get("url")
        password = value.get("password")
        if not isinstance(url, str) or not isinstance(password, str) or not password:
            continue
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme != "http" or parsed.hostname not in ("127.0.0.1", "localhost", "::1"):
            continue
        return url.rstrip("/"), password
    return None


def event_limit(value: Any) -> str | None:
    if not isinstance(value, dict) or value.get("type") not in FAILURE_EVENTS:
        return None
    data = value.get("data")
    if not isinstance(data, dict):
        return None
    error = data.get("error")
    if not isinstance(error, dict):
        return None
    error_type = error.get("type")
    genuine = (
        isinstance(error_type, str)
        and error_type.strip().lower() in ("provider.free-limit", "freeusagelimiterror")
    )
    if not genuine:
        message = error.get("message")
        genuine = (
            error.get("status") == 429
            and isinstance(message, str)
            and message.strip().lower().startswith("free usage limit reached")
        )
    if not genuine:
        response = error.get("response")
        body = response.get("body") if isinstance(response, dict) else None
        if isinstance(body, dict):
            genuine = is_limit_error_text(body)
        elif isinstance(body, str):
            genuine = bool(LIMIT_ERROR_RE.search(body))
    if not genuine:
        return None
    session_id = data.get("sessionID")
    return session_id if isinstance(session_id, str) else ""


def event_status(
    value: Any,
    running: dict[str, float],
    running_lock: threading.Lock,
) -> None:
    if not isinstance(value, dict) or value.get("type") != "session.status":
        return
    data = value.get("data")
    if not isinstance(data, dict):
        return
    session_id = data.get("sessionID")
    status = data.get("status")
    if not isinstance(session_id, str) or not session_id:
        return
    kind = status.get("type") if isinstance(status, dict) else None
    with running_lock:
        if kind in ("busy", "retry"):
            running[session_id] = time.time()
        elif kind == "idle":
            running.pop(session_id, None)


def running_sessions(
    running: dict[str, float],
    running_lock: threading.Lock,
) -> set[str]:
    with running_lock:
        return set(running)


def event_worker(
    stop: threading.Event,
    detected: "queue.Queue[str]",
    running: dict[str, float],
    running_lock: threading.Lock,
) -> None:
    query = "&".join(
        urllib.parse.urlencode({"types": event_type}) for event_type in EVENT_TYPES
    )
    connected = False
    while not stop.is_set():
        endpoint = service_endpoint()
        if not endpoint:
            if connected:
                log("OpenCode event stream disconnected; reconnecting.")
                connected = False
            stop.wait(EVENT_RETRY_SECONDS)
            continue
        url, password = endpoint
        auth = base64.b64encode(f"opencode:{password}".encode("utf-8")).decode("ascii")
        request = urllib.request.Request(
            f"{url}/api/event?{query}",
            headers={
                "Authorization": "Basic " + auth,
                "Accept": "text/event-stream",
                "User-Agent": USER_AGENT,
            },
        )
        try:
            with urllib.request.urlopen(request, timeout=SSE_TIMEOUT) as response:
                if not connected:
                    log("Connected to OpenCode's event stream.")
                    connected = True
                data_lines: list[str] = []
                for raw in response:
                    if stop.is_set():
                        return
                    line = raw.decode("utf-8", "replace").rstrip("\r\n")
                    if not line:
                        if not data_lines:
                            continue
                        payload = "\n".join(data_lines)
                        data_lines.clear()
                        try:
                            value = json.loads(payload)
                        except json.JSONDecodeError:
                            continue
                        event_status(value, running, running_lock)
                        session_id = event_limit(value)
                        if session_id is not None:
                            detected.put(session_id)
                        continue
                    if line.startswith(":"):
                        continue
                    field, _, text = line.partition(":")
                    if text.startswith(" "):
                        text = text[1:]
                    if field == "data":
                        data_lines.append(text)
        except (urllib.error.URLError, OSError, ValueError):
            pass
        except Exception as exc:
            log(f"event stream error: {exc}")
        if connected and not stop.is_set():
            log("OpenCode event stream closed; reconnecting.")
            connected = False
        stop.wait(EVENT_RETRY_SECONDS)


def log_limit_sessions(line: str) -> list[str] | None:
    if not isinstance(line, str) or not LIMIT_RE.search(line):
        return None
    if LOG_ERROR_LEVEL_RE.search(line) is None:
        return None
    if LOG_LIMIT_MESSAGE_RE.search(line) is None:
        return None
    if LIMIT_ERROR_RE.search(line) is None:
        return None
    return SESSION_RE.findall(line)


def drain_detection(
    path: Path,
    state: dict[str, Any],
    event_queue: "queue.Queue[str]",
) -> tuple[set[str], bool]:
    detected: set[str] = set()
    limited = False
    while True:
        try:
            session_id = event_queue.get_nowait()
        except queue.Empty:
            break
        limited = True
        if session_id:
            detected.add(session_id)
    try:
        lines = read_new_lines(path, state)
    except OSError:
        lines = []
    for line in lines:
        session_ids = log_limit_sessions(line)
        if session_ids is not None:
            limited = True
            detected.update(session_ids)
    return detected, limited


def watch(args: argparse.Namespace) -> int:
    global WATCH_LOOP_ACTIVE
    WATCH_LOOP_ACTIVE = True
    open_log_file(getattr(args, "log_file", ""))
    parent_pid = getattr(args, "parent_pid", 0) or 0
    if parent_pid and not process_alive(parent_pid):
        log(f"Client process {parent_pid} is already gone; not starting watcher.")
        return 0
    if acquire_watch_lock(args.proxy_port) is None:
        return 0
    start_parent_guard(parent_pid)
    vault_key_text = os.environ.pop("SESSION_VAULT_KEY", "")
    gh_token_hint = os.environ.pop("SESSION_GH_TOKEN", "")
    for name in ("GH_TOKEN", "GITHUB_TOKEN"):
        os.environ.pop(name, None)
    if not vault_key_text:
        log("SESSION_VAULT_KEY is missing; automatic restarts are disabled.")
        return 0
    try:
        vault_key = b64ud(vault_key_text)
    except WatchError as exc:
        log(f"{exc}; automatic restarts are disabled.")
        return 0
    if len(vault_key) != 64:
        log("the vault key is malformed; automatic restarts are disabled.")
        return 0
    if not args.repository:
        log("the repository is unknown; automatic restarts are disabled.")
        return 0
    if not shutil.which("gh"):
        log("gh is not installed; automatic restarts are disabled.")
        return 0
    if not shutil.which("opencode"):
        log("opencode is not installed; automatic restarts are disabled.")
        return 0

    state_dir = Path(args.state_dir)
    state_dir.mkdir(parents=True, exist_ok=True)
    configure_wake_state(state_dir / "queue_wake.json")
    restore_queue_wake_workers()
    gh_user = args.gh_user or args.repository.split("/", 1)[0]
    gh_token = resolve_gh_token(gh_user, gh_token_hint)
    if gh_token:
        log(f"GitHub credentials ready for {gh_user}.")
    else:
        log("GitHub credentials are not available yet; they will be requested again if needed.")

    path = log_path()
    log(f"Watcher {os.getpid()} looking for the OpenCode free usage limit in {path}.")
    state: dict[str, Any] = {"inode": None, "position": 0, "partial": ""}
    try:
        status = path.stat()
        state = {"inode": status.st_ino, "position": status.st_size, "partial": ""}
    except OSError:
        pass

    event_stop = threading.Event()
    event_queue: queue.Queue[str] = queue.Queue()
    running: dict[str, float] = {}
    running_lock = threading.Lock()
    threading.Thread(
        target=event_worker,
        args=(event_stop, event_queue, running, running_lock),
        daemon=True,
    ).start()
    if service_endpoint():
        log("Watching OpenCode failure events.")
    else:
        log("Waiting for OpenCode's event API; the log remains a fallback.")

    current_run = args.run_id
    current_proxy = proxy_identity(getattr(args, "proxy", ""), current_run)
    pending: set[str] | None = None
    next_try = 0.0
    cooldown_until = 0.0
    settle_until = 0.0
    limit_settle_until = 0.0
    insta_failures = 0
    reload_count = 0
    reload_pending = False
    resume_incomplete = False
    recovery_failures = 0
    retry_recovery_at = 0.0
    resume_state = state_dir / "resume.json"
    if recovery_state_pending(resume_state):
        retry_recovery_at = time.time() + RELOAD_RETRY_SECONDS
        log(f"Found unfinished session recovery; retrying in {RELOAD_RETRY_SECONDS}s.")
    stop = False

    def stop_watcher(_signum: int, _frame: Any) -> None:
        nonlocal stop
        stop = True

    signal.signal(signal.SIGINT, stop_watcher)
    signal.signal(signal.SIGTERM, stop_watcher)

    while not stop:
        now = time.time()

        if reload_pending:
            if now < next_try:
                time.sleep(POLL_SECONDS)
                continue
            started = time.time()
            try:
                log(f"Reload #{reload_count + 1}: restarting OpenCode...")
                reload_opencode()
                with running_lock:
                    running.clear()
                late, _ = drain_detection(path, state, event_queue)
                if late:
                    log(
                        f"The free limit hit {len(late)} more session(s) while "
                        "OpenCode restarted; adding them to the recovery list."
                    )
                try:
                    snapshot_sessions(resume_state, late, merge=True)
                except Exception as exc:
                    log(f"could not refresh the recovery list: {exc}")
                resumed, resume_incomplete = resume_sessions(resume_state, keep=True)
            except Exception as exc:
                log(f"reload/recovery failed: {exc}; retrying in {RELOAD_RETRY_SECONDS}s.")
                next_try = time.time() + RELOAD_RETRY_SECONDS
                continue
            reload_pending = False
            reload_count += 1
            elapsed = time.time() - started
            if resumed:
                settle_until = time.time() + INSTANT_FAILURE_WINDOW
                log(
                    f"Reload #{reload_count} complete in {elapsed:.1f}s; recovered "
                    f"{resumed} session(s). Watching {INSTANT_FAILURE_WINDOW}s for an "
                    "immediate limit."
                )
            else:
                settle_until = 0.0
                cooldown_until = time.time() + COOLDOWN_SECONDS
                if not resume_incomplete:
                    discard_resume(resume_state)
                log(
                    f"Reload #{reload_count} complete in {elapsed:.1f}s; "
                    "no sessions needed recovery."
                )
            if resume_incomplete:
                recovery_failures += 1
                if recovery_failures >= MAX_INSTANT_FAILURES:
                    retry_recovery_at = 0.0
                    log(
                        f"Stopping automatic recovery retries after {recovery_failures} "
                        "failures; keeping the recovery list for the next reload."
                    )
                else:
                    retry_recovery_at = time.time() + RELOAD_RETRY_SECONDS
                    log(
                        f"Recovery incomplete ({recovery_failures}/{MAX_INSTANT_FAILURES}); "
                        f"retrying in {RELOAD_RETRY_SECONDS}s."
                    )
            else:
                recovery_failures = 0
                retry_recovery_at = 0.0
            continue

        if pending is None:
            detected, limited = drain_detection(path, state, event_queue)
            if limited:
                instant = settle_until > 0 and now <= settle_until
                limit_settle_until = now + LIMIT_SETTLE_SECONDS
                pending = detected
                if instant:
                    insta_failures += 1
                    log(
                        f"Instant free-limit failure after recovery "
                        f"({insta_failures}/{MAX_INSTANT_FAILURES})."
                    )
                    if insta_failures >= MAX_INSTANT_FAILURES:
                        log(
                            "Stopping automatic reloads after "
                            f"{MAX_INSTANT_FAILURES} consecutive instant failures. "
                            "Restart the client to try again."
                        )
                        stop = True
                        continue
                    next_try = limit_settle_until + INSTANT_RETRY_SECONDS
                    settle_until = 0.0
                    if detected:
                        log(
                            f"The limit hit {len(detected)} recovered session(s); "
                            f"collecting other failures for {LIMIT_SETTLE_SECONDS:.0f}s "
                            f"before reloading again."
                        )
                    else:
                        log(
                            f"Collecting concurrent session failures for "
                            f"{LIMIT_SETTLE_SECONDS:.0f}s before reloading again."
                        )
                else:
                    if insta_failures:
                        log(
                            "The previous recovery made progress; resetting the "
                            "instant-failure count."
                        )
                        insta_failures = 0
                    settle_until = 0.0
                    if now < cooldown_until:
                        next_try = max(cooldown_until, limit_settle_until)
                        log(
                            "OpenCode free usage limit reached during cooldown; "
                            f"reloading in {int(next_try - now)}s."
                        )
                    else:
                        next_try = limit_settle_until
                        log(
                            "OpenCode free usage limit reached; collecting concurrent "
                            f"session failures for {LIMIT_SETTLE_SECONDS:.0f}s before "
                            "reloading."
                        )
            else:
                if settle_until and now >= settle_until:
                    settle_until = 0.0
                    insta_failures = 0
                    cooldown_until = now + COOLDOWN_SECONDS
                    if resume_incomplete:
                        log(
                            "Recovery settled, but some sessions were not recovered; "
                            "keeping the recovery list for the next reload."
                        )
                    else:
                        discard_resume(resume_state)
                    resume_incomplete = False
                    log(
                        "Recovery settled without an immediate limit; "
                        f"normal cooldown is {COOLDOWN_SECONDS}s."
                    )
                if retry_recovery_at and time.time() >= retry_recovery_at:
                    if recovery_state_pending(resume_state):
                        if recovery_failures >= MAX_INSTANT_FAILURES:
                            retry_recovery_at = 0.0
                        else:
                            pending = set()
                            next_try = 0.0
                            limit_settle_until = 0.0
                            log("Retrying incomplete session recovery with a fresh relay.")
                    else:
                        retry_recovery_at = 0.0
                if pending is None:
                    time.sleep(POLL_SECONDS)
                    continue

        if pending is not None and time.time() < limit_settle_until:
            while not stop and time.time() < limit_settle_until:
                extra, _ = drain_detection(path, state, event_queue)
                new = extra - pending
                if new:
                    pending |= new
                    log(
                        f"The free limit also hit {len(new)} more session(s); "
                        f"{len(pending)} session(s) will be recovered."
                    )
                time.sleep(
                    min(LIMIT_POLL_SECONDS, max(0.0, limit_settle_until - time.time()))
                )

        if stop:
            break

        if time.time() < next_try:
            extra, _ = drain_detection(path, state, event_queue)
            new = extra - pending
            if new:
                pending |= new
                log(
                    f"The free limit hit {len(new)} more session(s) while waiting; "
                    f"{len(pending)} session(s) will be recovered."
                )
            time.sleep(POLL_SECONDS)
            continue
        saved = read_json(resume_state, {})
        saved_sessions = saved.get("sessions") if isinstance(saved, dict) else None
        created = saved.get("created") if isinstance(saved, dict) else None
        has_pending_recovery = isinstance(saved_sessions, dict) and any(
            isinstance(entry, dict)
            and isinstance(entry.get("recovery"), dict)
            and entry["recovery"].get("phase") != "done"
            for entry in saved_sessions.values()
        )
        fresh = (
            isinstance(saved_sessions, dict)
            and bool(saved_sessions)
            and (
                has_pending_recovery
                or (
                    isinstance(created, int)
                    and time.time() - created <= RESUME_MAX_AGE
                )
            )
        )
        try:
            snapshot_sessions(
                resume_state,
                pending | running_sessions(running, running_lock),
                merge=fresh,
            )
        except Exception as exc:
            log(f"could not save the running sessions: {exc}")
        try:
            if not gh_token:
                gh_token = resolve_gh_token(gh_user, gh_token_hint)
                if not gh_token:
                    raise WatchError("GitHub credentials are not available. " + LOGIN_HINT)
            meta = restart_session(
                state_dir=state_dir,
                relay=args.relay,
                repository=args.repository,
                workflow=args.workflow,
                ref=args.ref,
                run_id=current_run,
                proxy=current_proxy,
                vault_key=vault_key,
                gh_token=gh_token,
            )
            current_run = str(meta.get("run_id") or current_run)
            returned_proxy = meta.get("proxy")
            if isinstance(returned_proxy, str) and PROXY_RE.fullmatch(returned_proxy):
                current_proxy = returned_proxy
            started = time.time()
            if not test_upstream(meta["ws"], meta["token"], args.proxy_port):
                raise WatchError("the replacement relay did not pass the egress check")
            log(f"Relay reachable after {time.time() - started:.1f}s.")
            swap_upstream(state_dir, meta["ws"], meta["token"])
            late, _ = drain_detection(path, state, event_queue)
            if late:
                log(
                    f"The free limit hit {len(late)} more session(s) while the "
                    "relay was replaced; adding them to the recovery list."
                )
            try:
                snapshot_sessions(
                    resume_state,
                    late | running_sessions(running, running_lock),
                    merge=True,
                )
            except Exception as exc:
                log(f"could not refresh the recovery list: {exc}")
            reload_pending = True
            pending = None
            next_try = 0.0
            log("Proxy switched to the new session relay; reloading OpenCode.")
        except WatchError as exc:
            log(f"automatic restart failed: {exc}; retrying in {RETRY_SECONDS}s.")
            next_try = time.time() + RETRY_SECONDS
        except Exception as exc:
            log(f"automatic restart failed: {exc}; retrying in {RETRY_SECONDS}s.")
            next_try = time.time() + RETRY_SECONDS
    event_stop.set()
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)

    snapshot = sub.add_parser("snapshot", help="save the sessions that a reload will interrupt")
    snapshot.add_argument("--state", required=True)

    resume = sub.add_parser("resume", help="recover the sessions saved by snapshot")
    resume.add_argument("--state", required=True)

    monitor = sub.add_parser("watch", help="watch OpenCode for the free usage limit")
    monitor.add_argument("--state-dir", required=True)
    monitor.add_argument("--proxy-port", type=int, required=True)
    monitor.add_argument("--relay", default="")
    monitor.add_argument("--repository", required=True)
    monitor.add_argument("--workflow", default=WORKFLOW)
    monitor.add_argument("--ref", default="main")
    monitor.add_argument("--run-id", default="")
    monitor.add_argument("--proxy", default="")
    monitor.add_argument("--gh-user", default="")
    monitor.add_argument("--log-file", default="")
    monitor.add_argument("--parent-pid", type=int, default=0)
    return parser


def main() -> int:
    args = build_parser().parse_args()
    try:
        if args.action == "snapshot":
            snapshot_sessions(Path(args.state))
        elif args.action == "resume":
            resume_sessions(Path(args.state))
        else:
            return watch(args)
        return 0
    except WatchError as exc:
        print(f"watch error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
