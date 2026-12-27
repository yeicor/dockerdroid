#!/usr/bin/env bash
# Downloads and verifies the offline runtime assets bundled in the APK:
#   - Termux PRoot + loader + loader32 (GPL-2.0)
#   - libtalloc (GPL-3.0, talloc library)
#   - libandroid-shmem (BSD-3-Clause)
#   - @xterm/xterm + @xterm/addon-fit (MIT)
#
# Only native aarch64/arm64 artifacts are used. No CPU emulator is ever
# downloaded or bundled: the engine executes linux/arm64 containers natively.
set -euo pipefail

if ! command -v patchelf >/dev/null 2>&1; then
  echo "error: patchelf is required to rewrite ELF RUNPATH entries to \$ORIGIN" >&2
  exit 1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CACHE="${ASSET_CACHE:-$ROOT/.cache/assets}"
TMP="$CACHE/extract"
RUNTIME="$ROOT/app/src/main/assets/runtime"
XTERM="$ROOT/app/src/main/assets/xterm"
mkdir -p "$CACHE" "$RUNTIME/bin" "$RUNTIME/libexec/proot" "$RUNTIME/lib" "$RUNTIME/licenses" "$XTERM"

TERMUX_BASE="https://packages.termux.dev/apt/termux-main/pool/main"
PROOT_DEB="proot_5.1.107.106_aarch64.deb"
TALLOC_DEB="libtalloc_2.6.0_aarch64.deb"
SHMEM_DEB="libandroid-shmem_0.7_aarch64.deb"
XTERM_TGZ="xterm-5.5.0.tgz"
FIT_TGZ="addon-fit-0.10.0.tgz"

fetch() {
  local url="$1" dest="$2" sum="$3"
  if [[ ! -f "$dest" ]]; then
    echo "fetch $url"
    curl -fsSL --retry 3 --max-time 120 -o "$dest.tmp" "$url"
    mv "$dest.tmp" "$dest"
  fi
  echo "$sum  $dest" | sha256sum -c -
}

fetch "$TERMUX_BASE/p/proot/$PROOT_DEB" "$CACHE/$PROOT_DEB" \
  0ac16044ed235e085e9f18ad834ae96220ef46d60a81449b60a65aa18de7c5fa
fetch "$TERMUX_BASE/libt/libtalloc/$TALLOC_DEB" "$CACHE/$TALLOC_DEB" \
  9e1a28ccd53d96cf3f45ee51275f006f642cada4ee551dc38a1a96d4978d753d
fetch "$TERMUX_BASE/liba/libandroid-shmem/$SHMEM_DEB" "$CACHE/$SHMEM_DEB" \
  0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6
fetch "https://registry.npmjs.org/@xterm/xterm/-/xterm-5.5.0.tgz" "$CACHE/$XTERM_TGZ" \
  bd954fa721872170188cc5d7e83e88db3c83c9a18a4e8d24c2783d26491f59d2
fetch "https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-0.10.0.tgz" "$CACHE/$FIT_TGZ" \
  917ac44972453d5eed52edc1e50260c76398ce48cf2290c2e60671102bba0b33

extract_deb() {
  local deb="$1" name
  name="$(basename "$deb" .deb)"
  rm -rf "$TMP/$name" && mkdir -p "$TMP/$name"
  (cd "$TMP/$name" && ar x "$deb" && tar -xJf data.tar.xz)
  echo "$TMP/$name"
}

P="$(extract_deb "$CACHE/$PROOT_DEB")/data/data/com.termux/files/usr"
T="$(extract_deb "$CACHE/$TALLOC_DEB")/data/data/com.termux/files/usr"
S="$(extract_deb "$CACHE/$SHMEM_DEB")/data/data/com.termux/files/usr"

copy() {
  local src="$1" dst="$2"
  install -D -m 0755 "$src" "$dst"
}

copy "$P/bin/proot" "$RUNTIME/bin/proot"
copy "$P/libexec/proot/loader" "$RUNTIME/libexec/proot/loader"
copy "$P/libexec/proot/loader32" "$RUNTIME/libexec/proot/loader32"
copy "$T/lib/libtalloc.so.2.6.0" "$RUNTIME/lib/libtalloc.so.2.6.0"
# Android assets do not preserve symlinks, so ship real copies for the SONAME
# symlinks too.
copy "$T/lib/libtalloc.so.2.6.0" "$RUNTIME/lib/libtalloc.so.2"
copy "$T/lib/libtalloc.so.2.6.0" "$RUNTIME/lib/libtalloc.so"
copy "$S/lib/libandroid-shmem.so" "$RUNTIME/lib/libandroid-shmem.so"

