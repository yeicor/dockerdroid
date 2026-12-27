# Architecture

DockerDroid AI is a single Android app containing a Kotlin/Compose frontend, a static Go ARM64 engine daemon/CLI, and a patched Termux PRoot runtime. It executes `linux/arm64` container userspace natively under PRoot. There is no emulation layer.

```text
┌─────────────────────────────────────────────────────────────┐
│ Android app (io.dockerdroid.ai, minSdk 26, targetSdk 28)    │
│                                                             │
│ Compose UI: Dashboard Images Containers Agent Terminal Settings
│        │                                                    │
│        ├─ EngineService (foreground service, notification)  │
│        ├─ EngineController (starts/monitors daemon, state)  │
│        ├─ RuntimeInstaller (extracts assets → filesDir)     │
│        ├─ EngineApi (loopback HTTP + WebSocket, bearer)     │
│        └─ WebView + xterm.js terminal (terminal.html)       │
└───────────────┬─────────────────────────────────────────────┘
                │ loopback TCP API (token) / local exec
┌───────────────▼─────────────────────────────────────────────┐
│ dockerdroid-engine serve (static Go linux/arm64)            │
│  HTTP API + Unix socket + handshake engine.json             │
│  images store · containers · volumes · registry pull        │
│  Dockerfile builder · Compose support in CLI shim           │
└───────────────┬─────────────────────────────────────────────┘
                │ proot argv + env (guest rootfs, binds, env)
┌───────────────▼─────────────────────────────────────────────┐
│ Termux PRoot (ARM64) + loader/loader32 + libtalloc/shmem    │
│  ptrace syscall path translation, direct native execution   │
└─────────────────────────────────────────────────────────────┘
```

## Android app

Package `io.dockerdroid.ai`.

### Lifecycle and runtime extraction

- `RuntimeInstaller.ensure()` runs before the engine starts. It copies APK assets to app-private storage:
  - `assets/engine/dockerdroid-engine` → `filesDir/bin/dockerdroid-engine` (mode 0755).
  - `assets/runtime/bin/proot` → `filesDir/runtime/proot` (0755).
  - `assets/runtime/libexec/proot/loader` and `loader32` → `filesDir/runtime/loader`, `loader32`.
  - `assets/runtime/lib/*` → `filesDir/runtime/lib/*`.
  - checksums, licenses, third-party notices.
- A `.asset-stamp` containing `lastUpdateTime:versionCode` prevents re-extraction on normal launches and forces it after app updates or reinstalls.
- Writes are atomic (`.<name>.tmp` then rename), and extraction failure leaves no trust in partial files.
- App targetSdk is intentionally 28 to retain the `untrusted_app_27` SELinux domain and execute extracted binaries on modern Android.

### EngineController and EngineService

- `EngineService` is a foreground service (`specialUse` subtype) with a low-importance notification. It keeps the daemon process alive when the activity is backgrounded and stops it on request/destroy.
- `EngineController.startBlocking()` launches:

  ```text
  filesDir/bin/dockerdroid-engine serve \
    --data-dir filesDir/engine-data \
    --runtime-dir filesDir/runtime \
    --tmp-dir filesDir/proot-tmp \
    --socket filesDir/docker.sock \
    --listen 127.0.0.1:0 \
    --engine-binary filesDir/bin/dockerdroid-engine \
    [--dns <configured servers>]
  ```

- The daemon writes `engine-data/engine.json` atomically with `listenAddr`, random bearer `token`, `unixSocket`, `dataDir`, `pid`, and timestamps. The controller waits up to 25 s for the handshake, then verifies `GET /v1/info` over the authenticated loopback API before reporting `Running`.
- Daemon stdout/stderr is captured to `engine-data/engine.log` (and the last 6 KB shown in Settings). If the process exits unexpectedly, controller status becomes `Error` with the log tail.
- On engine restart, containers persisted as `running` are marked `exited` with exit code 137 and error `engine restarted`; in-memory exec sessions do not survive daemon restarts.

