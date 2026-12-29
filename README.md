# DockerDroid

DockerDroid is a sideloaded Android app for the rooted **ARM64 Android device on LineageOS** that runs the **real Docker Engine** natively on ARM64, plus an optional provider-agnostic assistant (OpenCode, Codex, Claude, or off) and terminal UI. There is no QEMU, no CPU emulation, no binary translation and no kernel recompile.

The app launches a small privileged helper (`rootd`) through `su`. `rootd` stages the bundled Docker binaries, starts a source-patched Moby `dockerd` with stock `containerd`, `containerd-shim-runc-v2`, `runc`, `docker-proxy` and `docker-init`, configures Android networking, and exposes the real Docker Engine API on a root-only Unix socket plus a token-protected loopback API for the Android app.

> Verified on a physical rooted ARM64 Android device running LineageOS 24 (Android 17) / arm64 with APatch/KernelPatch root: app-launched engine startup, diagnostics, image pull/arm64 enforcement, container lifecycle, non-TTY and TTY exec WebSocket sessions, logs, published ports, bridge DNS/internet, image builds, host Compose, nested Docker and Compose inside containers, and the OpenCode 2.6.7 container all pass. See [Verification status](#verification-status).

## What it does

- Runs **real Docker Engine 29.10.2** (source-patched Moby `dockerd`), containerd 2.4.4, runc 1.6.1, Docker CLI 29.10.2, Docker Compose v5.8.1, Docker Buildx v0.39.1, docker-proxy and docker-init natively on `linux/arm64`. Only native ARM64 images are accepted; non-arm64 manifests are rejected (no emulation).
- Keeps all Docker runtime state (binaries, images, containers, volumes, credentials) in app-private storage at `<filesDir>/docker-engine` (on the test device `/data/user/0/io.dockerdroid.ai/files/docker-engine`, owned by root, mode `0700`), so uninstall and clear-storage remove it. Existing `/data/local/tmp/dockerdroid` state is migrated automatically on first start, and legacy file metadata paths are rewritten.
- Provides the real Docker Engine API over `<filesDir>/docker-engine/docker.sock`, so standard Docker tools including nested `docker` and `docker compose` work normally.
- Automatically injects the real Docker CLI at `/usr/local/bin/docker`, the Compose and Buildx plugins at `/usr/local/libexec/docker/cli-plugins/docker-compose` and `docker-buildx`, the host socket at `/var/run/docker.sock`, and `DOCKER_HOST=unix:///var/run/docker.sock` into containers created through the app API.
- Builds images from the app with bundled Docker Buildx: choose a context under `/workspace` or `/compose`, Dockerfile, one or more image tags, build args, optional target stage, and cache/pull options. Builds run `docker buildx build --platform linux/arm64 --load` against the local engine and return the captured build output.
- Manages Compose projects from the app: write or edit a project's `compose.yaml` in a full-screen editor with templates and SAF file import, start it with the bundled `docker-compose`, pull updated service images with **Update**, restart or take it down, manage each service container (status/logs/shell/start/stop/restart), preview/copy/share the config, and see projects created with the real Compose CLI from their labels. Lists Docker volumes with project/in-use state, the containers using each volume and mountpoint, opens a volume in Android Files, creates named volumes, and supports removing or pruning unused volumes with confirmation. Lists Docker networks with driver, scope, IPAM subnets/gateways, connected containers/IPs and Compose project, creates bridge/macvlan/ipvlan networks (optional subnet/gateway inside `172.16.0.0/12`, internal/attachable flags), removes unused networks with confirmation, and lets new containers pick a network in the create dialog.
- Exposes Docker volumes, running container filesystems, managed Compose files and the workspace to Android's Storage Access Framework on demand through a built-in `DocumentsProvider`, without copying Docker storage into shared storage. Native Android integrations include the Files provider, a home-screen engine widget, a Quick Settings tile for start/stop (Stop opens the in-app confirmation), launcher shortcuts (Start engine, Assistant, Containers, Browse files), and Settings shortcuts for Browse files, Pin widget, Notifications, Battery and App info.
- Watches for uninstall/clear-storage from the privileged helper: `rootd` ignores `SIGPIPE`, drains dockerd output through an internal pipe, terminates orphan container shims and container processes (including processes in `/docker/<id>` cgroups), lazy-unmounts runtime mounts, and removes the app-private runtime, legacy runtime and `/data/resolv.cfg`.
- Provides an optional provider-agnostic assistant: choose **Off**, **OpenCode**, **Codex** or **Claude**. A small floating action on Engine/Resources optionally creates or starts the provider container, writes Docker/Compose/Buildx resource instructions to `.dockerdroid/assistant-context.md` in the selected project/work dir, and opens an interactive session there over a WebSocket PTY rendered with vendored xterm.js 6.0.0. Every resource card and detail dialog also has an **Assistant** action that preloads the selected resource's context and keeps full Docker/Compose/Buildx/socket access. Each provider keeps `/root` in a persistent named volume (`opencode-root`, `codex-root`, `claude-root`) with the workspace root mounted at the **same absolute path** and the Docker CLI/Compose/Buildx/socket injected by `rootd`.
- Ships a dark Material 3 Compose UI with **Engine**, **Resources** (Images / Containers / Compose / Volumes / Networks behind compact single-line tabs), **Assistant**, **Terminal** and **Settings**, backed by a foreground service that keeps `rootd` and `dockerd` alive. Primary screens keep copy terse; longer explanations, diagnostics, logs and native-integration details live in collapsible cards. Destructive actions (engine stop, image/container/volume/network removal, image/volume prune, Compose down/delete, assistant remove/re-provision) ask for confirmation. Container logs and engine diagnostics/logs can be copied or shared through Android's sharesheet. The persistent notification opens the app on tap and offers a **Stop** action that asks for confirmation before stopping the engine; the app requests notification permission once on first launch.
- Includes a touch-friendly terminal: tap clicks/mouse events, drag scrolling (wheel events for TUI mouse protocols and scrollback for plain shells), long-press drag selection, a **Keyboard** button (the only explicit way to raise the soft keyboard; terminal taps do not), sticky Ctrl/Alt/Shift modifiers for the normal keyboard, special keys, copy/paste, OSC 52 clipboard support (used by provider TUIs' copy actions), and a fullscreen mode.

## How real Docker runs on this kernel

The stock LineageOS ARM64 kernel enables cgroup v2, overlayfs, FUSE, seccomp, bridge/veth/netfilter, and mount/UTS/net/cgroup namespaces, but it lacks `CONFIG_PID_NS`, `CONFIG_IPC_NS`, `CONFIG_SYSVIPC`, `CONFIG_POSIX_MQUEUE` and user namespaces. Instead of rebuilding the kernel (which would break weekly OTA updates), DockerDroid uses targeted patches and Android-specific plumbing:

- **Namespaces.** `scripts/patches/moby.patch` makes `dockerd` omit the PID namespace by default, omit the IPC namespace for non-host modes, and drop the default `/dev/mqueue` mount. Containers still get mount, UTS, network and cgroup namespaces, dropped capabilities and the normal OCI runtime, but they share the host PID and IPC context.
- **Root user namespace.** Containers run as root in the host user namespace; there is no user-namespace isolation. The Docker daemon itself runs as root. Treat containers as trusted workloads, not as a hostile-code sandbox.
- **Seccomp.** `dockerd` runs with `--seccomp-profile=unconfined`. With APatch/KernelPatch, `su` clears the seccomp mode of app-spawned root processes but leaves the app's filter chain attached; applying any OCI seccomp profile (even allow-all) re-activates that stale filter and crashes `runc` init with `SIGSYS` on `setgroups`. Leaving containers unconfined avoids this. This is another reason containers are not a security boundary.
- **Networking.** Android's `iptables` lacks the `addrtype` match, so `dockerd` runs with `--iptables=false --ip6tables=false --ip-forward=true --ip-masq=true --userland-proxy=true`. `rootd` adds the minimal `MASQUERADE`, `FORWARD` and `PREROUTING` rules plus Android policy routing (`ip rule` preferences `8900`/`9000` and a watchdog for the upstream table). Published ports use Docker's userland `docker-proxy`, and bridge connectivity/DNS works normally.
- **Android paths.** The containerd binaries are byte-patched from `/run/containerd` to `/data/local/tmp` (same-length replacement); `rootd` passes app-private data/exec/plugin/socket paths under `<filesDir>/docker-engine` to `dockerd`/`containerd`. Go's resolver and the patched `dockerd` read DNS from `/data/resolv.cfg` instead of `/etc/resolv.conf`; `DOCKERDROID_PLUGIN_ROOT` and `DOCKERDROID_RESOLV_CONF` are honored. `/data/resolv.cfg` is the only fixed path outside app storage, is written by `rootd`, and is removed on stop/cleanup. The app's `rootd` re-execs into PID 1's mount namespace with `nsenter -t 1 -m` when launched from the Android app, so containers see normal host mounts.
- **Root managers.** `rootd` is launched with `su -c ...`. Magisk and KernelSU show a superuser prompt; **APatch does not show an interactive `su` prompt** and requires the app to be allowlisted in APatch's Superuser package list (enable **DockerDroid** in the APatch manager, or add its UID to `/data/adb/ap/package_config`) before starting the engine. Magisk, KernelSU and APatch/KernelPatch `su` all work with the same launch path.
- **Android phantom-process killer.** Android's ActivityManager scans each app's cgroup and kills extra child processes (default limit 32) along with the app. `rootd` explicitly moves itself from `/apps/uid_*/pid_*` into the root cgroup at startup, so `rootd`, `dockerd`, `containerd`, shims and containers stay outside the app's cgroup and are not counted or killed by this limit.

See [docs/docker-feasibility.md](docs/docker-feasibility.md) for the kernel analysis and patch rationale, and [docs/architecture.md](docs/architecture.md) for internals.

## Quick start (build from source)

Prerequisites on the Linux build host:

- `bash`, `curl`, `tar`, `gzip`, `sha256sum`, `python3`, `patch`, `git`, `file`.
- Go (currently 1.27.5, pinned in `scripts/runtime-pins.env`) is fetched and patched automatically by `scripts/build-docker-assets.sh`; `scripts/build-rootd.sh` uses local Go or the cached toolchain.
- `aarch64-linux-gnu-gcc`, `make` and `gperf` to rebuild `runc` 1.6.1 from the pinned source (the upstream static `runc.arm64` release segfaults on Android's 4.19 kernel with libpathrs; the script cross-builds static libseccomp from the pinned source, builds runc with `RUNC_BUILDTAGS=-libpathrs`, and accepts `CROSS_CC`, `CROSS_HOST` or a prebuilt `RUNC_BIN` override).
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

On APatch, enable **DockerDroid** in the APatch Superuser package list before tapping **Start engine**. Magisk/KernelSU users grant the prompt when the engine first starts.

The app is side-loaded, `minSdk = 26`, `targetSdk = 28`. It deliberately keeps `targetSdk 28` to retain legacy storage behavior and the `untrusted_app_27` / W^X exemption used to execute the extracted `rootd` helper from app-private storage. It requires root via `su` (Magisk, KernelSU or APatch).

## Using the app

1. **Start the engine** from **Dashboard** (auto-start is enabled by default). On first run the app extracts `rootd` and the gzip-compressed Docker binaries from APK assets into its private files directory; `rootd` then stages the binaries into `<filesDir>/docker-engine`, migrates any legacy `/data/local/tmp/dockerdroid` runtime (rewriting container metadata paths and restarting previously running containers), and starts `dockerd`.
2. **Engine** shows engine state, handshake/API address, container/image/volume counts, free storage and diagnostic checks in a collapsible card. A failing start shows the root-manager hint and the tail of `rootd`/`dockerd` output.
3. **Resources** has five sections behind compact single-line icon tabs with a section-specific filter placeholder (**Filter images**, **Filter containers**, **Filter compose projects**, **Filter volumes**, **Filter networks**). Every resource card and detail dialog includes an **Assistant** action when a provider is configured; it opens the quick launcher with full context for that resource (container inspect/Compose file, curated image metadata, Compose project/services/YAML, volume mounts/containers, or network IPAM/endpoints) and full Docker access.
   - **Images** pulls only native `linux/arm64` image manifests, lists images, shows curated image details (tags, digests, platform, size, created, author/comment, entrypoint/cmd, workdir/user, exposed ports and config labels — image env is never returned), tags an image under a new repository tag, prunes dangling images by default or all unused images with **Prune**, and removes images (remove asks for confirmation). **Build** runs Buildx against `/workspace` or `/compose` contexts with tags, build args, target stage, no-cache and pull options; build output is shown in the dialog.
   - **Containers** creates/starts/stops/pauses/unpauses/restarts/removes containers, shows logs and published ports, opens a terminal shell, and shows full container details (ID, image, command, timestamps, ports, mounts, restart policy) with copy/logs/shell/Files actions plus a live **Monitor** for running containers (CPU, memory, network/block I/O, PIDs and process list, refreshed every 3 s). Bind mounts use host absolute paths; the workspace is mounted at the same absolute path when you want nested Docker/Compose bind paths to resolve back to the host. The create dialog accepts port mappings (`[hostIP:]hostPort:containerPort[/tcp|udp|sctp]`, e.g. `8080:80` or `127.0.0.1:5353:53/udp`), restart policies (`no`, `always`, `unless-stopped`, `on-failure[:max-retries]`) and lets new containers select the default network, a custom network or host/none. Containers started through Compose show their project/service labels.
   - **Compose** lists projects from Compose labels and from managed YAML files under `<runtimeDir>/compose`, with a search filter. **New** opens a full-screen editor with templates, optional SAF YAML import, project name validation and optional start after save; managed projects can be edited, started, **Update**d (pulls service images then runs `up -d --remove-orphans`), restarted, taken down (containers/networks removed, named volumes kept) or have their saved file deleted. **Manage** opens project details with config preview/copy/share/edit/Open in Files and per-service containers with status, ports and start/stop/restart/logs/shell/details actions. External projects without an accessible config file can still be taken down. Project names use lowercase letters, digits, `-` or `_`. Compose commands run the bundled `docker-compose` against the one local engine socket, so there is no nested daemon. Opening or sharing a YAML/Compose file (or plain text) with DockerDroid opens the editor prefilled.
   - **Volumes** lists Docker named volumes with driver, Compose project (if any), mountpoint, in-use state and the containers using each volume, with a search filter. **New** creates a named volume (validated name, driver default `local`); volumes can also be opened in Android Files, removed individually, or unused ones pruned. Removal asks for confirmation and warns when a volume is in use.
   - **Networks** lists built-in and custom Docker networks with driver, scope, Compose project, subnets/gateways and connected containers with IPs, with a search filter. **New** creates a bridge, macvlan or ipvlan network with optional IPv4 subnet and gateway inside `172.16.0.0/12`, plus internal/attachable flags; unused custom networks can be removed with confirmation, while built-in or in-use networks cannot be removed. Built-in networks also expose the **Assistant** action.
4. **Assistant** is optional and provider-agnostic:
   - Providers: **Off**, **OpenCode** (`ghcr.io/anomalyco/opencode:2.6.7`, container `opencode`, volume `opencode-root`, legacy `latest` defaults migrate automatically), **Codex** (`ghcr.io/openai/codex-universal:latest`, container `codex`, volume `codex-root`), or **Claude** (`node:22-bookworm-slim` with `@anthropic-ai/claude-code` installed into `/root/.local` on first session, container `claude`, volume `claude-root`). Image, container name and default workspace are editable per provider; default workspaces are `<workspace root>/opencode|codex|claude` under `Android/data/io.dockerdroid.ai/files/workspaces`.
   - The image entrypoint is cleared and replaced by `sh -c 'while true; do sleep 3600; done'` so the container stays alive for exec sessions. The workspace root is bind-mounted at the same absolute path and the provider's named volume is mounted at `/root`.
   - The small floating assistant action on Engine/Resources opens a quick launcher: pick a project/work dir (suggested from workspace directories), optionally enter a task, and **Open**. It creates the provider container if needed, starts it if stopped, writes `.dockerdroid/assistant-context.md` with Docker/Compose/Buildx environment, arm64/resource guidance, any selected resource context under `## Selected resource` and any task text, and opens the provider TUI in that work dir through xterm.js. The file lives at `.dockerdroid/assistant-context.md` relative to the work dir and is exposed as `DOCKERDROID_CONTEXT`.
   - Authentication uses each provider's normal flow in the TUI or **Connect/Login** button (`opencode auth login`, `codex login --device-auth`, Claude `/login`); credentials stay in the persistent root volume. The app does not store provider API keys and clears legacy `opencode_env` preferences on launch.
   - The **Assistant** tab manages provider selection, container provisioning/starting, **Open/Connect/Shell**, re-provisioning and removal. Docker CLI, Compose/Buildx plugins and the host Docker socket are injected into every assistant container so sessions can manage containers, images, volumes, networks, Compose projects and Buildx builds directly.
   - When the configured image is present locally and its container exists, the app checks the public registry over HTTPS (anonymous token auth, no saved credentials) and shows a terse **Update to `<tag>`** / **Update image** button when a newer stable arm64 version tag or a changed manifest digest (`latest`/mutable tags) is available. Checks are cached per image and local `RepoDigests` for 6 hours (15 minutes for no-update/failure results). Confirming pulls the new image, recreates the container while keeping the workspace and provider volume, and persists the new tag for semver updates.
5. **Terminal** renders the WebSocket PTY with touch mouse/selection support, sticky **Ctrl/Alt/Shift** modifiers that apply to the normal keyboard (one-shot, consumed after the next key), special keys (ESC, TAB, arrows, HOME, END, PGUP, PGDN, DEL), Copy/Paste/Select all/Clear/Reconnect, and **Fullscreen** (hides app chrome and system bars). Taps send left clicks/selection/scroll input without opening the keyboard; use the **Keyboard** button to focus the hidden terminal input and raise the soft keyboard. Scrolling works on provider TUIs: one- or two-finger drags send mouse-wheel events when the app enables mouse tracking, and scroll the local scrollback otherwise. Tap sends a left click; drag scrolls; long-press then drag selects text (via xterm selection in plain shells, or mouse drag when the app uses mouse tracking). OSC 52 clipboard writes from provider TUIs are copied to the Android clipboard.
6. **Settings** configures workspace root, DNS servers, registry credentials, auto-start, storage/all-files permissions, copy/shareable engine log tail and bundled component notices. A compact **System** section exposes **Browse files**, **Pin widget**, **Notifications** (requests permission if needed, then opens app notification settings), **Battery** (direct battery-optimization exemption prompt with settings fallback) and **App info**, with a live notifications/battery-optimization status line; integration details live in a collapsible card.

### Browsing Docker files and native integrations

Docker storage stays private inside app storage. To inspect or edit files from the Android **Files** app (or any SAF picker), DockerDroid registers the `io.dockerdroid.ai.documents` `DocumentsProvider`. It exposes four roots backed by `rootd`'s authenticated file API:

- **Docker volumes** — named volumes under `/volumes/<volume>`.
- **Running containers** — files from the merged rootfs of currently running containers under `/containers/<name>`.
- **Compose projects** — managed Compose YAML files under `/compose`.
- **Workspace** — the configured workspace root under `/workspace`.

The provider lists and stats paths through `rootd`, serves file reads on demand as read-only range-backed proxy file descriptors, and writes through a temporary copy in app cache that uploads atomically on `onFsync`/`onRelease`. It also supports create, mkdir, delete, rename and move within a storage root. It refuses path traversal, symlink escapes between roots, and deletion/renaming of shared roots. Nothing is exported to shared storage unless you explicitly save/copy it there.

Native integrations:

- **Home-screen widget** (`DockerDroid engine`): live engine state and container/image/volume summary, **Start** / **Stop** (Stop opens the in-app confirmation), **Assistant** and **Files** buttons; tapping the widget opens the app. Pin it from **Settings → Pin widget**; Android 12+ widget pickers show the live layout and description as preview.
- **Share and clipboard**: container logs and details can be copied, logs can be shared or refreshed in-dialog; Compose YAML can be copied/shared from the project detail; engine diagnostics and the engine log can be copied/shared to any Android share target. Opening or sharing a YAML/Compose file or text with DockerDroid opens the Compose editor prefilled.
- **Quick Settings tile** (`DockerDroid`): starts the engine when inactive. When running/starting, tapping opens the app's Stop confirmation dialog instead of stopping silently.
- **Launcher shortcuts**: **Start Docker engine**, **Assistant**, **Containers**, and **Browse Docker files** (the latter opens SAF at the volumes root).
- **Notification**: persistent notification with live container counts, an **Assistant** shortcut, a **Stop** action that opens the in-app confirmation, and a **Retry** action after failed starts; **Settings → Notifications** opens Android's notification settings for the app.
- **Adaptive launcher icon**: supports Android 8+ adaptive masks and Android 13+ themed/monochrome icons.
- **Settings → System**: **Browse files** opens the SAF browser focused on the volumes root (falls back to the Files app roots view); **Pin widget** requests launcher pinning; **Notifications** requests `POST_NOTIFICATIONS` on Android 13+ when needed and otherwise opens app notification settings; **Battery** opens the system exemption prompt (falling back to battery-optimization settings); **App info** opens app details; a status line reflects notification access and battery-optimization exemption and refreshes on resume.
- **Deep links from the Dashboard**: the container, image and volume stat tiles jump to the matching **Resources** section; volume/container/Compose cards have **Open in Files** actions focused on the matching SAF document.

On uninstall or **Clear storage**, the app's files directory disappears and `rootd`'s watchdog (which runs outside the app cgroup and ignores `SIGPIPE`) stops the engine, kills orphan container shims/children, unmounts leftover runtime mounts, removes `/data/resolv.cfg`, and removes both the app-private and legacy runtime directories.

### Real Docker CLI and nested Docker

Inside containers created through the app (including assistant containers), normal Docker commands work directly:

```sh
docker ps
docker run --rm alpine:3.20 uname -m        # -> aarch64
docker run -d --name web -p 8080:80 nginx:alpine
docker logs -f web
docker compose up -d
```

The container's `/var/run/docker.sock` is the host `dockerd` socket (`0600`, containers run as root), and `/usr/local/bin/docker` plus `/usr/local/libexec/docker/cli-plugins/docker-compose` and `docker-buildx` are the real binaries. Nested Compose and Buildx work using the same daemon; binding a workspace at its identical absolute host path makes relative binds and `-v "$PWD:..."` resolve to the host paths. Host-side CLI/Compose/Buildx commands also work from a root shell (set `APP` to your package's files directory; on the test device it is `/data/user/0/io.dockerdroid.ai/files/docker-engine`):

```sh
export APP=/data/user/0/io.dockerdroid.ai/files/docker-engine
export PATH="$APP/bin:$PATH"
export HOME="$APP"
export DOCKER_HOST="unix://$APP/docker.sock"
docker ps
```

`rootd` symlinks the Compose and Buildx plugins into `<runtimeDir>/.docker/cli-plugins/docker-compose` and `docker-buildx` (i.e. `$HOME/.docker/cli-plugins/`) for that `HOME`. The runtime directory is root-owned mode `0700`, so host-side commands need root.

## Honest limitations

- **No emulation, native ARM64 only.** No QEMU, binfmt, or instruction translation is bundled or invoked. Multi-arch images must publish a `linux/arm64` manifest; explicit non-arm64 platforms are rejected.
- **Shared host PID/IPC namespaces.** The kernel lacks `CONFIG_PID_NS`/`CONFIG_IPC_NS`/`CONFIG_SYSVIPC`/`CONFIG_POSIX_MQUEUE`; patched `dockerd` omits those namespaces and `/dev/mqueue`. Containers run as root in the host user namespace with no seccomp profile due to APatch/KernelPatch `su` filter behavior. **Containers are not a hostile-code security sandbox.** Do not run untrusted code.
- **Root daemon.** `rootd`, `dockerd`, `containerd` and `runc` run as root via `su`. Without superuser access the engine cannot start. APatch requires manual allowlisting; Magisk/KernelSU prompt.
- **Android networking workaround.** `dockerd` runs with `--iptables=false` because Android's `iptables` lacks `addrtype`; `rootd` manages `docker0`, policy routing, MASQUERADE and forwarding rules itself, and uses `docker-proxy` for published ports. Rules are cleaned up on engine stop, but a hard kill can leave stale rules until the next startup replaces them.
- **Android paths and storage.** Runtime binaries, images, containers, volumes and credentials live inside app-private storage at `<filesDir>/docker-engine` (on the test device root-owned `/data/user/0/io.dockerdroid.ai/files/docker-engine`, mode `0700`; socket and `auth.json` `0600`). Uninstall/clear-storage removes this directory via the app process and `rootd`'s watchdog cleanup; a pre-existing `/data/local/tmp/dockerdroid` directory from older versions is migrated once and removed on first start. `/data/resolv.cfg` is still generated by `rootd` because the source-patched Go resolver/dockerd read that fixed path, and is removed on stop/cleanup. Bind mounts resolve on the Android host, so workspace paths are host paths; default workspace is under `Android/data/io.dockerdroid.ai/files/workspaces`, and arbitrary `/storage/emulated/0` paths need All-files access. `DockerFilesProvider` exposes volumes, running container filesystems, managed Compose files and the workspace over SAF on demand without moving Docker storage to shared storage. Stopping the engine kills running containers (their data persists) and removes its network rules.
- **Credentials.** Registry credentials are stored readable by root only in `<filesDir>/docker-engine/auth.json`; assistant provider auth lives in the root-owned provider volume at `/root` (for example `opencode-root` at `/root/.local/share/opencode/auth.json`, `codex-root`, `claude-root`). The app does not store or inject provider API keys; legacy `opencode_env` values are removed from `SharedPreferences` on launch. All are plaintext-on-disk, not hardware-encrypted.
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
                             API client, terminal bridge, runtime installer,
                             DockerFilesProvider (SAF), EngineTileService (Quick Settings),
                             EngineWidgetProvider (home-screen widget), EngineIntegrations
  src/main/res/xml/shortcuts.xml
                             Launcher shortcuts (start engine, Assistant, containers, browse files)
  src/main/res/layout/widget_engine.xml
                             Home-screen engine widget layout
rootd/                       Privileged helper (Go, static linux/arm64)
  main.go                    Startup, mount-namespace re-exec, lifecycle, watchdog
  runtime.go                 Asset staging, dockerd launch, DNS, CA certs, cleanup,
                             orphan shim/container and docker-cgroup cleanup
  paths.go                   App-private runtime paths, legacy migration, app-presence
                             watchdog and uninstall/clear-storage cleanup
  files.go                   Virtual SAF file roots/list/stat/range/upload/rename API
  network.go                 Bridge policy routing, iptables rules, watchdog
  handlers.go                Token-protected HTTP API + WebSocket exec attach
  bridge.go, docker.go       Auth store, handshake, Docker Engine API client
  compose.go                 Managed Compose projects, labels and docker-compose commands
  build.go                   Buildx image build API with context/dockerfile safety checks
  images.go                  Image inspect/tag/prune API with curated metadata (no env)
  restart_policy.go          Restart-policy parsing and compact inspect labels
  ports.go                   Container port mapping parsing/validation
  stats.go                   Container stats and process list API
  resources.go               Volume list/remove/prune API with usedBy container names
  networks.go                Network list/create/remove API with IPAM/endpoint inspection
scripts/
  runtime-pins.env           Central upstream versions, Moby/runc commits, checksums
  refresh-runtime-pins.py    Resolve runc commit and refresh checksums for Renovate
  build-docker-assets.sh     Fetch pinned sources, cross-build libseccomp/runc,
                             patch and build dockerd/rootd, gzip assets
  build-rootd.sh             Build rootd for linux/arm64
  patches/moby.patch         Moby namespace/resolv.conf/plugin-root and BuildKit Android patches
  patches/go-stdlib-resolv-conf.patch
                             Go resolver reads /data/resolv.cfg
.github/
  renovate.json5             Renovate config (runtime pins, Gradle, Actions, Go)
  workflows/ci.yml           rootd tests, release APK build, pins/checksum/asset checks
                             on all branches and pull requests
  workflows/refresh-runtime-pins.yml
                             Refresh pins, rebuild and commit bundled runtime assets
                             on Renovate branches
docs/
  architecture.md            Component, runtime and API internals
  docker-feasibility.md      Kernel limitations, patches and verification
```

### Maintenance and dependency updates

All bundled runtime versions and source checksums live in `scripts/runtime-pins.env`. Both `scripts/build-docker-assets.sh` and `scripts/build-rootd.sh` read that file, so bumping a version only requires updating one place and rerunning the asset build to regenerate the binaries, notices and `checksums.sha256`.

Renovate (`.github/renovate.json5`) watches `scripts/runtime-pins.env` (Docker/Moby, containerd, runc, libseccomp, Compose, Buildx, Go, xterm.js, tini, and the Moby master commit) as well as Gradle dependencies and GitHub Actions. PRs are scheduled on weekends and use branch automerge once CI is green. When Renovate changes a runtime version pin, `.github/workflows/refresh-runtime-pins.yml` runs `scripts/refresh-runtime-pins.py` on the Renovate branch to resolve the matching runc tag commit and refresh every source checksum, installs the aarch64 cross tools, rebuilds all bundled runtime assets/notices/checksums, and commits the result so CI can validate it. CI runs on all branches including Renovate branches, runs `go vet`/`go test`/arm64 build for `rootd`, verifies the tracked bundled-asset checksums, pins (`scripts/refresh-runtime-pins.py --check`) and that bundled asset notices match the current pins, and builds the release APK.

To rebuild the bundled runtime assets after a pin change:

```bash
python3 scripts/refresh-runtime-pins.py
./scripts/build-docker-assets.sh
./scripts/build-rootd.sh   # when only rootd changed
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleRelease --console=plain
```

### Runtime layout on device

```text
<app filesDir>/                       app-private storage, e.g. /data/user/0/io.dockerdroid.ai/files
  bin/rootd                           extracted helper (0700)
  docker-runtime/assets/*.gz          gzip payloads copied from assets/*.bin
  docker-runtime/.asset-stamp         forces re-extraction after app updates
  docker-runtime/checksums.sha256, THIRD_PARTY_NOTICES.md
  engine-data/engine.json             rootd handshake (owned by app UID, 0600)
  engine-data/rootd.pid               helper PID file (owned by app UID)
  engine-data/engine.log              captured rootd/dockerd output
  docker-engine/                      root-owned runtime dir (0700), removed on uninstall/clear
    bin/                              staged static ARM64 binaries (0755)
      dockerd, containerd, containerd-shim-runc-v2, runc,
      docker, docker-compose, docker-buildx, docker-proxy, docker-init
    data/                             Docker root (overlay2, images, containers, volumes)
    exec/                             containerd/runc exec root and state
    plugins/                          Docker plugin socket directory
    .docker/cli-plugins/              docker-compose and docker-buildx symlinks for host-side
                                      CLI use with HOME=runtimeDir
    tmp/                              daemon temp directory
    cacerts.pem                       CA bundle assembled from Android system CAs
    compose/                          Managed Compose YAML files (0600, dir 0700)
    docker.sock                       Docker Engine Unix socket (0600)
    auth.json                         registry credentials (0600)
    dockerd.pid, rootd.pid            PIDs for stale-process cleanup
  cache/docker-saf/                   temporary copy-on-write uploads for SAF writes

/data/resolv.cfg                      rootd-generated DNS for Go/dockerd/containers;
                                      removed on engine stop, uninstall and clear-storage
/dev/shm                              mounted tmpfs if absent

Legacy /data/local/tmp/dockerdroid   migrated once into docker-engine/ and removed
```

## Verification status

Verified against the physical ARM64 Android device (rooted via APatch/KernelPatch, LineageOS 24 / Android 17, arm64) with the app-launched engine:

- App starts `rootd` through `su`, moves it out of the app cgroup, re-execs into PID 1's mount namespace, starts patched Moby `dockerd` 29.10.2 + containerd 2.4.4 + runc 1.6.1, writes a valid handshake, and passes `/v1/info` diagnostics.
- API auth, registry auth save/clear, `alpine:3.20` arm64 pull and non-arm64 rejection, images list, container create/start/stop/restart/kill/remove, name/ID lookup, logs with TTY/non-TTY handling, entrypoint/cmd overrides, and build from Dockerfile.
- Non-TTY and TTY WebSocket exec sessions, terminal resize, workdir, exit codes, session listing/kill, and workspace writes.
- Published port reachability via `docker-proxy`, container DNS resolution and bridge HTTPS access, image build and run, host `docker compose` up/logs/down, nested `docker run` and `docker compose` inside containers, and nested same-path workspace bind mounts.
- Buildx v0.39.1 bundled and injected into containers: `docker buildx version` reports v0.39.1, BuildKit executor patched for Android, and `/v1/images/build` builds a multi-stage Dockerfile with build args/target/no-cache, lists the resulting image, runs it, and rejects traversal/disallowed contexts, invalid tags, absolute or missing Dockerfiles and invalid build-arg names.
- Network API verified on device: built-in networks listed, custom bridge network created with a `172.28.0.0/24` subnet and gateway, container attached via `networkMode` received `172.28.0.2`, reached the gateway and internet (`GW-OK`/`NET-OK`), network list showed the live endpoint/IP, in-use removal returned 409, and removal succeeded after the container was removed; invalid names/drivers/subnets/gateways, duplicate creation and built-in deletion were rejected.
- Image inspect/tag API verified on device: existing images inspected by tag and ID with curated config and no Env field, image tagged to explicit and default `latest` test refs with the same ID shown in inspect/list, missing/unknown refs and invalid/whitespace/digest targets rejected, and test tags removed with the source image preserved.
- Container port publishing verified on device: create accepted TCP/UDP mappings with wildcard and explicit host IPs (`18081:8080/tcp`, `127.0.0.1:18082:8080/udp`, `18083:8081/tcp`), rejected malformed/out-of-range/conflicting mappings before creating a container, showed configured ports on the stopped container via inspect fallback, kept unique port entries while running, and served `PORTS-OK` through the published TCP port via `docker-proxy` on the device loopback.
- Container stats/top APIs verified on device: running container returned CPU/memory/network/block I/O counters, positive memory usage/limit, PIDs falling back to the live process count when cgroup `pids_stats` is unavailable, and a process table with `PID`/`CMD` titles and both `sleep` processes; missing containers returned 404 and a stopped container's top returned 409; test container removed.
- Container lifecycle/restart-policy and image-prune APIs verified on device: pause/unpause moved the container through `running`/`paused` states and rejected duplicate transitions with 409; create/inspect round-tripped `no`, `always`, `unless-stopped`, `on-failure` and `on-failure:N` while malformed policies/retry counts were rejected with 400; dangling-only prune removed an untagged test image while keeping tagged/in-use images, prune-all removed an unused tagged image while keeping images referenced by containers, and the default empty-body prune stayed dangling-only; test containers/images removed.
- OpenCode container provisioned through the app API (`ghcr.io/anomalyco/opencode:2.6.7`): CLI/Compose/socket injection, workspace bind, `opencode` 2.6.7 with copied host auth, nested Docker run and same-path bind write. The provider-agnostic assistant refactor uses Off/OpenCode/Codex/Claude presets, contextual quick launch and generated Docker/Compose/Buildx context files; on device, a provision-shaped assistant container verified workspace-root/workdir binds, relative `DOCKERDROID_CONTEXT` context file access, injected Docker 29.10.2/Compose v5.8.1/Buildx v0.39.1/socket and same-path workspace writes. Assistant update checks were verified in host tests against GHCR `anomalyco/opencode` (newer stable tag selection), GHCR `openai/codex-universal:latest` and Docker Hub `node:22-bookworm-slim` (manifest-digest comparison), and on device the signed release app detected `ghcr.io/anomalyco/opencode:2.7.0` for an installed `2.6.7` image and cached the update target. OpenCode behavior remains unchanged.
- Engine shutdown cleans up containers, `rootd`/`dockerd`/`containerd` and network rules.
- App-private runtime and legacy migration verified on device; `pm clear io.dockerdroid.ai` cleanup verified with zero remaining `rootd`/`dockerd`/`containerd`/shim/container processes, empty `/sys/fs/cgroup/docker`, no runtime mounts, and removal of `files/docker-engine`, app `files/`, legacy `/data/local/tmp/dockerdroid` and `/data/resolv.cfg`.
- SAF `DockerFilesProvider` verified on device via `content query`/`content read`/`content write`: roots and workspace listing with names/sizes, `saf-test.txt` read/write round-trip, and workspace/container file visibility.

Host-side build checks: `scripts/build-docker-assets.sh` produces reproducible pinned assets with checksums and notices; `python3 scripts/refresh-runtime-pins.py --check` verifies the centralized runtime pins/checksums; `./gradlew :app:assembleRelease` builds the non-debuggable APK; `go build` and `go test` cover `rootd`. GitHub Actions CI (`.github/workflows/ci.yml`) runs these checks on pushes and pull requests. No Android emulator was used.

See [docs/architecture.md](docs/architecture.md) and [docs/docker-feasibility.md](docs/docker-feasibility.md).
