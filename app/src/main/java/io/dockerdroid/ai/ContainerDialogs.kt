package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private fun containerDetailText(c: ContainerInfo): String = buildString {
    appendLine("Name: ${c.name}")
    appendLine("ID: ${c.id}")
    appendLine("Image: ${c.image}")
    appendLine("State: ${c.state} (${c.status})")
    if (c.command.isNotBlank()) appendLine("Command: ${c.command}")
    if (c.composeProject.isNotBlank()) {
        appendLine(
            "Compose: ${c.composeProject}" +
                if (c.composeService.isNotBlank()) "/${c.composeService}" else ""
        )
    }
    if (c.createdAt.isNotBlank()) appendLine("Created: ${formatTimestamp(c.createdAt)}")
    if (c.startedAt.isNotBlank()) appendLine("Started: ${formatTimestamp(c.startedAt)}")
    if (c.finishedAt.isNotBlank()) appendLine("Finished: ${formatTimestamp(c.finishedAt)}")
    if (c.restartCount > 0) appendLine("Restarts: ${c.restartCount}")
    if (c.ports.isNotEmpty()) appendLine("Ports:\n" + c.ports.joinToString("\n") { "  $it" })
    if (c.mounts.isNotEmpty()) appendLine("Mounts:\n" + c.mounts.joinToString("\n") { "  ${it.summary}" })
}

private fun formatProcessTable(p: ContainerProcesses): String {
    if (p.titles.isEmpty() || p.processes.isEmpty()) return "No processes."
    val rows = p.processes.take(60)
    val widths = p.titles.indices.map { i ->
        maxOf(p.titles[i].length, rows.maxOfOrNull { it.getOrElse(i) { "" }.length } ?: 0)
    }
    fun line(cells: List<String>): String =
        cells.mapIndexed { i, cell -> cell.padEnd(widths.getOrElse(i) { cell.length }) }
            .joinToString("  ")
            .trimEnd()
    val lines = ArrayList<String>()
    lines.add(line(p.titles))
    rows.forEach { row ->
        lines.add(line(p.titles.indices.map { row.getOrElse(it) { "" } }))
    }
    if (p.processes.size > rows.size) lines.add("… ${p.processes.size - rows.size} more")
    return lines.joinToString("\n")
}

