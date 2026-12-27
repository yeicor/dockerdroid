#!/usr/bin/env bash
# Cross-compiles the dockerdroid-engine daemon/CLI for native linux/arm64 and
# copies it into the app assets. The engine is pure Go (CGO disabled) and is
# injected as both the app's daemon and /usr/local/bin/docker in containers.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GO_BIN="${GO_BIN:-$(command -v go || true)}"
if [[ -z "$GO_BIN" && -x /tmp/opencode/pkgs/go/bin/go ]]; then
  GO_BIN=/tmp/opencode/pkgs/go/bin/go
fi
if [[ -z "$GO_BIN" ]]; then
  echo "error: Go toolchain not found; set GO_BIN" >&2
  exit 1
fi
VERSION="${VERSION:-1.0.0}"
OUT="$ROOT/app/src/main/assets/engine/dockerdroid-engine"
mkdir -p "$(dirname "$OUT")"

(
  cd "$ROOT/engine"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 "$GO_BIN" build \
    -trimpath -ldflags "-s -w -X main.version=$VERSION" \
    -o "$OUT" ./cmd/dockerdroid-engine
)
file "$OUT"
ls -lh "$OUT"
