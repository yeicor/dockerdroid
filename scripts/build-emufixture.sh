#!/usr/bin/env bash
# Builds the x86_64 UI-smoke fixture helper for the hosted Android emulator.
#
# The fixture is compiled only into debug APK builds (if present before Gradle
# runs) and is never bundled in release APKs. It serves deterministic generic
# demo data to exercise every app tab on an x86_64 emulator where the real
# linux/arm64 Docker runtime cannot execute.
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

OUT="${OUT:-$ROOT/app/src/debug/assets/docker/rootd}"
mkdir -p "$(dirname "$OUT")"

(
  cd "$ROOT/rootd"
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOTOOLCHAIN=local \
    "$GO_BIN" build -trimpath -buildvcs=false -o "$OUT" ./cmd/emufixture
)

chmod 755 "$OUT"

MARKER="${MARKER:-$ROOT/app/src/debug/assets/docker/ui-fixture}"
printf 'DockerDroid UI smoke fixture (debug builds only)\n' >"$MARKER"
echo "Built emulator UI fixture: $OUT"
