#!/usr/bin/env python3

import argparse
import asyncio
import base64
import hashlib
import hmac
import json
import os
import ssl
import struct
import time
import urllib.parse
from contextlib import suppress
from pathlib import Path

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_FRAME = 2 * 1024 * 1024
CHUNK_SIZE = 64 * 1024
STATS_SECONDS = 60
CONNECT_TIMEOUT = 12
PROBE_TIMEOUT = 4
ERROR_LOG_INTERVAL = 30
DEFAULT_EDGE_IPS = (
    "162.159.128.233",
    "172.64.154.211",
    "104.18.33.45",
    "172.67.68.1",
)
_ROUTES = {}
_ROUTE_LOCKS = {}
_LAST_UPSTREAM_ERROR = 0.0
_LAST_PROXY_ERROR = 0.0
_LAST_UPSTREAM_SIGNATURE = None


class UpgradeError(RuntimeError):
    def __init__(self, status):
        super().__init__(f"WebSocket upgrade failed: {status}")
        self.status = status


class Stats:
    def __init__(self):
        self.active = 0
        self.total = 0
        self.sent = 0
        self.received = 0


def human_bytes(value):
    if value < 1024:
        return f"{value} B"
    if value < 1024 * 1024:
        return f"{value / 1024:.1f} KB"
    return f"{value / (1024 * 1024):.1f} MB"


async def stats_loop(stats):
    last = (stats.active, stats.sent, stats.received)
    while True:
        await asyncio.sleep(STATS_SECONDS)
        current = (stats.active, stats.sent, stats.received)
        if current == last:
            continue
        last = current
        print(
            f"[{time.strftime('%H:%M:%S')}] proxy: {stats.active} active, "
            f"{stats.total} total, {human_bytes(stats.sent)} sent, "
            f"{human_bytes(stats.received)} received",
            flush=True,
        )


async def read_ws_frame(reader):
    first, second = await reader.readexactly(2)
    if first & 0x70:
        raise ValueError("unsupported WebSocket extension bits")
    opcode = first & 0x0F
    length = second & 0x7F
    if length == 126:
        length = struct.unpack("!H", await reader.readexactly(2))[0]
    elif length == 127:
        length = struct.unpack("!Q", await reader.readexactly(8))[0]
    if length > MAX_FRAME:
        raise ValueError("WebSocket frame too large")
    mask = await reader.readexactly(4) if second & 0x80 else None
    data = await reader.readexactly(length) if length else b""
    if mask:
        data = bytes(value ^ mask[i & 3] for i, value in enumerate(data))
    return opcode, data


def make_ws_frame(data, opcode=2, mask=False):
    length = len(data)
    mask_bit = 0x80 if mask else 0
    header = bytes([0x80 | opcode])
    if length < 126:
        header += bytes([mask_bit | length])
    elif length < 65536:
        header += bytes([mask_bit | 126]) + struct.pack("!H", length)
    else:
        header += bytes([mask_bit | 127]) + struct.pack("!Q", length)
    if not mask:
        return header + data
    key = os.urandom(4)
    return header + key + bytes(value ^ key[i & 3] for i, value in enumerate(data))


async def ws_send(writer, data, opcode=2, mask=False):
    writer.write(make_ws_frame(data, opcode, mask))
    await writer.drain()


def http_response(writer, status, reason, extra=""):
    writer.write(
        (f"HTTP/1.1 {status} {reason}\r\n{extra}"
         "Content-Length: 0\r\nConnection: close\r\n\r\n").encode("ascii")
    )


async def read_http_headers(reader, timeout=20):
    raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout)
    lines = raw.decode("latin-1").split("\r\n")
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            name, value = line.split(":", 1)
            headers[name.strip().lower()] = value.strip()
    return lines[0], headers


def parse_authority(authority):
    parsed = urllib.parse.urlsplit("//" + authority)
    if not parsed.hostname or parsed.username or parsed.password or parsed.path:
        raise ValueError("invalid CONNECT authority")
    port = parsed.port or 443
    if not 1 <= port <= 65535:
        raise ValueError("invalid destination port")
    return parsed.hostname, port


