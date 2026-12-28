#!/usr/bin/env bash
# Rebuilds all bundled real-Docker runtime assets for the APK:
#   - stock ARM64 Docker 29.10.2 bundle (docker CLI, containerd, shim, runc,
#     docker-proxy, docker-init) with containerd/shim path patches;
#   - dockerd rebuilt from pinned Moby source with Android kernel patches and
#     a Go stdlib resolver patch;
#   - Docker Compose v5.8.1 (arm64) and the rootd helper;
#   - gzip-compressed binaries in app/src/main/assets/docker/assets/;
#   - offline xterm.js assets, notices, licenses and checksums.
#
# No QEMU or CPU emulation is involved. Outputs are deterministic where
# upstream permits (gzip -n, pinned commits and checksums).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CACHE="${ASSET_CACHE:-$ROOT/.cache/assets}"
BUILD="$CACHE/build-docker-runtime"
DOCKER_ASSETS="$ROOT/app/src/main/assets/docker"
ASSETS="$DOCKER_ASSETS/assets"
XTERM="$ROOT/app/src/main/assets/xterm"
PATCHES="$ROOT/scripts/patches"
mkdir -p "$CACHE" "$BUILD/bin" "$ASSETS" "$DOCKER_ASSETS/licenses" "$XTERM"

for tool in curl tar gzip sha256sum python3 patch git file; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "error: required tool '$tool' not found in PATH" >&2
    exit 1
  fi
done

DOCKER_VERSION="29.10.2"
DOCKER_TGZ="${DOCKER_TGZ:-$CACHE/docker-${DOCKER_VERSION}-aarch64.tgz}"
DOCKER_URL="https://download.docker.com/linux/static/stable/aarch64/docker-${DOCKER_VERSION}.tgz"
DOCKER_TGZ_SHA256="99b00c61e432feedd1c723fb95c9d8b639e7d46948d527346764f467611d205f"

COMPOSE_VERSION="v5.8.1"
COMPOSE_BIN="${COMPOSE_BIN:-$CACHE/docker-compose-${COMPOSE_VERSION}-linux-aarch64}"
COMPOSE_URL="https://github.com/docker/compose/releases/download/${COMPOSE_VERSION}/docker-compose-linux-aarch64"
COMPOSE_SHA256="e169103deb35aa6633a78eca0a2a0658275d573dd689a33c839c71badfa00cce"

GO_VERSION="1.27.5"
GO_TARBALL="${GO_TARBALL:-$CACHE/go${GO_VERSION}.linux-amd64.tar.gz}"
GO_URL="https://go.dev/dl/go${GO_VERSION}.linux-amd64.tar.gz"
GO_SHA256="174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91"
GOROOT="$CACHE/go${GO_VERSION}"

MOBY_COMMIT="21e3f5ed3f80b7a60086050a725a130227d4bffc"
MOBY_REPO="https://github.com/moby/moby.git"
MOBY_CACHE="$CACHE/moby-${MOBY_COMMIT}"
ROOTD_VERSION="2.0.0"
BUILD_TIME="${BUILD_TIME:-2026-12-28T00:00:00Z}"

XTERM_VERSION="5.5.0"
XTERM_TGZ="$CACHE/xterm-${XTERM_VERSION}.tgz"
XTERM_URL="https://registry.npmjs.org/@xterm/xterm/-/xterm-${XTERM_VERSION}.tgz"
XTERM_SHA256="bd954fa721872170188cc5d7e83e88db3c83c9a18a4e8d24c2783d26491f59d2"
FIT_VERSION="0.10.0"
FIT_TGZ="$CACHE/addon-fit-${FIT_VERSION}.tgz"
FIT_URL="https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-${FIT_VERSION}.tgz"
FIT_SHA256="917ac44972453d5eed52edc1e50260c76398ce48cf2290c2e60671102bba0b33"
TINI_LICENSE="$CACHE/tini-v0.19.0-LICENSE"
TINI_LICENSE_URL="https://raw.githubusercontent.com/krallin/tini/v0.19.0/LICENSE"
TINI_LICENSE_SHA256="e5f46bca81266bdd511cf08018d66866870531794569c04f9b45f50dd23c28b0"

fetch() {
  local url="$1" dest="$2" sha="$3"
  if [[ ! -f "$dest" ]]; then
    echo "fetch $url"
    curl -fsSL --retry 3 --max-time 600 -o "$dest.tmp" "$url"
    mv "$dest.tmp" "$dest"
  fi
  echo "$sha  $dest" | sha256sum -c - >/dev/null
}

