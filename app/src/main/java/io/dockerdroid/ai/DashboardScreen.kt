package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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

private fun engineStatusColor(status: EngineStatus): Color = when (status) {
    is EngineStatus.Running -> OkGreen
    is EngineStatus.Starting, is EngineStatus.Stopping -> WarnAmber
    is EngineStatus.Error -> ErrRed
    EngineStatus.Stopped -> DimText
}

@Composable
private fun EngineHeroCard(
    status: EngineStatus,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val color = engineStatusColor(status)
    val title = when (status) {
        is EngineStatus.Running -> "Running"
        is EngineStatus.Starting -> "Starting…"
        is EngineStatus.Stopping -> "Stopping…"
        is EngineStatus.Error -> "Error"
        EngineStatus.Stopped -> "Stopped"
    }
    val detail = when (status) {
        is EngineStatus.Running -> "Docker API is ready for containers and OpenCode."
        is EngineStatus.Starting -> "Launching the Docker daemon…"
        is EngineStatus.Stopping -> "Stopping containers and the Docker daemon…"
        is EngineStatus.Error -> status.message.ifBlank { "Docker failed to start." }
        EngineStatus.Stopped -> "Start the engine to run containers and OpenCode."
    }
    val transitioning = status is EngineStatus.Starting || status is EngineStatus.Stopping

    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier.background(
                Brush.linearGradient(
                    listOf(
                        color.copy(alpha = 0.18f),
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.surface,
                    )
                )
            )
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(color.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (transitioning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.5.dp,
                                color = color,
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(color),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        Text(
                            text = "Docker engine",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = title,
                            fontSize = 26.sp,
                            lineHeight = 30.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (status is EngineStatus.Stopped) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                color
                            },
                        )
                    }
                }
                Text(
                    text = detail,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = if (status is EngineStatus.Error) ErrRed else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                when (status) {
                    EngineStatus.Stopped, is EngineStatus.Error -> Button(
                        onClick = onStart,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 11.dp),
                    ) {
                        Text(if (status is EngineStatus.Error) "Retry engine" else "Start engine")
                    }
                    is EngineStatus.Running, is EngineStatus.Starting -> OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, ErrRed.copy(alpha = 0.45f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrRed),
                        contentPadding = PaddingValues(vertical = 11.dp),
                    ) {
                        Text("Stop engine")
                    }
                    is EngineStatus.Stopping -> OutlinedButton(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 11.dp),
                    ) {
                        Text("Stopping…")
                    }
                }
            }
        }
    }
}

@Composable
fun DashboardScreen(
    status: EngineStatus,
    onOpenImages: () -> Unit = {},
    onOpenContainers: (ContainerSection) -> Unit = {},
) {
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
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenHeader("Engine") {
            StatusPill(status)
        }

        EngineHeroCard(
            status = status,
            onStart = { EngineService.start(context) },
            onStop = { EngineController.requestStopConfirmation() },
        )

        error?.let {
            NoticeBanner("Refresh error: $it", ErrRed)
        }

        if (status is EngineStatus.Running) {
            info?.let { i ->
                SectionCard("Overview") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatTile(
                            label = "Running containers",
                            value = "${i.runningContainers}/${i.runningContainers + i.stoppedContainers}",
                            modifier = Modifier.weight(1f),
                            onClick = { onOpenContainers(ContainerSection.Containers) },
                        )
                        StatTile(
                            label = "Images",
                            value = i.images.toString(),
                            modifier = Modifier.weight(1f),
                            onClick = onOpenImages,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatTile(
                            label = "Volumes",
                            value = i.volumes.toString(),
                            modifier = Modifier.weight(1f),
                            onClick = { onOpenContainers(ContainerSection.Volumes) },
                        )
                        StatTile(
                            label = "Free storage",
                            value = formatBytes(i.storageFreeBytes),
                            modifier = Modifier.weight(1f),
                        )
                    }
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
                    if (i.checks.isEmpty()) {
                        Text(
                            "No diagnostics returned.",
                            fontSize = 12.sp,
                            color = DimText,
                        )
                    }
                    i.checks.sortedBy { if (it.ok) 1 else 0 }.forEach { check ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (check.ok) "✓" else "✗",
                                    color = if (check.ok) OkGreen else ErrRed,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                )
                                Text(
                                    text = check.name,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                            Text(
                                text = check.detail,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                maxLines = if (check.ok) 2 else 6,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!check.ok && check.fix.isNotBlank()) {
                                Text(
                                    text = "Fix: ${check.fix}",
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = WarnAmber,
                                )
                            }
                        }
                    }
                }

                val h = status.handshake
                CollapsibleCard("Engine details") {
                    KV("Version", h.version)
                    KV("API version", h.apiVersion)
                    KV("Unix socket", h.unixSocket)
                    KV("Data dir", h.dataDir)
                    KV("PID", h.pid.toString())
                }
            } ?: SectionCard("Overview") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        "Reading Docker state…",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
