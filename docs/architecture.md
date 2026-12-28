# Architecture

DockerDroid AI is a single Android app (Kotlin/Compose frontend + foreground service) and a privileged Go helper (`rootd`) that runs **real Docker Engine** (`dockerd` + `containerd` + `runc` + `docker-proxy`) natively on ARM64 (`linux/arm64`). There is no CPU emulation, binary translation, custom container runtime or Docker CLI clone.

```text
┌─────────────────────────────────────────────────────────────────────┐
│ Android app (io.dockerdroid.ai, minSdk 26, targetSdk 28)            │
│                                                                     │
│ Compose UI: Dashboard Images Containers Agent Terminal Settings     │
│        │                                                            │
│        ├─ EngineService (foreground service + notification)         │
│        ├─ EngineController (launches/monitors rootd via su)         │
│        ├─ RuntimeInstaller (extracts rootd + compressed Docker bins)│
│        ├─ EngineApi (loopback HTTP + WebSocket, bearer token)       │
│        └─ WebView + xterm.js terminal (assets/xterm)                │
└───────────────┬─────────────────────────────────────────────────────┘
                │ su -c "exec rootd ..." + loopback HTTP/WS API
┌───────────────▼─────────────────────────────────────────────────────┐
│ rootd (static Go linux/arm64, runs as Android root)                 │
│  nsenter re-exec into init mount namespace                          │
│  stage/verify assets → start dockerd → network + DNS + CA setup     │
│  token-protected 127.0.0.1 API bridge (handshake in engine-data)    │
│  /v1/info diagnostics · container/image/exec wrappers · auth store  │
└───────────────┬─────────────────────────────────────────────────────┘
                │ real Docker Engine API on Unix socket (0600)
┌───────────────▼─────────────────────────────────────────────────────┐
│ dockerd 29.10.2 (source-patched Moby v2, static arm64)              │
│  ├─ containerd 2.4.4 + containerd-shim-runc-v2 (path-patched)       │
│  ├─ runc 1.6.1 (OCI containers, shared PID/IPC, seccomp unconfined) │
│  ├─ overlay2 storage + bridge docker0 + docker-proxy                │
│  └─ container binds: /usr/local/bin/docker, compose plugin, socket  │
└─────────────────────────────────────────────────────────────────────┘
```

## Bundled runtime components

| Component | Version | Notes |
| --- | --- | --- |
| `rootd` | 2.1.0 | This project's helper (`rootd/`), static Go arm64 |
| `dockerd` | 29.10.2 | Rebuilt from pinned Moby commit `21e3f5e` with `scripts/patches/moby.patch` + patched Go stdlib resolver |
| `containerd`, `containerd-shim-runc-v2` | 2.4.4 | Upstream containerd static ARM64 release with `/run/containerd` → `/data/local/tmp` byte patch |
| `runc` | 1.6.1 | Rebuilt from pinned upstream runc commit without libpathrs (the official static release crashes on Android 4.19), static PIE with libseccomp |
| `docker` CLI, `docker-proxy` | 29.10.2 | Stock Docker static bundle binaries |
| `docker-init` | 0.19.0 | tini, stock Docker static bundle |
| `docker-compose` | v5.8.1 | Upstream `docker-compose-linux-aarch64` |
| `@xterm/xterm`, `@xterm/addon-fit` | 6.0.0 / 0.11.0 | Vendored offline terminal UI |

All binaries are shipped in the APK under `app/src/main/assets/docker/` (Docker payloads gzip-compressed as `assets/*.bin`) with licenses, `THIRD_PARTY_NOTICES.md` and `checksums.sha256`.

## Android app

Package `io.dockerdroid.ai`.

### Runtime extraction (`RuntimeInstaller.kt`)

`RuntimeInstaller.ensure()` runs before the engine starts and populates app-private storage (`filesDir`):