### API client

`EngineApi` talks to the loopback HTTP API with `Authorization: Bearer <token>` from the handshake. It covers info/images/containers/volumes/exec sessions/DNS/auth. WebSocket terminal sessions use `GET /v1/sessions/{id}/attach?token=...` through the same loopback address.

### UI tabs

- **Dashboard**: engine state, loopback API address/PID, runtime summary (architecture, emulation disabled, host networking, counts, storage), native Docker feasibility reason, kernel PID namespace detection, diagnostic checks, and honest limitations.
- **Images**: pull image references, list/remove images.
- **Containers**: list/create/start/stop/restart/remove containers, view logs, and open an exec shell into a running container in **Terminal**.
- **Agent**: configure/provision the managed OpenCode container, open the OpenCode TUI, or open a shell in it.
- **Terminal**: WebView xterm.js terminal connected over a WebSocket PTY with an extra-key toolbar (ESC, TAB, CTRL keys, arrows, ENTER), reconnect/clear controls.
- **Settings**: auto-start toggle, workspace root, storage/all-files permission shortcuts, DNS, registry authentication, engine log tail, bundled component notices and verification warning.

`EngineApi`/UI state uses JSON over HTTP; images and containers refresh by polling every 2.5–3 s.

## Go engine binary

`engine/cmd/dockerdroid-engine` is a single static Go (`CGO_ENABLED=0`) binary built with `GOOS=linux GOARCH=arm64`. Behavior depends on `argv[0]`:

- Invoked as `docker` (or `docker-cli` / `dockerdroid-docker`) it runs the CLI shim (`engine/internal/cli`).
- `serve` / `daemon` starts the engine.
- `docker <cmd>` or `cli <cmd>` also runs the CLI scanner.

`scripts/build-engine.sh` cross-compiles with `-trimpath -ldflags "-s -w -X main.version=..."` and writes `app/src/main/assets/engine/dockerdroid-engine`, which the app extracts and the engine also injects into containers.

### Persistent store

`engine/internal/store` lays out `engine-data/`:

```text
state.json                 Images, containers, volumes metadata
config.json                Registry auth ({ "auths": { host: { auth: base64(user:pass) } } })
engine.json                API handshake (socket, loopback addr, token, pid)
engine.log                 Daemon output
resolv.conf                Generated nameserver list
blobs/sha256/<hex>         Content-addressed compressed layer blobs
images/sha256/<hex>/       Materialized image rootfs + metadata
containers/<id>/rootfs/    Container root filesystem copy
containers/<id>/logs/      output.log
containers/<id>/...        Container config/metadata
volumes/<name>/_data/      Named volume data
tmp/                       Engine temporary files (PRoot tmp defaults elsewhere in app)
```

`state.json` writes are atomic and mode 0600. Layer blobs are verified by digest during pulls.

### Registry pull and native architecture enforcement

`engine/internal/registry` implements OCI/Docker Distribution v2 pulls with optional bearer/basic auth (Docker config credentials):

- Parses image references (`repo:tag`, `repo@sha256:...`, Docker Hub shorthand normalization).
- Fetches manifests and manifest lists/OCI indexes. For multi-arch images it selects the `linux/arm64` manifest (handling variants) and verifies digest headers.
- If an explicit platform is requested that is not `linux/arm64`, or if no ARM64 manifest exists, returns an error stating that only native linux/arm64 images are supported (no emulation).
- Rejects legacy schema1 manifests.
- Downloads gzip/zstd layers (supported compressed formats handled by Go decompression) into the blob store and extracts/materializes the image rootfs with whiteout handling.
- Supports `pull`, `tag`, `rmi`, inspect/list, and registry login/logout stored in `config.json`.

### Images and Dockerfile builder

`engine/internal/engine/build.go` implements a Dockerfile parser/builder using the same rootfs/PRoot machinery:

- Continued lines and comments, variable expansion, `ARG`/`ENV`, multi-stage `FROM ... AS name` and `COPY --from=<stage|image>`.
- Supported instructions: `ARG`, `FROM`, `RUN`, `COPY`, `ADD`, `ENV`, `WORKDIR`, `USER`, `CMD`, `ENTRYPOINT`, `EXPOSE`, `LABEL`, `VOLUME`, `STOPSIGNAL`, `SHELL`.
- `RUN` executes through the container runtime under PRoot; temporary host placeholders used for bind-backed `RUN` steps are cleaned up after the build. Remote-URL `ADD` is rejected; local/context archive extraction is supported.
- `HEALTHCHECK` and `MAINTAINER` are accepted as compatibility no-ops; `ONBUILD` and unknown instructions are rejected.
- Build progress is streamed as events over `/v1/build` to the CLI.

### Containers and PRoot execution

`engine/internal/proot` constructs the argument/environment for every PRoot process:

```text
proot --kill-on-exit --link2symlink --sysvipc -L \
      (-0 | --change-id=uid:gid) \
      --rootfs=<rootfs> --cwd=<workdir> \
      --bind=/dev --bind=/proc --bind=/sys \
      --bind=/dev/urandom:/dev/random \
      [--bind=<host>:<guest> ...] \
      <resolved command and args>
```

Environment includes:

- `PROOT_LOADER=<runtime>/loader`, `PROOT_LOADER_32=<runtime>/loader32`
- `PROOT_TMP_DIR=<proot-tmp>`
- `PROOT_NO_SECCOMP=1` (default, configurable in `Runtime.DisableSeccomp`)
- `LD_LIBRARY_PATH=<runtime>/lib[:existing]` (fallback; primary resolution is patched ELF `RUNPATH`)

Because PRoot does not search a guest `PATH`, the engine resolves `argv[0]` against the container rootfs `PATH` and workdir before launching. TTY processes use a PTY with resize support; non-TTY processes use pipes and can capture separate stdout/stderr.

Container creation resolves binds and named volumes:

- Bind specs `host:guest[:ro]` create missing host directories and translate paths in nested-container mode.
- Named volumes live under `volumes/<name>/_data` and are created on demand.
- Automatically injected into every container:
  - engine binary bind at `/usr/local/bin/docker` (the same multi-call binary)
  - `--bind=<engine>/docker.sock:/var/run/docker.sock`
  - env `DOCKER_HOST=unix:///var/run/docker.sock`
  - env `DOCKERDROID_PARENT_CONTAINER=<container id>`
  - generated `/etc/resolv.conf` (unless image/container provides one)
- Container process output is fanned out through an `OutputHub` (replayable live/output streaming) and appended to `containers/<id>/logs/output.log`. Removing a container kills its run/sessions and cleans rootfs/logs; `--rm` marks it auto-remove on exit.

#### Nested container bind translation

When the CLI inside a container creates a child container, the CLI sends `ParentContainer` (from `DOCKERDROID_PARENT_CONTAINER`) with bind sources as seen inside the parent. The engine's `translateParentPath` maps each guest path to a host path using the parent's binds/volumes (longest matching guest bind) or, if not covered by a bind, the parent container rootfs. This allows `docker run -v /workspace/app:/app ...` or Compose relative paths from `/workspace` to work naturally inside the OpenCode container.

### API server

`engine/internal/api` starts two HTTP servers:

1. **Loopback TCP** on `127.0.0.1:0` (ephemeral port) with bearer token authentication. Used by the Android app and (optional) external host CLI via port forwarding.
2. **Unix socket** (`filesDir/docker.sock`, mode 0600), unauthenticated, exposed into containers at `/var/run/docker.sock`. Containers are same-UID processes under Android's app sandbox, so normal in-container `docker` commands work without token handling.

Routes (`/v1/...`):

