package io.dockerdroid.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
fun DashboardScreen(status: EngineStatus) {
    val context = LocalContext.current
    var info by remember { mutableStateOf<EngineInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(status) {
        val running = status as? EngineStatus.Running
        if (running == null) {
            info = null
            error = null
            return@LaunchedEffect
        }
        val api = EngineApi(running.handshake)
        while (isActive) {
            try {
                val value = withContext(Dispatchers.IO) { api.info() }
                info = value
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(2500)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionCard("Engine") {
            when (status) {
                is EngineStatus.Running -> Text(
                    "Running · loopback API ${status.handshake.listenAddr} · PID ${status.handshake.pid}",
                    fontSize = 13.sp,
                )
                is EngineStatus.Starting -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("  Extracting Docker binaries and starting rootd + dockerd via su…", fontSize = 13.sp)
                }
                is EngineStatus.Stopping -> Text("Stopping containers, dockerd and rootd…", fontSize = 13.sp)
                is EngineStatus.Error -> Text(
                    status.message,
                    color = ErrRed,
                    fontSize = 12.sp,
                )
                EngineStatus.Stopped -> Text(
                    "Engine is stopped. Starting it extracts the bundled real Docker binaries, then launches the privileged rootd helper through su (Magisk, KernelSU or APatch) to run source-patched Moby dockerd in a foreground service. Root access is required. On APatch, enable DockerDroid AI in the APatch Superuser package list before starting (APatch has no interactive prompt).",
                    fontSize = 13.sp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { EngineService.start(context) },
                    enabled = status is EngineStatus.Stopped || status is EngineStatus.Error,
                ) {
                    Text(if (status is EngineStatus.Error) "Retry start" else "Start engine")
                }
                OutlinedButton(
                    onClick = { EngineService.stop(context) },
                    enabled = status is EngineStatus.Running || status is EngineStatus.Starting,
                ) {
                    Text("Stop engine")
                }
            }
            when (status) {
                is EngineStatus.Running -> {
                    val h = status.handshake
                    KV("API version", h.apiVersion)
                    KV("Unix socket", h.unixSocket)
                    KV("Data dir", h.dataDir)
                    KV("Version", h.version)
                }
                else -> {}
            }
        }

        info?.let { i ->
            SectionCard("Runtime summary") {
                KV("Architecture", i.architecture)
                KV("Platform", i.operatingSystem)
                KV("Emulation", if (i.emulation) "ENABLED (unexpected)" else "disabled · native ARM64 only")
                KV("Networking", if (i.hostNetworking) "host network" else "bridge docker0 + policy routing + docker-proxy ports")
                KV("Containers", "${i.runningContainers} running / ${i.stoppedContainers} stopped")
                KV("Images", i.images.toString())
                KV("Volumes", i.volumes.toString())
                KV("Free storage", "${formatBytes(i.storageFreeBytes)} of ${formatBytes(i.storageTotalBytes)}")
                if (i.pidNamespace.isNotBlank()) KV("Kernel PID namespace", i.pidNamespace)
            }

            SectionCard("Real Docker engine") {
                Text(i.nativeDockerReason, fontSize = 12.sp)
            }

            SectionCard("Diagnostics") {
                if (i.checks.isEmpty()) {
                    Text("No diagnostics returned.", fontSize = 12.sp)
                }
                i.checks.forEach { check ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row {
                            Text(
                                text = if (check.ok) "✓" else "✗",
                                color = if (check.ok) OkGreen else ErrRed,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                            )
                            Text(
                                text = check.name,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        Text(
                            text = check.detail,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!check.ok && check.fix.isNotBlank()) {
                            Text(
                                text = "Fix: ${check.fix}",
                                fontSize = 11.sp,
                                color = WarnAmber,
                            )
                        }
                    }
                }
            }
        }

        error?.let {
            Text("Refresh error: $it", color = ErrRed, fontSize = 12.sp)
        }

        SectionCard("Constraints & honest limitations") {
            Text(
                "• Native linux/arm64 only. Every image layer must match the device CPU architecture; non-arm64 manifests are rejected with a clear error. There is no x86/x86_64 translation layer and no QEMU anywhere in this app.\n" +
                    "• Root required. rootd, dockerd, containerd and runc run as root via su (Magisk, KernelSU or APatch); without superuser access the engine cannot start. Magisk/KernelSU prompt for access; on APatch you must enable DockerDroid AI in the APatch Superuser package list (no interactive prompt).\n" +
                    "• Shared host PID/IPC. The stock LineageOS ARM64 (ARM64 Android device) kernel lacks CONFIG_PID_NS, CONFIG_IPC_NS, CONFIG_SYSVIPC, CONFIG_POSIX_MQUEUE and user namespaces. The source-patched dockerd omits PID and IPC namespaces and /dev/mqueue mounts, so containers share the Android host PID/IPC context and run as root in the host user namespace. Containers are root-equivalent and are NOT a security boundary for hostile code.\n" +
                    "• Android iptables workaround. The device iptables lacks addrtype, so dockerd runs with --iptables=false. rootd installs the bridge forwarding/NAT rules and Android policy routing (ip rule) itself, and published ports use Docker's userland docker-proxy. Rules are cleaned up when rootd stops.\n" +
                    "• Container seccomp disabled. dockerd runs with --seccomp-profile=unconfined because APatch/KernelPatch su clears the seccomp mode of app-spawned root processes but leaves the app's filter chain attached; installing an OCI seccomp profile would re-enable that stale filter and crash runc init with SIGSYS on setgroups.\n" +
                    "• Storage and paths. Images/containers live under root-owned /data/local/tmp/dockerdroid (outside app-private storage). Bind mounts use paths on the Android host; mounting a workspace at the same absolute path inside a container makes nested Docker/Compose -v paths resolve back to the host. Stopping the engine kills running containers (their data remains) and removes rootd's network rules.\n" +
                    "• Kernel rebuilds are intentionally avoided so weekly LineageOS OTA updates keep working; namespace isolation cannot be restored without a custom kernel.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
