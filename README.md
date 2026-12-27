# DockerDroid AI

DockerDroid AI is a single sideloaded Android app for the **ARM64 Android device on LineageOS** that provides a Docker-like container environment using a bundled, native **ARM64 PRoot** engine, plus a managed **OpenCode** container and terminal UI.

> [!IMPORTANT]
> Build-time verification only: this repository was developed in an environment with **no physical ARM64 Android device connected** (`adb devices` was empty) and **no Android emulator/system image installed**. The Go engine test suite, `go vet`, ARM64 cross-compilation, and the Gradle APK build pass, and the APK contents were inspected, but PRoot execution, registry networking, WebView terminal rendering, and OpenCode TUI behavior on a real device are **not yet verified**. Check the in-app Dashboard diagnostics after installing.

## What it does

- Runs container root filesystems natively on `linux/arm64` under PRoot — **no QEMU, no x86 emulation, no binary translation**.
- Pulls Docker/OCI images directly from registries by selecting the native `linux/arm64` manifest. Images that only publish other architectures are rejected with an explicit error.
- Provides a Docker-compatible CLI shim (`/usr/local/bin/docker` inside containers, injected automatically) with common commands: `run`, `create`, `start`, `stop`, `restart`, `kill`, `rm`, `exec`, `attach`, `wait`, `logs`, `pull`, `tag`, `rmi`, `images`, `ps`, `inspect`, `version`, `info`, `build`, `login`, `logout`, `volume`, `network`, `system`, and a `compose` subset.
- Supports a useful Dockerfile subset (multi-stage `FROM`, `ARG`, `RUN`, `COPY`/`ADD`, `ENV`, `WORKDIR`, `USER`, `CMD`, `ENTRYPOINT`, `EXPOSE`, `LABEL`, `VOLUME`, `STOPSIGNAL`, `SHELL`).
- Supports a Docker Compose v2 subset: `up`, `down`, `ps`, `logs`, `build`, `pull`, `start`, `stop`, `restart`, `rm`, `config`.
- Automatically injects the engine binary at `/usr/local/bin/docker` and bind-mounts the engine Unix socket at `/var/run/docker.sock` in every container, with `DOCKER_HOST=unix:///var/run/docker.sock` and `DOCKERDROID_PARENT_CONTAINER=<id>` set, so an agent inside a container can run normal `docker` and `docker compose` commands to create sibling containers.
- Provisions a long-lived OpenCode container (`ghcr.io/anomalyco/opencode:latest` by default) with the workspace bind-mounted at `/workspace` and a persistent named volume `opencode-root` at `/root`, and attaches the OpenCode TUI over a WebSocket PTY rendered with vendored xterm.js.
- Ships an offline, dark Material 3 Compose UI with tabs: **Dashboard**, **Images**, **Containers**, **Agent**, **Terminal**, and **Settings**, backed by a foreground service that keeps the engine alive.

## Why not real Docker?

Native Docker cannot run on a stock LineageOS ARM64 kernel without recompiling it: the kernel is built with `# CONFIG_PID_NS is not set`, and PID namespaces cannot be added by APatch/KernelPatch at runtime. This project intentionally avoids kernel rebuilds so weekly LineageOS OTA updates continue to work. APatch root alone is therefore not sufficient.

See [docs/docker-feasibility.md](docs/docker-feasibility.md) for the full analysis and the honest limitations of the PRoot fallback.

## Quick start (build from source)

Prerequisites on the Linux build host:

- Go 1.24+ (the project was built with Go 1.27.5) for the engine.
- `patchelf` for rewriting the bundled Termux ELF `RUNPATH` entries.
- `curl`, `tar`, `ar`, `xz`, `sha256sum` for asset fetching.
- JDK 17+ and Android SDK with platform `android-37.1` / build-tools available.
- Gradle is provided by the wrapper (`./gradlew`, Gradle 9.9.3).

```bash
# 1. Cross-compile the static ARM64 engine into app assets
./scripts/build-engine.sh

# 2. Download, verify, patch and unpack PRoot runtime + xterm.js assets
./scripts/fetch-assets.sh

# 3. Build the debug APK
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleDebug --console=plain

# Output: app/build/outputs/apk/debug/app-debug.apk
```