async def relay(tcp_reader, tcp_writer, ws_reader, ws_writer, ws_mask, stats=None):
    async def tcp_to_ws():
        try:
            while True:
                chunk = await tcp_reader.read(CHUNK_SIZE)
                if not chunk:
                    break
                if stats is not None:
                    stats.sent += len(chunk)
                await ws_send(ws_writer, chunk, opcode=2, mask=ws_mask)
        except (asyncio.CancelledError, ConnectionError, OSError):
            pass
        finally:
            with suppress(Exception):
                await ws_send(ws_writer, b"", opcode=8, mask=ws_mask)

    async def ws_to_tcp():
        try:
            while True:
                opcode, data = await read_ws_frame(ws_reader)
                if opcode == 8:
                    break
                if opcode == 9:
                    await ws_send(ws_writer, data, opcode=10, mask=ws_mask)
                elif opcode in (1, 2, 0) and data:
                    if stats is not None:
                        stats.received += len(data)
                    tcp_writer.write(data)
                    await tcp_writer.drain()
        except (asyncio.CancelledError, ConnectionError, OSError, asyncio.IncompleteReadError):
            pass
        finally:
            tcp_writer.close()

    tasks = [asyncio.create_task(tcp_to_ws()), asyncio.create_task(ws_to_tcp())]
    try:
        done, pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        for task in pending:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
    finally:
        tcp_writer.close()
        ws_writer.close()
        with suppress(Exception):
            await tcp_writer.wait_closed()
        with suppress(Exception):
            await ws_writer.wait_closed()


async def handle_ws(reader, writer, token, path):
    try:
        request, headers = await read_http_headers(reader)
        method, target, _version = request.split(" ", 2)
        request_path = urllib.parse.urlsplit(target).path
        auth_ok = hmac.compare_digest(headers.get("authorization", ""), "Bearer " + token)
        upgrade_ok = headers.get("upgrade", "").lower() == "websocket"
        key = headers.get("sec-websocket-key", "")
        if method != "GET" or request_path != path or not upgrade_ok or not key:
            http_response(writer, 400, "Bad Request")
            await writer.drain()
            return
        if not auth_ok:
            http_response(writer, 401, "Unauthorized", "WWW-Authenticate: Bearer\r\n")
            await writer.drain()
            return
        if headers.get("sec-websocket-version") != "13":
            http_response(writer, 426, "Upgrade Required", "Sec-WebSocket-Version: 13\r\n")
            await writer.drain()
            return

        accept = base64.b64encode(hashlib.sha1((key + GUID).encode("ascii")).digest()).decode("ascii")
        writer.write(
            ("HTTP/1.1 101 Switching Protocols\r\n"
             "Upgrade: websocket\r\nConnection: Upgrade\r\n"
             f"Sec-WebSocket-Accept: {accept}\r\n\r\n").encode("ascii")
        )
        await writer.drain()

        opcode, data = await asyncio.wait_for(read_ws_frame(reader), 20)
        if opcode not in (1, 2):
            raise ValueError("expected a WebSocket text/binary target frame")
        host, port = parse_authority(data.decode("utf-8").strip())
        try:
            tcp_reader, tcp_writer = await asyncio.wait_for(
                asyncio.open_connection(host, port), 20
            )
        except Exception:
            await ws_send(writer, b"ERR", opcode=1)
            return
        await ws_send(writer, b"OK", opcode=1)
        await relay(tcp_reader, tcp_writer, reader, writer, ws_mask=False)
    except (asyncio.IncompleteReadError, asyncio.TimeoutError, ValueError, UnicodeError):
        pass
    except Exception as exc:
        print(f"relay connection error: {exc}", flush=True)
    finally:
        writer.close()
        with suppress(Exception):
            await writer.wait_closed()


async def serve(port, token, path):
    server = await asyncio.start_server(
        lambda r, w: handle_ws(r, w, token, path), "127.0.0.1", port
    )
    print(f"relay server listening on 127.0.0.1:{port}{path}", flush=True)
    async with server:
        await server.serve_forever()


def edge_ips():
    configured = os.environ.get("SESSION_EDGE_IPS", "")
    values = tuple(item for item in configured.replace(",", " ").split() if item)
    return values or DEFAULT_EDGE_IPS