@Composable
private fun DetailLine(label: String, value: String, mono: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = label,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text = value,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ContainerDetailDialog(
    target: ContainerInfo,
    api: EngineApi?,
    onDismiss: () -> Unit,
    onLogs: () -> Unit,
    onShell: () -> Unit,
    onFiles: () -> Unit,
    onAssistant: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var showMonitor by remember(target.id) { mutableStateOf(false) }
    var stats by remember(target.id) { mutableStateOf<ContainerStats?>(null) }
    var processes by remember(target.id) { mutableStateOf<ContainerProcesses?>(null) }
    var monitorError by remember(target.id) { mutableStateOf<String?>(null) }
    var monitorLoading by remember(target.id) { mutableStateOf(false) }
    var refreshTick by remember(target.id) { mutableStateOf(0) }
    LaunchedEffect(showMonitor, refreshTick, target.id) {
        if (!showMonitor || !target.isRunning || api == null) return@LaunchedEffect
        monitorLoading = true
        try {
            while (true) {
                try {
                    val (s, p) = withContext(Dispatchers.IO) {
                        api.containerStats(target.id) to api.containerProcesses(target.id)
                    }
                    stats = s
                    processes = p
                    monitorError = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    monitorError = e.message ?: e.toString()
                    break
                }
                monitorLoading = false
                delay(3000)
            }
        } finally {
            monitorLoading = false
        }
    }
    CompactDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Container · ${target.name}",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val color = stateColor(target.state)
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(color),
                    )
                    SmallTag(
                        text = target.state + if (target.state == "exited") " ${target.exitCode}" else "",
                        color = color,
                    )
                    Text(
                        text = target.status,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CompactAction(
                        text = "Copy",
                        onClick = {
                            copyTextToClipboard(context, target.name, containerDetailText(target))
                        },
                    )
                    CompactAction(text = "Logs", onClick = onLogs)
                    if (onAssistant != null) {
                        CompactAction(
                            text = "Assistant",
                            color = AccentBlue,
                            onClick = onAssistant,
                        )
                    }
                    if (target.isRunning) {
                        CompactAction(text = "Shell", color = AccentBlue, onClick = onShell)
                        CompactAction(
                            text = "Files",
                            color = AccentBlue,
                            onClick = onFiles,
                        )
                        if (api != null) {
                            CompactAction(
                                text = if (showMonitor) "Hide monitor" else "Monitor",
                                color = AccentBlue,
                                onClick = { showMonitor = !showMonitor },
                            )
                        }
                    }
                }
                DetailLine("ID", target.id, mono = true)
                DetailLine("Image", target.image)
                if (target.command.isNotBlank()) {
                    DetailLine("Command", target.command, mono = true)
                }
                if (target.composeProject.isNotBlank()) {
                    DetailLine(
                        "Compose project",
                        target.composeProject +
                            if (target.composeService.isNotBlank()) " / ${target.composeService}" else "",
                    )
                }
                if (target.createdAt.isNotBlank()) {
                    DetailLine("Created", formatTimestamp(target.createdAt))
                }
                if (target.startedAt.isNotBlank()) {
                    DetailLine("Started", formatTimestamp(target.startedAt))
                }
                if (target.finishedAt.isNotBlank()) {
                    DetailLine("Finished", formatTimestamp(target.finishedAt))
                }
                if (target.restartCount > 0) {
                    DetailLine("Restarts", target.restartCount.toString())
                }
                if (target.restartPolicy.isNotBlank()) {
                    DetailLine("Restart policy", target.restartPolicy)
                }
                if (target.ports.isNotEmpty()) {
                    DetailLine("Ports", target.ports.joinToString("\n"), mono = true)
                }
                if (target.mounts.isNotEmpty()) {
                    DetailLine(
                        "Mounts",
                        target.mounts.joinToString("\n") { it.summary },
                        mono = true,
                    )
                }
                if (showMonitor && target.isRunning && api != null) {
                    if (monitorLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    monitorError?.let { NoticeBanner(it, ErrRed) }
                    stats?.let { s ->
                        DetailLine(
                            "CPU",
                            String.format(Locale.US, "%.1f%%", s.cpuPercent),
                        )
                        DetailLine(
                            "Memory",
                            "${formatBytes(s.memoryUsage)} / ${formatBytes(s.memoryLimit)} (" +
                                String.format(Locale.US, "%.1f%%", s.memoryPercent) + ")",
                        )
                        DetailLine(
                            "Network",
                            "RX ${formatBytes(s.networkRx)} · TX ${formatBytes(s.networkTx)}",
                        )
                        DetailLine(
                            "Block I/O",
                            "Read ${formatBytes(s.blockRead)} · Write ${formatBytes(s.blockWrite)}",
                        )
                        DetailLine("PIDs", s.pids.toString())
                    }
                    processes?.let { p ->
                        DetailLine(
                            "Processes (${p.processes.size})",
                            formatProcessTable(p),
                            mono = true,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactAction(
                            text = "Refresh",
                            enabled = !monitorLoading,
                            onClick = { refreshTick++ },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComposeProjectDetailDialog(
    project: ComposeProject,
    containers: List<ContainerInfo>,
    api: EngineApi,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    onOpenShell: (ContainerInfo) -> Unit,
    onOpenLogs: (ContainerInfo) -> Unit,
    onOpenContainerDetail: (ContainerInfo) -> Unit,
    onOpenEditor: (String) -> Unit,
    onOutput: (String, String) -> Unit,
    onOpenFiles: (String) -> Unit,
    onAssistant: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(project.name) { mutableStateOf<String?>(null) }
    var error by remember(project.name) { mutableStateOf<String?>(null) }
    var content by remember(project.name) { mutableStateOf<String?>(null) }
    var loadingContent by remember(project.name) { mutableStateOf(true) }
    var showConfig by remember(project.name) { mutableStateOf(false) }
    var confirmDown by remember(project.name) { mutableStateOf(false) }
    var showLogs by remember(project.name) { mutableStateOf(false) }
    var logsText by remember(project.name) { mutableStateOf("") }
    var logsError by remember(project.name) { mutableStateOf<String?>(null) }
    var logsLoading by remember(project.name) { mutableStateOf(false) }
    var logsRefresh by remember(project.name) { mutableStateOf(0) }

    LaunchedEffect(project.name) {
        try {
            val detail = withContext(Dispatchers.IO) { api.getComposeProject(project.name) }
            content = detail.content
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        } finally {
            loadingContent = false
        }
    }

    LaunchedEffect(showLogs, logsRefresh, project.name) {
        if (!showLogs) return@LaunchedEffect
        logsLoading = true
        logsError = null
        try {
            logsText = withContext(Dispatchers.IO) { api.composeLogs(project.name, 300) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logsError = e.message ?: e.toString()
        } finally {
            logsLoading = false
        }
    }

    fun runProjectAction(key: String, fallback: String, block: suspend () -> String) {
        scope.launch {
            busy = key
            error = null
            try {
                val out = withContext(Dispatchers.IO) { block() }
                onOutput("Compose · ${project.name}", out.ifBlank { fallback })
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busy = null
            }
        }
    }

    fun runContainerAction(target: ContainerInfo, key: String, block: suspend () -> Unit) {
        scope.launch {
            busy = "container:${target.id}:$key"
            error = null
            try {
                withContext(Dispatchers.IO) { block() }
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busy = null
            }
        }
    }

    val tagColor = composeStatusColor(project.status)
    val sortedContainers = containers.sortedWith(
        compareBy<ContainerInfo> { it.composeService }.thenBy { it.name }
    )
    val configText = content.orEmpty()

    CompactDialog(
        onDismissRequest = { if (busy == null) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Project · ${project.name}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    SmallTag(composeStatusLabel(project.status), tagColor)
                    Text(
                        text = buildString {
                            append("${project.running}/${project.total} running")
                            if (project.paused > 0) append(" · ${project.paused} paused")
                        },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (project.configFile.isNotBlank()) {
                    DetailLine(
                        "Compose file" + if (project.managed) " (managed)" else "",
                        project.configFile,
                        mono = true,
                    )
                }
                if (busy != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                error?.let { NoticeBanner(it, ErrRed) }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (!project.isRunning && !project.isPaused && project.configFile.isNotBlank()) {
                        CompactAction(
                            text = "Start",
                            color = OkGreen,
                            enabled = busy == null,
                            onClick = {
                                runProjectAction("up", "Project ${project.name} started.") {
                                    api.composeUp(project.name)
                                }
                            },
                        )
                    }
                    if (project.running > 0) {
                        CompactAction(
                            text = "Pause",
                            color = WarnAmber,
                            enabled = busy == null,
                            onClick = {
                                runProjectAction("pause", "Project ${project.name} paused.") {
                                    api.composePause(project.name)
                                }
                            },
                        )
                    }
                    if (project.paused > 0) {
                        CompactAction(
                            text = "Unpause",
                            color = OkGreen,
                            enabled = busy == null,
                            onClick = {
                                runProjectAction("unpause", "Project ${project.name} unpaused.") {
                                    api.composeUnpause(project.name)
                                }
                            },
                        )
                    }
                    if (project.activeCount > 0) {
                        CompactAction(
                            text = "Stop",
                            color = WarnAmber,
                            enabled = busy == null,
                            onClick = {
                                runProjectAction("stop", "Project ${project.name} stopped.") {
                                    api.composeStop(project.name)
                                }
                            },
                        )
                    }
                    if (project.hasContainers) {
                        CompactAction(
                            text = "Restart",
                            enabled = busy == null && project.configFile.isNotBlank(),
                            onClick = {
                                runProjectAction("restart", "Project ${project.name} restarted.") {
                                    api.composeRestart(project.name)
                                }
                            },
                        )
                    }
                    if (project.configFile.isNotBlank()) {
                        CompactAction(
                            text = "Pull",
                            color = AccentBlue,
                            enabled = busy == null,
                            onClick = {
                                runProjectAction("pull", "Project ${project.name} images pulled.") {
                                    api.composePull(project.name)
                                }
                            },
                        )
                        CompactAction(
                            text = "Update",
                            color = AccentBlue,
                            enabled = busy == null,
                            onClick = {
                                runProjectAction("update", "Project ${project.name} updated.") {
                                    api.composeUp(project.name, pull = true)
                                }
                            },
                        )
                    }
                    CompactAction(
                        text = "Logs",
                        enabled = busy == null && project.hasContainers,
                        onClick = { showLogs = true },
                    )
                    if (project.hasContainers) {
                        CompactAction(
                            text = "Down",
                            color = WarnAmber,
                            enabled = busy == null,
                            onClick = { confirmDown = true },
                        )
                    }
                    if (onAssistant != null) {
                        CompactAction(
                            text = "Assistant",
                            color = AccentBlue,
                            enabled = busy == null,
                            onClick = onAssistant,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Config",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    if (loadingContent) {
                        Text(
                            text = "Loading…",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    CompactAction(
                        text = if (showConfig) "Hide" else "Preview",
                        enabled = configText.isNotBlank(),
                        onClick = { showConfig = !showConfig },
                    )
                    CompactAction(
                        text = "Copy",
                        enabled = configText.isNotBlank(),
                        onClick = {
                            copyTextToClipboard(context, "${project.name}.yaml", configText)
                        },
                    )
                    CompactAction(
                        text = "Share",
                        enabled = configText.isNotBlank(),
                        onClick = { shareText(context, "${project.name}.yaml", configText) },
                    )
                    CompactAction(
                        text = "Edit",
                        enabled = configText.isNotBlank() && busy == null,
                        onClick = { onOpenEditor(configText) },
                    )
                    if (project.managed && project.fileName.isNotBlank()) {
                        CompactAction(
                            text = "Open in Files",
                            color = AccentBlue,
                            enabled = busy == null,
                            onClick = { onOpenFiles("/compose/${project.fileName}") },
                        )
                    }
                }
                if (showConfig && configText.isNotBlank()) {
                    SelectionContainer {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            ),
                        ) {
                            Text(
                                text = highlightYaml(configText),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(7.dp),
                            )
                        }
                    }
                } else if (!loadingContent && configText.isBlank()) {
                    Text(
                        text = "No readable compose file for this project.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = "Services",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (sortedContainers.isEmpty()) {
                    Text(
                        text = "No containers. Start the project to create them.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                sortedContainers.forEach { c ->
                    val service = c.composeService.ifBlank { c.name }
                    val stateTint = stateColor(c.state)
                    val containerBusy = busy?.startsWith("container:${c.id}:") == true
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        ),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(stateTint),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = service,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (c.name != service) {
                                        Text(
                                            text = c.name,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                SmallTag(
                                    text = c.state + if (c.state == "exited") " ${c.exitCode}" else "",
                                    color = stateTint,
                                )
                            }
                            Text(
                                text = c.image,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (c.ports.isNotEmpty()) {
                                Text(
                                    text = c.ports.joinToString(" · "),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (containerBusy) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (!c.isRunning && !c.isPaused) {
                                    CompactAction(
                                        text = "Start",
                                        color = OkGreen,
                                        enabled = busy == null,
                                        onClick = {
                                            runContainerAction(c, "start") { api.startContainer(c.id) }
                                        },
                                    )
                                }
                                if (c.isRunning) {
                                    CompactAction(
                                        text = "Stop",
                                        color = WarnAmber,
                                        enabled = busy == null,
                                        onClick = {
                                            runContainerAction(c, "stop") { api.stopContainer(c.id, 8) }
                                        },
                                    )
                                    CompactAction(
                                        text = "Pause",
                                        color = WarnAmber,
                                        enabled = busy == null,
                                        onClick = {
                                            runContainerAction(c, "pause") { api.pauseContainer(c.id) }
                                        },
                                    )
                                }
                                if (c.isPaused) {
                                    CompactAction(
                                        text = "Unpause",
                                        color = OkGreen,
                                        enabled = busy == null,
                                        onClick = {
                                            runContainerAction(c, "unpause") { api.unpauseContainer(c.id) }
                                        },
                                    )
                                }
                                if (!c.isPaused) {
                                    CompactAction(
                                        text = "Restart",
                                        enabled = busy == null,
                                        onClick = {
                                            runContainerAction(c, "restart") { api.restartContainer(c.id, 8) }
                                        },
                                    )
                                }
                                CompactAction(
                                    text = "Logs",
                                    enabled = busy == null,
                                    onClick = { onOpenLogs(c) },
                                )
                                if (c.isRunning) {
                                    CompactAction(
                                        text = "Shell",
                                        color = AccentBlue,
                                        enabled = busy == null,
                                        onClick = { onOpenShell(c) },
                                    )
                                }
                                CompactAction(
                                    text = "Details",
                                    enabled = busy == null,
                                    onClick = { onOpenContainerDetail(c) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = busy == null) { Text("Close") }
        },
    )

    if (confirmDown) {
        ConfirmActionDialog(
            title = "Take project down?",
            message = "Stops and removes containers and networks for '${project.name}'. Named volumes are kept.",
            confirmLabel = "Down",
            onDismiss = { confirmDown = false },
            onConfirm = {
                confirmDown = false
                runProjectAction("down", "Project ${project.name} stopped.") {
                    api.composeDown(project.name, removeVolumes = false)
                }
            },
        )
    }

    if (showLogs) {
        CompactDialog(
            onDismissRequest = { showLogs = false },
            title = { Text("Logs · ${project.name}", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        CompactAction(
                            text = "Copy",
                            enabled = logsText.isNotBlank(),
                            onClick = { copyTextToClipboard(context, "Compose logs", logsText) },
                        )
                        CompactAction(
                            text = "Share",
                            enabled = logsText.isNotBlank(),
                            onClick = { shareText(context, "Logs · ${project.name}", logsText) },
                        )
                        CompactAction(
                            text = "Refresh",
                            enabled = !logsLoading,
                            onClick = { logsRefresh++ },
                        )
                    }
                    if (logsLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    logsError?.let { NoticeBanner(it, ErrRed) }
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 320.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                text = logsText.ifBlank { if (logsLoading) "Loading…" else "(no logs yet)" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLogs = false }) { Text("Close") }
            },
        )
    }
}