Install on a connected device with USB debugging enabled:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app is side-loaded and deliberately targets API 28 (`targetSdk = 28`) so it stays in the `untrusted_app_27` SELinux domain with the W^X exemption needed to execute the extracted engine/PRoot binaries on modern Android. It requires at least Android 8.0 (`minSdk = 26`).

## Using the app

1. **Start the engine** from **Dashboard** (auto-start is enabled by default). On first run the app extracts the bundled runtime and engine from APK assets into its private files directory and launches the daemon in a foreground service.
2. **Pull images** from **Images** or enter a reference and tap **Pull image**. Only image layers whose manifest resolves to `linux/arm64` are accepted.
3. **Create containers** from **Containers**, or use a shell inside any running container (opens in **Terminal**).
4. **Provision OpenCode** from **Agent**:
   - Default image: `ghcr.io/anomalyco/opencode:latest`
   - Default container name: `opencode`
   - Default workspace: `<default workspace root>/opencode`
   - Optional `KEY=VALUE` environment lines (for provider API keys etc.) are added to `HOME=/root`, `TERM=xterm-256color`, `COLORTERM=truecolor`.
   - **Provision & start** pulls if missing, recreates the container if it already exists (the `opencode-root` volume is preserved), and starts a long-lived sleep loop by overriding the image entrypoint.
   - **OpenCode TUI** runs `opencode` via an exec session in the running container and attaches the xterm.js terminal over a WebSocket PTY. The toolbar provides ESC, TAB, CTRL-C/D/L/R/Z, arrows, and ENTER keys.
   - **Open shell** opens `/bin/sh` inside the managed container.
5. **Inside the OpenCode container**, normal commands work:

   ```sh
   docker ps
   docker run --rm alpine:3.20 uname -m        # -> aarch64
   docker run -d --name web nginx:alpine
   docker logs -f web
   docker compose up -d
   ```

   The CLI detects `DOCKERDROID_PARENT_CONTAINER` and asks the engine to translate bind paths as seen inside the parent container (`/workspace/...`, parent named volumes, or the parent rootfs) back to host paths before creating child containers.
6. **Settings** configures the workspace root, DNS servers, registry credentials, auto-start, storage permissions, all-files access (for binding `/storage/emulated/0/...` paths), and shows the engine log and diagnostic checks.

## Supported command surface

| Area | Supported | Notes / rejected |
| --- | --- | --- |
| Containers | `run`, `create`, `start`, `stop`, `restart`, `kill`, `rm`, `exec`, `attach`, `wait`, `logs`, `ps`, `inspect` | `pause`, `unpause`, `rename`, `update`, `stats`, `top`, `port` are rejected with clear errors |
| Images | `pull`, `build`, `tag`, `rmi`, `images`, `inspect` | `push` rejected; registry auth supports login/logout/token config |
| Compose | `up`, `down`, `ps`, `logs`, `build`, `pull`, `start`, `stop`, `restart`, `rm`, `config`, `version` | Basic v2 subset; one container per service, host networking, named volumes prefixed with project name; `deploy.replicas > 1` and tmpfs are rejected |
| Volumes / networks | `volume create/ls/rm/inspect`, host network only | Non-host network creation/attachment not supported |
| System | `version`, `info`, `system df`, `login`, `logout` | — |

Container default commands are resolved against the guest rootfs `PATH` because PRoot executes commands by path and does not search a guest `PATH` itself.

## Honest limitations

