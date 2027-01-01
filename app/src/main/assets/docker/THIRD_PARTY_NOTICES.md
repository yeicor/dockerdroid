# Bundled Docker runtime notices

DockerDroid runs real Docker natively on ARM64 (`linux/arm64`) through the
privileged `rootd` helper. No CPU emulator, QEMU or binary translation layer is
included. `rootd` is this project's helper (built from `rootd/`); every other
executable below comes from an upstream release and is shipped gzip-compressed
in the APK, then extracted to the app-private runtime `bin/` directory at runtime.

| Component | Version | Source | License |
| --- | --- | --- | --- |
| `dockerd` | 29.10.2 (Moby v2) | https://github.com/moby/moby (source build from commit `21e3f5ed3f80b7a60086050a725a130227d4bffc` + patches) | Apache-2.0 |
| `docker` CLI, `docker-proxy` | 29.10.2 | https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz | Apache-2.0 |
| `containerd`, `containerd-shim-runc-v2` | 2.4.4 | https://github.com/containerd/containerd/releases/download/v2.4.4/containerd-static-2.4.4-linux-arm64.tar.gz (path-patched) | Apache-2.0 |
| `runc` | 1.6.1 | https://github.com/opencontainers/runc (source build from commit `37b7bd4ed6b544b5fe01ef2787252aff23531f21` without libpathrs) | Apache-2.0 |
| `docker-init` | 0.19.0 (tini) | https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz | MIT |
| `docker-compose` | v5.8.1 | https://github.com/docker/compose/releases/tag/v5.8.1 (`docker-compose-linux-aarch64`) | Apache-2.0 |
| `docker-buildx` | v0.39.1 | https://github.com/docker/buildx/releases/tag/v0.39.1 (`buildx-v0.39.1.linux-arm64`) | Apache-2.0 |
| `libseccomp` (static, inside `runc`) | 2.6.2 | https://github.com/seccomp/libseccomp/releases/download/v2.6.2/libseccomp-2.6.2.tar.gz | LGPL-2.1 |
| `@xterm/xterm`, `@xterm/addon-fit` | 6.0.0 / 0.11.0 | https://github.com/xtermjs/xterm.js | MIT |

## Source inputs

- Docker static bundle: `https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz`
  sha256 `99b00c61e432feedd1c723fb95c9d8b639e7d46948d527346764f467611d205f`
  (used for `docker`, `docker-proxy` and `docker-init`; its older bundled
  containerd/runc binaries are replaced by the newer releases below).
- containerd 2.4.4 static release
  `containerd-static-2.4.4-linux-arm64.tar.gz`,
  sha256 `be896bc722befedcc2bf825680611aebc9ba4624830652965cc391b4b3fb2f9e`.
- runc v1.6.1 source at commit `37b7bd4ed6b544b5fe01ef2787252aff23531f21`,
  tarball `https://github.com/opencontainers/runc/archive/37b7bd4ed6b544b5fe01ef2787252aff23531f21.tar.gz`, sha256 `e32450e5febc261915d0de47fe67a4d386df82f45ab4209d713b07482517be20`.
- libseccomp 2.6.2 source
  `https://github.com/seccomp/libseccomp/releases/download/v2.6.2/libseccomp-2.6.2.tar.gz`, sha256 `6b845d352c6d7887d8d134c43d86850d40f5dcee11ad1675c18197ae4d869d42`,
  cross-built as a static arm64 library for runc.
- Docker Compose release binary `docker-compose-linux-aarch64` v5.8.1,
  sha256 `e169103deb35aa6633a78eca0a2a0658275d573dd689a33c839c71badfa00cce`.
- Docker Buildx release binary `buildx-v0.39.1.linux-arm64`,
  sha256 `05c88e0f9152825e609a1cdb391faf14d5f94d23d071eaecb87bae69d98da8b8`.
- Moby source commit `21e3f5ed3f80b7a60086050a725a130227d4bffc` with the patches in
  `scripts/patches/moby.patch` (Android namespace/resolv.conf/plugin-root
  adjustments) and `scripts/patches/go-stdlib-resolv-conf.patch` (patched Go
  1.27.5 standard library resolver reading `/data/resolv.cfg`, since
  Android has no `/etc/resolv.conf`).
