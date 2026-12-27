# Real Docker feasibility on ARM64 Android device / LineageOS

## Target

- Device: ARM64 Android device (`linux/arm64`).
- OS: current LineageOS weekly builds.
- Constraint: do not break weekly LineageOS OTA updates by replacing the kernel.
- Hard requirement: **no QEMU, no CPU emulation, native ARM64 execution**.

## Verdict

**Native Docker (dockerd/runc/containerd) is not usable on the stock LineageOS ARM64 kernel without recompiling the kernel.** The kernel is built with `# CONFIG_PID_NS is not set`. Linux PID namespaces are a compile-time kernel feature; a container runtime cannot create them if the running kernel lacks them. A fallback userspace engine based on Termux PRoot was chosen instead.

The engine reports this at runtime in `GET /v1/info` and the app's Dashboard, reading `/proc/config.gz` when accessible:

- `Native Docker: supported=false` with the reason string.
- `Kernel PID namespace: disabled (CONFIG_PID_NS is not set)` (or `unknown` if `/proc/config.gz` is unavailable).

## Why stock Docker does not work

Docker's runtime (`runc`/`containerd`) relies on Linux kernel isolation primitives that the stock kernel does not provide or expose to an Android app:

1. **PID namespaces (`CONFIG_PID_NS`)** are disabled in the targeted stock LineageOS kernel. Without them, `unshare(CLONE_NEWPID)`/`clone(CLONE_NEWPID)` fails and a container cannot have its own init/PID 1 tree. This is a compile-time kernel option, not a runtime sysctl.
2. **Other namespaces and cgroups** are needed in combination (mount, UTS, IPC, network, cgroup, user namespaces depending on configuration). Even if some are present, PID namespace support is mandatory for standard OCI runtimes.
3. **`overlayfs` / storage drivers and mount permissions** are restricted for unprivileged Android apps under SELinux and the Android sandbox. Root alone does not bypass all SELinux domain constraints cleanly.
4. **Android process model** (Zygote, activity manager, SELinux app domains, W^X restrictions, per-app UID) is fundamentally different from a normal Linux host. `dockerd` expects to manage system-wide networking, iptables, cgroups, and mounts.

## Why APatch / KernelPatch cannot fix it

APatch with KernelPatch provides kernel-level root and patching capabilities on Android without reflashing/rebuilding a boot image kernel. However:

- APatch/KernelPatch can hook existing kernel functions and modify runtime behavior, but it **cannot synthesize a kernel subsystem that was compiled out**. PID namespace code (`kernel/pid_namespace.c` paths, `CLONE_NEWPID` handling, namespace-aware PID allocation) is not present in a kernel built with `CONFIG_PID_NS=n`.
- Patching enough of the kernel to add PID namespaces, cgroups, and mount/overlay behavior would effectively require shipping a rebuilt kernel or extensive binary kernel module/patch work, which is fragile, tied to each weekly LineageOS kernel build, and contrary to the requirement to avoid kernel recompiles.
- Even a rooted device still faces SELinux and Android framework constraints for `dockerd` networking and mounts.

**Conclusion:** APatch root alone is not a viable path to real Docker here. A custom kernel with `CONFIG_PID_NS=y` (plus other required options) could in theory support native Docker, but that requires rebuilding and maintaining the kernel for every LineageOS update. That trade-off was explicitly rejected.

## Chosen fallback: native ARM64 PRoot container engine

The app bundles a static Go ARM64 engine and the Termux PRoot runtime. PRoot is a user-space `ptrace`-based path translator that makes a root filesystem appear as `/` for a guest process using the **host kernel directly**. It does not emulate CPU instructions and does not translate binaries. Guest ARM64 instructions execute directly on the ARM64 CPU cores.

### Native-only image policy

- Registry pulls inspect OCI/Docker manifest lists and select the `linux/arm64` manifest automatically.
- If an image only publishes other platforms (e.g. `linux/amd64`), the pull fails with a clear error such as `unsupported platform linux/amd64: this engine only runs native linux/arm64 images (no emulation)`.
- `--platform` requests for non-`linux/arm64` platforms are rejected by the engine.
- No QEMU user-mode binaries, binfmt_misc hooks, x86 instruction translators, or emulation arguments are included or invoked anywhere in the project.

This satisfies "already published multi-arch Docker images" for images that publish an ARM64 variant: the native ARM64 layers are downloaded and executed directly.

### Performance characteristics

- **CPU compute** runs natively — no instruction translation overhead.
- **Syscalls** are intercepted by PRoot via `ptrace` because path translation and syscall emulation are implemented in user space. `PROOT_NO_SECCOMP=1` is set by default for Android compatibility, so all syscalls take the slower ptrace path. Expect near-native throughput for CPU-bound work and measurable overhead for syscall-heavy workloads (many small file operations, process creation). This is not identical to native Docker performance.

### PRoot runtime configuration

The engine invokes PRoot with:

- `--kill-on-exit --link2symlink --sysvipc -L`
- `-0` for root containers or `--change-id=uid:gid` for non-root users
- `--rootfs=<container rootfs> --cwd=<workdir>`
- `--bind=/dev --bind=/proc --bind=/sys --bind=/dev/urandom:/dev/random`
- per-container `--bind=<host>:<guest>` mounts
- environment: `PROOT_LOADER`, `PROOT_LOADER_32`, `PROOT_TMP_DIR`, `LD_LIBRARY_PATH=<runtime>/lib` (fallback), and `PROOT_NO_SECCOMP=1`

Termux's shipped `proot`, `libtalloc`, and `libandroid-shmem` ELFs originally have `DT_RUNPATH=/data/data/com.termux/files/usr/lib`. `scripts/fetch-assets.sh` rewrites those to `$ORIGIN/../lib` (for `proot`) and `$ORIGIN` (for the shared libraries) with `patchelf`, so the Android linker resolves them from the app's private runtime directory regardless of user/profile path.

### Security and behavior caveats

- PRoot is **not a security boundary**. Guest processes run with the app's UID (root inside the container is mapped to the app UID or requested UID), and all mounts remain writable from the host perspective.
- Bind mounts marked `:ro` are recorded for compatibility but PRoot does not enforce read-only binds.
- All containers share the Android host network namespace. Port publishing flags are accepted/recorded but cannot be remapped without network namespaces; services bind directly on the host network.
- Networking uses Android's connectivity; DNS can be configured in Settings and is written to the engine `resolv.conf` used for new containers.
- The app targets API 28 because Android 10+ W^X policy blocks executing app-private files for apps targeting API 29+, while `targetSdk 28` keeps the `untrusted_app_27` domain used by PRoot-based apps.

## Verification honesty

No physical ARM64 Android device was attached during development (`adb devices` was empty), and no Android emulator/system image was installed or used. The feasibility conclusion is based on kernel configuration analysis and host-side tests of the Go engine; the app's Dashboard diagnostics are designed to verify the runtime state on the actual device (PRoot files, engine binary, socket, architecture, and `/proc/config.gz` PID namespace status).
