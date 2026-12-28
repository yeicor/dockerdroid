#!/usr/bin/env python3
from __future__ import annotations

import json
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import watch


def main() -> int:
    config_path = HERE / "config.json"
    try:
        config = json.loads(config_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(f"secure-session bootstrap: could not read config.json: {exc}", flush=True)
        return 2
    finally:
        try:
            config_path.unlink()
        except OSError:
            pass
    if not isinstance(config, dict):
        print("secure-session bootstrap: invalid config.json", flush=True)
        return 2

    repository = str(config.get("repository") or "").strip()
    workflow = str(config.get("workflow") or "session.yml").strip()
    ref = str(config.get("ref") or "main").strip()
    gh_user = str(config.get("gh_user") or "").strip() or repository.split("/", 1)[0]
    gh_token = str(config.get("gh_token") or "").strip()
    vault_key_text = str(config.get("vault_key") or "").strip()
    proxy_id = str(config.get("proxy_id") or "").strip()
    try:
        proxy_port = int(config.get("proxy_port") or 18080)
    except (TypeError, ValueError):
        proxy_port = 18080

    if not repository or "/" not in repository:
        print("secure-session bootstrap: repository is not configured", flush=True)
        return 2
    if not vault_key_text:
        print("secure-session bootstrap: repository vault key is not configured", flush=True)
        return 2
    if proxy_id and not watch.PROXY_RE.fullmatch(proxy_id):
        print("secure-session bootstrap: proxy identifier is invalid", flush=True)
        return 2

    try:
        vault_key = watch.b64ud(vault_key_text)
    except watch.WatchError as exc:
        print(f"secure-session bootstrap: invalid repository vault key: {exc}", flush=True)
        return 2
    if len(vault_key) != 64:
        print("secure-session bootstrap: repository vault key must decode to 64 bytes", flush=True)
        return 2

    try:
        meta = watch.restart_session(
            state_dir=HERE,
            relay="",
            repository=repository,
            workflow=workflow,
            ref=ref,
            run_id=str(config.get("run_id") or ""),
            proxy=proxy_id,
            vault_key=vault_key,
            gh_token=gh_token,
        )
    except watch.WatchError as exc:
        print(f"secure-session bootstrap: could not start session: {exc}", flush=True)
        return 1
    except Exception as exc:
        print(f"secure-session bootstrap: unexpected error: {type(exc).__name__}: {exc}", flush=True)
        return 1

    ws = meta.get("ws")
    token = meta.get("token")
    if not isinstance(ws, str) or not isinstance(token, str):
        print("secure-session bootstrap: session command did not include a relay endpoint", flush=True)
        return 1
    returned_proxy = meta.get("proxy")
    if isinstance(returned_proxy, str) and watch.PROXY_RE.fullmatch(returned_proxy):
        proxy_id = returned_proxy
    if not proxy_id:
        proxy_id = watch.proxy_identity("", str(meta.get("run_id") or ""))

    env = os.environ.copy()
    for name in (
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "http_proxy",
        "https_proxy",
        "all_proxy",
        "GH_TOKEN",
        "GITHUB_TOKEN",
    ):
        env.pop(name, None)
    env.update(
        {
            "HOME": "/root",
            "TERM": env.get("TERM") or "xterm-256color",
            "SESSION_VAULT_KEY": vault_key_text,
            "SESSION_GH_TOKEN": gh_token,
            "SESSION_REPOSITORY": repository,
            "SESSION_RUN_ID": str(meta.get("run_id") or ""),
            "SESSION_PROXY": proxy_id,
            "SESSION_REF": str(meta.get("ref") or ref),
            "SESSION_GH_USER": gh_user,
            "SESSION_WORKFLOW": workflow,
            "SESSION_PORT": str(proxy_port),
        }
    )
    client = HERE / "client.sh"
    os.execve("/bin/bash", ["bash", str(client), ws, token], env)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