def route_key(parsed):
    tls = parsed.scheme == "wss"
    return parsed.hostname, parsed.port or (443 if tls else 80), tls


def route_lock(key):
    lock = _ROUTE_LOCKS.get(key)
    if lock is None:
        lock = asyncio.Lock()
        _ROUTE_LOCKS[key] = lock
    return lock


def status_code(status):
    parts = status.split()
    if len(parts) < 2 or not parts[0].startswith("HTTP/"):
        return None
    try:
        return int(parts[1])
    except ValueError:
        return None


async def probe_route(parsed, address=None):
    tls = parsed.scheme == "wss"
    port = parsed.port or (443 if tls else 80)
    context = ssl.create_default_context() if tls else None
    started = time.monotonic()
    writer = None
    try:
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(
                address or parsed.hostname, port, ssl=context,
                server_hostname=parsed.hostname if tls else None,
            ),
            PROBE_TIMEOUT,
        )
        writer.write(
            (f"GET / HTTP/1.1\r\nHost: {parsed.netloc}\r\n"
             "Connection: close\r\n\r\n").encode("ascii")
        )
        await writer.drain()
        status = (await asyncio.wait_for(reader.readline(), PROBE_TIMEOUT)).decode("latin-1").strip()
        return status, time.monotonic() - started
    except Exception:
        return None, time.monotonic() - started
    finally:
        if writer is not None:
            writer.close()
            with suppress(Exception):
                await writer.wait_closed()


async def select_route(parsed):
    tls = parsed.scheme == "wss"
    port = parsed.port or (443 if tls else 80)
    if not tls or port != 443:
        return None
    direct, _direct_time = await probe_route(parsed)
    if status_code(direct or "") == 400:
        print(
            f"[{time.strftime('%H:%M:%S')}] upstream: direct route healthy",
            flush=True,
        )
        return None
    candidates = edge_ips()
    results = await asyncio.gather(*(probe_route(parsed, ip) for ip in candidates))
    healthy = [
        (elapsed, ip) for ip, (status, elapsed) in zip(candidates, results)
        if status_code(status or "") == 400
    ]
    if healthy:
        elapsed, ip = min(healthy)
        print(
            f"[{time.strftime('%H:%M:%S')}] upstream: direct route "
            f"{'unavailable' if direct is None else 'returned ' + direct}; "
            f"using edge {ip} (HTTP 400, {elapsed:.1f}s)",
            flush=True,
        )
        return ip
    reachable = [
        (elapsed, ip, status) for ip, (status, elapsed) in zip(candidates, results)
        if status is not None
    ]
    if reachable:
        elapsed, ip, status = min(reachable)
        print(
            f"[{time.strftime('%H:%M:%S')}] upstream: direct route "
            f"{'unavailable' if direct is None else 'returned ' + direct}; "
            f"using edge {ip} ({status}, {elapsed:.1f}s)",
            flush=True,
        )
        return ip
    print(
        f"[{time.strftime('%H:%M:%S')}] upstream: no route answered; "
        "will retry on demand",
        flush=True,
    )
    return None


async def prepare_route(parsed):
    key = route_key(parsed)
    async with route_lock(key):
        if key in _ROUTES:
            return
        _ROUTES[key] = await select_route(parsed)


async def open_websocket_route(parsed, token, address):
    tls = parsed.scheme == "wss"
    port = parsed.port or (443 if tls else 80)
    path = parsed.path or "/"
    if parsed.query:
        path += "?" + parsed.query
    context = ssl.create_default_context() if tls else None
    reader, writer = await asyncio.wait_for(
        asyncio.open_connection(
            address or parsed.hostname, port, ssl=context,
            server_hostname=parsed.hostname if tls else None,
        ),
        CONNECT_TIMEOUT,
    )
    key = base64.b64encode(os.urandom(16)).decode("ascii")
    host_header = parsed.netloc
    writer.write(
        (f"GET {path} HTTP/1.1\r\nHost: {host_header}\r\n"
         "Upgrade: websocket\r\nConnection: Upgrade\r\n"
         f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n"
         f"Authorization: Bearer {token}\r\n\r\n").encode("ascii")
    )
    await writer.drain()
    status, headers = await read_http_headers(reader)
    expected = base64.b64encode(hashlib.sha1((key + GUID).encode("ascii")).digest()).decode("ascii")
    if not status.startswith("HTTP/1.1 101 ") or headers.get("sec-websocket-accept") != expected:
        writer.close()
        with suppress(Exception):
            await writer.wait_closed()
        raise UpgradeError(status)
    return reader, writer


