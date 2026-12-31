# Real Docker feasibility on ARM64 Android device / LineageOS

## Target and constraints

- Device: ARM64 Android device (`linux/arm64`).
- OS: LineageOS 24 (Android 17) weekly builds, rooted with APatch/KernelPatch (Magisk and KernelSU use the same `su` launch path).
- Hard requirements: **real Docker**, **no QEMU or CPU emulation**, near-native performance, **no kernel rebuilds** (preserve weekly OTA updates).

## Verdict

**Real Docker works on the stock LineageOS ARM64 kernel** using a source-patched Moby `dockerd`, stock `containerd`/`runc`, a privileged `rootd` helper and Android-specific networking/path plumbing — with explicit, documented limitations:

- containers share the host PID and IPC namespaces (no `CONFIG_PID_NS`, `CONFIG_IPC_NS`, `CONFIG_SYSVIPC`, `CONFIG_POSIX_MQUEUE`);
- containers run as root in the host user namespace (no user namespaces) and without seccomp profiles (`--seccomp-profile=unconfined`) on APatch/KernelPatch;
- `dockerd` runs with `--iptables=false` and `rootd` manages forwarding/NAT/policy routing; published ports use `docker-proxy`;
- containers are **not a security boundary** for hostile code.

No kernel image, kernel module or OTA-breaking change is needed. No CPU emulation or binary translation is used: ARM64 container binaries execute directly on the device CPU.

## Kernel capabilities and gaps

The stock LineageOS ARM64 kernel provides:

- cgroup v2, overlayfs, FUSE, seccomp, bridge/veth/netfilter, mount/UTS/net/cgroup namespaces;
- root access through APatch/KernelPatch on the test device.

It lacks:

- `CONFIG_PID_NS` (PID namespaces)
- `CONFIG_IPC_NS` (IPC namespaces)
- `CONFIG_SYSVIPC`
- `CONFIG_POSIX_MQUEUE` (kernel POSIX message queues / mqueue filesystem)
- user namespace support needed for rootless-style isolation

These are compile-time kernel choices; APatch/KernelPatch hooks cannot synthesize the missing PID/IPC namespace subsystems or kernel mqueue filesystem. Rebuilding the kernel with those options would break the no-kernel-rebuild/OTA constraint. Instead DockerDroid patches the parts of Docker that request unsupported kernel features and works around Android's userspace differences.

## What had to be patched or worked around

### 1. PID namespace (`CONFIG_PID_NS=n`)

Stock `dockerd` asks the OCI runtime to create a new PID namespace for containers. `runc` fails on `unshare`/`clone` with `CLONE_NEWPID`. `scripts/patches/moby.patch` modifies `daemon/oci_linux.go` (`WithNamespaces`) to omit the PID namespace by default even when the container does not request `--pid=host`. Containers therefore share the Android host PID tree. This is a real semantic limitation (for example, containers can see host processes via `/proc`), not a cosmetic flag.

### 2. IPC namespace and mqueue (`CONFIG_IPC_NS=n`, `CONFIG_POSIX_MQUEUE=n`)

The same Moby patch:

- removes the IPC namespace from all non-host IPC modes in `WithNamespaces`, so containers share host IPC context;
- removes the default `/dev/mqueue` mqueue mount from `DefaultLinuxSpec()` in `daemon/pkg/oci/defaults.go`, because the kernel cannot mount the mqueue filesystem.

### 3. Android paths and DNS (no `/run`, no `/etc/resolv.conf`)

