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
                    Text("  Extracting runtime assets and starting daemon…", fontSize = 13.sp)
                }
                is EngineStatus.Stopping -> Text("Stopping engine and container processes…", fontSize = 13.sp)
                is EngineStatus.Error -> Text(
                    status.message,
                    color = ErrRed,
                    fontSize = 12.sp,
                )
                EngineStatus.Stopped -> Text(
                    "Engine is stopped. Starting it extracts the bundled PRoot runtime and launches the native ARM64 daemon in a foreground service.",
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
                KV("Networking", if (i.hostNetworking) "host network (-p recorded, not remapped)" else "disabled")
                KV("Containers", "${i.runningContainers} running / ${i.stoppedContainers} stopped")
                KV("Images", i.images.toString())
                KV("Volumes", i.volumes.toString())
                KV("Free storage", "${formatBytes(i.storageFreeBytes)} of ${formatBytes(i.storageTotalBytes)}")
                if (i.pidNamespace.isNotBlank()) KV("Kernel PID namespace", i.pidNamespace)
            }

            SectionCard("Native Docker feasibility") {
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
                    "• Host networking only. Port mappings such as -p 8080:80 are parsed and stored for Docker CLI compatibility, but PRoot cannot remap ports; services listen directly on the Android host network.\n" +
                    "• PRoot is user-space path translation, not a security sandbox. Read-only bind mounts (ro) are not enforced as read-only.\n" +
                    "• Native Docker needs kernel PID namespaces. Stock LineageOS ARM64 (ARM64 Android device) kernels have CONFIG_PID_NS disabled; APatch/KernelPatch cannot add compiled-out namespaces, and this project intentionally avoids kernel rebuilds so weekly LineageOS OTA updates keep working.\n" +
                    "• This build environment had no physical ARM64 Android device or Android emulator attached. Host-side engine tests and the APK build pass, but on-device PRoot behavior is unverified here; check these diagnostics on the device.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