# The Termux packages have DT_RUNPATH=/data/data/com.termux/files/usr/lib,
# which does not exist inside this app's private files directory. Rewrite the
# search paths relative to the binary so the Android linker resolves them
# from whichever directory RuntimeInstaller extracts them to (including
# secondary users/work profiles). LD_LIBRARY_PATH is set too as a fallback.
patchelf --set-rpath '$ORIGIN/../lib' "$RUNTIME/bin/proot"
for lib in libtalloc.so libtalloc.so.2 libtalloc.so.2.6.0 libandroid-shmem.so; do
  patchelf --set-rpath '$ORIGIN' "$RUNTIME/lib/$lib"
done

# License texts shipped with the Termux packages (symlinked in the .debs to
# the shared Termux license directory).
curl -fsSL --retry 3 --max-time 60 -o "$RUNTIME/licenses/GPL-2.0.txt" \
  https://raw.githubusercontent.com/spdx/license-list-data/main/text/GPL-2.0-only.txt
curl -fsSL --retry 3 --max-time 60 -o "$RUNTIME/licenses/GPL-3.0.txt" \
  https://raw.githubusercontent.com/spdx/license-list-data/main/text/GPL-3.0-only.txt
cp "$S/share/doc/libandroid-shmem/copyright" "$RUNTIME/licenses/libandroid-shmem.BSD-3-Clause.txt"

# xterm.js offline web terminal assets.
rm -rf "$TMP/xterm" && mkdir -p "$TMP/xterm/xterm" "$TMP/xterm/fit"
tar -xzf "$CACHE/$XTERM_TGZ" -C "$TMP/xterm/xterm" --strip-components=1
tar -xzf "$CACHE/$FIT_TGZ" -C "$TMP/xterm/fit" --strip-components=1
cp "$TMP/xterm/xterm/lib/xterm.js" "$XTERM/xterm.js"
cp "$TMP/xterm/xterm/css/xterm.css" "$XTERM/xterm.css"
cp "$TMP/xterm/fit/lib/addon-fit.js" "$XTERM/addon-fit.js"
cp "$TMP/xterm/xterm/LICENSE" "$XTERM/LICENSE"
cp "$TMP/xterm/fit/LICENSE" "$XTERM/LICENSE.addon-fit"

(
  cd "$RUNTIME"
  find bin libexec lib -type f -print0 | sort -z | xargs -0 sha256sum
) > "$RUNTIME/checksums.sha256"

cat > "$RUNTIME/THIRD_PARTY_NOTICES.md" <<'EOF'
# Bundled runtime notices

This APK runs container userspace natively on ARM64 (`linux/arm64`) using
PRoot. No CPU emulation or binary translation layer is included.

| Component | Version | Source | License |
| --- | --- | --- | --- |
| Termux PRoot (`bin/proot`, `libexec/proot/loader`, `loader32`) | 5.1.107.106 | https://github.com/termux/proot | GPL-2.0 |
| termux libtalloc (`lib/libtalloc.so.2.6.0`) | 2.6.0 | https://talloc.samba.org/ | GPL-3.0 (Termux package) |
| termux libandroid-shmem (`lib/libandroid-shmem.so`) | 0.7 | https://github.com/termux/libandroid-shmem | BSD-3-Clause |
| @xterm/xterm (`xterm.js`, `xterm.css`) | 5.5.0 | https://github.com/xtermjs/xterm.js | MIT |
| @xterm/addon-fit (`addon-fit.js`) | 0.10.0 | https://github.com/xtermjs/xterm.js | MIT |

Binaries were extracted from the Termux `aarch64` packages:

- https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.106_aarch64.deb
- https://packages.termux.dev/apt/termux-main/pool/main/libt/libtalloc/libtalloc_2.6.0_aarch64.deb
- https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb

License texts are under `licenses/` and `../xterm/LICENSE*`. The exact
sha256 of each bundled file is listed in `checksums.sha256`.

The ELF `DT_RUNPATH` entries of `bin/proot` and the bundled shared libraries
were rewritten from the Termux prefix to `$ORIGIN`-relative paths so the
Android linker resolves them from the app's private runtime directory; the
binaries are otherwise unmodified from the Termux packages above.
EOF

echo "runtime assets written to app/src/main/assets/{runtime,xterm}"
