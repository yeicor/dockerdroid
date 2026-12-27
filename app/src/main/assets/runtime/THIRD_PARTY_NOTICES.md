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