- `@xterm/xterm` 6.0.0 and `@xterm/addon-fit` 0.11.0 npm
  tarballs; license texts are in `../xterm/LICENSE` and
  `../xterm/LICENSE.addon-fit`.

## Patches applied to upstream binaries

- `dockerd` was rebuilt from the Moby source commit above with Go 1.27.5,
  `CGO_ENABLED=0 GOOS=linux GOARCH=arm64`, static tags `grpcnotrace netgo
  osusergo static_build nri_no_wasm`, and the two source patches. The Moby
  patch:
  - removes the default `/dev/mqueue` mount (kernel has no mqueue support);
  - omits the PID namespace by default and IPC namespace for all non-host IPC
    modes (kernel has `CONFIG_PID_NS`/`CONFIG_IPC_NS` disabled);
  - honors `DOCKERDROID_PLUGIN_ROOT` and `DOCKERDROID_RESOLV_CONF`;
  - uses `cfg.GetResolvConf()` for host/user-defined network containers;
  - falls back to `DOCKERDROID_OS_NAME`/`DOCKERDROID_OS_VERSION`
    when `/etc/os-release` and `/usr/lib/os-release` are absent, avoiding
    repeated missing-os-release warnings from every `/info` call.
  The Go standard library patch changes `net/dnsclient_unix.go` to read
  `/data/resolv.cfg` instead of `/etc/resolv.conf`.
- `containerd` and `containerd-shim-runc-v2` are the upstream 2.4.4
  static ARM64 binaries with every literal `/run/containerd` byte sequence
  replaced in-place by `/data/local/tmp` (same length, 15 bytes), because
  Android has no writable `/run`; `rootd` keeps active containerd state under
  `/data/local/tmp/dockerdroid/exec/containerd`.
- `runc` is rebuilt from the pinned source commit with Go 1.27.5 for
  `linux/arm64`, `CGO_ENABLED=1`, static PIE, the `seccomp` build tag
  (statically linked libseccomp 2.6.2) and **without**
  libpathrs (`RUNC_BUILDTAGS=-libpathrs`), because the upstream static
  release's libpathrs crashes with SIGSEGV on Android's 4.19 kernel.
- `docker`, `docker-proxy`, `docker-init`, `docker-compose` and
  `docker-buildx` are unmodified upstream ARM64 binaries. `docker` is
  bind-mounted to `/usr/local/bin/docker`, `docker-compose` and
  `docker-buildx` to `/usr/local/libexec/docker/cli-plugins/`, and the
  Docker Unix socket to `/var/run/docker.sock` inside containers created by
  `rootd`.

Uncompressed binary sha256 values (after extraction to
`/data/local/tmp/dockerdroid/bin`):

| Binary | sha256 |
| --- | --- |
| `dockerd` | `89c16943007e0425398274c0c9013cea2477c24de6fde761af348ed4c5280766` |
| `containerd` | `0f708dcd2d27c12af5f70c9ce599216e00f728b4cf9529259508be174163d0da` |
| `containerd-shim-runc-v2` | `98660a3e5deab267e8b0ee876c9972e94a9aff9821748ed47c3a49cbf281cd29` |
| `docker` | `e7cd77e9ab8d2d0c02251799b48c5e6c2bfd0fd2c8e44c762e96dd265b91e43c` |
| `docker-compose` | `e169103deb35aa6633a78eca0a2a0658275d573dd689a33c839c71badfa00cce` |
| `docker-buildx` | `05c88e0f9152825e609a1cdb391faf14d5f94d23d071eaecb87bae69d98da8b8` |
| `docker-proxy` | `6d15126e598e32f6a2e123f1702346c237b221677fb7da0ba31a6ef588708ce8` |
| `runc` | `2044aecf403efa089b42f1b917de2051bc34c3d98856b60ebbed04df764ec67b` |
| `docker-init` | `bbe9f3affc87360e9f2514a891f8729e917972efd00e35d47dd40ad6e1693b5e` |

License texts for the bundled runtime are under `licenses/`. The exact sha256
of every file shipped under `assets/docker` is in `checksums.sha256`. No Linux
kernel image or kernel module is bundled; kernel rebuilds are intentionally
avoided so LineageOS OTA updates keep working.
