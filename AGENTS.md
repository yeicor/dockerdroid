# DockerDroid project instructions

DockerDroid is an Android app (Kotlin/Compose) plus a privileged Go helper (`rootd`) that runs real Docker Engine natively on rooted ARM64 Android devices. Read `docs/architecture.md` and `docs/docker-feasibility.md` for the detailed design before changing runtime/networking behavior.

## Build and verification

- Android unit tests + release build: `./gradlew :app:testDebugUnitTest :app:assembleRelease`
- Debug APK for emulator smoke tests: `./gradlew :app:assembleDebug`
- Go helper (use the project-local toolchain):
  - `cd rootd && ../.cache/assets/go1.27.5/bin/go vet ./...`
  - `cd rootd && ../.cache/assets/go1.27.5/bin/go test ./...`
- Rebuild production `rootd` after Go changes: `./scripts/build-rootd.sh` (updates `app/src/main/assets/docker/rootd`; keep `checksums.sha256` in sync and never overwrite the production `rootd` with the debug fixture).
- Rebuild bundled Docker/xterm assets: `./scripts/build-docker-assets.sh` (verifies pins/checksums; xterm is transpiled to Chrome 69 with esbuild `0.28.2` for API 28 WebView).
- UI smoke test on the local emulator (`emulator-5554`, Android 9 x86_64, 1080x2400/420 dpi):
  `ANDROID_SERIAL=emulator-5554 ./scripts/ui-smoke.sh --rooted --apk app/build/outputs/apk/debug/app-debug.apk --shots /tmp/opencode/shots-ui`
- Commit and push tested feature/docs changes; watch the resulting CI run.

## Platform and deployment quirks

- **Android kernel networking UID quirk:** UIDs in the Android app range (e.g. `10001`) have their network traffic dropped on this Android kernel, which made the coordinator unreachable. For unprivileged processes/containers that need networking, use `nobody`/`65534` (unprivileged with normal networking), not a custom app-range UID.
- **Root managers:** Magisk/KernelSU prompt for `su`; APatch has no interactive prompt, so the app package/UID must be allowlisted before the engine can start.
- **Mount namespace and cgroup:** app-launched processes get a private mount namespace; `rootd` re-execs through `nsenter -t 1 -m` to join host mounts and moves itself to the root cgroup so Android's phantom-process killer does not reap Docker children.
- **Paths:** Docker/runtime data lives in app-private `<filesDir>/docker-engine`; `/data/resolv.cfg` is the only rootd-managed path outside app storage and must be cleaned on stop/uninstall/clear-storage. Legacy `/data/local/tmp/dockerdroid` data is migrated on first start.
- **Images:** arm64 only (`linux/arm64`); there is no QEMU/emulation and non-arm64 images are rejected.
- **API 28 WebView (Chrome 69):** bundled xterm assets must stay Chrome-69 compatible (build script transpiles them and `terminal.html` includes polyfills). Do not replace them with untranspiled modern bundles.
- **Debug fixture vs production:** `rootd/cmd/emufixture` and `scripts/build-emufixture.sh` produce a debug-only emulator fixture (buffers in generated ignored assets). CI `ui-smoke` uses the debug APK + fixture (`--rooted`); release APK must contain the real production `rootd`.
- **Screenshots/docs:** use generic fixture/emulator demo data only; never include personal phone content, secrets, or private screenshots. Keep README concise with screenshots near the top and note that CI screenshot data is a generic fixture.
- **Process/environment hygiene:** do not print unfiltered `ps`; do not expose secrets; never run `opencode auth export`; never delete user OpenCode volumes/auth or existing `cortex-cluster` data; preserve the host proxy `127.0.0.1:18080` when working locally.

## UI conventions

- Dark, compact Material 3 style; keep dense tool screens using full width.
- Reference UX: Engine tab (10 dp outer horizontal / 8 dp vertical padding, full-width cards, equal-weight stat tiles, compact action strips that scroll when there are many actions).
- Use `CompactDialog` for tool dialogs and preserve DockerDroid security warnings/confirmations.
- Settings sections are consistent collapsible accordions (`CollapsibleCard`). Action groups should fill width evenly when few actions (`AdaptiveActions` / `ActionButton`) and scroll horizontally when there are many; avoid mixed-height action rows.
- Terminal must fill the screen width edge-to-edge (no xterm side padding; scrollable toolbars use full-width viewports with inner edge padding).
