# DockerDroid AI

DockerDroid AI is a sideloaded Android app for the rooted **ARM64 Android device on LineageOS** that runs the **real Docker Engine** natively on ARM64, plus a managed **OpenCode** container and terminal UI. There is no QEMU, no CPU emulation, no binary translation and no kernel recompile.

The app launches a small privileged helper (`rootd`) through `su`. `rootd` stages the bundled Docker binaries, starts a source-patched Moby `dockerd` with stock `containerd`, `containerd-shim-runc-v2`, `runc`, `docker-proxy` and `docker-init`, configures Android networking, and exposes the real Docker Engine API on a root-only Unix socket plus a token-protected loopback API for the Android app.

> Verified on a physical rooted ARM64 Android device running LineageOS 24 (Android 17) / arm64 with APatch/KernelPatch root: app-launched engine startup, diagnostics, image pull/arm64 enforcement, container lifecycle, non-TTY and TTY exec WebSocket sessions, logs, published ports, bridge DNS/internet, image builds, host Compose, nested Docker and Compose inside containers, and the OpenCode 2.6.7 container all pass. See [Verification status](#verification-status).

## What it does

- Runs **real Docker Engine 29.10.2** (source-patched Moby `dockerd`), containerd 2.4.4, runc 1.6.1, Docker CLI 29.10.2, Docker Compose v5.8.1, docker-proxy and docker-init natively on `linux/arm64`. Only native ARM64 images are accepted; non-arm64 manifests are rejected (no emulation).
- Provides the real Docker Engine API over `/data/local/tmp/dockerdroid/docker.sock`, so standard Docker tools including nested `docker` and `docker compose` work normally.
- Automatically injects the real Docker CLI at `/usr/local/bin/docker`, the Compose plugin at `/usr/local/libexec/docker/cli-plugins/docker-compose`, the host socket at `/var/run/docker.sock`, and `DOCKER_HOST=unix:///var/run/docker.sock` into containers created through the app API.
- Provisions a managed long-lived OpenCode container (`ghcr.io/anomalyco/opencode:2.6.7` by default; the GHCR `latest` tag is stale at 1.19.6) with the host workspace mounted at the **same absolute path**, a persistent named volume `opencode-root` at `/root`, and an OpenCode TUI attached over a WebSocket PTY rendered with vendored xterm.js 6.0.0.
- Ships a dark Material 3 Compose UI with **Dashboard**, **Images**, **Containers**, **Agent**, **Terminal** and **Settings**, backed by a foreground service that keeps `rootd` and `dockerd` alive.

## How real Docker runs on this kernel

The stock LineageOS ARM64 kernel enables cgroup v2, overlayfs, FUSE, seccomp, bridge/veth/netfilter, and mount/UTS/net/cgroup namespaces, but it lacks `CONFIG_PID_NS`, `CONFIG_IPC_NS`, `CONFIG_SYSVIPC`, `CONFIG_POSIX_MQUEUE` and user namespaces. Instead of rebuilding the kernel (which would break weekly OTA updates), DockerDroid uses targeted patches and Android-specific plumbing:

- **Namespaces.** `scripts/patches/moby.patch` makes `dockerd` omit the PID namespace by default, omit the IPC namespace for non-host modes, and drop the default `/dev/mqueue` mount. Containers still get mount, UTS, network and cgroup namespaces, dropped capabilities and the normal OCI runtime, but they share the host PID and IPC context.
- **Root user namespace.** Containers run as root in the host user namespace; there is no user-namespace isolation. The Docker daemon itself runs as root. Treat containers as trusted workloads, not as a hostile-code sandbox.
- **Seccomp.** `dockerd` runs with `--seccomp-profile=unconfined`. With APatch/KernelPatch, `su` clears the seccomp mode of app-spawned root processes but leaves the app's filter chain attached; applying any OCI seccomp profile (even allow-all) re-activates that stale filter and crashes `runc` init with `SIGSYS` on `setgroups`. Leaving containers unconfined avoids this. This is another reason containers are not a security boundary.
- **Networking.** Android's `iptables` lacks the `addrtype` match, so `dockerd` runs with `--iptables=false --ip6tables=false --ip-forward=true --ip-masq=true --userland-proxy=true`. `rootd` adds the minimal `MASQUERADE`, `FORWARD` and `PREROUTING` rules plus Android policy routing (`ip rule` preferences `8900`/`9000` and a watchdog for the upstream table). Published ports use Docker's userland `docker-proxy`, and bridge connectivity/DNS works normally.
- **Android paths.** The containerd binaries are byte-patched from `/run/containerd` to `/data/local/tmp`; Go's resolver and the patched `dockerd` read DNS from `/data/resolv.cfg` instead of `/etc/resolv.conf`; `DOCKERDROID_PLUGIN_ROOT` and `DOCKERDROID_RESOLV_CONF` are honored. The app's `rootd` re-execs into PID 1's mount namespace with `nsenter -t 1 -m` when launched from the Android app, so containers see normal host mounts.
- **Root managers.** `rootd` is launched with `su -c ...`. Magisk and KernelSU show a superuser prompt; **APatch does not show an interactive `su` prompt** and requires the app to be allowlisted in APatch's Superuser package list (enable **DockerDroid AI** in the APatch manager, or add its UID to `/data/adb/ap/package_config`) before starting the engine. Magisk, KernelSU and APatch/KernelPatch `su` all work with the same launch path.
- **Android phantom-process killer.** Android's ActivityManager scans each app's cgroup and kills extra child processes (default limit 32) along with the app. `rootd` explicitly moves itself from `/apps/uid_*/pid_*` into the root cgroup at startup, so `rootd`, `dockerd`, `containerd`, shims and containers stay outside the app's cgroup and are not counted or killed by this limit.

See [docs/docker-feasibility.md](docs/docker-feasibility.md) for the kernel analysis and patch rationale, and [docs/architecture.md](docs/architecture.md) for internals.

## Quick start (build from source)

Prerequisites on the Linux build host:

- `bash`, `curl`, `tar`, `gzip`, `sha256sum`, `python3`, `patch`, `git`, `file`.
- Go 1.27.5 is fetched and patched automatically by `scripts/build-docker-assets.sh`; `scripts/build-rootd.sh` uses local Go or the cached toolchain.
- An `aarch64-linux-gnu` GCC cross compiler with static libseccomp for arm64 to rebuild `runc` 1.6.1 from the pinned source (the upstream static `runc.arm64` release segfaults on Android's 4.19 kernel with libpathrs; the script builds it with `RUNC_BUILDTAGS=-libpathrs` and accepts `CROSS_CC`, `CGO_CFLAGS`, `CGO_LDFLAGS` or a prebuilt `RUNC_BIN` override).
- JDK 17+ and an Android SDK with platform `android-37.1` and build-tools. Gradle is provided by the wrapper (`./gradlew`, Gradle 9.9.4).

```bash
# 1. Fetch pinned sources, apply patches, build dockerd + rootd, and
#    generate compressed Docker assets, xterm.js, licenses and checksums.
./scripts/build-docker-assets.sh

# 2. Build the non-debuggable release APK
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleRelease --console=plain

# Output: app/build/outputs/apk/release/app-release.apk
```

Release builds are non-debuggable and signed with the local debug keystore so they update over the existing sideload install; use a private keystore if distributing to other users.

Install on a connected rooted device with USB debugging enabled:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

On APatch, enable **DockerDroid AI** in the APatch Superuser package list before tapping **Start engine**. Magisk/KernelSU users grant the prompt when the engine first starts.

The app is side-loaded, `minSdk = 26`, `targetSdk = 28`. It deliberately keeps `targetSdk 28` to retain legacy storage behavior and the `untrusted_app_27` / W^X exemption used to execute the extracted `rootd` helper from app-private storage. It requires root via `su` (Magisk, KernelSU or APatch).

## Using the app

1. **Start the engine** from **Dashboard** (auto-start is enabled by default). On first run the app extracts `rootd` and the gzip-compressed Docker binaries from APK assets into its private files directory; `rootd` then stages and starts `dockerd`.
2. **Dashboard** shows engine state, handshake/API address, architecture, networking mode, container/image/volume counts, free storage, diagnostic checks, and the honest limitations. A failing start shows the root-manager hint and the tail of `rootd`/`dockerd` output.
3. **Images** pulls only native `linux/arm64` image manifests and lists/removes images.
4. **Containers** creates/starts/stops/restarts/removes containers, shows logs, and opens a terminal shell. Bind mounts use host absolute paths; the workspace is mounted at the same absolute path when you want nested Docker/Compose bind paths to resolve back to the host.
5. **Agent** provisions OpenCode:
   - Default image: `ghcr.io/anomalyco/opencode:2.6.7` (configurable; stored legacy `latest` defaults are migrated automatically).
   - Default container name: `opencode`.
   - Default workspace: `<default workspace root>/opencode` (under `Android/data/io.dockerdroid.ai/files/workspaces`).
   - Optional `KEY=VALUE` environment lines are added to `HOME=/root`, `TERM=xterm-256color`, `COLORTERM=truecolor`.
   - The image entrypoint is cleared and replaced by `sh -c 'while true; do sleep 3600; done'` so the container stays alive for exec sessions. The workspace is mounted at the same absolute path and the named volume `opencode-root` is mounted at `/root`.
   - **OpenCode TUI** runs `opencode` via an exec session and attaches xterm.js over a WebSocket PTY; **Shell in container** opens `/bin/sh`.
6. **Terminal** renders the WebSocket PTY with an extra-key toolbar (ESC, TAB, CTRL-C/D/L/R/Z, arrows, ENTER).
7. **Settings** configures workspace root, DNS servers, registry credentials, auto-start, storage/all-files permissions, and shows the engine log tail and bundled component notices.

### Real Docker CLI and nested Docker

Inside containers created through the app (including OpenCode), normal Docker commands work directly:

```sh
docker ps
docker run --rm alpine:3.20 uname -m        # -> aarch64
docker run -d --name web -p 8080:80 nginx:alpine
docker logs -f web
docker compose up -d
```

The container's `/var/run/docker.sock` is the host `dockerd` socket (`0600`, containers run as root), and `/usr/local/bin/docker` plus `/usr/local/libexec/docker/cli-plugins/docker-compose` are the real binaries. Nested Compose works using the same daemon; binding a workspace at its identical absolute host path makes relative binds and `-v "$PWD:..."` resolve to the host paths. Host-side CLI/Compose commands also work from a root shell:

```sh
export PATH=/data/local/tmp/dockerdroid/bin:$PATH
export HOME=/data/local/tmp/dockerdroid
export DOCKER_HOST=unix:///data/local/tmp/dockerdroid/docker.sock
docker ps
```

`rootd` symlinks the Compose plugin into `/data/local/tmp/dockerdroid/.docker/cli-plugins/docker-compose` for that `HOME`.

## Honest limitations

- **No emulation, native ARM64 only.** No QEMU, binfmt, or instruction translation is bundled or invoked. Multi-arch images must publish a `linux/arm64` manifest; explicit non-arm64 platforms are rejected.
- **Shared host PID/IPC namespaces.** The kernel lacks `CONFIG_PID_NS`/`CONFIG_IPC_NS`/`CONFIG_SYSVIPC`/`CONFIG_POSIX_MQUEUE`; patched `dockerd` omits those namespaces and `/dev/mqueue`. Containers run as root in the host user namespace with no seccomp profile due to APatch/KernelPatch `su` filter behavior. **Containers are not a hostile-code security sandbox.** Do not run untrusted code.
- **Root daemon.** `rootd`, `dockerd`, `containerd` and `runc` run as root via `su`. Without superuser access the engine cannot start. APatch requires manual allowlisting; Magisk/KernelSU prompt.
- **Android networking workaround.** `dockerd` runs with `--iptables=false` because Android's `iptables` lacks `addrtype`; `rootd` manages `docker0`, policy routing, MASQUERADE and forwarding rules itself, and uses `docker-proxy` for published ports. Rules are cleaned up on engine stop, but a hard kill can leave stale rules until the next startup replaces them.
- **Android paths and storage.** Runtime binaries, images, containers, volumes and state live under root-owned `/data/local/tmp/dockerdroid` (runtime dir `0700`, socket and `auth.json` `0600`); the app's handshake/log/assets live in app-private `filesDir`. Bind mounts resolve on the Android host, so workspace paths are host paths; default workspace is under `Android/data/io.dockerdroid.ai/files/workspaces`, and arbitrary `/storage/emulated/0` paths need All-files access. Stopping the engine kills running containers (their data persists) and removes its network rules.
- **Credentials.** Registry credentials are stored readable by root only in `/data/local/tmp/dockerdroid/auth.json`; OpenCode provider auth lives in the root-owned `opencode-root` volume at `/root/.local/share/opencode/auth.json` (0600); optional app env values are in app-private `SharedPreferences`. All are plaintext-on-disk, not hardware-encrypted.
- **No kernel rebuilds.** Weekly LineageOS OTA updates keep working because no kernel image/module is replaced; restoring PID/IPC namespaces or user-namespace isolation would require a custom kernel.
- **Tested configuration.** Validated on ARM64 Android device / LineageOS 24 / Android 17 / arm64 with APatch/KernelPatch root. Other kernels, LineageOS builds or root managers may behave differently; check Dashboard diagnostics.

## Repository layout

```text
app/                         Android app (Kotlin, Jetpack Compose, Material 3)
  src/main/assets/docker/    rootd, gzip-compressed Docker binaries (*.bin),
                             licenses, THIRD_PARTY_NOTICES.md, checksums.sha256
  src/main/assets/xterm/     Vendored @xterm/xterm + addon-fit
  src/main/java/io/dockerdroid/ai/
                             UI screens, foreground service, engine controller,
                             API client, terminal bridge, runtime installer
rootd/                       Privileged helper (Go, static linux/arm64)
  main.go                    Startup, mount-namespace re-exec, lifecycle
  runtime.go                 Asset staging, dockerd launch, DNS, CA certs, cleanup
  network.go                 Bridge policy routing, iptables rules, watchdog
  handlers.go                Token-protected HTTP API + WebSocket exec attach
  bridge.go, docker.go       Auth store, handshake, Docker Engine API client
scripts/
  build-docker-assets.sh     Fetch pinned sources, patch, build, gzip assets
  build-rootd.sh             Build rootd for linux/arm64
  patches/moby.patch         Moby namespace/resolv.conf/plugin-root patches
  patches/go-stdlib-resolv-conf.patch
                             Go resolver reads /data/resolv.cfg
docs/
  architecture.md            Component, runtime and API internals
  docker-feasibility.md      Kernel limitations, patches and verification
```

### Runtime layout on device

```text
/data/local/tmp/dockerdroid/          root-owned runtime dir (0700)
  bin/                                staged static ARM64 binaries (0755)
    dockerd, containerd, containerd-shim-runc-v2, runc,
    docker, docker-compose, docker-proxy, docker-init
  data/                               Docker root (overlay2, images, containers, volumes)
  exec/                               containerd/runc exec root and state
  plugins/                            Docker plugin socket directory
  .docker/cli-plugins/docker-compose  symlink for host-side Compose with HOME=runtimeDir
  tmp/                                daemon temp directory
  cacerts.pem                         CA bundle assembled from Android system CAs
  docker.sock                         Docker Engine Unix socket (0600)
  auth.json                           registry credentials (0600)
  dockerd.pid, rootd.pid              PIDs for stale-process cleanup

/data/resolv.cfg                      generated DNS servers for Go/dockerd/containers
/dev/shm                              mounted tmpfs if absent

<app filesDir>/                       app-private storage (uid io.dockerdroid.ai)
  bin/rootd                           extracted helper (0755)
  docker-runtime/assets/*.gz          gzip payloads copied from assets/*.bin
  docker-runtime/.asset-stamp         forces re-extraction after app updates
  docker-runtime/checksums.sha256, THIRD_PARTY_NOTICES.md
  engine-data/engine.json             rootd handshake (owned by app UID, 0600)
  engine-data/rootd.pid               helper PID file (owned by app UID)
  engine-data/engine.log              captured rootd/dockerd output
```

## Verification status

Verified against the physical ARM64 Android device (rooted via APatch/KernelPatch, LineageOS 24 / Android 17, arm64) with the app-launched engine:

- App starts `rootd` through `su`, moves it out of the app cgroup, re-execs into PID 1's mount namespace, starts patched Moby `dockerd` 29.10.2 + containerd 2.4.4 + runc 1.6.1, writes a valid handshake, and passes `/v1/info` diagnostics.
- API auth, registry auth save/clear, `alpine:3.20` arm64 pull and non-arm64 rejection, images list, container create/start/stop/restart/kill/remove, name/ID lookup, logs with TTY/non-TTY handling, entrypoint/cmd overrides, and build from Dockerfile.
- Non-TTY and TTY WebSocket exec sessions, terminal resize, workdir, exit codes, session listing/kill, and workspace writes.
- Published port reachability via `docker-proxy`, container DNS resolution and bridge HTTPS access, image build and run, host `docker compose` up/logs/down, nested `docker run` and `docker compose` inside containers, and nested same-path workspace bind mounts.
- OpenCode container provisioned through the app API (`ghcr.io/anomalyco/opencode:2.6.7`): CLI/Compose/socket injection, workspace bind, `opencode` 2.6.7 with copied host auth, nested Docker run and same-path bind write.
- Engine shutdown cleans up containers, `rootd`/`dockerd`/`containerd` and network rules.

Host-side build checks: `scripts/build-docker-assets.sh` produces reproducible pinned assets with checksums and notices; `./gradlew :app:assembleRelease` builds the non-debuggable APK; `go build` builds `rootd`. No Android emulator was used.

See [docs/architecture.md](docs/architecture.md) and [docs/docker-feasibility.md](docs/docker-feasibility.md).