def log_upstream_error(host, exc):
    global _LAST_UPSTREAM_ERROR
    now = time.monotonic()
    if now - _LAST_UPSTREAM_ERROR >= ERROR_LOG_INTERVAL:
        _LAST_UPSTREAM_ERROR = now
        detail = f"{type(exc).__name__}: {exc}" if str(exc) else type(exc).__name__
        if host:
            detail = detail.replace(host, "<endpoint>")
        print(
            f"[{time.strftime('%H:%M:%S')}] upstream: {detail[:200]}",
            flush=True,
        )


def log_proxy_error(message):
    global _LAST_PROXY_ERROR
    now = time.monotonic()
    if now - _LAST_PROXY_ERROR >= ERROR_LOG_INTERVAL:
        _LAST_PROXY_ERROR = now
        print(
            f"[{time.strftime('%H:%M:%S')}] proxy error: {message[:240]}",
            flush=True,
        )


async def open_websocket(url, token):
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme not in ("ws", "wss") or not parsed.hostname:
        raise ValueError("--url must be a ws:// or wss:// URL")
    key = route_key(parsed)
    if key not in _ROUTES:
        await prepare_route(parsed)
    address = _ROUTES.get(key)
    try:
        return await open_websocket_route(parsed, token, address)
    except UpgradeError:
        raise
    except Exception:
        async with route_lock(key):
            if _ROUTES.get(key, None) == address:
                _ROUTES.pop(key, None)
        await prepare_route(parsed)
        try:
            return await open_websocket_route(parsed, token, _ROUTES.get(key))
        except Exception as exc:
            log_upstream_error(parsed.hostname, exc)
            raise


def read_upstream(state_file):
    state = json.loads(Path(state_file).read_text(encoding="utf-8"))
    url = state.get("url")
    token = state.get("token")
    if not isinstance(url, str) or not url.startswith(("ws://", "wss://")):
        raise ValueError("invalid upstream URL")
    if not isinstance(token, str) or len(token) < 32:
        raise ValueError("invalid upstream token")
    return url, token