- **No emulation, native ARM64 only.** No QEMU binaries, assets, arguments, or docs are bundled or invoked. Multi-arch images are accepted only when a `linux/arm64` manifest exists; x86/x86_64 images fail with an error.
- **Host networking only.** Containers share the Android host network namespace. `-p`/`--publish` mappings are parsed and recorded for CLI compatibility, but PRoot cannot remap ports or create network namespaces; services listen directly on the host network.
- **PRoot is not a security sandbox.** It is a `ptrace`-based user-space path translation layer. Read-only bind mounts (`:ro`) are recorded but **not enforced as read-only**, and containers run with the app's UID (optionally mapped via `--change-id`). Do not use this as an untrusted-code security boundary.
- **Syscall overhead.** CPU instructions execute natively on the ARM64 cores (no instruction translation), but syscall-heavy workloads pay PRoot ptrace overhead. PRoot is configured with `PROOT_NO_SECCOMP=1` by default for Android compatibility, which means every syscall is intercepted.
- **Native Docker requires a custom kernel.** Stock LineageOS ARM64 has `CONFIG_PID_NS` disabled; APatch/KernelPatch cannot add compiled-out namespaces. Avoiding kernel rebuilds preserves weekly OTA updates.
- **Termux-derived runtime.** PRoot (GPL-2.0), libtalloc (GPL-3.0), and libandroid-shmem (BSD-3-Clause) come from Termux ARM64 packages. `scripts/fetch-assets.sh` rewrites their ELF `RUNPATH` from `/data/data/com.termux/files/usr/lib` to `$ORIGIN`-relative paths so the Android linker finds the libraries in the app's private runtime directory. License texts and checksums are bundled under `app/src/main/assets/runtime/`.
- **App-private storage and credentials.** Engine state, images, rootfses, logs, registry credentials (`engine-data/config.json`), and settings (`SharedPreferences`) are stored in the app's private data directory. Registry credentials are stored plaintext as Docker `auths` base64 entries, not hardware-encrypted.
- **No on-device verification in this environment.** Physical testing on a ARM64 Android device was impossible here (`adb devices` empty), and no emulator was available/used. Use the Dashboard diagnostics to confirm PRoot runtime files, socket, architecture, and kernel PID namespace state on a real device.

## Repository layout

```text
app/                     Android app (Kotlin, Jetpack Compose, Material 3)
  src/main/assets/       Bundled ARM64 engine, patched PRoot runtime, xterm.js, terminal.html
  src/main/java/io/dockerdroid/ai/
                         UI screens, foreground service, engine controller/API, runtime installer
engine/                  Pure-Go engine daemon + Docker-compatible CLI shim (CGO disabled)
  cmd/dockerdroid-engine Main entrypoint: serve daemon or docker CLI behavior
  internal/              api, cli, engine, proot, registry, archive, store, ref
scripts/fetch-assets.sh  Download/verify/patch runtime and xterm assets
scripts/build-engine.sh  Cross-compile engine for linux/arm64 into APK assets
docs/                    Feasibility analysis and architecture details
```

Runtime layout on device (app-private `filesDir`):

```text
bin/dockerdroid-engine         Static ARM64 daemon/CLI binary
runtime/proot                  Termux PRoot binary (RUNPATH=$ORIGIN/../lib)
runtime/loader, loader32       PRoot loaders
runtime/lib/                   libtalloc.so* and libandroid-shmem.so (RUNPATH=$ORIGIN)
runtime/checksums.sha256       SHA-256 of shipped runtime files
runtime/licenses/              Third-party license texts
engine-data/                   state.json, config.json, engine.json handshake, engine.log, images/, containers/, volumes/
docker.sock                    Unix socket exposed to containers
proot-tmp/                     PRoot temporary directory
```

## Verification status

Executed in the build environment:

```bash
cd engine && /path/to/go test ./... -count=1 && /path/to/go vet ./...
GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build ./cmd/dockerdroid-engine
ANDROID_HOME=/path/to/Android/Sdk ./gradlew :app:assembleDebug --console=plain
```

The Go test suite uses a fake guest runtime (it cannot execute ARM64 binaries on the x86_64 host and does not use QEMU). It covers image build/pull logic, container lifecycle, exec/TTY sessions, bind translation for nested containers, platform rejection, volumes, CLI commands, and compose lifecycle. Host-side checks also confirmed the patched ELF `RUNPATH` entries and APK asset contents, but these are not substitutes for testing on the ARM64 Android device.

See [docs/architecture.md](docs/architecture.md) for internals and [docs/docker-feasibility.md](docs/docker-feasibility.md) for the native-Docker feasibility analysis.