fetch "$DOCKER_URL" "$DOCKER_TGZ" "$DOCKER_TGZ_SHA256"
fetch "$COMPOSE_URL" "$COMPOSE_BIN" "$COMPOSE_SHA256"
fetch "$GO_URL" "$GO_TARBALL" "$GO_SHA256"
fetch "$XTERM_URL" "$XTERM_TGZ" "$XTERM_SHA256"
fetch "$FIT_URL" "$FIT_TGZ" "$FIT_SHA256"
fetch "$TINI_LICENSE_URL" "$TINI_LICENSE" "$TINI_LICENSE_SHA256"

# 1. Go 1.27.5 with the standard-library resolver patched to read
#    /data/resolv.cfg (Android has no /etc/resolv.conf).
if [[ ! -x "$GOROOT/bin/go" ]]; then
  rm -rf "$GOROOT"
  mkdir -p "$GOROOT"
  tar -xzf "$GO_TARBALL" -C "$GOROOT" --strip-components=1
fi
if ! grep -q 'getSystemDNSConfigNamed("/data/resolv.cfg")' "$GOROOT/src/net/dnsclient_unix.go"; then
  (cd "$GOROOT" && patch -p1 < "$PATCHES/go-stdlib-resolv-conf.patch")
fi
GO_BIN="$GOROOT/bin/go"
"$GO_BIN" version | grep -q "go${GO_VERSION}" || {
  echo "error: unexpected Go version from $GO_BIN" >&2
  exit 1
}

# 2. Extract pinned Moby source and apply the Android namespace/resolv.conf patch.
SRC="$BUILD/moby-src"
rm -rf "$SRC"
mkdir -p "$SRC"
if [[ -n "${MOBY_SRC:-}" ]]; then
  git -C "$MOBY_SRC" archive "$MOBY_COMMIT" | tar -x -C "$SRC"
else
  if [[ ! -d "$MOBY_CACHE/.git" ]]; then
    mkdir -p "$MOBY_CACHE"
    git -C "$MOBY_CACHE" init -q
    git -C "$MOBY_CACHE" remote add origin "$MOBY_REPO"
  fi
  if ! git -C "$MOBY_CACHE" cat-file -e "$MOBY_COMMIT^{commit}" 2>/dev/null; then
    git -C "$MOBY_CACHE" fetch --depth 1 origin "$MOBY_COMMIT"
  fi
  git -C "$MOBY_CACHE" archive "$MOBY_COMMIT" | tar -x -C "$SRC"
fi
(cd "$SRC" && patch -p1 < "$PATCHES/moby.patch")

# 3. Build static arm64 dockerd with fixed version metadata.
(
  cd "$SRC"
  PATH="$GOROOT/bin:$PATH" GOROOT="$GOROOT" GOTOOLCHAIN=local \
    CGO_ENABLED=0 GOOS=linux GOARCH=arm64 "$GO_BIN" build \
    -trimpath -buildvcs=false \
    -tags 'grpcnotrace netgo osusergo static_build nri_no_wasm' \
    -ldflags "-s -w -X github.com/moby/moby/v2/dockerversion.Version=${DOCKER_VERSION} -X github.com/moby/moby/v2/dockerversion.GitCommit=${MOBY_COMMIT:0:7} -X github.com/moby/moby/v2/dockerversion.BuildTime=${BUILD_TIME}" \
    -o "$BUILD/bin/dockerd" ./cmd/dockerd
)

# 4. Stage stock Docker 29.10.2 binaries and apply the containerd/shim path patch.
rm -rf "$BUILD/stock-docker"
mkdir -p "$BUILD/stock-docker"
tar -xzf "$DOCKER_TGZ" -C "$BUILD/stock-docker"
STOCK="$BUILD/stock-docker/docker"
install -m 0755 "$STOCK/docker" "$BUILD/bin/docker"
install -m 0755 "$STOCK/runc" "$BUILD/bin/runc"
install -m 0755 "$STOCK/docker-proxy" "$BUILD/bin/docker-proxy"
install -m 0755 "$STOCK/docker-init" "$BUILD/bin/docker-init"
install -m 0755 "$COMPOSE_BIN" "$BUILD/bin/docker-compose"

patch_containerd_path() {
  python3 - "$1" "$2" <<'PY'
import sys
src, dst = sys.argv[1], sys.argv[2]
data = open(src, "rb").read()
needle = b"/run/containerd"
replacement = b"/data/local/tmp"
assert len(needle) == len(replacement) == 15
count = data.count(needle)
if count == 0:
    raise SystemExit(f"error: {needle!r} not found in {src}")
with open(dst, "wb") as f:
    f.write(data.replace(needle, replacement))
print(f"patched {count} occurrence(s) of /run/containerd in {dst}")
PY
  chmod 0755 "$2"
}
patch_containerd_path "$STOCK/containerd" "$BUILD/bin/containerd"
patch_containerd_path "$STOCK/containerd-shim-runc-v2" "$BUILD/bin/containerd-shim-runc-v2"