async def handle_proxy(client_reader, client_writer, url, token, state_file=None, stats=None):
    global _LAST_UPSTREAM_SIGNATURE
    ws_reader = ws_writer = None
    destination = "unknown"
    if state_file:
        try:
            url, token = read_upstream(state_file)
        except (OSError, ValueError, json.JSONDecodeError) as exc:
            log_proxy_error(
                f"could not read upstream state: {type(exc).__name__}"
            )
            with suppress(Exception):
                http_response(client_writer, 502, "Bad Gateway")
                await client_writer.drain()
            client_writer.close()
            with suppress(Exception):
                await client_writer.wait_closed()
            return
        signature = (
            url,
            hashlib.sha256(token.encode("utf-8")).hexdigest()[:12],
        )
        if signature != _LAST_UPSTREAM_SIGNATURE:
            _LAST_UPSTREAM_SIGNATURE = signature
            print(
                f"[{time.strftime('%H:%M:%S')}] upstream set to the session relay",
                flush=True,
            )
    try:
        raw = await asyncio.wait_for(client_reader.readuntil(b"\r\n\r\n"), 30)
        lines = raw.decode("latin-1").split("\r\n")
        method, target, version = lines[0].split(" ", 2)
        is_connect = method.upper() == "CONNECT"

        if is_connect:
            authority = target
            parse_authority(authority)
            destination = authority
            forwarded_request = None
        else:
            parsed = urllib.parse.urlsplit(target)
            if parsed.scheme.lower() != "http" or not parsed.hostname:
                raise ValueError("non-CONNECT proxy requests must use an absolute http:// URL")
            if parsed.username or parsed.password:
                raise ValueError("userinfo in proxy request URLs is not supported")
            destination_port = parsed.port or 80
            host = parsed.hostname
            authority = (f"[{host}]:{destination_port}" if ":" in host
                         else f"{host}:{destination_port}")
            destination = authority
            path = parsed.path or "/"
            if parsed.query:
                path += "?" + parsed.query
            forwarded_headers = []
            for header in lines[1:]:
                if not header:
                    continue
                name = header.split(":", 1)[0].strip().lower()
                if name not in ("proxy-authorization", "proxy-connection"):
                    forwarded_headers.append(header)
            forwarded_request = (
                f"{method} {path} {version}\r\n" +
                "\r\n".join(forwarded_headers) + "\r\n\r\n"
            ).encode("latin-1")

        ws_reader, ws_writer = await open_websocket(url, token)
        await ws_send(ws_writer, authority.encode("utf-8"), opcode=1, mask=True)
        opcode, data = await asyncio.wait_for(read_ws_frame(ws_reader), 25)
        if opcode != 1 or data != b"OK":
            raise RuntimeError("tunnel server rejected destination")

        if is_connect:
            client_writer.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            await client_writer.drain()
        else:
            await ws_send(ws_writer, forwarded_request, opcode=2, mask=True)
            if stats is not None:
                stats.sent += len(forwarded_request)
    except Exception as exc:
        detail = f"{type(exc).__name__}: {exc}" if str(exc) else type(exc).__name__
        upstream_host = urllib.parse.urlsplit(url).hostname or ""
        if upstream_host:
            detail = detail.replace(upstream_host, "<endpoint>")
        log_proxy_error(f"request to {destination} failed: {detail}")
        with suppress(Exception):
            http_response(client_writer, 502, "Bad Gateway")
            await client_writer.drain()
        if ws_writer is not None:
            ws_writer.close()
            with suppress(Exception):
                await ws_writer.wait_closed()
        return

    if stats is not None:
        stats.active += 1
        stats.total += 1
    try:
        await relay(client_reader, client_writer, ws_reader, ws_writer, ws_mask=True, stats=stats)
    finally:
        if stats is not None:
            stats.active -= 1
        client_writer.close()
        with suppress(Exception):
            await client_writer.wait_closed()


async def connect(url, port, token, state_file=None):
    stats = Stats()
    server = await asyncio.start_server(
        lambda r, w: handle_proxy(r, w, url, token, state_file, stats),
        "127.0.0.1", port,
    )
    initial = url
    if state_file:
        try:
            initial, _ = read_upstream(state_file)
        except (OSError, ValueError, json.JSONDecodeError):
            pass
    parsed = urllib.parse.urlsplit(initial)
    if parsed.scheme in ("ws", "wss") and parsed.hostname:
        await prepare_route(parsed)
    target = f" (upstream from {state_file})" if state_file else ""
    print(
        f"[{time.strftime('%H:%M:%S')}] local proxy listening on "
        f"127.0.0.1:{port}{target}; upstream session relay configured",
        flush=True,
    )
    stats_task = asyncio.create_task(stats_loop(stats))
    async with server:
        await server.serve_forever()
    stats_task.cancel()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="mode", required=True)
    server_parser = sub.add_parser("serve", help="run the WebSocket egress endpoint")
    server_parser.add_argument("--port", type=int, default=18081)
    server_parser.add_argument("--path", default="/session")
    client_parser = sub.add_parser("connect", help="run the local HTTP CONNECT proxy")
    client_parser.add_argument("--url", required=True)
    client_parser.add_argument("--port", type=int, default=18080)
    client_parser.add_argument(
        "--state-file",
        help="read the current upstream URL and token from this JSON file per connection",
    )
    args = parser.parse_args()

    token = os.environ.get("SESSION_TOKEN", "")
    if len(token) < 32:
        parser.error("SESSION_TOKEN must be set to a random secret of at least 32 characters")
    if args.mode == "serve":
        if not args.path.startswith("/"):
            parser.error("--path must start with /")
        runner = serve(args.port, token, args.path)
    else:
        runner = connect(args.url, args.port, token, args.state_file)
    try:
        asyncio.run(runner)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