- **containerd paths.** Android has no writable `/run`. `scripts/build-docker-assets.sh` byte-patches every literal `/run/containerd` in the stock `containerd` and `containerd-shim-runc-v2` binaries to `/data/local/tmp` (same 15-byte length), and `rootd` passes an app-private exec root (`<app filesDir>/docker-engine/exec`) to `dockerd`.
- **resolv.conf.** Android has no `/etc/resolv.conf`. The Go standard library used to build `dockerd` is patched at `net/dnsclient_unix.go` to read `/data/resolv.cfg`; Moby's `setupResolvConf()` also accepts `DOCKERDROID_RESOLV_CONF=/data/resolv.cfg`, and the network setup uses `cfg.GetResolvConf()` instead of hardcoded `/etc/resolv.conf`. `rootd` writes `/data/resolv.cfg` from Android `net.dns*` properties, user Settings, or `1.1.1.1`/`8.8.8.8` fallback and removes it on engine stop and uninstall/clear-storage. It is the only rootd-managed path outside app storage because the patched resolver hardcodes it.
- **Plugin sockets.** Android has no `/run/docker/plugins`; Moby's `getPluginExecRoot()` honors `DOCKERDROID_PLUGIN_ROOT=<app filesDir>/docker-engine/plugins`.
- **Runtime layout.** Binaries, Docker data, exec state, socket, PID files, root-only `auth.json` (`0600`) and temporary files live inside app-private storage at `<app filesDir>/docker-engine` (on the test device `/data/user/0/com.github.yeicor.dockerdroid/files/docker-engine`, mode `0700`, root-owned). The app's handshake, PID marker, log and extracted assets live in sibling app-private directories owned by the app UID. Older builds used `/data/local/tmp/dockerdroid`; on first start `rootd` records running containers, stops the legacy daemon and orphan shims, moves the runtime data into app-private storage, rewrites absolute legacy paths inside `config.v2.json`/`hostconfig.json`, restarts the recorded containers and removes the legacy directory. Because the app's private directory disappears on uninstall/clear-storage, `rootd`'s app-presence watchdog (ignoring `SIGPIPE`, draining dockerd output through an internal pipe) stops containers/orphan shims and removes runtime mounts, the runtime directory and `/data/resolv.cfg`. Docker contents are exposed to Android Files only on demand through the app's SAF `DocumentsProvider` (`volumes`, running `containers`, `workspace`), using proxy file descriptors and copy-on-write temp uploads rather than moving Docker storage into shared storage.
- **CA trust.** `rootd` assembles `cacerts.pem` from Android system CA stores and passes `SSL_CERT_FILE` to `dockerd`.

### 4. Networking (`iptables` lacks `addrtype`)

The device's `iptables` does not support the `addrtype` match that Docker's networking relies on. `rootd` therefore starts `dockerd` with:

```text
--bridge=docker0 --iptables=false --ip6tables=false \
--ip-forward=true --ip-masq=true --userland-proxy=true
```

and handles the remaining plumbing itself:

- sets `/proc/sys/net/ipv4/ip_forward=1`;
- adds `MASQUERADE` for `172.16.0.0/12` to non-container destinations, accepts `FORWARD` traffic to/from the container range, and accepts `PREROUTING` traffic destined to it;
- installs Android policy routing rules (`ip rule` preference `8900` for traffic **to** the container range via `main`, preference `9000` for traffic **from** the container range via the current upstream table) so traffic bypasses Android's priority-32000 forwarded-traffic drop;
- runs a watchdog that re-discovers the upstream table for `1.1.1.1` and updates preference `9000` when the active network changes;
- relies on Docker's userland `docker-proxy` for published ports (`-p`), since DNAT-style port publishing is not used;
- cleans up its policy rules, iptables rules and `docker0` on clean shutdown.

### 5. Root, mount namespace and APatch/KernelPatch

