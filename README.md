# DockerDroid

DockerDroid runs the real Docker Engine natively on rooted ARM64 Android devices. A privileged Go helper (`rootd`) starts and manages `dockerd`, containerd, runc, the Docker CLI, Compose, and Buildx, while an Android app provides the UI and an optional AI assistant.

No QEMU, emulation, or binary translation is involved.

## Screenshots

| Engine | Images | Containers |
| --- | --- | --- |
| <img src="docs/screenshots/engine.webp" width="240" alt="Docker Engine tab with a running engine"> | <img src="docs/screenshots/images.webp" width="240" alt="Images list with pull/load, build and prune toolbar actions"> | <img src="docs/screenshots/containers.webp" width="240" alt="Running container cards with lifecycle actions"> |
| **Compose** | **Container details** | **Compose monitor** |
| <img src="docs/screenshots/compose.webp" width="240" alt="Compose project cards with actions"> | <img src="docs/screenshots/container-detail.webp" width="240" alt="Container details with lifecycle, logs, shell actions and live monitor graphs"> | <img src="docs/screenshots/compose-detail.webp" width="240" alt="Compose project details with aggregated monitor graphs"> |
| **Terminal shell** | **Assistant** | **Settings** |
| <img src="docs/screenshots/shell.webp" width="240" alt="Embedded terminal shell connected to a container"> | <img src="docs/screenshots/assistant.webp" width="240" alt="Assistant configuration screen"> | <img src="docs/screenshots/settings.webp" width="240" alt="Settings screen"> |

These screenshots are refreshed automatically by CI after pushes to `main`.

## Features

- **Docker Engine** — real `dockerd` on `linux/arm64`, managed by a foreground service, with recent Docker activity/events, disk usage, pruning, diagnostics, and full live engine details (OS/architecture, kernel, CPU/RAM, storage/logging/cgroup drivers, runtime versions, security options, networking, features).
- **Resources** — images (pull/re-pull, build with network/extra hosts/shared memory, save/load tar, push, copy info), containers (inspected details with healthcheck config/log and copy info, advanced create/update CPU/memory/IO/ulimit/OOM/cgroup/DNS/namespace/expose/volumes-from/domain/MAC options, network connect/disconnect with aliases and static IPv4, remove, open published ports in the browser, duplicate configuration, shell, one-off exec, files via SAF, changes, export, logs, auto-tracking live CPU/memory/network/block I/O graphs with process table, state filters and bulk actions), Compose projects (start existing containers without recreating, card build/create, project copy info, aggregated project/container monitor graphs, project kill-all with signal, per-service kill/remove, and bulk actions), volumes, and networks (including static IPv4) in one tab, plus Android Files (SAF) integration for volumes, running containers and the workspace.
- **Assistant** — optional OpenCode, Codex, or Claude container with workspace access and full Docker access; resource cards can open an assistant with the selected resource's context, and OpenCode includes old-session cleanup that keeps credentials under `/root`.
- **Terminal** — tabbed WebSocket PTY shells and live streaming container/Compose logs in xterm.js, with touch/mouse controls, pause/resume tail, timestamps, scrollback, long-press tab full-name popups, adjustable font size, and keyboard-focused compact mode that hides tab/navigation chrome.
- **Android integrations** — Storage Access Framework file provider, home-screen widget, Quick Settings tile, launcher shortcuts, and notifications.
- **In-app updates** — checks GitHub Releases automatically (at most once a day) or on demand in **Settings → Updates**, downloads the APK over HTTPS, verifies its SHA-256 and signing certificate, and opens Android's package installer; no app store is involved.
- **Backup & restore** — creates a single offline zip with app settings, Docker engine data (images, containers, volumes, networks, Compose files and registry credentials) and optional workspace files via Android's file picker; restores validate archives first, replace engine data atomically, remap workspace paths on a new device, and stop/restart the engine around the operation. Store backups securely because they include credentials and workspace contents.
- **Private runtime** — Docker data, binaries, credentials (with secret-free credential management), and sockets live under app-private storage.

## Requirements

- Rooted ARM64 Android device (Android 8.0+, `minSdk 26`, `targetSdk 28`).
- A supported root manager: Magisk, KernelSU, or APatch. APatch users must allowlist DockerDroid before starting the engine.
- Build host: Linux, JDK 17+, Android SDK with platform `android-37.1` and build-tools, plus `bash`, `curl`, `tar`, `gzip`, `sha256sum`, `python3`, `patch`, `git`, `file`, and Node.js (`node`/`npx`, used to transpile xterm.js for Android 9 WebView).
- The full asset build also needs `aarch64-linux-gnu-gcc`, `make`, and `gperf`.

## Build

```bash
# Fetch/build bundled Docker binaries, rootd, and assets
./scripts/build-docker-assets.sh

# Build only rootd after changing Go code (uses cached/local Go)
./scripts/build-rootd.sh

# Build the release APK
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleRelease --console=plain
```

The release APK is written to `app/build/outputs/apk/release/app-release.apk`.

Published release builds are signed by CI with the stable release keystore stored in repository secrets (`ANDROID_KEYSTORE_BASE64` decoded to `ANDROID_KEYSTORE_PATH`, plus `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`). Local builds without those variables use the debug key and will not install over signed releases. Release tags must match `versionName` without the leading `v` and increase `versionCode`.

Run the Android unit tests with:

```bash
./gradlew :app:testDebugUnitTest --console=plain
```

## Install and Use

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

1. Allowlist DockerDroid in your root manager (required on APatch).
2. Open the app and start the engine from the **Engine** tab.
3. Browse images, containers, Compose projects, volumes, and networks in **Resources**.
4. Configure and open an assistant in **Assistant** if desired.

On first launch, bundled binaries are extracted into app storage. On uninstall or clear-storage, `rootd`'s watchdog stops the engine, removes containers and runtime data, and cleans up host rules and generated files.

## Repository Layout

```text
app/                 Android app (Kotlin, Compose, Material 3)
rootd/               Privileged Go helper (static linux/arm64)
scripts/             Runtime build scripts and patches
docs/                Architecture and feasibility documentation
.github/             CI and dependency-update workflows
```

## Documentation

- [Architecture](docs/architecture.md) — components, runtime lifecycle, API, file provider, and internals.
- [Docker feasibility](docs/docker-feasibility.md) — kernel constraints, patches, and rationale.

## Important Notes

- Containers run as root and share the host PID/IPC context on typical target kernels; they are **not** a security sandbox. Do not run untrusted code.
- Only native `linux/arm64` images are supported.
- Stopping the engine stops running containers; container and volume data persists.
- Runtime binaries and assets are pinned in `scripts/runtime-pins.env` and updated through Renovate/CI.
- Release APKs are signed with a stable release key so later versions install as updates. An older debug-signed install must be uninstalled once before switching to signed releases; keep the release keystore backed up because losing it prevents smooth updates.
