#!/usr/bin/env bash
# Builds the privileged rootd helper for native linux/arm64.
#
# rootd stages the bundled real Docker binaries, starts the source-patched
# Moby dockerd/containerd, configures Android networking and exposes the
# authenticated loopback API used by the Android app. It is launched through
# root su (Magisk, KernelSU or APatch) by EngineController; it is not a
# container engine of its own.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ -f "$ROOT/scripts/runtime-pins.env" ]]; then
  # shellcheck source=scripts/runtime-pins.env
  source "$ROOT/scripts/runtime-pins.env"
fi
GO_VERSION="${GO_VERSION:-1.27.5}"
GO_BIN="${GO_BIN:-$(command -v go || true)}"
if [[ -z "$GO_BIN" && -x "$ROOT/.cache/assets/go${GO_VERSION}/bin/go" ]]; then
  GO_BIN="$ROOT/.cache/assets/go${GO_VERSION}/bin/go"
fi
if [[ -z "$GO_BIN" && -x /tmp/opencode/pkgs/go/bin/go ]]; then
  GO_BIN=/tmp/opencode/pkgs/go/bin/go
fi
if [[ -z "$GO_BIN" ]]; then
  echo "error: Go toolchain not found; set GO_BIN" >&2
  exit 1
fi

VERSION="${VERSION:-${ROOTD_VERSION:-2.1.0}}"
OUT="${OUT:-$ROOT/app/src/main/assets/docker/rootd}"
mkdir -p "$(dirname "$OUT")"

(
  cd "$ROOT/rootd"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOTOOLCHAIN=local "$GO_BIN" build \
    -trimpath -buildvcs=false -ldflags "-s -w -X main.version=$VERSION -X main.defaultEngineVersion=${DOCKER_VERSION:-unknown}" \
    -o "$OUT" .
)
chmod 755 "$OUT"
file "$OUT"
ls -lh "$OUT"
