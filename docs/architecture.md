# Architecture

DockerDroid is a single Android app (Kotlin/Compose frontend + foreground service) and a privileged Go helper (`rootd`) that runs **real Docker Engine** (`dockerd` + `containerd` + `runc` + `docker-proxy`) natively on ARM64 (`linux/arm64`). There is no CPU emulation, binary translation, custom container runtime or Docker CLI clone.

```text
┌─────────────────────────────────────────────────────────────────────┐
│ Android app (io.dockerdroid.ai, minSdk 26, targetSdk 28)            │
│                                                                     │
│ Compose UI: Engine Resources Assistant Terminal Settings            │
│        │                                                            │
│        ├─ EngineService (foreground service + notification)         │
│        ├─ EngineController (launches/monitors rootd via su)         │
│        ├─ RuntimeInstaller (extracts rootd + compressed Docker bins)│
│        ├─ EngineApi (loopback HTTP + WebSocket, bearer token)       │
│        ├─ DockerFilesProvider (SAF DocumentsProvider + proxy FDs)   │
│        ├─ EngineWidgetProvider + EngineTileService (Quick Settings) │
│        ├─ EngineIntegrations (widget/tile status refresh)           │
│        └─ WebView + xterm.js terminal (assets/xterm)                │
└───────────────┬─────────────────────────────────────────────────────┘
                │ su -c "exec rootd ..." + loopback HTTP/WS API
┌───────────────▼─────────────────────────────────────────────────────┐
│ rootd (static Go linux/arm64, runs as Android root)                 │
│  nsenter re-exec into init mount namespace, escapes app cgroup      │
│  app-private runtime dir (filesDir/docker-engine) + legacy migrate  │
│  stage/verify assets → start dockerd → network + DNS + CA setup     │
│  token-protected 127.0.0.1 API bridge (handshake in engine-data)    │
│  /v1/info · container/image/build/compose/volume/exec/file API      │
│  app-presence watchdog: stops orphan shims/containers, cleans up    │
└───────────────┬─────────────────────────────────────────────────────┘
                │ real Docker Engine API on Unix socket (0600)
┌───────────────▼─────────────────────────────────────────────────────┐
│ dockerd 29.10.2 (source-patched Moby v2, static arm64)              │
│  ├─ containerd 2.4.4 + containerd-shim-runc-v2 (path-patched)       │
│  ├─ runc 1.6.1 (OCI containers, shared PID/IPC, seccomp unconfined) │
│  ├─ overlay2 storage + bridge docker0 + docker-proxy                │
│  └─ container binds: /usr/local/bin/docker, Compose/Buildx, socket  │
└─────────────────────────────────────────────────────────────────────┘
```

## Bundled runtime components

| Component | Version | Notes |
| --- | --- | --- |
| `rootd` | 2.1.0 | This project's helper (`rootd/`), static Go arm64 |
| `dockerd` | 29.10.2 | Rebuilt from pinned Moby commit `21e3f5e` with `scripts/patches/moby.patch` + patched Go stdlib resolver |
| `containerd`, `containerd-shim-runc-v2` | 2.4.4 | Upstream containerd static ARM64 release with `/run/containerd` → `/data/local/tmp` byte patch |
| `runc` | 1.6.1 | Rebuilt from pinned upstream runc commit without libpathrs (the official static release crashes on Android 4.19), static PIE with statically linked libseccomp 2.6.2 |
| `libseccomp` | 2.6.2 | Cross-built static arm64 library linked into `runc` |
| `docker` CLI, `docker-proxy` | 29.10.2 | Stock Docker static bundle binaries |
| `docker-init` | 0.19.0 | tini, stock Docker static bundle |
| `docker-compose` | v5.8.1 | Upstream `docker-compose-linux-aarch64` |
| `docker-buildx` | v0.39.1 | Upstream `buildx-v0.39.1.linux-arm64` |
| `@xterm/xterm`, `@xterm/addon-fit` | 6.0.0 / 0.11.0 | Vendored offline terminal UI |

