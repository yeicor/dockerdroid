# Bundled Docker runtime notices

DockerDroid AI runs real Docker natively on ARM64 (`linux/arm64`) through the
privileged `rootd` helper. No CPU emulator, QEMU or binary translation layer is
included. `rootd` is this project's helper (built from `rootd/`); every other
executable below comes from an upstream release and is shipped gzip-compressed
in the APK, then extracted to `/data/local/tmp/dockerdroid/bin` at runtime.

| Component | Version | Source | License |
| --- | --- | --- | --- |
| `dockerd` | 29.10.2 (Moby v2) | https://github.com/moby/moby (source build from commit `21e3f5ed3f80b7a60086050a725a130227d4bffc` + patches) | Apache-2.0 |
| `docker` CLI, `docker-proxy` | 29.10.2 | https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz | Apache-2.0 |
| `containerd`, `containerd-shim-runc-v2` | 2.4.3 | https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz (path-patched) | Apache-2.0 |
| `runc` | 1.5.3 | https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz | Apache-2.0 |
| `docker-init` | 0.19.0 (tini) | https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz | MIT |
| `docker-compose` | v5.8.1 | https://github.com/docker/compose/releases/tag/v5.8.1 (`docker-compose-linux-aarch64`) | Apache-2.0 |
| `@xterm/xterm`, `@xterm/addon-fit` | 5.5.0 / 0.10.0 | https://github.com/xtermjs/xterm.js | MIT |

## Source inputs

- Docker static bundle: `https://download.docker.com/linux/static/stable/aarch64/docker-29.10.2.tgz`
  sha256 `99b00c61e432feedd1c723fb95c9d8b639e7d46948d527346764f467611d205f`
  (contains `docker`, `dockerd`, `containerd`, `containerd-shim-runc-v2`, `ctr`,
  `runc`, `docker-proxy`, `docker-init`).
- Docker Compose release binary `docker-compose-linux-aarch64` v5.8.1,
  sha256 `e169103deb35aa6633a78eca0a2a0658275d573dd689a33c839c71badfa00cce`.
- Moby source commit `21e3f5ed3f80b7a60086050a725a130227d4bffc` with the patches in
  `scripts/patches/moby.patch` (Android namespace/resolv.conf/plugin-root
  adjustments) and `scripts/patches/go-stdlib-resolv-conf.patch` (patched Go
  1.27.5 standard library resolver reading `/data/resolv.cfg`, since
  Android has no `/etc/resolv.conf`).
- `@xterm/xterm` 5.5.0 and `@xterm/addon-fit` 0.10.0 npm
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
  - uses `cfg.GetResolvConf()` for host/user-defined network containers.
  The Go standard library patch changes `net/dnsclient_unix.go` to read
  `/data/resolv.cfg` instead of `/etc/resolv.conf`.
- `containerd` and `containerd-shim-runc-v2` are the stock 2.4.3 binaries from
  the Docker static bundle with every literal `/run/containerd` byte sequence
  replaced in-place by `/data/local/tmp` (same length, 15 bytes), because
  Android has no writable `/run`; `rootd` keeps active containerd state under
  `/data/local/tmp/dockerdroid/exec/containerd`.
- `docker`, `docker-proxy`, `runc`, `docker-init` and `docker-compose` are
  unmodified upstream ARM64 binaries. `docker` is bind-mounted to
  `/usr/local/bin/docker`, `docker-compose` to
  `/usr/local/libexec/docker/cli-plugins/docker-compose`, and the Docker Unix
  socket to `/var/run/docker.sock` inside containers created by `rootd`.

Uncompressed binary sha256 values (after extraction to
`/data/local/tmp/dockerdroid/bin`):

| Binary | sha256 |
| --- | --- |
| `dockerd` | `08673dc2fbff3de6d32611bfb39dcc2242b5a3f4d9a1f7beb3ebaf01b09732f2` |
| `containerd` | `92428c17604901e7e2708abe092e37a8f49791b4c707ce9e71832e72ec2eb5ec` |
| `containerd-shim-runc-v2` | `5b8f8f4ea136d051457366032f9f2e3198e9c68c0e34e379df2c415a216df860` |
| `docker` | `e7cd77e9ab8d2d0c02251799b48c5e6c2bfd0fd2c8e44c762e96dd265b91e43c` |
| `docker-compose` | `e169103deb35aa6633a78eca0a2a0658275d573dd689a33c839c71badfa00cce` |
| `docker-proxy` | `6d15126e598e32f6a2e123f1702346c237b221677fb7da0ba31a6ef588708ce8` |
| `runc` | `56681ff948a9e1d53036c9fc8006b4ac35b7720e5efe5c3e409ad04186dcdb65` |
| `docker-init` | `bbe9f3affc87360e9f2514a891f8729e917972efd00e35d47dd40ad6e1693b5e` |

License texts for the bundled runtime are under `licenses/`. The exact sha256
of every file shipped under `assets/docker` is in `checksums.sha256`. No Linux
kernel image or kernel module is bundled; kernel rebuilds are intentionally
avoided so LineageOS OTA updates keep working.
