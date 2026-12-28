package io.dockerdroid.ai

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private fun diagnosticsReport(info: EngineInfo): String = buildString {
    appendLine("DockerDroid AI diagnostics")
    appendLine("Engine: ${info.version}")
    appendLine("OS/arch: ${info.operatingSystem}/${info.architecture}")
    appendLine(
        "Containers: ${info.runningContainers} running, ${info.stoppedContainers} stopped · " +
            "${formatCount(info.images, "image")} · ${formatCount(info.volumes, "volume")}"
    )
    appendLine(
        "Storage: ${formatBytes(info.storageFreeBytes)} free of ${formatBytes(info.storageTotalBytes)}"
    )
    for (check in info.checks) {
        appendLine("${if (check.ok) "[ok]" else "[fail]"} ${check.name}: ${check.detail}")
        if (!check.ok && check.fix.isNotBlank()) appendLine("  fix: ${check.fix}")
    }
}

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
                EngineController.cachedInfo = value
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(3000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ScreenHeader("Engine") {
            StatusPill(status)
        }

        SectionCard("Control") {
            when (status) {
                is EngineStatus.Running -> {
                    val h = status.handshake
                    Text(
                        "API ${h.listenAddr} · PID ${h.pid}",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is EngineStatus.Starting -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        "Starting Docker engine…",
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                is EngineStatus.Stopping -> Text("Stopping Docker engine…", fontSize = 12.sp)
                is EngineStatus.Error -> Text(
                    status.message,
                    color = ErrRed,
                    fontSize = 12.sp,
                )
                EngineStatus.Stopped -> Text(
                    "Engine stopped.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { EngineService.start(context) },
                    enabled = status is EngineStatus.Stopped || status is EngineStatus.Error,
                ) {
                    Text(if (status is EngineStatus.Error) "Retry" else "Start")
                }
                OutlinedButton(
                    onClick = { EngineController.requestStopConfirmation() },
                    enabled = status is EngineStatus.Running || status is EngineStatus.Starting,
                ) {
                    Text("Stop")
                }
            }
        }

        info?.let { i ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                StatTile(
                    label = "Containers",
                    value = "${i.runningContainers}/${i.runningContainers + i.stoppedContainers}",
                    modifier = Modifier.weight(1f),
                )
                StatTile(
                    label = "Images",
                    value = i.images.toString(),
                    modifier = Modifier.weight(1f),
                )
                StatTile(
                    label = "Volumes",
                    value = i.volumes.toString(),
                    modifier = Modifier.weight(1f),
                )
                StatTile(
                    label = "Free",
                    value = formatBytes(i.storageFreeBytes),
                    modifier = Modifier.weight(1f),
                )
            }

            val failing = i.checks.filter { !it.ok }
            CollapsibleCard(
                title = "Diagnostics",
                initiallyExpanded = failing.isNotEmpty(),
                trailing = {
                    if (i.checks.isNotEmpty()) {
                        SmallTag(
                            text = if (failing.isEmpty()) "${i.checks.size}/${i.checks.size}" else "${failing.size} failed",
                            color = if (failing.isEmpty()) OkGreen else ErrRed,
                        )
                    }
                },
            ) {
                if (i.checks.isEmpty()) {
                    Text("No diagnostics returned.", fontSize = 11.sp, color = DimText)
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactAction(
                            text = "Share diagnostics",
                            onClick = {
                                shareText(context, "DockerDroid diagnostics", diagnosticsReport(i))
                            },
                        )
                    }
                }
                i.checks.sortedBy { if (it.ok) 1 else 0 }.forEach { check ->
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (check.ok) "✓" else "✗",
                                color = if (check.ok) OkGreen else ErrRed,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                            )
                            Text(
                                text = check.name,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(start = 5.dp),
                            )
                        }
                        Text(
                            text = check.detail,
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            maxLines = if (check.ok) 2 else 6,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!check.ok && check.fix.isNotBlank()) {
                            Text(
                                text = "Fix: ${check.fix}",
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                color = WarnAmber,
                            )
                        }
                    }
                }
            }

            (status as? EngineStatus.Running)?.let { running ->
                val h = running.handshake
                CollapsibleCard("Engine details") {
                    KV("Version", h.version)
                    KV("API version", h.apiVersion)
                    KV("Unix socket", h.unixSocket)
                    KV("Data dir", h.dataDir)
                    KV("PID", h.pid.toString())
                }
            }
        }

        error?.let {
            Text("Refresh error: $it", color = ErrRed, fontSize = 11.sp)
        }
    }
}