All binaries are shipped in the APK under `app/src/main/assets/docker/` (Docker payloads gzip-compressed as `assets/*.bin`) with licenses, `THIRD_PARTY_NOTICES.md` and `checksums.sha256`. The versions/commits/checksums in the table above are centralized in `scripts/runtime-pins.env` and updated via Renovate plus `scripts/refresh-runtime-pins.py`; see [Asset build pipeline](#asset-build-pipeline).

## Android app

Package `io.dockerdroid.ai`.

### Runtime extraction (`RuntimeInstaller.kt`)

`RuntimeInstaller.ensure()` runs before the engine starts and populates app-private storage (`filesDir`):

- `assets/docker/rootd` → `filesDir/bin/rootd` (mode `0700`).
- `assets/docker/assets/<name>.bin` → `filesDir/docker-runtime/assets/<name>.gz` for `dockerd`, `containerd`, `containerd-shim-runc-v2`, `runc`, `docker`, `docker-compose`, `docker-buildx`, `docker-proxy`, `docker-init`.
- `assets/docker/checksums.sha256` and `THIRD_PARTY_NOTICES.md` → `filesDir/docker-runtime/` (best effort).
- All app-private extraction directories are mode `0700` and extracted files `0600`/`0700` (only the owning app UID and root can read them).
- `engineDir` is `filesDir/docker-engine`; `rootd` (not the app) creates and populates it at runtime as a root-owned `0700` directory and removes it on uninstall/clear-storage.
- Legacy files from older app versions (the previous `runtime` directory, `bin/dockerdroid-engine`, `filesDir/docker.sock`) are removed during extraction.

The `.bin` suffix on compressed assets is intentional: Android's asset merger auto-decompresses and renames files ending in `.gz`, so gzip payloads are stored as `.bin` and written as `<name>.gz` for `rootd` to decompress. A `.asset-stamp` containing `lastUpdateTime:versionCode` skips re-extraction until the app update time or version changes. Writes go through a temporary file and rename; missing/empty required assets fail startup.

The app targets API 28 (`minSdk 26`) so it retains legacy storage behavior and the `untrusted_app_27` / W^X exemption needed to execute the extracted `rootd` helper from app-private storage.

### Engine lifecycle (`EngineController.kt`, `EngineService.kt`)

`EngineService` is a foreground service (`specialUse`) with a low-importance notification. Tapping the notification opens `MainActivity`; a running engine shows live container counts plus **Assistant** and **Stop** actions (Stop opens `MainActivity` with a confirmation dialog before stopping `rootd`/`dockerd`); a failed start shows **Retry**. While running, the service refreshes `/v1/info` every 15 s on a non-blocking executor to keep the summary current. It keeps the engine alive while the activity is backgrounded and stops it on request/destroy.

`EngineController.startBlocking()` builds and launches:

```text
su -c 'exec ' '<filesDir>/bin/rootd' \
  --app-dir '<filesDir>' \
  --runtime-dir '<filesDir>/docker-engine' \
  --workspace '<workspace root>' \
  --package '<package name>' \
  --handshake '<filesDir>/engine-data/engine.json' \
  --pid-file '<filesDir>/engine-data/rootd.pid' \
  --uid '<app uid>' \
  [--dns '<configured servers>']
```

Arguments are shell-quoted for `su`. `--runtime-dir` keeps all Docker state in app-private storage; `--workspace` exposes the configured workspace through the file API; `--package` lets the watchdog distinguish uninstall from clear-storage. `su` comes from the device's root manager:

- **Magisk / KernelSU**: show a superuser prompt; grant access to DockerDroid.
- **APatch**: has no interactive `su` prompt. The app's UID/package must be allowlisted in APatch's Superuser package list (for example via the APatch manager, or an entry such as `io.dockerdroid.ai,0,1,<uid>,0,u:r:magisk:s0` in `/data/adb/ap/package_config` followed by reloading APatch's uid listener) before starting the engine. Without it, non-allowlisted app UIDs cannot execute `/system/bin/su`.

`rootd` writes `engine-data/engine.json` (JSON handshake, mode 0600, owned by the app UID) once its API bridge is listening. The controller waits up to 120 s for a valid handshake, verifies `GET /v1/info` over the authenticated loopback API, and reports `Running`. `rootd` stdout/stderr is streamed into the UI log tail and `engine-data/engine.log`. If startup fails or the process exits, the controller cleans up stale `rootd`/handshake files and reports an error including root-manager hints and the log tail. On stop, it calls `POST /v1/shutdown`, waits up to 20 s, and falls back to TERM/KILL through `su`.

If the app process disappears (uninstall/clear-storage/force-stop), the pipe to the app closes. `rootd` ignores `SIGPIPE`, forwards `dockerd` output through its own internal pipe drained by a best-effort writer, and keeps running long enough for the app-presence watchdog to stop containers and clean up storage.

### API client (`EngineApi.kt`)

`EngineApi` uses the loopback address and random bearer token from the handshake:

- HTTP requests set `Authorization: Bearer <token>`.
- WebSocket attach uses `ws://<listenAddr>/v1/sessions/<id>/attach?token=<token>` (also accepted via bearer header).
- It covers info/diagnostics, Docker events, images (including Buildx builds, inspect/tag/history/push, and streaming save/load), containers (including stats/process monitoring, one-off exec/run, changes, streaming export and per-path archive copy in/out), Compose projects, volumes (including local-volume tar backup/restore), networks, exec sessions, logs, DNS, registry auth and credential listing, shutdown, and the `/v1/files/*` virtual file API used by `DockerFilesProvider` (list/stat/roots, `Range` reads, uploads, mkdir, delete, rename).

### UI tabs

- **Engine**: compact single-line status hero (green/amber/red status icon, **Docker Engine** and state on one row, plus small gray app/Docker/API/arch versions) with start/retry, restart and stop actions. **Overview** comes first (containers/images/volumes/free-storage stat tiles that navigate to **Resources**), followed by the collapsible **Recent activity** card (polls Docker events default last hour, newest first, with refresh/share and a full **Activity** dialog with 15m/1h/6h/24h windows, type chips, text search, copy/share and refresh), **Disk usage** (live summary, image layers, refresh/browse files/prune/share actions), collapsible **Diagnostics** (real failures sorted first, then warnings, then compact pass summaries; expected stock-kernel workarounds are amber warnings rather than failures, with **Share diagnostics** via Android sharesheet). Engine details and the live engine log entry live in **Settings**. Action bars adapt to the available width: as many actions as fit stay inline in equal full-width columns and the rest collapse into the **More**/**Tools** menu, so wide/landscape screens show more actions without a hardcoded split. Primary copy is terse; longer explanations live in collapsible cards.
- **Resources**: compact icon+label tabs for **Images**, **Containers**, **Compose**, **Volumes** and **Networks** and a filter row whose placeholder matches the active section (**Filter images**, **Filter containers**, **Filter compose projects**, **Filter volumes**, **Filter networks**) with inline icon-only actions for the active section (**Pull/Load**/**Build**/**Prune** images, **New**/**Prune** containers, **New** compose project, **New**/**Prune** volumes, **New**/**Prune** networks). Files shortcuts stay context-specific on container, volume and network detail/card actions (opening Android Files SAF directly on the DockerDroid provider). Containers add state filter chips with live counts (**All**, **Running**, **Paused**, **Exited**) and bulk **Start all / Stop all / Restart all / Pause all / Unpause all** actions scoped to the current search and state filter; Compose projects add bulk **Start all / Stop all / Restart all / Pause all / Unpause all** actions scoped to the current search.
  - Images: the default view is just the image list; the small **Pull/Load** toolbar icon next to **Build** opens a compact dialog with an image-reference field (empty by default, placeholder `ubuntu:latest`) plus **Pull**, **Load tar** (docker-save tarballs via SAF) and **Import rootfs** actions. The list supports saving an image as a tar via SAF from the card or **Details**, **Push** from the card overflow or **Details** for tagged images, re-pulling an existing tagged image with **Pull latest**, **Details** for curated image metadata/config (no Env) with **Copy info**, history, push and tagging under a new repository tag, pruning dangling or all unused images with confirmation and a reclaimed-space result message, removing images (remove asks for confirmation), and **Build** to run Buildx against `/workspace` or `/compose` contexts with Dockerfile path, multiple tags, build args, labels, target stage, build network, extra hosts, shared memory, no-cache/pull options and captured build output shown in-dialog. Docker Hub search and quick assistant-image prefill buttons are intentionally not shown.
  - Containers: list/filter/create/start/stop/pause/unpause/restart/remove containers (remove asks for confirmation), view logs (copy/share/refresh in-dialog), open a shell in **Terminal**, show published ports inline, inspect full details (loaded on demand from `GET /v1/containers/{ref}` so real-engine inspect fields are complete: ID, image/image ID, command, state, timestamps, restart count, restart policy, health state and recent healthcheck log entries, healthcheck command/timing, PID/OOMKilled/error, TTY/stdin flags, domain name/MAC address, exposed/published ports, volumes-from, mounts, env, resource limits including memory reservation/swap/swappiness, CPU shares/period/quota/sets and block I/O weight, cgroup/IPC/PID/UTS namespace modes, capabilities, supplementary groups, log driver/options, network mode/addresses/aliases, extra hosts/DNS/sysctls/tmpfs/devices and command) with **Copy info**, logs/shell/Files actions, stop/restart honoring the configured stop timeout, and Compose project/service labels. Running containers with published TCP ports expose **Open port** (single port opens the device browser at `http://127.0.0.1:<port>`, multiple ports show a chooser with **Open in browser** and **Copy URL** plus explicit host IPs/IPv6 formatting), and Details/Compose service cards offer the same action. **Duplicate** in Details prefills the create form from inspect (image, name `<source>-copy`, entrypoint/cmd in argv mode, env, labels without Compose project labels, mounts, published port specs, workdir/hostname/domain/user, TTY/stdin flags, MAC address, exposed ports, volumes-from, resource limits/reservation/swap/shares/period/quota/CPU and memory-node sets/block I/O weight/swappiness, capabilities, supplementary groups, log driver/options, healthcheck command/timing, extra hosts/DNS/sysctls, runtime flags, network mode/aliases/static IPv4, cgroup namespace mode and restart policy/retries) while omitting DockerDroid's injected CLI/socket/env entries. Running containers support **Exec** for non-interactive one-off commands (command tokens, workdir, user, environment, exit code and capped output) and **Changes** for filesystem diffs; any container can be **Export**ed as a tar via SAF or use **Copy out**/**Copy in** in Details to save a specific container path as a tar archive or extract a device tar archive at a container directory (works for running and stopped containers). Details **Update** edits the live container's restart policy/retries, memory limit/reservation/swap/swappiness, CPU cores/period/quota/shares/CPU set/memory-node set, block I/O weight and PIDs limit with validated cross-field limits (blank resets a limit, blank swap leaves Docker to derive it, `-1` means unlimited swap/quota or default swappiness, and CPU shares accept 0 or 2–262144). The create form accepts image, name, command/entrypoint overrides, workdir, env, binds, port mappings, restart policy (`no`, `always`, `unless-stopped`, `on-failure[:max-retries]`), TTY/stdin flags, labels, pull-if-missing, a network selector (default, host/none or any custom network; custom networks also accept aliases, an optional static IPv4 and an optional MAC address), exposed (guest-only) ports, volumes-from, and advanced runtime/resource options (hostname/domain name, user, memory limit/reservation/swap/swappiness, CPU cores/shares/period/quota/CPU and memory-node sets/block I/O weight, PIDs limit, capabilities, supplementary groups, log driver/options, healthcheck command/timing, extra hosts, DNS, sysctls, tmpfs, devices, security options, cgroup/IPC/PID/UTS modes, shared memory, stop signal/timeout, read-only rootfs, auto-remove, init, privileged). Running containers can open their merged rootfs in Android Files. Details also expose **Manage networks** to list connected networks (with address and aliases), disconnect them, and connect any other available network with optional aliases/static IPv4, plus **Remove** with the same force/anonymous-volume confirmations as container cards.
  - Container **Details** includes a **Monitor** toggle for running containers that polls stats/processes every 3 s and shows CPU %, memory usage/limit, network and block I/O, PIDs and the top process table, with a manual refresh and error banner; monitoring stops when hidden/dialog closes.
  - Compose: list/filter projects discovered from Compose labels and/or managed YAML files; create/edit a managed project in a full-screen YAML editor with templates, SAF import, project-name validation and optional start after save; start stopped projects with existing containers via `compose start` (without recreating) or create/start missing containers with `up -d --remove-orphans` (plus optional pull/build/force-recreate), update with `pull` then `up -d --remove-orphans`, build images (`build` with no-cache/pull), create containers (`create`), pull, validate, restart, show running processes (`top`), kill all running project containers with a selectable signal (confirmation dialog), take down (with confirmation, optional volume removal and image removal `local`/`all`), and delete the managed file. Project cards expose start/stop/logs plus pull, build (no-cache/pull options), create, update, restart, kill all, down and manage in the overflow; **Manage** opens config preview/copy/share/edit, **Copy info** for the project summary, a **Resolved** action that renders `docker compose config` output, validate, plus per-service container cards with status, ports, start/stop/restart/logs/shell/exec/details/kill/remove actions. Output is shown in a copy/shareable dialog. External projects are listed as unmanaged; they can be taken down even when the config file is unavailable (containers/networks removed, volumes kept).
  - Volumes: list/filter named volumes with driver, Compose project label, mountpoint, live in-use state and `usedBy` container names; create named volumes, open a volume in Android Files, **Back up**/**Restore** local volumes as tar via SAF (card and details actions), copy details, launch **Assistant** when configured, remove a volume or prune unused volumes (removal/prune ask for confirmation).
  - Networks: list/filter networks with driver, scope, Compose project, IPAM subnets/gateways, connected container names/IPs/aliases and built-in/custom state; create bridge/macvlan/ipvlan networks with optional IPv4 subnet/gateway inside `172.16.0.0/12` and internal/attachable flags; **Details** actions include **Manage connections**, **Copy info**, **Assistant** when configured and **Remove** for unused custom networks; remove unused custom networks with confirmation (built-in or in-use networks cannot be removed). Connecting a container accepts optional network aliases and an optional static IPv4 address (validated as a dotted-quad address without a prefix and passed to Docker endpoint IPAM) or leaves them blank for automatic allocation.
- **Assistant**: optional provider-agnostic assistant with **Off**, **OpenCode**, **Codex** and **Claude** providers. Select the provider, edit its image/container name/default workspace, provision/start it, open the provider TUI, run its login/connect flow, or shell into it; re-provision and remove ask for confirmation. Provider API keys are owned by each provider under `/root` in its persistent volume; the app does not store or inject provider keys and removes legacy `opencode_env` prefs on launch. Every resource card and detail dialog (including built-in networks) has an **Assistant** action when a provider is configured; it collects full context for that resource (container inspect/Compose file, curated image metadata, Compose project/services/YAML, volume mounts/containers, or network IPAM/endpoints), ensures the provider container is running, and opens the provider TUI directly in the configured default workspace (workspace changes live only in the Assistant tab). General Android/DockerDroid guidance lives in a managed block of workspace `AGENTS.md` (with a `CLAUDE.md` `@AGENTS.md` import for Claude), which all providers auto-read; the resource-specific context is typed into the editable TUI prompt as fast simulated keystrokes (newlines sent as Ctrl+J, never Enter) without being sent so the user can see, modify it or add a task before sending, rather than landing as a terminal paste blob. No task popup or context-file read request is involved.
- **Terminal**: tabbed WebView xterm.js terminal with one tab per shell PTY and per live log stream. Shell tabs connect over the WebSocket PTY with touch mouse clicks/drags, long-press selection, wheel/scrollback drag scrolling, explicit **Keyboard** button for soft-keyboard focus (taps stay click/selection/scroll gestures and do not raise the IME), sticky Ctrl/Alt/Shift modifiers, special keys, copy/paste, OSC 52 clipboard handling, reconnect and clear controls, and fullscreen mode. Shell tabs can request a one-shot editable prefill, waited for full-screen readiness and typed once as paced keystrokes without submitting. Xterm fits whole character columns against the full pane width (without reserving hidden scrollbar width), centers any leftover sub-cell columns, and keeps the pane background edge-to-edge. Log tabs stream container or Compose logs via the Docker logs API, OpenCode dev-session logs from rootd's redacted `/v1/secure-session/logs` tail endpoint, and engine logs from `engine-data/engine.log` on a polling tail loop (engine lines get ANSI severity/rootd coloring), preserve scrollback while following the tail, and expose copy/copy-all/share/clear, pause/resume tail and (for Docker logs) timestamp toggle controls; a new shell tab can be opened from any running container. The header keeps compact scrollable tabs (labels with status dots) inline with pinned icon-only **+ Shell** and fullscreen actions so they remain reachable when tabs overflow, without a redundant title/status row. The single-line overflow toolbar includes global **A−/A+** font-size controls (persisted in `AppPrefs` as `terminal_font_size`, clamped 8–24 px) that resize every open xterm session and refit the active tab. The WebView is kept mounted but invisible while another app tab is active so terminal tabs survive navigation without bleeding through other screens.
- **Settings**: compact grouped cards for auto-start/start/stop, workspace root and storage permissions, a **Workspace** card with a **Browse workspace** SAF shortcut when configured, a **System** section (Browse files, Pin widget, Notifications, Battery, App info, plus a notifications/battery-optimization status line refreshed on resume), collapsible native-integration details, DNS, registry credentials with a secret-free saved-credential list/remove action, **Engine details** card with a **Live log** row whose **Open** button opens the live ANSI-colored engine log terminal tab, followed by **Refresh**/**Copy details**/**Share diagnostics** plus handshake info and live `/v1/info` fields (version, API version, socket, data/runtime dirs, OS/architecture, host networking, PID namespace, container/image/volume counts, storage, features, PID), and collapsible bundled-component provenance and warnings. Stop and destructive actions always go through the shared confirmation dialog.

### Native Android integrations

- **SAF DocumentsProvider (`DockerFilesProvider.kt`, authority `io.dockerdroid.ai.documents`)**:
  - Roots come from `GET /v1/files/roots`: `volumes` (`/volumes`), `containers` (`/containers`, running containers only) and `workspace` (`/workspace`, when configured). Managed Compose YAML files stay reachable through the `/compose` virtual path in the in-app browser and file API, but are intentionally not a separate SAF root because the SAF tree only exposed managed files and could be empty for unmanaged projects. Document IDs are base64url-encoded virtual paths.
  - `queryRoots`/`queryDocument`/`queryChildDocuments`/`findDocumentPath`/`getDocumentType`, metadata and file-setup calls (`openDocument`, `createDocument`, `deleteDocument`, `renameDocument`, `moveDocument`) run their authenticated `rootd` file API work on a dedicated single-thread executor with StrictMode network detection relaxed, because DocumentsProvider callbacks can arrive on the main thread and loopback HTTP calls there throw `NetworkOnMainThreadException`; proxy file descriptors use a `HandlerThread` with the same relaxed policy. Document cursors expose name, size, mime type, mtime and flags (directories are readable/writable/creatable, files support write/delete/rename) and set a matching notification URI (roots, document, or child-documents), while mutations notify both the parent's child-documents/document URIs (and both locations on move/rename) plus the changed documents on uploads/edits so Android Files refreshes automatically. Errors keep their underlying cause and include the exception class when the message is blank.
  - Read opens use `StorageManager.openProxyFileDescriptor` on a dedicated `HandlerThread` with a read-only callback backed by HTTP `Range` reads (`EngineApi.readFileRange`). Files are not downloaded whole for browsing.
  - Writes copy the current file into `cacheDir/docker-saf` (truncating for `w`, downloading first for append/update modes), apply writes via `RandomAccessFile`, and upload atomically with `PUT /v1/files/content` on `onFsync`/`onRelease` (the proxy handler flushes on sync and release). Temp files are deleted on failure/release.
  - `createDocument`, `deleteDocument`, `renameDocument`, `moveDocument` map to `rootd` mkdir/PUT/DELETE/rename. `isChildDocument` enforces tree containment; moves/renames cannot cross storage roots, and shared roots (`/`, `/volumes`, `/containers`, `/compose`, `/workspace`, individual volume/container roots) cannot be deleted or renamed.
  - If the engine is not running or the handshake is missing, `queryRoots` still returns fallback roots with an explanatory summary so Files can show the provider without leaking errors.
- **Home-screen widget (`EngineWidgetProvider.kt`, `res/layout/widget_engine.xml`)**: shows live engine status and container/image/volume summary; **Start** launches `EngineService` directly, **Stop** opens `MainActivity` with the Stop confirmation, **Assistant** and **Files** open the matching tab/SAF browser, and tapping the widget opens the app. `EngineIntegrations.notifyStatusChanged()` refreshes the widget and Quick Settings tile whenever `EngineController` changes status; `MainActivity.onStop` also requests a refresh. Pin it with `AppWidgetManager.requestPinAppWidget` from Settings.
- **Quick Settings tile (`EngineTileService.kt`)**: shows active state from `EngineController.status` (with subtitle on API 29+); tapping when inactive starts the engine (unlocking if the shade is locked); tapping when running/starting opens `MainActivity` with the Stop confirmation action rather than stopping directly.
- **Launcher shortcuts (`res/xml/shortcuts.xml`)**: **Start Docker engine** (`ACTION_SHORTCUT_START_ENGINE`), **Assistant** (`ACTION_SHORTCUT_OPENCODE`), **Containers** (`ACTION_SHORTCUT_CONTAINERS`, opens **Resources → Containers**), and **Browse Docker files** (`ACTION_SHORTCUT_BROWSE_FILES`). `MainActivity` is `singleTop` and handles them in `onCreate`/`onNewIntent`; tab/section shortcuts request navigation through `AppNavigation`, which `AppRoot`/`ResourcesScreen` consume once.
- **Android Files integration**: Files actions across the dashboard, Resources cards, container details, volumes and Settings call `openDockerFiles(context, rootId, documentPath)` in `AndroidShare.kt`, which opens Android Files directly on the DockerDroid SAF provider at the matching directory document URI (`ACTION_VIEW` with the directory mime type; paths under `/compose` fall back to the volumes root because Compose YAML stays in the Compose editor and is not a SAF root), with `ACTION_OPEN_DOCUMENT`, provider roots and toast fallbacks. There is no redundant in-app file browser; Android Files provides browsing, preview/edit, upload, rename, move and delete through `DockerFilesProvider`.
- **Settings system shortcuts**: `MainActivity` exposes `openAppInfo()`, `openNotificationSettings()` (requests `POST_NOTIFICATIONS` on Android 13+ when missing, falling back to app notification settings after denial), `openBatterySettings()` (uses `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` when not already exempt, falling back to battery-optimization settings), `openDockerFiles()`, and `pinEngineWidget()` for the Settings **System** section. A one-time `POST_NOTIFICATIONS` request runs in `onPostResume` on first launch.
- **Share and clipboard (`AndroidShare.kt`)**: text helpers use `ClipboardManager` and `Intent.ACTION_SEND` chooser for container logs, engine diagnostics and engine logs without exposing credentials or engine tokens. `MainActivity` also accepts `ACTION_VIEW`/`ACTION_SEND` for YAML/plain-text Compose files or text (max 256 KiB), reads the content off the main thread and opens the Compose editor prefilled with a name derived from the file name.
- **Notification actions**: the foreground notification shows live `Running · n/m containers · Docker <version>` status, an **Assistant** action (`ACTION_SHORTCUT_OPENCODE`), and a **Stop** action that launches `MainActivity` with `ACTION_CONFIRM_STOP`/`EXTRA_CONFIRM_STOP` to set `EngineController.stopConfirmation` for the shared confirmation dialog. Failed starts replace Stop with **Retry** (starts `EngineService` again). `EngineService` polls `/v1/info` every 15 s while running to update the summary.
- **Launcher icon**: `res/mipmap-anydpi-v26/ic_launcher.xml` provides an adaptive icon (background color plus foreground vector) and `res/mipmap-anydpi-v33` adds a monochrome `<adaptive-icon>` layer for Android 13+ themed icons.

## `rootd` helper

`rootd` is a static Go binary (`CGO_ENABLED=0 GOOS=linux GOARCH=arm64`) with no dependency on the Android framework.

### Startup and mount-namespace handling

1. `ensureHostMountNamespace()` compares `/proc/self/ns/mnt` with `/proc/1/ns/mnt`. App-launched processes live in a private mount namespace; when they differ, `rootd` re-execs itself via `/system/bin/nsenter -t 1 -m -- <rootd> <original args>` with `DOCKERDROID_HOST_MNT=1` in the environment. This keeps the PID and runs `rootd` (and its `dockerd`/`containerd` descendants) in PID 1's mount namespace, which OCI/runc containers require. A second attempt that still differs fails explicitly.
2. Ignores `SIGPIPE` so loss of the app's stdout/stderr pipe does not kill the helper before cleanup, and records its own PID in the app-owned `--pid-file` (updated again right after migration).
3. Parses flags `--app-dir`, `--handshake`, `--pid-file`, `--uid`, `--dns`, `--runtime-dir`, `--workspace`, `--package`; verifies effective UID is 0; calls `escapeAppCgroup()`, which moves rootd to the root cgroup (`/sys/fs/cgroup/cgroup.procs`) if it is still in an Android `/apps/uid_*/pid_*` cgroup. This keeps `rootd`, `dockerd`, `containerd`, shims and containers outside ActivityManager's `PhantomProcessList` scan (which only reads the app cgroup and would otherwise kill >32 child processes and the app).
4. Runs `migrateLegacyRuntime(runtimeDir)` before creating the new layout: if `/data/local/tmp/dockerdroid` exists, it records currently running containers from the legacy socket, stops the legacy `rootd`/`dockerd`/`containerd` and orphan shims/containers, lazy-unmounts legacy mounts, moves runtime data into the app-private dir (`os.Rename`, falling back to `cp -a` into a sibling temp path when `/data/local/tmp` and `/data/user/0` are different mounts), and removes the legacy directory. After `dockerd` starts, `rewriteLegacyContainerPaths()` rewrites old absolute metadata prefixes in `containers/*/config.v2.json` and `hostconfig.json`, and `restartPendingContainers()` starts the recorded containers.
5. Sets runtime paths under `<appDir>/docker-engine` (default if `--runtime-dir` is omitted), creates `bin`, `data`, `exec`, `plugins`, `tmp` with mode `0700`, writes `rootd.pid`, and stops stale `rootd` and `dockerd`/`containerd` PIDs plus orphan shims/containers.
6. Stages and decompresses Docker binaries into `<runtimeDir>/bin` (gzip size checked via the footer ISIZE field to skip unchanged files; atomic write + rename + chmod 0755). Creates `<runtimeDir>/.docker/cli-plugins/docker-compose` and `docker-buildx` symlinks for host-side CLI use with `HOME=<runtimeDir>`.
7. Builds `cacerts.pem` from `/apex/com.android.conscrypt/cacerts/*` and `/system/etc/security/cacerts/*`.
8. Applies DNS (`--dns` or Android `net.dns1..4`, fallback `1.1.1.1`/`8.8.8.8`) to `/data/resolv.cfg`; ensures `/dev/shm` is a tmpfs if absent.
9. Installs network rules (see below) and starts the network watchdog.
10. Starts `dockerd` (see below), waits up to 90 s for the Unix socket and `/_ping`, then chmods the socket to `0600`; restarts any containers recorded by legacy migration.
11. Starts the API bridge on `127.0.0.1:0`, writes the handshake, starts `watchAppPresence`, and waits for `SIGTERM`/`SIGINT`/`SIGHUP`, unexpected `dockerd` exit, or an app-removal signal.
12. Shutdown kills running containers via the Docker API, stops `dockerd`/containerd and orphan container processes, closes sessions, removes policy/iptables rules and `docker0`, removes `/data/resolv.cfg`, handshake/socket/PID files. It re-checks the app data directory, package list and PID marker on the shutdown path too, so cleanup cannot be skipped if a clear-storage/uninstall races with `SIGTERM`. When app removal is detected, `cleanupAppStorage()` removes the runtime and legacy directories, lazy-unmounts leftovers and removes the whole app data directory on uninstall (or `files/` on clear-storage).

### App-presence watchdog and orphan cleanup (`paths.go`, `runtime.go`)

`watchAppPresence()` polls every second and signals `rootd` when:

- `--app-dir` no longer exists (clear-storage/uninstall removed app data);
- `--package` is absent from `/data/system/packages.list` (uninstall);
- `--pid-file` (the app-owned PID marker) stays missing for 3 seconds (app data cleared or process torn down). If `/data/system/packages.list` is unreadable, it does not treat that as an uninstall signal.

On app removal/uninstall, the Docker socket may already be gone, so the normal Docker API cannot stop containers. `stopOrphanContainers(dirs...)` closes that gap. It scans `/proc` and selects only:

- `containerd-shim-runc-v2` executables matching `<runtime>/bin/containerd-shim-runc-v2` for each runtime dir (including a `(deleted)` suffix), and
- processes whose cgroup contains `/docker/<id>`.

It expands descendants of those roots so container children are terminated even if their shim already died or they escaped the cgroup. Each target's `/proc/<pid>/stat` start time is recorded and re-checked before every signal so recycled PIDs cannot be targeted; PID 1 and `rootd` itself are excluded. Targets receive `SIGTERM`, then `SIGKILL` after a short grace period; empty `/sys/fs/cgroup/docker/*` directories are removed (populated directories are left alone). The same routine is invoked by stale-dockerd startup cleanup, normal `stopDockerd`, legacy-runtime stop/migration, and `cleanupAppStorage`. `unmountUnder()` lazy-detaches any lingering mounts below the runtime directories before removal.

### Docker daemon (`runtime.go`)

`startDockerd()` runs:

```text
<runtimeDir>/bin/dockerd \
  --data-root <runtimeDir>/data \
  --exec-root <runtimeDir>/exec \
  --pidfile <runtimeDir>/dockerd.pid \
  --host unix://<runtimeDir>/docker.sock \
  --storage-driver=overlay2 \
  --bridge=docker0 \
  --iptables=false --ip6tables=false \
  --ip-forward=true --ip-masq=true --userland-proxy=true \
  --seccomp-profile=unconfined
```

`<runtimeDir>` is the app-private `<filesDir>/docker-engine` (for example `/data/user/0/io.dockerdroid.ai/files/docker-engine`), mode `0700`, owned by root. `dockerd` receives a sanitized environment: `PATH` with runtime `/system/bin` dirs, `HOME=<runtimeDir>`, `TMPDIR=<runtimeDir>/tmp`, `DOCKER_RAMDISK=1`, `SSL_CERT_FILE=<runtimeDir>/cacerts.pem`, `DOCKERDROID_PLUGIN_ROOT=<runtimeDir>/plugins`, and `DOCKERDROID_RESOLV_CONF=/data/resolv.cfg`. It runs in its own process group. Its stdout/stderr are connected to an internal pipe drained by `rootd` (not directly to the app's pipe), so loss of the app process cannot deliver `SIGPIPE` to `dockerd`.

`dockerd` manages `containerd` as a child (`containerd --config <runtimeDir>/exec/containerd/containerd.toml`, configuration generated by dockerd). The upstream containerd/shim 2.4.4 binaries are byte-patched so every `/run/containerd` literal becomes `/data/local/tmp` (same-length replacement), because Android has no writable `/run`; the daemon's actual data/exec/socket/plugin paths are passed at runtime under `<runtimeDir>`. Container cgroups live under `/sys/fs/cgroup/docker/<id>`, also outside the app cgroup; empty cgroup directories left by dead shims are removed during orphan cleanup.

The Moby source patch (`scripts/patches/moby.patch`) makes these behavioral changes:

- Drops the default `/dev/mqueue` mount (kernel lacks POSIX mqueue support).
- Omits the IPC namespace for non-host IPC modes and always omits the PID namespace, so containers share the host IPC/PID context.
- Honors `DOCKERDROID_PLUGIN_ROOT` and `DOCKERDROID_RESOLV_CONF`, and uses `cfg.GetResolvConf()` in host/user-defined network branches.
- For BuildKit when `DOCKER_RAMDISK` is set (always on this Android setup): places runc state under a writable executor-specific root instead of `/run`, drops PID/IPC namespaces and the `/dev/mqueue` mount and cgroup namespace from BuildKit exec specs, and skips the default BuildKit seccomp profile (the same APatch/KernelPatch seccomp-filter issue as regular containers).

The Go standard-library resolver patch (`scripts/patches/go-stdlib-resolv-conf.patch`) changes `net/dnsclient_unix.go` to read `/data/resolv.cfg` instead of `/etc/resolv.conf`.

`--seccomp-profile=unconfined` is required on APatch/KernelPatch: `su` clears seccomp mode for the app-spawned root process but leaves the app's filter chain attached; installing any OCI seccomp filter (even allow-all) re-enables that stale chain, and `runc` init dies with `SIGSYS` on `setgroups` (called in `setupUser`/`finalizeNamespace` after seccomp init). The daemon still runs containers with dropped capabilities, mount/UTS/net/cgroup namespaces and cgroups, but without seccomp or PID/IPC isolation they are not a security sandbox.

### Networking (`network.go`)

The bridge subnet is `172.16.0.0/12` (Docker default range for `docker0`). `rootd`:

- writes `1` to `/proc/sys/net/ipv4/ip_forward`;
- checks/inserts iptables rules:
  - `nat POSTROUTING -s 172.16.0.0/12 ! -d 172.16.0.0/12 -j MASQUERADE`
  - `filter FORWARD -s 172.16.0.0/12 -j ACCEPT`
  - `filter FORWARD -d 172.16.0.0/12 -j ACCEPT`
  - `nat PREROUTING -d 172.16.0.0/12 -j ACCEPT`
- determines the upstream routing table for `1.1.1.1` with `ip route get` and installs Android policy rules:
  - preference `8900`: `to 172.16.0.0/12 lookup main`
  - preference `9000`: `from 172.16.0.0/12 lookup <upstream table>`
  These bypass Android's default priority-32000 rule that drops unmarked forwarded traffic.
- runs a watchdog every 4 s that recomputes the upstream table (for Wi-Fi/mobile changes) and refreshes preference `9000` when it changes.

Because the device's iptables lacks `addrtype`, `dockerd` runs with `--iptables=false`; published ports are handled by `docker-proxy` listeners rather than DNAT. Cleanup deletes the policy rules, iptables rules and `docker0` bridge.

### DNS and CA certificates

`applyDNS()` writes `nameserver` lines to `/data/resolv.cfg` (mode 0644, atomic rename). The patched Go resolver and patched dockerd read it; dockerd copies it into container `/etc/resolv.conf`. `/v1/dns` rewrites the same file for new/restarted containers. `/data/resolv.cfg` is the one hardcoded path outside app storage; `rootd` removes it on normal stop and on uninstall/clear-storage cleanup. TLS pulls trust the assembled Android system CA bundle via `SSL_CERT_FILE` and `/etc/ssl/certs` as appropriate.

### API bridge (`bridge.go`, `handlers.go`)

`startBridge()` listens on `127.0.0.1:0` with a random 32-byte hex bearer token. All routes except WebSocket attach require `Authorization: Bearer <token>`; attach also accepts `?token=<token>`. The Unix socket is a separate root-only (`0600`) channel used by real Docker clients.

Handshake JSON (`engine-data/engine.json`, mode 0600, owned by app UID):

```json
{
  "version": "Docker 29.10.2 (source-patched Moby dockerd)",
  "apiVersion": "1.58",
  "listenAddr": "127.0.0.1:<ephemeral>",
  "token": "<64 hex chars>",
  "unixSocket": "/data/user/0/io.dockerdroid.ai/files/docker-engine/docker.sock",
  "dataDir": "/data/user/0/io.dockerdroid.ai/files/docker-engine/data",
  "pid": 12345,
  "startedAt": "2026-12-28T11:40:59Z"
}
```

Routes:

- `GET /v1/info` — Docker `/info` + `/version` summary, storage stats, architecture/OS, native-Docker flags, container/image/volume counts, diagnostics checks (`ok`, `severity` of `ok`/`warn`/`fail`, `detail`, `fix`), features.
- `GET /v1/images`, `POST /v1/images/pull`, `POST /v1/images/remove`, `POST /v1/images/prune`, `POST /v1/images/build`, `GET /v1/images/inspect?ref=`, `GET /v1/images/history?ref=`, `POST /v1/images/tag`, `POST /v1/images/push`, `GET /v1/images/save?ref=`, `POST /v1/images/load`.
  - Pull forces `platform=linux/arm64` and rejects explicit non-arm64 platforms. Registry auth from `auth.json` is sent as `X-Registry-Auth`.
  - Save streams Docker `/images/{ref}/get` tar output with a sanitized suggested filename (`image-<ref>.tar`). Load accepts a docker-save tar stream up to 4 GiB (`?quiet=1` supported), parses Docker's JSON progress stream, and returns `{output, loaded}` with up to 200 progress lines and deduplicated loaded refs; both time out after 15 minutes.
  - Prune takes optional `{"danglingOnly":bool}` (default true), sends Docker `/images/prune` with `filters={"dangling":{"true":true}}` or `{"dangling":{"false":true}}` so default/prune-all semantics match the Docker CLI, and returns `{deleted,reclaimedBytes,danglingOnly}` with deleted refs deduplicated (preferring `Untagged` over `Deleted`).
  - Inspect returns curated metadata for an image tag or ID (`id`, `repoTags`, `repoDigests`, `created`, `size`, platform fields, author/comment and config entrypoint/cmd/workdir/user/exposedPorts/labels); image Env is deliberately omitted so baked secrets are not exposed to the client. Missing images return 404.
  - Tag takes `{"source","target"}`. `target` must be a repository tag (digest targets are rejected) and defaults to `:latest` when no tag is given; Docker `/images/{source}/tag` is called and the updated image summary is returned. Missing source images return 404.
  - Build takes `context` (virtual path under `/workspace` or `/compose`, default `/workspace`), `dockerfile` (relative path inside the context, default `Dockerfile`), `tags` (1–16 required image tags), optional `buildArgs` (map of valid env-style names to values), `labels`, `target`, `network`, `extraHosts` (up to 64 `host:ip`/`host-gateway` entries), `shmSizeBytes` (up to 1 TiB), `noCache`, `pull`, and `load` (default true). Paths reject `..`, symlink escapes and non-directory contexts; the staged `docker-buildx` runs `build --progress=plain --platform linux/arm64 --tag ... --file ... --build-arg ... --label ... --add-host ... --network ... --shm-size ... --target ... --no-cache --pull --load .` in the context directory against `DOCKER_HOST=unix://<runtimeDir>/docker.sock`, with a 15-minute timeout, and returns `{output, tags}` (output capped at 64 KiB; failures include up to 8 KiB of tail).
- `GET /v1/containers?all=1`, `POST /v1/containers`, `GET /v1/containers/{ref}`, `POST /v1/containers/{ref}/start|stop|restart|pause|unpause|kill`, `DELETE /v1/containers/{ref}?force=1&volumes=1`.
  - Pause/unpause proxy Docker `/containers/{ref}/pause|unpause`; invalid state transitions (already paused, not paused, not running) and Docker conflicts return 409.
  - `GET /v1/containers/{ref}/stats` reads Docker `/containers/{ref}/stats?stream=false` and returns `{stats:{cpuPercent, memoryUsage, memoryLimit, memoryPercent, networkRx, networkTx, blockRead, blockWrite, pids}}`: CPU uses the Docker delta/online-CPU formula, memory subtracts `total_inactive_file`/`inactive_file`/`cache`, network and block counters are summed, percentages rounded to 2 decimals, and `pids` falls back to the live `top` row count when cgroup `pids_stats` is unavailable (observed on the test kernel).
  - `GET /v1/containers/{ref}/top` maps Docker `/containers/{ref}/top` to `{processes:{titles, processes}}`; missing containers return 404 and stopped containers return Docker's 409.
  - Create takes `image`, `name`, `pullIfMissing`, `binds`, `ports`, `env`, `labels`, `agent`, `overrideEntrypoint`, `entrypoint`, `overrideCmd`, `cmd`, `workdir`, `hostname`, `domainname`, `user`, `networkMode`, `restartPolicy`, `tty`, `openStdin`, `macAddress`, `expose` (guest-only port specs/ranges, max 1024 expanded), `volumesFrom` (`container[:ro|rw]`), `cgroupnsMode` (`private`/`host`), plus advanced options: `memoryBytes`/`memoryReservationBytes`/`memorySwapBytes` (positive bytes or `-1` unlimited for swap), `memorySwappiness` (`-1` default or 0–100), `cpuShares` (0 or 2–262144), `nanoCpus`, `cpuPeriod` (0 or 1000–1000000 µs), `cpuQuota` (0, `-1` unlimited or ≥1000 µs), `cpusetCpus`/`cpusetMems` (number/range lists), `blkioWeight` (0 or 10–1000), `pidsLimit`, `capAdd`/`capDrop`, `groupAdd`, `logDriver`/`logOptions`, `healthcheck` (`test`: `CMD`/`CMD-SHELL`/`NONE`; optional `intervalSeconds`/`timeoutSeconds`/`startPeriodSeconds` 0–86400 and `retries` 0–1000), `readOnlyRootfs`, `autoRemove`, `privileged`, `init`, `extraHosts`, `dns`, `sysctls`, `tmpfs`, `devices`, `securityOpt`, `ipcMode`, `pidMode`, `utsMode`, `shmSizeBytes`, `stopSignal`, `stopTimeout`, `networkAliases` and `ipv4Address` (aliases/static IP require a user-defined network; MAC requires bridge or a user-defined network and all map to `NetworkingConfig.EndpointsConfig`). `ports` entries use `[hostIP:]hostPort:containerPort[/tcp|udp|sctp]` (IPv6 host IPs in brackets); ports must be `1`–`65535`, host IPs must parse, duplicate container ports and conflicting host port/protocol bindings are rejected with 400, and the parsed values populate Docker `ExposedPorts` and `HostConfig.PortBindings`. Inspect exposes configured bindings via `HostConfig.PortBindings` when `NetworkSettings.Ports` is empty (not started/stopped) and deduplicates wildcard IPv4/IPv6 bindings. `restartPolicy` accepts `no`/empty, `always`, `unless-stopped`, or `on-failure[:max-retries]` (`max-retries` 0–1000, only valid with `on-failure`) and maps to `HostConfig.RestartPolicy`; inspect/list expose the compact label (`no` omitted) and paused inspect reports `state:"paused"`/`status:"Paused"`. Inspect also returns health state and recent health log entries, healthcheck config, OOMKilled/error/PID, TTY/stdin, domain name/MAC, exposed ports/volumes-from, memory reservation/swap/swappiness, CPU shares/period/quota/sets, block I/O weight, cgroup namespace mode, supplementary groups, log config, sorted network addresses and endpoint aliases. Update accepts restart policy, memory limit/reservation/swap/swappiness, CPU shares/limit/period/quota/sets, block I/O weight and PIDs limit.
  - It automatically adds binds unless already present: `<bin>/docker:/usr/local/bin/docker:ro`, `<bin>/docker-compose:/usr/local/libexec/docker/cli-plugins/docker-compose:ro`, `<bin>/docker-buildx:/usr/local/libexec/docker/cli-plugins/docker-buildx:ro`, `<sock>/docker.sock:/var/run/docker.sock`; adds `DOCKER_HOST=unix:///var/run/docker.sock` unless supplied; stores `agent` as label `dockerdroid.agent`.
  - Container responses include `composeProject` and `composeService` from labels `com.docker.compose.project`/`com.docker.compose.service` (list entries include them too), plus `ports` (published/exposed port strings), `mounts` (type/name/source/destination/mode/rw), `startedAt`, `finishedAt` and `restartCount` from inspect.
- `GET /v1/compose/projects`, `GET /v1/compose/projects/{name}`, `PUT /v1/compose/projects/{name}`, `DELETE /v1/compose/projects/{name}`, `POST /v1/compose/projects/{name}/up|down|start|restart|stop|kill|pause|unpause|pull|build|create|scale|validate`, `GET /v1/compose/projects/{name}/config|top|logs`.
  - Managed projects are stored as `<runtimeDir>/compose/<name>.yaml` (file `0600`, dir `0700`, max 256 KiB); project names match `^[a-z0-9][a-z0-9_-]{0,62}$`. Projects are also derived from running/stopped containers carrying Compose labels; their config file from `com.docker.compose.project.config_files` is accepted only if it resolves inside `<runtimeDir>` or the configured workspace root.
  - `up` accepts optional `{"pull","build","forceRecreate"}` body flags; `down` accepts `{"removeVolumes","removeImages"}` where `removeImages` is `local` or `all` (`--rmi`); `build` accepts `{"noCache","pull"}`; `kill` accepts optional `{"signal"}` (validated stop signal; default SIGKILL) and runs `compose kill --signal` or, when an external project has no readable config file, kills running labeled containers via the Docker API; `create` runs `create`; `config` (`GET`) returns resolved `docker compose config` YAML; `top` (`GET`) returns `docker compose top`; `start`/`pull`/`restart`/`stop`/`pause`/`unpause`/`scale`/`validate` run the matching Compose commands. The helper runs with `DOCKER_HOST=unix://<sock>`, `HOME=<runtimeDir>`, the staged binary directory on `PATH`, and a timeout suited to the command (10 minutes default, 15 minutes for build/up). If an external project's config file is unavailable, `start` falls back to starting its created/exited/dead labeled containers via the Docker API, and `down` falls back to stopping/removing labeled containers and project networks via the Docker API (volumes kept, with an output note when image removal was requested).
- `GET /v1/volumes`, `POST /v1/volumes`, `DELETE /v1/volumes/{name}?force=0|1`, `POST /v1/volumes/prune`, `GET /v1/volumes/{name}/archive`, `PUT /v1/volumes/{name}/archive`.
  - Volume create takes `{"name","driver"}` (name validated against Docker's volume-name rule, driver defaults to `local`), calls Docker `/volumes/create`, and returns the created `volume`. The list includes `name`, `driver`, `mountpoint`, `createdAt`, labels, Compose `project`, `inUse` and `usedBy` (deduplicated container names) computed from all containers' volume mounts. Prune returns `deleted` names and `reclaimedBytes`.
  - `GET /v1/volumes/{name}/archive` streams a tar archive of an existing local-driver volume's `<dataRoot>/volumes/<name>/_data` directory with a sanitized `volume-<name>.tar` filename; non-local drivers and missing volumes return an error. `PUT /v1/volumes/{name}/archive` accepts a tar or gzip-compressed tar stream up to 4 GiB and extracts it into that volume directory. Entry names must be relative and `..`-free; absolute paths, escaping symlinks/hard links, extraction through a symlink parent directory and empty archives are rejected, while regular files, directories and in-volume links are restored.
- `GET /v1/networks`, `POST /v1/networks`, `DELETE /v1/networks/{name}`.
  - Network list calls Docker `/networks` and inspects each network so it includes `name`, `id`, `driver`, `scope`, `createdAt`, `internal`, `attachable`, `ipv6`, `builtin`, `ipam` (`subnet`/`gateway`), connected `endpoints` (`id`/`name`/`ipv4`/`ipv6`/`aliases`), `usedBy`, labels, Compose `project` and options. Connect/disconnect accepts `{"container","ipv4Address","aliases","force"}` and maps aliases/static IP to Docker `EndpointConfig`.
  - Network create takes `{"name","driver","internal","attachable","subnet","gateway"}`. Names follow Docker's network-name rule and may not collide with built-ins (`bridge`/`host`/`none`); driver is `bridge` (default), `macvlan` or `ipvlan`; IPv6 is rejected on this Android setup; optional IPv4 subnet must be a canonical `/16`–`/30` network inside `172.16.0.0/12` (the range covered by rootd policy routing/NAT), and optional gateway must be an IPv4 host address inside that subnet. Create calls Docker `/networks/create` and returns the inspected `network`; duplicate names/subnets return 409.
  - Network remove rejects built-ins and maps Docker 403/409 (in use/forbidden) to 409 and missing networks to 404.
- `GET /v1/events?since=&limit=` — reads Docker's `/events` stream bounded by `since` (default: last 2 hours, capped to the last 7 days) through the current time and `limit` (default 150, max 500), returning newest-first `{events:[{type,action,actorId,actorName,image,scope,time,timeNano,attributes}],since,until}` with a filtered set of safe attributes (`name`, `image`, `exitCode`, `signal`, `type`, `execID`, `container`, Compose project/service).
- `GET /v1/containers/{ref}/logs?tail=N` — real Docker logs, demuxed for non-TTY containers and raw for TTY containers.
- `POST /v1/containers/{ref}/exec` — creates a Docker exec instance, records an in-memory session (`id`, `containerId`, `title`, `command`, `tty`, `running`, `exitCode`) and returns it. Exec start/attach happens when a WebSocket connects. Optional `user` maps to Docker exec `User`.
- `POST /v1/containers/{ref}/exec/run` — executes a non-interactive command (up to 64 args, 64 env entries, optional absolute `workdir` and `user`), returning `{output, exitCode, truncated}`. Output is capped at 2 MiB and commands time out after 120 seconds; truncation kills the exec and reports exit code `-1`.
- `GET /v1/containers/{ref}/changes` — maps Docker `/containers/{ref}/changes` to `{changes:[{path, kind, kindCode}]}` (`modified`, `added`, `deleted`).
- `GET /v1/containers/{ref}/export` — streams Docker `/containers/{ref}/export` tar output with a sanitized suggested filename (`container-<ref>.tar`; 15-minute timeout).
- `GET /v1/containers/{ref}/archive?path=<container-path>` — streams a container file or directory from Docker's archive endpoint as tar with a sanitized suggested filename; `path` must be absolute, and symlinks/traversal are resolved by Docker inside the container.
- `PUT /v1/containers/{ref}/archive?path=<container-path>` — streams a tar archive request body (up to 4 GiB) to Docker's archive endpoint to extract into the absolute container directory path; works for running and stopped containers.
- `GET /v1/sessions`, `GET /v1/sessions/{id}`, `DELETE /v1/sessions/{id}` (kills active exec process), `GET /v1/sessions/{id}/attach`.
- `POST /v1/dns` — rewrites `/data/resolv.cfg`.
- `GET /v1/auth` — lists saved registry credentials as `{credentials:[{registry, username}]}`, sorted by registry; passwords/tokens are never returned.
- `POST /v1/auth` — saves/removes registry credentials in `<runtimeDir>/auth.json` (mode 0600, JSON list `{registry, username, password}`), normalizing Docker Hub aliases. Blank username and password removes the normalized registry entry.
- `GET /v1/files/roots` — `{"roots":[{id,title,summary,documentId}]}` for `/volumes`, `/containers` and (when configured and present) `/workspace` (`/compose` is not a SAF root).
- `GET /v1/files/list?path=<virtual>` — `{"path":..., "entries":[{name,path,isDir,size,mtime}]}` for roots, named volumes, running containers, workspace, `/compose` and directories inside them. `?path=/` lists the registered roots (`/volumes`, `/containers`, `/workspace`).
- `GET /v1/files/stat?path=<virtual>` — `{"document":{...}}` metadata for a root or file.
- `GET /v1/files/content?path=<virtual>` — file bytes with HTTP `Content-Type: application/octet-stream`, `Last-Modified`, `Accept-Ranges`/`Range` support via `http.ServeContent`; directories are rejected.
- `PUT /v1/files/content?path=<virtual>` — streams request body into a temp file in the destination directory, preserves existing mode or uses `0644`, and atomically renames into place. Parent must exist; root directories and directory targets are rejected.
- `DELETE /v1/files/content?path=<virtual>` — recursive delete of a path; shared roots (`/`, `/volumes`, `/containers`, `/compose`, `/workspace`, individual volume/container roots) are protected.
- `POST /v1/files/mkdir?path=<virtual>` — creates a directory (`0755`) under an existing root; roots are protected.
- `POST /v1/files/rename` — body `{"from":...,"to":...}` renames/moves within the same storage root; cross-root moves and shared roots are rejected.
- `POST /v1/shutdown` — replies `{"ok":true}` and signals `rootd` with SIGTERM after 150 ms.

File API virtual paths map as follows: `/volumes/<volume>/...` → `<dataRoot>/volumes/<volume>/_data/...`; `/containers/<name>/...` → the running container's graph-driver `MergedDir` (resolved from Docker inspect; non-running containers are rejected); `/compose/...` → `<runtimeDir>/compose/...`; `/workspace/...` → the configured workspace root. `cleanVirtualPath()` rejects NUL and `..`; `secureJoin()` evaluates symlinks and verifies the resolved path stays within the selected physical root, including for new-file parents. Volume/container names are validated with a strict name regex. Listing `/volumes` exposes only each volume's `_data` directory, not Docker's volume metadata.

The bridge translates between the app's simplified JSON and the real Docker Engine API (`dockerd` HTTP API v1.51 on the Unix socket). Exec attach uses a raw HTTP Upgrade/hijack-style connection to `/exec/{id}/start`, strips Docker's 8-byte stream multiplexing headers for non-TTY output, and resizes TTY execs via `/exec/{id}/resize`.

### WebSocket PTY protocol

Client → server JSON messages:

- `{"type":"input","data":"<base64>"}`
- `{"type":"resize","cols":N,"rows":M}`

Server → client JSON messages:

- `{"type":"data","data":"<base64>"}`
- `{"type":"exit","code":N}` (also emitted when the client disconnects, killing the exec process)
- `{"type":"error","message":"..."}`

The app's `EngineApi` builds the attach URL with the session token; the WebView bootstraps xterm.js and exposes input/resize/reconnect/clear plus clipboard/modifier/selection reporting to Kotlin through `AndroidTerminal`. `terminal.html` translates touch input into left clicks, long-press drag mouse events/selection, and wheel or scrollback scrolling without focusing the hidden textarea or requesting the IME; the toolbar **Keyboard** button is the only path that calls `focusTerminalInput()` and `showSoftInput()` to raise the soft keyboard. It registers an OSC 52 handler for OpenCode's copy action and applies one-shot sticky Ctrl/Alt/Shift modifiers to soft-keyboard input and special-key sequences. Terminal fitting computes character columns from the full pane width (reclaiming FitAddon's 14 px hidden-scrollbar reserve) and centers leftover sub-cell width via CSS while the background remains full-bleed. Assistant shell tabs carry a one-shot `prefill` draft through `TerminalController`; `terminal.html` waits for the provider TUI's alternate-screen mode to settle, types the draft as fast per-chunk simulated keystrokes with newlines sent as LF/Ctrl+J instead of Enter (never bracketed paste, retrying after clearing backspaces if a startup dialog swallowed it), and reports completion through `reportPrefillComplete` so Kotlin clears the pending draft. Fullscreen is coordinated through `TerminalController.fullscreen`.

## Containers, binds and Assistant

Containers are real OCI containers executed by `runc` under `containerd` with `overlay2` storage and cgroup limits. Patched `dockerd` omits PID/IPC namespaces and `/dev/mqueue`, and the daemon passes `--seccomp-profile=unconfined`; the mount, UTS, network and cgroup namespaces and capability dropping remain active.

- Bind mounts are host paths (e.g. `/storage/emulated/0/...` or the default app external files workspace root). Named volumes are managed by Docker under the data root.
- Because containers share the host `docker.sock`, container-to-`dockerd` operations are sibling-container operations against the same daemon, not a nested daemon. The injected real `docker` CLI and Compose/Buildx plugins use `DOCKER_HOST=unix:///var/run/docker.sock`.
- Mounting the workspace at the same absolute path inside a container makes nested bind mounts like `-v "$PWD:/data"` resolve to the same host path; rootd does not need path translation.
- Host-side Docker Compose and Buildx work with `HOME=<runtimeDir>` (for example `/data/user/0/io.dockerdroid.ai/files/docker-engine`) because `rootd` creates `.docker/cli-plugins/docker-compose` and `docker-buildx` relative to that runtime directory; `DOCKER_HOST` points at `<runtimeDir>/docker.sock`.
- The app's **Compose** section stores managed project YAML files in `<runtimeDir>/compose` and invokes the staged `docker-compose` binary directly with `DOCKER_HOST=unix://<runtimeDir>/docker.sock`, `HOME=<runtimeDir>`, and `COMPOSE_ANSI=never`/`NO_COLOR=1`. Managed files are exposed read/write through the `/compose` virtual path in the in-app file browser and file API (not as a separate SAF root); editing them does not require restarting the engine. **Volumes** reads `/volumes` from the Docker API and combines it with container mounts to report in-use state; prune calls Docker's `/volumes/prune` (unused volumes only). **Networks** reads/creates/removes Docker networks; custom bridge subnets are restricted to the `172.16.0.0/12` range that rootd's routing and MASQUERADE rules cover.

### Managed assistant container (`Assistant.kt`, `AssistantScreen.kt`)

The Assistant tab is optional (provider `none` disables the tab's controls and the floating action) and provisions a per-provider container:

- Providers/presets:
  - **OpenCode**: image `ghcr.io/anomalyco/opencode:2.7.0`, name `opencode`, volume `opencode-root`, workspace `<workspaceRoot>/opencode`, TUI `["opencode"]`, login `["opencode","auth","login"]`. Upstream publishes OpenCode 2.x under versioned tags while the stale `:latest` tag still resolves to 1.x, so the default uses the current official versioned image (tracked by Renovate); stored legacy `ghcr.io/anomalyco/opencode:2.6.7` and `ghcr.io/anomalyco/opencode:latest` defaults are migrated to it while custom tags are preserved.
  - **Codex**: image `ghcr.io/openai/codex-universal:latest`, name `codex`, volume `codex-root`, workspace `<workspaceRoot>/codex`, TUI `["codex"]`, login `["codex","login","--device-auth"]`.
  - **Claude**: image `node:latest`, name `claude`, volume `claude-root`, workspace `<workspaceRoot>/claude`, TUI/login install `@anthropic-ai/claude-code` into `/root/.local` on first run then exec `claude` with `PATH=/root/.local/bin:...`. Stored legacy `node:22-bookworm-slim` defaults are migrated to `node:latest` while custom image tags are preserved.
- All provider images, container names and default workspaces are editable and persisted per provider; OpenCode keeps its legacy preference keys.
- Request: `entrypoint: []`, `overrideEntrypoint: true`, `cmd: ["sh","-c","while true; do sleep 3600; done"]`, `overrideCmd: true`, `workdir: <workspace>`, env `HOME=/root`, `TERM=xterm-256color`, `COLORTERM=truecolor`, binds `<workspaceRoot>:<workspaceRoot>` (plus the provider default workspace and selected quick-launch workdir when outside it), the provider volume at `/root`, label/agent `<provider id>`, `pullIfMissing: true`.
- Provisioning removes an existing container of the same name (without deleting volumes), creates the workspace directory and provider auto-loaded guidance if needed, creates and starts the container.
- General guidance is written into `<defaultWorkspace>/AGENTS.md` as a managed block, preserving surrounding user content; OpenCode and Codex load it directly, and `CLAUDE.md` gets a one-time `@AGENTS.md` import (preserving existing Claude instructions) so Claude loads the same file. The old `.dockerdroid/assistant-context.md` file is removed when guidance is refreshed. Guidance covers the mounted Docker socket, `docker`/Compose/Buildx availability, arm64-only builds, workspace path mapping, and resource/cleanup/destructive-action rules.
- Quick launch from a resource card/detail **Assistant** action has no dialog and no workspace/provider selector: it always uses the provider's configured default workspace, updates the auto-loaded guidance, creates/starts the provider container as needed, and directly execs the provider TUI in that default workspace with no auto-submitting prompt arguments or environment context-file variable. Once the TUI has entered full-screen mode, `terminal.html` types the inline resource-specific context (with a default task line) into the editable composer as fast simulated keystrokes, using Ctrl+J/LF for newlines so nothing submits and no paste blob is shown; the user can see, edit or extend it before sending. Changing the assistant or its workspace happens only in the Assistant tab. Docker, Compose, Buildx and the host socket stay available so the assistant can inspect, fix, update or remove the selected resource as requested.
- For **OpenCode**, the Session card's **Cleanup sessions** action opens a compact dialog that lists top-level sessions through the container's `opencode api session.list` (cursor-paginated) and filters them by age (7 days, 30 days, 90 days, or all) using `time.updated`/`time.created`; a stopped container is started first, candidates are counted without showing session content, and deletion requires explicit confirmation before calling `opencode api session.remove --param sessionID=<id>` per session. Credentials and configuration under `/root` stay in the persistent volume; deleting sessions removes their messages/parts so SQLite can reuse freed pages without unbounded database growth. Failures report the API error without touching credentials.
- Because `rootd` injects the Docker CLI, Compose/Buildx plugins and socket, every assistant container can manage sibling containers, build images and run Compose projects from the workspace directly.
- The Session card's **More → Update image** action is opt-in and never runs automatically on start/open; confirming pulls the configured image tag (for example the pinned official OpenCode `:2.7.0` tag) and recreates the container with the existing workspace binds and provider volume. The app does not query registries directly; Docker's normal pull handles tag updates, while Renovate updates the default image tag in source, so no update cache or registry API client is needed.
- With **Developer mode** enabled, OpenCode's Assistant tab also shows a **Dev session** card for the rootd-managed secure session (`/root/.dockerdroid-secure-session/client.log` in the configured container): repository/workflow/ref/port, GitHub token and vault key fields, an enable switch and **Save**/**Logs**/**Restart**/**Disable & forget** actions. The card polls `/v1/secure-session/status` for configuration and state only (no inline log viewer); **Logs** opens a standard live log tab in **Terminal** backed by `GET /v1/secure-session/logs?tail=…`, which tails and redacts the session log through rootd with the same copy/share/pause/resume/scrollback controls as other log tabs. When staging the session client, rootd also installs the bundled `opencode-recovery-nav` TUI/RPC plugin into the container's `/root/.config/opencode/plugin/recovery-nav` so recovered-session navigation RPCs work on Android just like on desktop.

## Asset build pipeline

`scripts/runtime-pins.env` is the single source of truth for upstream versions, the Moby/runc commits and source archive checksums. `scripts/refresh-runtime-pins.py` resolves the runc tag commit and refreshes checksums (or checks them with `--check`). `.github/renovate.json5` matches the branch-automerge policy (`automergeType: branch`, dependency dashboard, error PRs) and wires the runtime/version pins, the Moby `master` commit, default assistant container images and standard Gradle/Go/Actions dependencies to Renovate; GitHub Actions stay digest-pinned. `.github/workflows/refresh-runtime-pins.yml` runs on `renovate/**` pushes, installs the aarch64 cross tools (`gcc-aarch64-linux-gnu`, `gperf`), refreshes derived pins/checksums, rebuilds all bundled runtime assets/notices/checksums and pushes the result back to the Renovate branch. `.github/workflows/ci.yml` runs on all branches (including Renovate branches) and pull requests, runs **rootd** tests, verifies tracked checksums, pins and that bundled asset notices match the current pins, and builds the release APK.

`scripts/build-docker-assets.sh` reads `scripts/runtime-pins.env` and is the reproducible full asset build:

1. Fetches pinned inputs with SHA-256 verification:
   - Docker 29.10.2 static ARM64 bundle (`docker`, `docker-proxy`, `docker-init`)
   - containerd 2.4.4 static ARM64 release (`containerd`, `containerd-shim-runc-v2`)
   - runc 1.6.1 source at commit `37b7bd4ed6b544b5fe01ef2787252aff23531f21`
   - libseccomp v2.6.2 source (cross-built static arm64 library for runc)
   - Docker Compose v5.8.1 `docker-compose-linux-aarch64`
   - Docker Buildx v0.39.1 `buildx-v0.39.1.linux-arm64`
   - Go 1.27.5 `linux-amd64` toolchain
   - `@xterm/xterm` 6.0.0 and `@xterm/addon-fit` 0.11.0 npm tarballs
   - tini v0.19.0 license text
2. Patches Go's `net/dnsclient_unix.go` to read `/data/resolv.cfg`.
3. Extracts pinned Moby source commit `21e3f5ed3f80b7a60086050a725a130227d4bffc`, applies `scripts/patches/moby.patch`, and builds static ARM64 `dockerd` with tags `grpcnotrace netgo osusergo static_build nri_no_wasm` and fixed version metadata (`29.10.2`, commit, build time).
4. Cross-builds static arm64 libseccomp from the pinned source into the asset cache, then builds static PIE ARM64 `runc` from the pinned source with `CGO_ENABLED=1`, the `seccomp` tag and `RUNC_BUILDTAGS=-libpathrs` (the upstream static release's libpathrs segfaults on Android's 4.19 kernel) using `aarch64-linux-gnu-gcc` and a generated pkg-config path; accepts a prebuilt `RUNC_BIN` override.
5. Stages upstream ARM64 binaries; byte-patches `/run/containerd` → `/data/local/tmp` (15 bytes) in `containerd` and `containerd-shim-runc-v2`; copies the Compose and Buildx binaries.
6. Builds `rootd` via `scripts/build-rootd.sh` (`-trimpath -buildvcs=false -ldflags '-s -w -X main.version=...'`), installs it to `assets/docker/rootd`.
7. gzip-compresses each Docker binary with `gzip -9 -n` into `app/src/main/assets/docker/assets/<name>.bin`.
8. Copies xterm.js files into `app/src/main/assets/xterm/`.
9. Writes license texts, `THIRD_PARTY_NOTICES.md` (including exact binary SHA-256s and source checksums) and `checksums.sha256` for every file under `app/src/main/assets/docker/`.

`scripts/build-rootd.sh` alone can rebuild `rootd` when only the Go helper changed; the full script also refreshes checksums/notices. `.cache/` holds fetched sources/build artifacts and is gitignored; generated assets under `app/src/main/assets/` are tracked.

## Testing

- Host build checks: `scripts/build-docker-assets.sh` verifies input checksums and reproduces deterministic asset outputs; `scripts/refresh-runtime-pins.py --check`, `scripts/build-rootd.sh`, `go test ./...` and `./gradlew :app:assembleRelease` verify pins and compile/test the helper and APK. `.github/workflows/ci.yml` runs these checks in CI.
- Automated UI smoke checks: `scripts/ui-smoke.sh` installs the APK on a connected device or emulator, walks every app tab, verifies key UI text, opens terminal and font controls/dialogs, captures screenshots and fails on app crashes or `FATAL EXCEPTION` logcat entries. CI runs it on a headless x86_64 API 28 emulator and uploads the screenshots as an artifact. `scripts/ui-smoke.sh --rooted` additionally verifies the engine reaches **Running**, opens a running container shell and live logs when run on a rooted ARM64 device. `.github/workflows/rooted-device.yml` runs the rooted flow on a self-hosted ARM64 device runner on demand; the standard hosted runners cannot run the arm64 binaries or provide root. On pushes to `main`, CI runs `scripts/update-readme-screenshots.sh` against the emulator smoke screenshots and commits the curated WebP gallery under `docs/screenshots/` (with `docs/screenshots/**` excluded from push CI triggers so the refresh commit does not loop).
- On-device verification ran on a rooted physical ARM64 Android device (LineageOS 24 / Android 17, APatch/KernelPatch, arm64) with the app-launched engine. End-to-end scripts exercised the token-protected API and the real Docker CLI/Compose: `/v1/info` diagnostics, auth save/clear, arm64 pull and amd64 rejection, container create/start/stop/restart/kill/remove, logs, TTY/non-TTY exec with WebSocket attach/resize/kill, workspace writes, published port reachability through `docker-proxy` (including create-dialog host/container/protocol mappings), container stats/top monitoring (including cgroup PIDs fallback and stopped-container rejection), container pause/unpause with 409 state-conflict handling, restart-policy create/inspect validation, dangling/all image prune with in-use image preservation, bridge DNS/https, `docker build`, host Compose up/logs/down, nested `docker run`/Compose inside containers, same-path workspace binds, custom network create/attach/list/remove with gateway and internet reachability, Buildx builds through `/v1/images/build`, image inspect/tag with curated metadata and tag validation, the OpenCode container with copied host auth, injected CLI/Compose/socket and nested Docker, and a provider-assistant-shaped container verifying workspace-root/workdir binds, auto-loaded `AGENTS.md` guidance with the `CLAUDE.md` import, and Docker/Compose/Buildx injection and same-path writes. JVM unit tests cover assistant presets, inline editable resource prompts, managed `AGENTS.md`/`CLAUDE.md` merging and workspace guidance writes.
- Storage/cleanup verification: app-private runtime operation (`filesDir/docker-engine`), legacy `/data/local/tmp/dockerdroid` migration/removal, and `pm clear io.dockerdroid.ai` recovery. After clear-storage, device checks confirmed no `rootd`, `dockerd`, `containerd`, shim or container processes, no `/docker/` cgroup processes, no runtime mounts or overlay entries left in `/sys/fs/cgroup/docker`, no `files/docker-engine`, app `files/`, legacy runtime or `/data/resolv.cfg`, and the app recreated its data directory cleanly.
- SAF verification on device with `content query`/`content read`/`content write`: `queryRoots` returned volumes/containers/workspace, workspace children listed with correct `_display_name`/`_size`/MIME type, `saf-test.txt` read and write round-trip persisted through the proxy file descriptor upload path, and nested `opencode/demo/index.html` was visible.
- There is no Android emulator path or host-side fake guest runtime: real container tests require a rooted arm64 device with Docker binaries installed.