- The Android app launches `rootd` through `su -c 'exec ...'`. Magisk/KernelSU prompt the user. APatch has **no interactive `su` prompt**: the app's package/UID must be allowlisted in APatch's Superuser package list (for example an entry `com.github.yeicor.dockerdroid,0,1,<uid>,0,u:r:magisk:s0` in `/data/adb/ap/package_config`, with APatch's uid listener reloaded) before the engine can start.
- App processes run in a private mount namespace. When launched from the app, `rootd` detects that `/proc/self/ns/mnt` differs from `/proc/1/ns/mnt` and re-execs itself via `nsenter -t 1 -m -- <rootd> ...` (guarded by `DOCKERDROID_HOST_MNT=1`), keeping the same PID while giving `dockerd`/`containerd`/`runc` the host mount namespace. Without this, containers failed during init (exit status 2, missing `/proc/<pid>/ns/net` for bridge sandboxes).
- `dockerd`, `containerd`, `runc` and containers run as root. `docker.sock` is mode `0600`; the loopback API is token-protected.
- Android's ActivityManager phantom-process killer scans only each app's own cgroup and kills surplus children (default limit 32) and the app. `rootd` explicitly moves itself from `/apps/uid_*/pid_*` to the root cgroup at startup, so `rootd`, `dockerd`, `containerd`, shims and containers (under `/sys/fs/cgroup/docker/<id>`) stay outside that scan and are not subject to the 32-process limit.
- Because rootd lives outside the app cgroup, Android gives it no uninstall/clear-storage callback. It runs a watchdog on app data directory presence, package presence in `/data/system/packages.list`, and the app-owned PID marker. It ignores `SIGPIPE`, pipes dockerd output through its own drainer, and on removal stops daemon processes plus orphan `containerd-shim-runc-v2` processes and their descendants (matching executable path or `/docker/<id>` cgroup, verifying `/proc/<pid>/stat` start time before signaling), cleans empty `/sys/fs/cgroup/docker/*` directories, lazy-unmounts leftover mounts, and deletes app-private/legacy runtime and `/data/resolv.cfg`.

### 6. Seccomp on APatch/KernelPatch (`--seccomp-profile=unconfined`)

A subtle APatch/KernelPatch behavior blocked app-launched containers even after namespaces and mounts were fixed:

- App processes run with an Android seccomp filter (`Seccomp: 2` in `/proc/<pid>/status`). When APatch's `su` spawns a root child, the child reports `Seccomp: 0` (mode cleared) but the underlying filter chain remains attached.
- `runc` applies OCI seccomp before finalizing the container process user/namespaces when `noNewPrivileges` is false. Applying any new filter — even an allow-all profile — re-enables/seals the stale app filter chain, and runc's `setupUser` calls `setgroups`, which dies with `SIGSYS: bad system call`. This reproduces with a custom allow-all seccomp JSON, while `--security-opt seccomp=unconfined` works.
- DockerDroid therefore runs `dockerd` with `--seccomp-profile=unconfined`. Containers still get dropped capabilities and mount/UTS/net/cgroup namespaces, but this removes seccomp filtering and is another reason containers are not a hostile-code sandbox. A root implementation that fully detaches inherited seccomp filters would allow re-enabling profiles.

### 7. Absolute ARM64 only

`rootd` requests pulls with platform `linux/arm64` and rejects explicit non-arm64 platforms. Images without an arm64 manifest fail with a clear error. No QEMU, binfmt_misc handler or instruction translator is bundled or invoked.

## Performance

Container binaries are native ARM64 and run directly on the ARM64 CPU cores under real `runc`/`containerd` with `overlay2` storage. There is no `ptrace` syscall interception, no userspace path translation, and no CPU emulation. The remaining overheads are normal container overhead plus rootd's token-protected API bridge for app UI operations.

## Verification honesty

Tested on a physical rooted ARM64 Android device running LineageOS 24 (Android 17, arm64) with APatch/KernelPatch. With the app-launched engine (launched by the Android app via `su`), the following passed end to end:

- startup into PID 1 mount namespace, patched Moby `dockerd` 29.10.2 ready, diagnostics `/v1/info`;
- auth save/clear, arm64 image pull (`alpine:3.20`), amd64 rejection;
- container create/start/stop/restart/kill/remove, entrypoint/cmd overrides, logs (TTY and non-TTY), workspace writes;
- non-TTY and TTY exec WebSocket sessions with resize, exit codes, session list/kill;
- published port via `docker-proxy`, container DNS and bridge HTTPS, `docker build` and run;
- host `docker compose` up/logs/down;
- nested `docker run` and nested `docker compose` inside a container;
- OpenCode container provisioned through the app API with copied host auth, injected CLI/Compose/socket, workspace bind, nested Docker and same-path workspace bind writes;
- clean shutdown removing containers, daemons and network rules;
- app-private runtime operation, legacy `/data/local/tmp/dockerdroid` migration/removal, and `pm clear com.github.yeicor.dockerdroid` cleanup with zero remaining engine/container processes or mounts, empty docker cgroups, and removal of app runtime storage, legacy runtime and `/data/resolv.cfg`;
- SAF `DockerFilesProvider` roots/listing and file read/write round-trip through Android `content` commands.

Not claimed: hostile-code isolation, PID/IPC namespace isolation, seccomp profiles on APatch/KernelPatch, non-ARM64 images, or behavior on other kernels/root managers without re-verification. The Dashboard diagnostics report the actual runtime state and limitations.