- `GET /health`, `/version`, `/info`; `POST /dns`, `POST /auth`
- `POST /images/pull`, `GET /images`, `GET /images/inspect`, `POST /images/tag`, `POST /images/remove`
- `GET /containers`, `POST /containers`, `GET /containers/{id}`, `DELETE /containers/{id}`
- `POST /containers/{id}/start|stop|restart|kill`, `GET /containers/{id}/logs`, `GET /containers/{id}/attach`, `POST /containers/{id}/exec`
- `GET /sessions`, `GET /sessions/{id}`, `DELETE /sessions/{id}`, `GET /sessions/{id}/attach`
- `GET/POST /volumes`, `DELETE /volumes/{name}`
- `POST /build` (streamed events)

Handshake/API metadata is written to `engine.json` only after listeners are bound, and removed by the app when stopping the engine.

### WebSocket PTY protocol

Attach endpoints upgrade to WebSocket. JSON messages carry base64-encoded bytes (UTF-8 text from xterm.js, arbitrary PTY bytes back):

- Client → server: `{"type":"input","data":"<base64>"}`, `{"type":"resize","cols":N,"rows":M}`
- Server → client: `{"type":"data","data":"<base64>"}`, `{"type":"exit","code":N}`, `{"type":"error","message":"..."}`

The WebView (`app/src/main/assets/terminal.html`) uses vendored `@xterm/xterm` 5.5.0 + `@xterm/addon-fit` 0.10.0 loaded from `file:///android_asset/`, bridges status/exit/error to Kotlin via `AndroidTerminal`, and exposes `startSession`, `terminalInput`, `reconnectSession`, and `clearTerminal` JS functions.

## CLI shim and Compose

`engine/internal/cli` implements Docker-compatible argument parsing and prints Docker-like output. It discovers the engine via:

1. `DOCKER_HOST=unix:///path/to/docker.sock` (inside containers: `/var/run/docker.sock`).
2. If unset, `/var/run/docker.sock` when it exists, then `DOCKERDROID_DATA` + `/docker.sock`, then `unix:///var/run/docker.sock` as the final default.

For `tcp://`/`http(s)://` DOCKER_HOST endpoints, the bearer token comes from `DOCKERDROID_TOKEN` or from `engine.json` discovered via `DOCKERDROID_DATA`, next to the executable, or under `~/.dockerdroid/engine.json`. Unix-socket commands carry no token; loopback TCP API calls require the token from `engine.json`.

Supported top-level commands: `run`, `create`, `start`, `stop`, `restart`, `kill`, `rm`, `exec`, `attach`, `wait`, `logs`, `pull`, `tag`, `rmi`, `images`, `ps`, `inspect`, `version`, `info`, `build`, `login`, `logout`, `volume`, `network`, `system`, `compose`, plus `container`/`image` subcommand forms. Unsupported commands (`push`, `stats`, `top`, `port`, `pause`, `unpause`, `rename`, `update`) fail with clear messages.

### Compose subset

`compose.go` parses `compose.yaml`/`compose.yml`/`docker-compose.yaml`/`docker-compose.yml` with `gopkg.in/yaml.v3`, supports `-f`, `-p`, `--env-file`, `--project-directory`, `.env` variable expansion (`$VAR`, `${VAR}`, `:-`/`-` defaults), and service keys `image`, `build`, `command`, `entrypoint`, `environment`, `env_file`, `volumes` (bind/volume; tmpfs rejected), `ports` (recorded), `labels`, `working_dir`, `user`, `hostname`, `container_name`, `restart`, `tty`, `stdin_open`, `depends_on`, `platform` (must be native), `deploy` (replicas >1 rejected), `profiles`, and `network_mode` (host only).