# 5. Build rootd and gzip every Docker binary into the APK assets.
GO_BIN="$GO_BIN" VERSION="$ROOTD_VERSION" OUT="$BUILD/bin/rootd" \
  "$ROOT/scripts/build-rootd.sh"
install -m 0755 "$BUILD/bin/rootd" "$DOCKER_ASSETS/rootd"

# Android's resource merger transparently decompresses assets whose file name
# ends in .gz and strips the suffix. Store gzip payloads with a .bin suffix so
# they stay compact in the APK and byte-identical to the checksums below;
# RuntimeInstaller writes them to the app files dir as <name>.gz for rootd.
for name in dockerd containerd containerd-shim-runc-v2 runc docker docker-compose docker-proxy docker-init; do
  gzip -9 -n -c "$BUILD/bin/$name" > "$ASSETS/$name.bin.tmp"
  mv "$ASSETS/$name.bin.tmp" "$ASSETS/$name.bin"
  chmod 0644 "$ASSETS/$name.bin"
done

# 6. xterm.js offline terminal assets.
rm -rf "$BUILD/xterm"
mkdir -p "$BUILD/xterm/xterm" "$BUILD/xterm/fit"
tar -xzf "$XTERM_TGZ" -C "$BUILD/xterm/xterm" --strip-components=1
tar -xzf "$FIT_TGZ" -C "$BUILD/xterm/fit" --strip-components=1
install -m 0644 "$BUILD/xterm/xterm/lib/xterm.js" "$XTERM/xterm.js"
install -m 0644 "$BUILD/xterm/xterm/css/xterm.css" "$XTERM/xterm.css"
install -m 0644 "$BUILD/xterm/fit/lib/addon-fit.js" "$XTERM/addon-fit.js"
install -m 0644 "$BUILD/xterm/xterm/LICENSE" "$XTERM/LICENSE"
install -m 0644 "$BUILD/xterm/fit/LICENSE" "$XTERM/LICENSE.addon-fit"

# 7. Licenses, notices and checksums.
install -m 0644 "$SRC/LICENSE" "$DOCKER_ASSETS/licenses/Apache-2.0.txt"
install -m 0644 "$TINI_LICENSE" "$DOCKER_ASSETS/licenses/MIT-docker-init.txt"

sha_of() { sha256sum "$1" | awk '{print $1}'; }
H_DOCKERD="$(sha_of "$BUILD/bin/dockerd")"
H_CONTAINERD="$(sha_of "$BUILD/bin/containerd")"
H_SHIM="$(sha_of "$BUILD/bin/containerd-shim-runc-v2")"
H_DOCKER="$(sha_of "$BUILD/bin/docker")"
H_COMPOSE="$(sha_of "$BUILD/bin/docker-compose")"
H_PROXY="$(sha_of "$BUILD/bin/docker-proxy")"
H_RUNC="$(sha_of "$BUILD/bin/runc")"
H_INIT="$(sha_of "$BUILD/bin/docker-init")"

cat > "$DOCKER_ASSETS/THIRD_PARTY_NOTICES.md" <<EOF
# Bundled Docker runtime notices

