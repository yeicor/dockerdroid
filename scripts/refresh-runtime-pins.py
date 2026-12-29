#!/usr/bin/env python3
"""Refresh derived runtime pins and source checksums.

Reads scripts/runtime-pins.env, resolves the runc tag commit, downloads missing
upstream source archives into the asset cache (or a temporary cache in CI), and
either updates the derived values or verifies that the file is current.

Usage:
  scripts/refresh-runtime-pins.py          # update scripts/runtime-pins.env
  scripts/refresh-runtime-pins.py --check  # fail if derived values are stale
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PINS_PATH = ROOT / "scripts" / "runtime-pins.env"


def read_pins(path: Path) -> dict[str, str]:
    pins: dict[str, str] = {}
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        pins[key.strip()] = value.strip()
    return pins


def update_pins(path: Path, updates: dict[str, str]) -> bool:
    lines = path.read_text().splitlines()
    remaining = dict(updates)
    out: list[str] = []
    for raw in lines:
        match = re.match(r"^([A-Z0-9_]+)=(.*)$", raw)
        if match and match.group(1) in updates:
            key = match.group(1)
            out.append(f"{key}={updates[key]}")
            remaining.pop(key, None)
        else:
            out.append(raw)
    for key, value in remaining.items():
        out.append(f"{key}={value}")
    new_text = "\n".join(out) + "\n"
    old_text = path.read_text()
    if new_text != old_text:
        path.write_text(new_text)
        return True
    return False


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def resolve_tag_commit(repo_url: str, tag: str) -> str:
    output = subprocess.check_output(
        ["git", "ls-remote", "--tags", repo_url, f"refs/tags/{tag}", f"refs/tags/{tag}^{{}}"],
        text=True,
        timeout=60,
    )
    refs: dict[str, str] = {}
    for line in output.splitlines():
        parts = line.split("\t", 1)
        if len(parts) == 2:
            refs[parts[1].strip()] = parts[0].strip()
    commit = refs.get(f"refs/tags/{tag}^{{}}") or refs.get(f"refs/tags/{tag}")
    if not commit:
        raise RuntimeError(f"tag {tag} not found in {repo_url}")
    return commit


def download(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".tmp")
    last_error: Exception | None = None
    for attempt in range(4):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "dockerdroid-ai-runtime-pins"})
            with urllib.request.urlopen(req, timeout=120) as response, tmp.open("wb") as handle:
                while True:
                    chunk = response.read(1024 * 1024)
                    if not chunk:
                        break
                    handle.write(chunk)
            os.replace(tmp, dest)
            return
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            last_error = exc
            try:
                tmp.unlink()
            except FileNotFoundError:
                pass
            if attempt < 3:
                time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"failed to download {url}: {last_error}")


def ensure_asset(url: str, dest: Path) -> str:
    if not dest.exists():
        print(f"download {url}", file=sys.stderr)
        download(url, dest)
    return sha256_file(dest)


def compute_updates(pins: dict[str, str], cache: Path) -> dict[str, str]:
    updates: dict[str, str] = {}

    docker_version = pins["DOCKER_VERSION"]
    updates["DOCKER_TGZ_SHA256"] = ensure_asset(
        f"https://download.docker.com/linux/static/stable/aarch64/docker-{docker_version}.tgz",
        cache / f"docker-{docker_version}-aarch64.tgz",
    )

    containerd_version = pins["CONTAINERD_VERSION"]
    updates["CONTAINERD_SHA256"] = ensure_asset(
        "https://github.com/containerd/containerd/releases/download/"
        f"v{containerd_version}/containerd-static-{containerd_version}-linux-arm64.tar.gz",
        cache / f"containerd-static-{containerd_version}-linux-arm64.tar.gz",
    )

    runc_version = pins["RUNC_VERSION"]
    runc_commit = resolve_tag_commit("https://github.com/opencontainers/runc.git", runc_version)
    updates["RUNC_COMMIT"] = runc_commit
    updates["RUNC_SRC_SHA256"] = ensure_asset(
        f"https://github.com/opencontainers/runc/archive/{runc_commit}.tar.gz",
        cache / f"runc-{runc_commit}.tar.gz",
    )

    libseccomp_version = pins["LIBSECCOMP_VERSION"]
    updates["LIBSECCOMP_SHA256"] = ensure_asset(
        "https://github.com/seccomp/libseccomp/releases/download/"
        f"{libseccomp_version}/libseccomp-{libseccomp_version.lstrip('v')}.tar.gz",
        cache / f"libseccomp-{libseccomp_version.lstrip('v')}.tar.gz",
    )

    compose_version = pins["COMPOSE_VERSION"]
    updates["COMPOSE_SHA256"] = ensure_asset(
        f"https://github.com/docker/compose/releases/download/{compose_version}/docker-compose-linux-aarch64",
        cache / f"docker-compose-{compose_version}-linux-aarch64",
    )

    buildx_version = pins["BUILDX_VERSION"]
    updates["BUILDX_SHA256"] = ensure_asset(
        f"https://github.com/docker/buildx/releases/download/{buildx_version}/buildx-{buildx_version}.linux-arm64",
        cache / f"buildx-{buildx_version}-linux-arm64",
    )

    go_version = pins["GO_VERSION"]
    updates["GO_SHA256"] = ensure_asset(
        f"https://go.dev/dl/go{go_version}.linux-amd64.tar.gz",
        cache / f"go{go_version}.linux-amd64.tar.gz",
    )

    xterm_version = pins["XTERM_VERSION"]
    updates["XTERM_SHA256"] = ensure_asset(
        f"https://registry.npmjs.org/@xterm/xterm/-/xterm-{xterm_version}.tgz",
        cache / f"xterm-{xterm_version}.tgz",
    )

    fit_version = pins["FIT_VERSION"]
    updates["FIT_SHA256"] = ensure_asset(
        f"https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-{fit_version}.tgz",
        cache / f"addon-fit-{fit_version}.tgz",
    )

    tini_version = pins["TINI_VERSION"]
    updates["TINI_LICENSE_SHA256"] = ensure_asset(
        f"https://raw.githubusercontent.com/krallin/tini/{tini_version}/LICENSE",
        cache / f"tini-{tini_version}-LICENSE",
    )

    return updates


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify without writing changes")
    parser.add_argument("--pins", type=Path, default=PINS_PATH)
    parser.add_argument("--cache", type=Path, default=None)
    args = parser.parse_args()

    default_cache = Path(os.environ.get("ASSET_CACHE", ROOT / ".cache" / "assets"))
    cache = args.cache or default_cache
    pins = read_pins(args.pins)
    maybe_temp: tempfile.TemporaryDirectory[str] | None = None
    if args.check and not cache.exists():
        maybe_temp = tempfile.TemporaryDirectory(prefix="runtime-pins-")
        cache = Path(maybe_temp.name)
    try:
        updates = compute_updates(pins, cache)
    finally:
        if maybe_temp is not None:
            maybe_temp.cleanup()

    stale = {key: (pins.get(key), value) for key, value in updates.items() if pins.get(key) != value}
    if args.check:
        if stale:
            for key, (current, expected) in sorted(stale.items()):
                print(f"stale {key}: file has {current!r}, expected {expected!r}", file=sys.stderr)
            return 1
        print("runtime pins are up to date")
        return 0

    changed = update_pins(args.pins, updates)
    for key, (current, value) in sorted(stale.items()):
        print(f"updated {key}: {current} -> {value}")
    if not changed:
        print("runtime pins are already up to date")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