- Default container name: `<project>-<service>-1`, overridable by `container_name`.
- Named volumes are project-prefixed unless external or explicitly named.
- `up` uses host networking only (no networks are created), creates containers and named volumes, optionally builds/pulls, respects simple `depends_on` ordering, and accepts `-d`, `--build`, `--no-build`, `--force-recreate`, `--remove-orphans`, `--pull`, `-t/--timeout`, `--no-deps` (some flags such as `--wait`/`--pull` are accepted for compatibility).
- Commands: `up`, `down`, `ps`, `logs`, `build`, `pull`, `start`, `stop`, `restart`, `rm`, `config`, `version`.

## OpenCode integration

The Agent tab (`AgentScreen.kt`) provisions a managed container with defaults:

- Image: `ghcr.io/anomalyco/opencode:latest` (native ARM64 Alpine image; configurable).
- Name: `opencode`.
- Overrides entrypoint to `["sh","-c","while true; do sleep 3600; done"]` so the container stays alive for interactive session attachment.
- Workdir `/workspace`; binds host workspace → `/workspace` and named volume `opencode-root` → `/root`.
- Environment: `HOME=/root`, `TERM=xterm-256color`, `COLORTERM=truecolor`, plus user `KEY=VALUE` lines.
- Labels `dockerdroid.agent=opencode`, and pull-if-missing enabled.
- Provisioning removes any existing container of the same name (without removing volumes), creates the workspace directory if needed, creates and starts the new container.
- **OpenCode TUI** starts an exec session `opencode` with TTY/stdin in `/workspace` and attaches it in the Terminal tab. **Open shell** starts `/bin/sh`.
- Because the engine injects `/usr/local/bin/docker` and `/var/run/docker.sock`, the OpenCode agent can use ordinary Docker CLI/Compose commands to deploy sibling containers, with parent-relative binds translated correctly.

## Asset pipeline

`scripts/fetch-assets.sh`:

- Downloads pinned Termux ARM64 debs (`proot_5.1.107.106_aarch64.deb`, `libtalloc_2.6.0_aarch64.deb`, `libandroid-shmem_0.7_aarch64.deb`) and npm xterm tarballs (`xterm-5.5.0.tgz`, `addon-fit-0.10.0.tgz`) into `.cache/assets`.
- Verifies SHA-256 checksums of each download.
- Extracts binaries/libraries into `app/src/main/assets/runtime` and xterm files into `app/src/main/assets/xterm`.
- Rewrites ELF `RUNPATH` with `patchelf` to `$ORIGIN`-relative paths because Android assets flatten symlinks and the extracted location is app-private, not Termux's path. `libtalloc.so` and `libtalloc.so.2` are shipped as real copies of `libtalloc.so.2.6.0`.
- Writes `runtime/checksums.sha256`, license texts, and `runtime/THIRD_PARTY_NOTICES.md`.

`scripts/build-engine.sh` builds the engine into `assets/engine/dockerdroid-engine`.

Both scripts are needed before building the APK from a fresh checkout; `.cache/` is ignored while generated assets under `app/src/main/assets/` are tracked.

## Testing model and gaps

Go tests run on the x86_64 development host. Because the app's ARM64 binaries cannot run on the host (and no emulation is used), tests substitute a fake `GuestRuntime` (`engine/internal/testutil`) that records/emulates process launch without executing ARM64 code. Test coverage includes:

- Engine: build (Dockerfile features), create/start/run/logs/exec/TTY input/resize/stop/remove, named volumes, parent bind translation, platform rejection, registry pull (httptest registry), inspect/info/version.
- CLI: end-to-end API calls and output, compose lifecycle/config, error paths.
- Archive/ref/registry unit tests.

Not covered by host tests (must be verified on a real device):

- Actual Termux PRoot/loader execution on Android, linker resolution of `$ORIGIN` RUNPATH, Android SELinux/W^X execution policy.
- Registry TLS/network operation on Android, DNS resolution inside containers.
- WebView xterm.js rendering/input bridge on device.
- OpenCode image pull and TUI behavior end-to-end.

The Dashboard diagnostics surface runtime files, engine binary, socket availability, native architecture, and `/proc/config.gz` PID namespace state to make on-device verification straightforward.