- `assets/docker/rootd` → `filesDir/bin/rootd` (mode `0700`).
- `assets/docker/assets/<name>.bin` → `filesDir/docker-runtime/assets/<name>.gz` for `dockerd`, `containerd`, `containerd-shim-runc-v2`, `runc`, `docker`, `docker-compose`, `docker-proxy`, `docker-init`.
- `assets/docker/checksums.sha256` and `THIRD_PARTY_NOTICES.md` → `filesDir/docker-runtime/` (best effort).
- All app-private extraction directories are mode `0700` and extracted files `0600`/`0700` (only the owning app UID and root can read them).
- Legacy files from older app versions (the previous `runtime` directory, `bin/dockerdroid-engine`, `filesDir/docker.sock`) are removed during extraction.

The `.bin` suffix on compressed assets is intentional: Android's asset merger auto-decompresses and renames files ending in `.gz`, so gzip payloads are stored as `.bin` and written as `<name>.gz` for `rootd` to decompress. A `.asset-stamp` containing `lastUpdateTime:versionCode` skips re-extraction until the app update time or version changes. Writes go through a temporary file and rename; missing/empty required assets fail startup.

The app targets API 28 (`minSdk 26`) so it retains legacy storage behavior and the `untrusted_app_27` / W^X exemption needed to execute the extracted `rootd` helper from app-private storage.

### Engine lifecycle (`EngineController.kt`, `EngineService.kt`)

`EngineService` is a foreground service (`specialUse`) with a low-importance notification. It keeps the engine alive while the activity is backgrounded and stops it on request/destroy.

`EngineController.startBlocking()` builds and launches:

```text
su -c 'exec ' '<filesDir>/bin/rootd' \
  --app-dir '<filesDir>' \
  --handshake '<filesDir>/engine-data/engine.json' \
  --pid-file '<filesDir>/engine-data/rootd.pid' \
  --uid '<app uid>' \
  [--dns '<configured servers>']
```

Arguments are shell-quoted for `su`. `su` comes from the device's root manager:

- **Magisk / KernelSU**: show a superuser prompt; grant access to DockerDroid AI.
- **APatch**: has no interactive `su` prompt. The app's UID/package must be allowlisted in APatch's Superuser package list (for example via the APatch manager, or an entry such as `io.dockerdroid.ai,0,1,<uid>,0,u:r:magisk:s0` in `/data/adb/ap/package_config` followed by reloading APatch's uid listener) before starting the engine. Without it, non-allowlisted app UIDs cannot execute `/system/bin/su`.

`rootd` writes `engine-data/engine.json` (JSON handshake, mode 0600, owned by the app UID) once its API bridge is listening. The controller waits up to 120 s for a valid handshake, verifies `GET /v1/info` over the authenticated loopback API, and reports `Running`. `rootd` stdout/stderr is streamed into the UI log tail and `engine-data/engine.log`. If startup fails or the process exits, the controller cleans up stale `rootd`/handshake files and reports an error including root-manager hints and the log tail. On stop, it calls `POST /v1/shutdown`, waits up to 20 s, and falls back to TERM/KILL through `su`.

### API client (`EngineApi.kt`)

`EngineApi` uses the loopback address and random bearer token from the handshake:

- HTTP requests set `Authorization: Bearer <token>`.
- WebSocket attach uses `ws://<listenAddr>/v1/sessions/<id>/attach?token=<token>` (also accepted via bearer header).
- It covers info/diagnostics, images, containers, exec sessions, logs, DNS, registry auth and shutdown.

### UI tabs

- **Dashboard**: engine status, loopback API address/PID, runtime summary (architecture, emulation disabled, bridge networking, counts, storage), real-Docker reason, diagnostics, and constraints/limitations.
- **Images**: pull native arm64 images, list and remove images.
- **Containers**: list/create/start/stop/restart/remove containers, view logs, open a shell in **Terminal**. The create form accepts image, name, command/entrypoint overrides, workdir, env, binds, labels, agent label and pull-if-missing.
- **Agent**: configure and provision the managed OpenCode container, open the OpenCode TUI or shell into it.
- **Terminal**: WebView xterm.js connected over the WebSocket PTY with an extra-key toolbar; reconnect/clear controls.
- **Settings**: auto-start, workspace root, storage/all-files permissions, DNS, registry credentials, engine log tail, bundled-component provenance and warnings.

## `rootd` helper

`rootd` is a static Go binary (`CGO_ENABLED=0 GOOS=linux GOARCH=arm64`) with no dependency on the Android framework.

### Startup and mount-namespace handling

1. `ensureHostMountNamespace()` compares `/proc/self/ns/mnt` with `/proc/1/ns/mnt`. App-launched processes live in a private mount namespace; when they differ, `rootd` re-execs itself via `/system/bin/nsenter -t 1 -m -- <rootd> <original args>` with `DOCKERDROID_HOST_MNT=1` in the environment. This keeps the PID and runs `rootd` (and its `dockerd`/`containerd` descendants) in PID 1's mount namespace, which OCI/runc containers require. A second attempt that still differs fails explicitly.
2. Parses flags `--app-dir`, `--handshake`, `--pid-file`, `--uid`, `--dns`; verifies effective UID is 0; calls `escapeAppCgroup()`, which moves rootd to the root cgroup (`/sys/fs/cgroup/cgroup.procs`) if it is still in an Android `/apps/uid_*/pid_*` cgroup. This keeps `rootd`, `dockerd`, `containerd`, shims and containers outside ActivityManager's `PhantomProcessList` scan (which only reads the app cgroup and would otherwise kill >32 child processes and the app). Creates `/data/local/tmp/dockerdroid` and subdirectories `bin`, `data`, `exec`, `plugins`, `tmp` with mode `0700`.
3. Stops stale `rootd` and `dockerd`/`containerd` PIDs recorded in the PID files. Writes `/data/local/tmp/dockerdroid/rootd.pid` and the app-owned `--pid-file`; removes any stale handshake.
4. Stages and decompresses Docker binaries into `/data/local/tmp/dockerdroid/bin` (gzip size checked via the footer ISIZE field to skip unchanged files; atomic write + rename + chmod 0755). Creates `~/.docker/cli-plugins/docker-compose` symlink under the runtime dir for host-side Compose with `HOME=/data/local/tmp/dockerdroid`.
5. Builds `cacerts.pem` from `/apex/com.android.conscrypt/cacerts/*` and `/system/etc/security/cacerts/*`.
6. Applies DNS (`--dns` or Android `net.dns1..4`, fallback `1.1.1.1`/`8.8.8.8`) to `/data/resolv.cfg`; ensures `/dev/shm` is a tmpfs if absent.
7. Installs network rules (see below) and starts the network watchdog.
8. Starts `dockerd` (see below), waits up to 90 s for the Unix socket and `/_ping`, then chmods the socket to `0600`.
9. Starts the API bridge on `127.0.0.1:0`, writes the handshake, and waits for SIGTERM/SIGINT/SIGHUP or unexpected `dockerd` exit.
10. Shutdown kills running containers via the Docker API, stops `dockerd`/containerd, closes sessions, removes policy/iptables rules and `docker0`, removes handshake/socket/PID files.

### Docker daemon (`runtime.go`)

`startDockerd()` runs:

```text
/data/local/tmp/dockerdroid/bin/dockerd \
  --data-root /data/local/tmp/dockerdroid/data \
  --exec-root /data/local/tmp/dockerdroid/exec \
  --pidfile /data/local/tmp/dockerdroid/dockerd.pid \
  --host unix:///data/local/tmp/dockerdroid/docker.sock \
  --storage-driver=overlay2 \
  --bridge=docker0 \
  --iptables=false --ip6tables=false \
  --ip-forward=true --ip-masq=true --userland-proxy=true \
  --seccomp-profile=unconfined
```

`dockerd` receives a sanitized environment: `PATH` with runtime `/system/bin` dirs, `HOME=/data/local/tmp/dockerdroid`, `TMPDIR=/data/local/tmp/dockerdroid/tmp`, `DOCKER_RAMDISK=1`, `SSL_CERT_FILE=/data/local/tmp/dockerdroid/cacerts.pem`, `DOCKERDROID_PLUGIN_ROOT=/data/local/tmp/dockerdroid/plugins`, and `DOCKERDROID_RESOLV_CONF=/data/resolv.cfg`. It runs in its own process group.

`dockerd` manages `containerd` as a child (`containerd --config /data/local/tmp/dockerdroid/exec/containerd/containerd.toml`, configuration generated by dockerd). The upstream containerd/shim 2.4.4 binaries are byte-patched so every `/run/containerd` path becomes `/data/local/tmp`, because Android has no writable `/run`. Container cgroups live under `/sys/fs/cgroup/docker/<id>`, also outside the app cgroup.

The Moby source patch (`scripts/patches/moby.patch`) makes three behavioral changes:

- Drops the default `/dev/mqueue` mount (kernel lacks POSIX mqueue support).
- Omits the IPC namespace for non-host IPC modes and always omits the PID namespace, so containers share the host IPC/PID context.
- Honors `DOCKERDROID_PLUGIN_ROOT` and `DOCKERDROID_RESOLV_CONF`, and uses `cfg.GetResolvConf()` in host/user-defined network branches.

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

`applyDNS()` writes `nameserver` lines to `/data/resolv.cfg` (mode 0644, atomic rename). The patched Go resolver and patched dockerd read it; dockerd copies it into container `/etc/resolv.conf`. `/v1/dns` rewrites the same file for new/restarted containers. TLS pulls trust the assembled Android system CA bundle via `SSL_CERT_FILE` and `/etc/ssl/certs` as appropriate.

### API bridge (`bridge.go`, `handlers.go`)

`startBridge()` listens on `127.0.0.1:0` with a random 32-byte hex bearer token. All routes except WebSocket attach require `Authorization: Bearer <token>`; attach also accepts `?token=<token>`. The Unix socket is a separate root-only (`0600`) channel used by real Docker clients.

Handshake JSON (`engine-data/engine.json`, mode 0600, owned by app UID):

```json
{
  "version": "Docker 29.10.2 (source-patched Moby dockerd)",
  "apiVersion": "1.58",
  "listenAddr": "127.0.0.1:<ephemeral>",
  "token": "<64 hex chars>",
  "unixSocket": "/data/local/tmp/dockerdroid/docker.sock",
  "dataDir": "/data/local/tmp/dockerdroid/data",
  "pid": 12345,
  "startedAt": "2026-12-28T11:40:59Z"
}
```

Routes:

- `GET /v1/info` — Docker `/info` + `/version` summary, storage stats, architecture/OS, native-Docker flags, container/image/volume counts, diagnostics checks, features.
- `GET /v1/images`, `POST /v1/images/pull`, `POST /v1/images/remove`.
  - Pull forces `platform=linux/arm64` and rejects explicit non-arm64 platforms. Registry auth from `auth.json` is sent as `X-Registry-Auth`.
- `GET /v1/containers?all=1`, `POST /v1/containers`, `GET /v1/containers/{ref}`, `POST /v1/containers/{ref}/start|stop|restart|kill`, `DELETE /v1/containers/{ref}?force=1&volumes=1`.
  - Create takes `image`, `name`, `pullIfMissing`, `binds`, `env`, `labels`, `agent`, `overrideEntrypoint`, `entrypoint`, `overrideCmd`, `cmd`, `workdir`, `tty`, `openStdin`.
  - It automatically adds binds unless already present: `<bin>/docker:/usr/local/bin/docker:ro`, `<bin>/docker-compose:/usr/local/libexec/docker/cli-plugins/docker-compose:ro`, `<sock>/docker.sock:/var/run/docker.sock`; adds `DOCKER_HOST=unix:///var/run/docker.sock` unless supplied; stores `agent` as label `dockerdroid.agent`.
- `GET /v1/containers/{ref}/logs?tail=N` — real Docker logs, demuxed for non-TTY containers and raw for TTY containers.
- `POST /v1/containers/{ref}/exec` — creates a Docker exec instance, records an in-memory session (`id`, `containerId`, `title`, `command`, `tty`, `running`, `exitCode`) and returns it. Exec start/attach happens when a WebSocket connects.
- `GET /v1/sessions`, `GET /v1/sessions/{id}`, `DELETE /v1/sessions/{id}` (kills active exec process), `GET /v1/sessions/{id}/attach`.
- `POST /v1/dns` — rewrites `/data/resolv.cfg`.
- `POST /v1/auth` — saves/removes registry credentials in `/data/local/tmp/dockerdroid/auth.json` (mode 0600, JSON list `{registry, username, password}`), normalizing Docker Hub aliases.
- `POST /v1/shutdown` — replies `{"ok":true}` and signals `rootd` with SIGTERM after 150 ms.

The bridge translates between the app's simplified JSON and the real Docker Engine API (`dockerd` HTTP API v1.51 on the Unix socket). Exec attach uses a raw HTTP Upgrade/hijack-style connection to `/exec/{id}/start`, strips Docker's 8-byte stream multiplexing headers for non-TTY output, and resizes TTY execs via `/exec/{id}/resize`.

### WebSocket PTY protocol

Client → server JSON messages:

- `{"type":"input","data":"<base64>"}`
- `{"type":"resize","cols":N,"rows":M}`

Server → client JSON messages:

- `{"type":"data","data":"<base64>"}`
- `{"type":"exit","code":N}` (also emitted when the client disconnects, killing the exec process)
- `{"type":"error","message":"..."}`

The app's `EngineApi` builds the attach URL with the session token; the WebView bootstraps xterm.js and exposes input/resize/reconnect/clear to Kotlin through `AndroidTerminal`.

## Containers, binds and OpenCode

Containers are real OCI containers executed by `runc` under `containerd` with `overlay2` storage and cgroup limits. Patched `dockerd` omits PID/IPC namespaces and `/dev/mqueue`, and the daemon passes `--seccomp-profile=unconfined`; the mount, UTS, network and cgroup namespaces and capability dropping remain active.

- Bind mounts are host paths (e.g. `/storage/emulated/0/...` or the default app external files workspace root). Named volumes are managed by Docker under the data root.
- Because containers share the host `docker.sock`, container-to-`dockerd` operations are sibling-container operations against the same daemon, not a nested daemon. The injected real `docker` CLI and Compose plugin use `DOCKER_HOST=unix:///var/run/docker.sock`.
- Mounting the workspace at the same absolute path inside a container makes nested bind mounts like `-v "$PWD:/data"` resolve to the same host path; rootd does not need path translation.
- Host-side Docker Compose works with `HOME=/data/local/tmp/dockerdroid` because `rootd` creates `.docker/cli-plugins/docker-compose` relative to that runtime directory.

### Managed OpenCode container (`AgentScreen.kt`)

The Agent tab provisions:

- Image: `ghcr.io/anomalyco/opencode:2.6.7` by default (configurable; must be native arm64). Stored legacy `ghcr.io/anomalyco/opencode:latest` preferences are migrated to the pinned tag because GHCR's `latest` still resolves to OpenCode 1.19.6.
- Name: `opencode` by default.
- Workspace: default `<workspaceRoot>/opencode`; UI shows it as an absolute host path.
- Request: `entrypoint: []`, `overrideEntrypoint: true`, `cmd: ["sh","-c","while true; do sleep 3600; done"]`, `overrideCmd: true`, `workdir: <workspace>`, env `HOME=/root`, `TERM=xterm-256color`, `COLORTERM=truecolor` plus user env, binds `<workspace>:<workspace>` and `opencode-root:/root`, label/agent `opencode`, `pullIfMissing: true`.
- Provisioning removes an existing container of the same name (without deleting volumes), creates the workspace directory if needed, creates and starts the container.
- **OpenCode TUI** creates a TTY exec session `["opencode"]` in `<workspace>` and attaches the Terminal tab; **Shell** execs `["/bin/sh"]`.
- Because `rootd` injects the Docker CLI, Compose plugin and socket, OpenCode can manage sibling containers and run Compose projects from the workspace directly.

## Asset build pipeline

`scripts/build-docker-assets.sh` is the reproducible full asset build:

1. Fetches pinned inputs with SHA-256 verification:
   - Docker 29.10.2 static ARM64 bundle (`docker`, `docker-proxy`, `docker-init`)
   - containerd 2.4.4 static ARM64 release (`containerd`, `containerd-shim-runc-v2`)
   - runc 1.6.1 source at commit `37b7bd4ed6b544b5fe01ef2787252aff23531f21`
   - Docker Compose v5.8.1 `docker-compose-linux-aarch64`
   - Go 1.27.5 `linux-amd64` toolchain
   - `@xterm/xterm` 6.0.0 and `@xterm/addon-fit` 0.11.0 npm tarballs
   - tini v0.19.0 license text
2. Patches Go's `net/dnsclient_unix.go` to read `/data/resolv.cfg`.
3. Extracts pinned Moby source commit `21e3f5ed3f80b7a60086050a725a130227d4bffc`, applies `scripts/patches/moby.patch`, and builds static ARM64 `dockerd` with tags `grpcnotrace netgo osusergo static_build nri_no_wasm` and fixed version metadata (`29.10.2`, commit, build time).
4. Builds static PIE ARM64 `runc` from the pinned source with `CGO_ENABLED=1`, the `seccomp` tag and `RUNC_BUILDTAGS=-libpathrs` (the upstream static release's libpathrs segfaults on Android's 4.19 kernel); uses `aarch64-linux-gnu-gcc` with arm64 libseccomp or a prebuilt `RUNC_BIN`.
5. Stages upstream ARM64 binaries; byte-patches `/run/containerd` → `/data/local/tmp` (15 bytes) in `containerd` and `containerd-shim-runc-v2`; copies Compose binary.
6. Builds `rootd` via `scripts/build-rootd.sh` (`-trimpath -buildvcs=false -ldflags '-s -w -X main.version=...'`), installs it to `assets/docker/rootd`.
7. gzip-compresses each Docker binary with `gzip -9 -n` into `app/src/main/assets/docker/assets/<name>.bin`.
8. Copies xterm.js files into `app/src/main/assets/xterm/`.
9. Writes license texts, `THIRD_PARTY_NOTICES.md` (including exact binary SHA-256s and source checksums) and `checksums.sha256` for every file under `app/src/main/assets/docker/`.

`scripts/build-rootd.sh` alone can rebuild `rootd` when only the Go helper changed; the full script also refreshes checksums/notices. `.cache/` holds fetched sources/build artifacts and is gitignored; generated assets under `app/src/main/assets/` are tracked.

## Testing

- Host build checks: `scripts/build-docker-assets.sh` verifies input checksums and reproduces deterministic asset outputs; `scripts/build-rootd.sh`, `go test ./...` and `./gradlew :app:assembleRelease` compile and test the helper and APK.
- On-device verification ran on a rooted physical ARM64 Android device (LineageOS 24 / Android 17, APatch/KernelPatch, arm64) with the app-launched engine. End-to-end scripts exercised the token-protected API and the real Docker CLI/Compose: `/v1/info` diagnostics, auth save/clear, arm64 pull and amd64 rejection, container create/start/stop/restart/kill/remove, logs, TTY/non-TTY exec with WebSocket attach/resize/kill, workspace writes, published port reachability through `docker-proxy`, bridge DNS/https, `docker build`, host Compose up/logs/down, nested `docker run`/Compose inside containers, same-path workspace binds, and the OpenCode 2.6.7 container with copied host auth, injected CLI/Compose/socket and nested Docker.
- There is no Android emulator path or host-side fake guest runtime: real container tests require a rooted arm64 device with Docker binaries installed.