DockerDroid AI runs real Docker natively on ARM64 (\`linux/arm64\`) through the
privileged \`rootd\` helper. No CPU emulator, QEMU or binary translation layer is
included. \`rootd\` is this project's helper (built from \`rootd/\`); every other
executable below comes from an upstream release and is shipped gzip-compressed
in the APK, then extracted to \`/data/local/tmp/dockerdroid/bin\` at runtime.

| Component | Version | Source | License |
| --- | --- | --- | --- |
| \`dockerd\` | ${DOCKER_VERSION} (Moby v2) | https://github.com/moby/moby (source build from commit \`${MOBY_COMMIT}\` + patches) | Apache-2.0 |
| \`docker\` CLI, \`docker-proxy\` | ${DOCKER_VERSION} | ${DOCKER_URL} | Apache-2.0 |
| \`containerd\`, \`containerd-shim-runc-v2\` | 2.4.3 | ${DOCKER_URL} (path-patched) | Apache-2.0 |
| \`runc\` | 1.5.3 | ${DOCKER_URL} | Apache-2.0 |
| \`docker-init\` | 0.19.0 (tini) | ${DOCKER_URL} | MIT |
| \`docker-compose\` | ${COMPOSE_VERSION} | https://github.com/docker/compose/releases/tag/${COMPOSE_VERSION} (\`docker-compose-linux-aarch64\`) | Apache-2.0 |
| \`@xterm/xterm\`, \`@xterm/addon-fit\` | ${XTERM_VERSION} / ${FIT_VERSION} | https://github.com/xtermjs/xterm.js | MIT |

## Source inputs

- Docker static bundle: \`${DOCKER_URL}\`
  sha256 \`${DOCKER_TGZ_SHA256}\`
  (contains \`docker\`, \`dockerd\`, \`containerd\`, \`containerd-shim-runc-v2\`, \`ctr\`,
  \`runc\`, \`docker-proxy\`, \`docker-init\`).
- Docker Compose release binary \`docker-compose-linux-aarch64\` ${COMPOSE_VERSION},
  sha256 \`${COMPOSE_SHA256}\`.
- Moby source commit \`${MOBY_COMMIT}\` with the patches in
  \`scripts/patches/moby.patch\` (Android namespace/resolv.conf/plugin-root
  adjustments) and \`scripts/patches/go-stdlib-resolv-conf.patch\` (patched Go
  ${GO_VERSION} standard library resolver reading \`/data/resolv.cfg\`, since
  Android has no \`/etc/resolv.conf\`).
- \`@xterm/xterm\` ${XTERM_VERSION} and \`@xterm/addon-fit\` ${FIT_VERSION} npm
  tarballs; license texts are in \`../xterm/LICENSE\` and
  \`../xterm/LICENSE.addon-fit\`.

## Patches applied to upstream binaries

- \`dockerd\` was rebuilt from the Moby source commit above with Go ${GO_VERSION},
  \`CGO_ENABLED=0 GOOS=linux GOARCH=arm64\`, static tags \`grpcnotrace netgo
  osusergo static_build nri_no_wasm\`, and the two source patches. The Moby
  patch:
  - removes the default \`/dev/mqueue\` mount (kernel has no mqueue support);
  - omits the PID namespace by default and IPC namespace for all non-host IPC
    modes (kernel has \`CONFIG_PID_NS\`/\`CONFIG_IPC_NS\` disabled);
  - honors \`DOCKERDROID_PLUGIN_ROOT\` and \`DOCKERDROID_RESOLV_CONF\`;
  - uses \`cfg.GetResolvConf()\` for host/user-defined network containers.
  The Go standard library patch changes \`net/dnsclient_unix.go\` to read
  \`/data/resolv.cfg\` instead of \`/etc/resolv.conf\`.
- \`containerd\` and \`containerd-shim-runc-v2\` are the stock 2.4.3 binaries from
  the Docker static bundle with every literal \`/run/containerd\` byte sequence
  replaced in-place by \`/data/local/tmp\` (same length, 15 bytes), because
  Android has no writable \`/run\`; \`rootd\` keeps active containerd state under
  \`/data/local/tmp/dockerdroid/exec/containerd\`.
- \`docker\`, \`docker-proxy\`, \`runc\`, \`docker-init\` and \`docker-compose\` are
  unmodified upstream ARM64 binaries. \`docker\` is bind-mounted to
  \`/usr/local/bin/docker\`, \`docker-compose\` to
  \`/usr/local/libexec/docker/cli-plugins/docker-compose\`, and the Docker Unix
  socket to \`/var/run/docker.sock\` inside containers created by \`rootd\`.

Uncompressed binary sha256 values (after extraction to
\`/data/local/tmp/dockerdroid/bin\`):

| Binary | sha256 |
| --- | --- |
| \`dockerd\` | \`${H_DOCKERD}\` |
| \`containerd\` | \`${H_CONTAINERD}\` |
| \`containerd-shim-runc-v2\` | \`${H_SHIM}\` |
| \`docker\` | \`${H_DOCKER}\` |
| \`docker-compose\` | \`${H_COMPOSE}\` |
| \`docker-proxy\` | \`${H_PROXY}\` |
| \`runc\` | \`${H_RUNC}\` |
| \`docker-init\` | \`${H_INIT}\` |

License texts for the bundled runtime are under \`licenses/\`. The exact sha256
of every file shipped under \`assets/docker\` is in \`checksums.sha256\`. No Linux
kernel image or kernel module is bundled; kernel rebuilds are intentionally
avoided so LineageOS OTA updates keep working.
EOF
chmod 0644 "$DOCKER_ASSETS/THIRD_PARTY_NOTICES.md"

(
  cd "$DOCKER_ASSETS"
  find . -type f ! -name checksums.sha256 -print0 | LC_ALL=C sort -z | xargs -0 sha256sum
) > "$DOCKER_ASSETS/checksums.sha256"
chmod 0644 "$DOCKER_ASSETS/checksums.sha256"

echo "Docker runtime assets written to $DOCKER_ASSETS and $XTERM"
