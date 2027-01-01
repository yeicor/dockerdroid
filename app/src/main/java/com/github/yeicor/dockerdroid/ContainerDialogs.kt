package com.github.yeicor.dockerdroid

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private fun mbField(bytes: Long): String =
    if (bytes > 0) ((bytes + 1024 * 1024 - 1) / (1024 * 1024)).toString() else ""

fun healthcheckConfigText(c: ContainerInfo): String = buildList {
    if (c.healthcheckTest.isNotEmpty()) {
        val test = when (c.healthcheckTest[0].uppercase()) {
            "NONE" -> "disabled"
            "CMD-SHELL" -> "CMD-SHELL " + c.healthcheckTest.drop(1).joinToString(" ")
            "CMD" -> "CMD " + c.healthcheckTest.drop(1).joinToString(" ")
            else -> c.healthcheckTest.joinToString(" ")
        }
        add("test $test")
    }
    if (c.healthcheckIntervalSeconds > 0) add("interval ${c.healthcheckIntervalSeconds}s")
    if (c.healthcheckTimeoutSeconds > 0) add("timeout ${c.healthcheckTimeoutSeconds}s")
    if (c.healthcheckStartPeriodSeconds > 0) add("start period ${c.healthcheckStartPeriodSeconds}s")
    if (c.healthcheckRetries > 0) add("retries ${c.healthcheckRetries}")
}.joinToString("\n")

fun healthLogText(log: List<ContainerHealthLog>, limit: Int = 5): String {
    if (log.isEmpty()) return ""
    val recent = log.takeLast(limit.coerceAtLeast(1))
    return recent.joinToString("\n") { entry ->
        val time = formatTimestamp(entry.end.ifBlank { entry.start })
        val header = buildList {
            if (time.isNotBlank()) add(time)
            add("exit ${entry.exitCode}")
        }.joinToString(" · ")
        val output = entry.output.trim().lineSequence()
            .filter { it.isNotBlank() }
            .take(4)
            .joinToString("\n  ")
        if (output.isBlank()) header else "$header\n  $output"
    }
}

fun containerInfoText(c: ContainerInfo): String = buildString {
    appendLine("Container: ${c.name}")
    appendLine("ID: ${c.id}")
    appendLine("Image: ${c.image}")
    if (c.imageId.isNotBlank()) appendLine("Image ID: ${c.imageId}")
    appendLine("State: ${c.state}" + if (c.state == "exited") " (${c.exitCode})" else "")
    if (c.status.isNotBlank()) appendLine("Status: ${c.status}")
    if (c.health.isNotBlank()) appendLine("Health: ${c.health}")
    if (c.command.isNotBlank()) appendLine("Command: ${c.command}")
    if (c.entrypoint.isNotEmpty()) appendLine("Entrypoint: ${joinCommandTokens(c.entrypoint)}")
    if (c.cmd.isNotEmpty()) appendLine("Cmd: ${joinCommandTokens(c.cmd)}")
    if (c.composeProject.isNotBlank()) {
        appendLine(
            "Compose project: ${c.composeProject}" +
                if (c.composeService.isNotBlank()) " / ${c.composeService}" else ""
        )
    }
    if (c.hostname.isNotBlank()) appendLine("Hostname: ${c.hostname}")
    if (c.domainname.isNotBlank()) appendLine("Domain name: ${c.domainname}")
    if (c.macAddress.isNotBlank()) appendLine("MAC address: ${c.macAddress}")
    if (c.user.isNotBlank()) appendLine("User: ${c.user}")
    if (c.workingDir.isNotBlank()) appendLine("Working dir: ${c.workingDir}")
    if (c.createdAt.isNotBlank()) appendLine("Created: ${formatTimestamp(c.createdAt)}")
    if (c.startedAt.isNotBlank()) appendLine("Started: ${formatTimestamp(c.startedAt)}")
    if (c.finishedAt.isNotBlank()) appendLine("Finished: ${formatTimestamp(c.finishedAt)}")
    if (c.restartCount > 0) appendLine("Restarts: ${c.restartCount}")
    if (c.restartPolicy.isNotBlank()) appendLine("Restart policy: ${c.restartPolicy}")
    if (c.pid > 0) appendLine("PID: ${c.pid}")
    if (c.oomKilled) appendLine("OOM killed: yes")
    if (c.error.isNotBlank()) appendLine("Error: ${c.error}")
    if (c.memoryBytes > 0) appendLine("Memory limit: ${formatBytes(c.memoryBytes)}")
    if (c.memoryReservationBytes > 0) {
        appendLine("Memory reservation: ${formatBytes(c.memoryReservationBytes)}")
    }
    if (c.memorySwapBytes == -1L) {
        appendLine("Memory swap: unlimited")
    } else if (c.memorySwapBytes > 0) {
        appendLine("Memory swap: ${formatBytes(c.memorySwapBytes)}")
    }
    if (c.nanoCpus > 0) {
        appendLine("CPU limit: " + String.format(Locale.US, "%.2f cores", c.cpuLimitCores))
    }
    if (c.cpuShares > 0) appendLine("CPU shares: ${c.cpuShares}")
    if (c.cpuPeriod > 0) appendLine("CPU period: ${c.cpuPeriod}µs")
    if (c.cpuQuota != 0L) {
        appendLine("CPU quota: " + if (c.cpuQuota == -1L) "unlimited" else "${c.cpuQuota}µs")
    }
    if (c.cpusetCpus.isNotBlank()) appendLine("CPU set: ${c.cpusetCpus}")
    if (c.cpusetMems.isNotBlank()) appendLine("Memory nodes: ${c.cpusetMems}")
    if (c.blkioWeight > 0) appendLine("Block I/O weight: ${c.blkioWeight}")
    if (c.memorySwappiness >= 0) appendLine("Memory swappiness: ${c.memorySwappiness}")
    if (c.pidsLimit > 0) appendLine("PIDs limit: ${c.pidsLimit}")
    val flags = buildList {
        if (c.tty) add("tty")
        if (c.openStdin) add("open stdin")
        if (c.readOnlyRootfs) add("read-only rootfs")
        if (c.autoRemove) add("auto-remove")
        if (c.privileged) add("privileged")
        if (c.init) add("docker-init")
    }
    if (flags.isNotEmpty()) appendLine("Runtime flags: ${flags.joinToString(", ")}")
    if (c.capAdd.isNotEmpty()) appendLine("Cap add: ${c.capAdd.joinToString(", ")}")
    if (c.capDrop.isNotEmpty()) appendLine("Cap drop: ${c.capDrop.joinToString(", ")}")
    if (c.groupAdd.isNotEmpty()) appendLine("Supplementary groups: ${c.groupAdd.joinToString(", ")}")
    if (c.logDriver.isNotBlank()) appendLine("Log driver: ${c.logDriver}")
    if (c.logOptions.isNotEmpty()) {
        appendLine("Log options:")
        c.logOptions.toSortedMap().forEach { (k, v) -> appendLine("  $k=$v") }
    }
    if (c.networkMode.isNotBlank()) appendLine("Network mode: ${c.networkMode}")
    val networkNames = (c.networks.keys + c.networkAliases.keys).toSortedSet()
    if (networkNames.isNotEmpty()) {
        appendLine("Networks:")
        networkNames.forEach { name ->
            val address = c.networks[name].orEmpty()
            val aliases = c.networkAliases[name].orEmpty()
            val parts = buildList {
                add(name)
                if (address.isNotBlank()) add(address)
                if (aliases.isNotEmpty()) add("aliases: ${aliases.joinToString(", ")}")
            }.joinToString(" · ")
            appendLine("  $parts")
        }
    }
    if (c.extraHosts.isNotEmpty()) {
        appendLine("Extra hosts:")
        c.extraHosts.forEach { appendLine("  $it") }
    }
    if (c.dns.isNotEmpty()) appendLine("DNS: ${c.dns.joinToString(", ")}")
    if (c.dnsSearch.isNotEmpty()) appendLine("DNS search: ${c.dnsSearch.joinToString(", ")}")
    if (c.dnsOptions.isNotEmpty()) appendLine("DNS options: ${c.dnsOptions.joinToString(", ")}")
    if (c.ulimits.isNotEmpty()) {
        appendLine("Ulimits:")
        c.ulimits.sortedBy { it.name }.forEach { item ->
            appendLine("  " + if (item.soft == item.hard) "${item.name}=${item.soft}" else "${item.name}=${item.soft}:${item.hard}")
        }
    }
    if (c.oomScoreAdj != 0) appendLine("OOM score adjustment: ${c.oomScoreAdj}")
    if (c.cgroupParent.isNotBlank()) appendLine("Cgroup parent: ${c.cgroupParent}")
    if (c.sysctls.isNotEmpty()) {
        appendLine("Sysctls:")
        c.sysctls.toSortedMap().forEach { (k, v) -> appendLine("  $k=$v") }
    }
    if (c.tmpfs.isNotEmpty()) {
        appendLine("Tmpfs:")
        c.tmpfs.toSortedMap().forEach { (path, opts) ->
            appendLine("  " + if (opts.isBlank()) path else "$path=$opts")
        }
    }
    if (c.devices.isNotEmpty()) {
        appendLine("Devices:")
        c.devices.forEach { appendLine("  $it") }
    }
    if (c.securityOpt.isNotEmpty()) {
        appendLine("Security options:")
        c.securityOpt.forEach { appendLine("  $it") }
    }
    if (c.shmSizeBytes > 0) appendLine("Shared memory: ${formatBytes(c.shmSizeBytes)}")
    if (c.stopSignal.isNotBlank()) appendLine("Stop signal: ${c.stopSignal}")
    if (c.stopTimeout > 0) appendLine("Stop timeout: ${c.stopTimeout}s")
    val namespaceModes = buildList {
        if (c.ipcMode.isNotBlank()) add("IPC ${c.ipcMode}")
        if (c.pidMode.isNotBlank()) add("PID ${c.pidMode}")
        if (c.utsMode.isNotBlank()) add("UTS ${c.utsMode}")
        if (c.cgroupnsMode.isNotBlank()) add("Cgroup ${c.cgroupnsMode}")
    }
    if (namespaceModes.isNotEmpty()) appendLine("Namespaces: ${namespaceModes.joinToString(", ")}")
    if (c.exposedPorts.isNotEmpty()) appendLine("Exposed ports: ${c.exposedPorts.joinToString(", ")}")
    if (c.ports.isNotEmpty()) {
        appendLine("Ports:")
        c.ports.forEach { appendLine("  $it") }
    }
    if (c.volumesFrom.isNotEmpty()) {
        appendLine("Volumes from:")
        c.volumesFrom.forEach { appendLine("  $it") }
    }
    if (c.mounts.isNotEmpty()) {
        appendLine("Mounts:")
        c.mounts.forEach { appendLine("  ${it.summary}") }
    }
    if (c.env.isNotEmpty()) {
        appendLine("Environment:")
        c.env.forEach { appendLine("  $it") }
    }
    if (c.labels.isNotEmpty()) {
        appendLine("Labels:")
        c.labels.toSortedMap().forEach { (k, v) -> appendLine("  $k=$v") }
    }
    val healthcheck = healthcheckConfigText(c)
    if (healthcheck.isNotBlank()) {
        appendLine("Healthcheck:")
        healthcheck.lineSequence().forEach { appendLine("  $it") }
    }
    val healthLog = healthLogText(c.healthLog, c.healthLog.size)
    if (healthLog.isNotBlank()) {
        appendLine("Health log:")
        healthLog.lineSequence().forEach { appendLine("  $it") }
    }
}.trimEnd()

fun composeProjectInfoText(project: ComposeProject, containers: List<ContainerInfo>): String = buildString {
    appendLine("Compose project: ${project.name}")
    appendLine("Status: ${project.status}")
    appendLine("Containers: ${project.running}/${project.total} running" +
        if (project.paused > 0) " · ${project.paused} paused" else "")
    if (project.managed) appendLine("Managed: yes")
    if (project.configFile.isNotBlank()) appendLine("Compose file: ${project.configFile}")
    if (project.services.isNotEmpty()) appendLine("Services: ${project.services.joinToString(", ")}")
    if (containers.isNotEmpty()) {
        appendLine("Project containers:")
        containers.sortedWith(compareBy<ContainerInfo> { it.composeService }.thenBy { it.name })
            .forEach { c ->
                appendLine(
                    "  ${c.composeService.ifBlank { c.name }} · ${c.name} · ${c.state}" +
                        (if (c.health.isNotBlank()) " (${c.health})" else "") +
                        " · ${c.image}"
                )
            }
    }
}.trimEnd()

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

@Composable
fun RemoveContainerDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
    onRemoved: (ContainerInfo) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var force by remember(container.id) { mutableStateOf(true) }
    var removeVolumes by remember(container.id) { mutableStateOf(false) }
    var busy by remember(container.id) { mutableStateOf(false) }
    var error by remember(container.id) { mutableStateOf<String?>(null) }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Remove container?", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Removes '${container.name}'." +
                        if (force && (container.isRunning || container.isPaused)) " Running containers are stopped first." else "",
                    fontSize = 12.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = force,
                        onCheckedChange = { force = it },
                        enabled = !busy,
                    )
                    Text("Force remove (stops if running)", fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = removeVolumes,
                        onCheckedChange = { removeVolumes = it },
                        enabled = !busy,
                    )
                    Text("Remove anonymous volumes", fontSize = 12.sp, color = WarnAmber)
                }
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            withContext(Dispatchers.IO) {
                                api.removeContainer(container.id, force = force, volumes = removeVolumes)
                            }
                            onRemoved(container)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Removing…" else "Remove", color = ErrRed, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

private val killSignalOptions = listOf(
    "KILL" to "SIGKILL · stop immediately (unsaved data may be lost)",
    "TERM" to "SIGTERM · graceful termination",
    "INT" to "SIGINT · interrupt",
    "HUP" to "SIGHUP · hang up / reload",
    "QUIT" to "SIGQUIT · quit with core dump",
    "USR1" to "SIGUSR1 · application defined",
    "USR2" to "SIGUSR2 · application defined",
    "STOP" to "SIGSTOP · pause the process",
    "CONT" to "SIGCONT · resume the process",
)

@Composable
fun ComposeKillDialog(
    projectName: String,
    enabled: Boolean = true,
    onDismiss: () -> Unit,
    onKill: (String) -> Unit,
) {
    var signal by remember(projectName) { mutableStateOf("KILL") }
    CompactDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        title = { Text("Kill project containers?", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Sends a signal to all running containers in '$projectName'.",
                    fontSize = 12.sp,
                )
                OverflowRow(spacing = 5.dp) {
                    killSignalOptions.forEach { (value, _) ->
                        FilterChip(
                            selected = signal == value,
                            onClick = { signal = value },
                            enabled = enabled,
                            label = { Text(value, fontSize = 11.sp) },
                        )
                    }
                }
                Text(
                    text = killSignalOptions.firstOrNull { it.first == signal }?.second.orEmpty(),
                    fontSize = 12.sp,
                    color = if (signal == "KILL" || signal == "STOP") {
                        WarnAmber
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled,
                onClick = { onKill(signal) },
            ) { Text("Send SIG$signal", color = ErrRed, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = enabled,
            ) { Text("Cancel") }
        },
    )
}

@Composable
fun KillContainerDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
    onKilled: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var signal by remember(container.id) { mutableStateOf("KILL") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val signals = killSignalOptions
    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Send signal", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Signal sent to '${container.name}'.",
                    fontSize = 12.sp,
                )
                OverflowRow(spacing = 5.dp) {
                    signals.forEach { (value, _) ->
                        FilterChip(
                            selected = signal == value,
                            onClick = {
                                signal = value
                                error = null
                            },
                            enabled = !busy,
                            label = { Text(value, fontSize = 11.sp) },
                        )
                    }
                }
                Text(
                    text = signals.firstOrNull { it.first == signal }?.second.orEmpty(),
                    fontSize = 12.sp,
                    color = if (signal == "KILL" || signal == "STOP") WarnAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            withContext(Dispatchers.IO) { api.killContainer(container.id, signal) }
                            onKilled(signal)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Sending…" else "Send SIG$signal") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

private fun changeKindColor(kind: String): androidx.compose.ui.graphics.Color = when (kind) {
    "added" -> OkGreen
    "deleted" -> ErrRed
    "modified" -> WarnAmber
    else -> AccentBlue
}

@Composable
fun RunContainerCommandDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var command by remember(container.id) { mutableStateOf("") }
    var workdir by remember(container.id) { mutableStateOf("") }
    var user by remember(container.id) { mutableStateOf("") }
    var envText by remember(container.id) { mutableStateOf("") }
    var showOptions by remember(container.id) { mutableStateOf(false) }
    var busy by remember(container.id) { mutableStateOf(false) }
    var error by remember(container.id) { mutableStateOf<String?>(null) }
    var result by remember(container.id) { mutableStateOf<ExecRunResult?>(null) }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                "Run command · ${container.name}",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val current = result
                if (current == null) {
                    Text(
                        "Executes a non-interactive command in the running container. Output is capped at 2 MiB and commands time out after 120 seconds.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("Command") },
                        placeholder = { Text("ls -la /") },
                        enabled = !busy,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FilterChip(
                        selected = showOptions,
                        onClick = { showOptions = !showOptions },
                        enabled = !busy,
                        label = { Text("Options", fontSize = 11.sp) },
                    )
                    if (showOptions) {
                        OutlinedTextField(
                            value = workdir,
                            onValueChange = { workdir = it },
                            label = { Text("Working directory (optional)") },
                            placeholder = { Text("/app") },
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = user,
                            onValueChange = { user = it },
                            label = { Text("User / uid:gid (optional)") },
                            placeholder = { Text("1000:1000") },
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = envText,
                            onValueChange = { envText = it },
                            label = { Text("Environment (KEY=VALUE per line)") },
                            enabled = !busy,
                            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    error?.let { NoticeBanner(it, ErrRed) }
                } else {
                    OverflowRow(spacing = 5.dp) {
                        SmallTag(
                            text = "exit ${current.exitCode}",
                            color = if (current.exitCode == 0) OkGreen else ErrRed,
                        )
                        if (current.truncated) SmallTag("output truncated", WarnAmber)
                    }
                    if (current.output.isBlank()) {
                        Text(
                            "Command finished with no output.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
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
                                    text = current.output,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(7.dp),
                                )
                            }
                        }
                        AdaptiveActions(
                            actions = buildList {
                            add(ActionItem(
                                label = "Copy output",
                                enabled = current.output.isNotBlank(),
                                onClick = {
                                    copyTextToClipboard(context, "Command output", current.output)
                                },
                            ))
                                                    },
                        )
                    }
                }
            }
        },
        confirmButton = {
            val current = result
            if (current == null) {
                Button(
                    enabled = !busy && command.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                val tokens = splitCommandTokens(command.trim())
                                if (tokens.isEmpty()) throw IllegalArgumentException("Command is required")
                                val env = parseKeyValueLines(envText, "Environment").entries
                                    .map { "${it.key}=${it.value}" }
                                result = withContext(Dispatchers.IO) {
                                    api.execRun(
                                        containerId = container.id,
                                        cmd = tokens,
                                        workdir = workdir.trim(),
                                        env = env,
                                        user = user.trim(),
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: e.toString()
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "Running…" else "Run") }
            } else {
                Button(onClick = onDismiss) { Text("Close") }
            }
        },
        dismissButton = {
            if (result == null) {
                TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
            }
        },
    )
}

@Composable
fun ContainerChangesDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
) {
    var changes by remember(container.id) { mutableStateOf<List<ContainerChange>?>(null) }
    var busy by remember(container.id) { mutableStateOf(false) }
    var error by remember(container.id) { mutableStateOf<String?>(null) }
    var refreshTick by remember(container.id) { mutableStateOf(0) }

    LaunchedEffect(container.id, refreshTick) {
        busy = true
        error = null
        try {
            changes = withContext(Dispatchers.IO) { api.containerChanges(container.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        } finally {
            busy = false
        }
    }

    CompactDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "Filesystem changes · ${container.name}",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
                val list = changes
                if (list != null) {
                    if (list.isEmpty() && !busy) {
                        Text(
                            "No filesystem changes compared with the image.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (list.isNotEmpty()) {
                        Text(
                            "${formatCount(list.size, "changed path")} compared with the image",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        AdaptiveActions(
                            actions = listOf(
                                ActionItem(
                                    label = "Refresh",
                                    enabled = !busy,
                                    onClick = { refreshTick++ },
                                ),
                            ),
                        )
                        list.forEach { change ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                SmallTag(change.kind, changeKindColor(change.kind))
                                SelectionContainer {
                                    Text(
                                        text = change.path,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
fun ContainerDetailDialog(
    target: ContainerInfo,
    api: EngineApi?,
    onDismiss: () -> Unit,
    onLogs: () -> Unit,
    onShell: () -> Unit,
    onFiles: () -> Unit,
    onAssistant: (() -> Unit)? = null,
    onChanged: () -> Unit = {},
    onDuplicate: ((ContainerInfo) -> Unit)? = null,
    onRemoved: ((ContainerInfo) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val openablePorts = remember(target.id, target.ports) { openablePublishedPorts(target.ports) }
    var showPorts by remember(target.id) { mutableStateOf(false) }
    var monitorSamples by remember(target.id) { mutableStateOf<List<StatsPoint>>(emptyList()) }
    var monitorProcesses by remember(target.id) { mutableStateOf<ContainerProcesses?>(null) }
    var monitorError by remember(target.id) { mutableStateOf<String?>(null) }
    var monitorLoading by remember(target.id) { mutableStateOf(false) }
    var refreshTick by remember(target.id) { mutableStateOf(0) }
    var busyAction by remember(target.id) { mutableStateOf<String?>(null) }
    var actionError by remember(target.id) { mutableStateOf<String?>(null) }
    var actionNotice by remember(target.id) { mutableStateOf<String?>(null) }
    var confirmKill by remember(target.id) { mutableStateOf(false) }
    var showRename by remember(target.id) { mutableStateOf(false) }
    var renameValue by remember(target.id) { mutableStateOf(target.name) }
    var showUpdate by remember(target.id) { mutableStateOf(false) }
    var updatePolicy by remember(target.id) {
        mutableStateOf(target.restartPolicy.substringBefore(":").ifBlank { "no" })
    }
    var updateRetries by remember(target.id) {
        mutableStateOf(target.restartPolicy.substringAfter(":", "").takeIf { ":" in target.restartPolicy }.orEmpty())
    }
    var updateMemory by remember(target.id) {
        mutableStateOf(if (target.memoryBytes > 0) (target.memoryBytes / (1024 * 1024)).toString() else "")
    }
    var updateCpu by remember(target.id) {
        mutableStateOf(
            if (target.nanoCpus > 0) {
                String.format(Locale.US, "%.2f", target.cpuLimitCores).trimEnd('0').trimEnd('.')
            } else {
                ""
            }
        )
    }
    var updateReservation by remember(target.id) {
        mutableStateOf(mbField(target.memoryReservationBytes))
    }
    var updateSwap by remember(target.id) {
        mutableStateOf(
            when {
                target.memorySwapBytes == -1L -> "-1"
                else -> mbField(target.memorySwapBytes)
            }
        )
    }
    var updateShares by remember(target.id) {
        mutableStateOf(if (target.cpuShares > 0) target.cpuShares.toString() else "")
    }
    var updatePids by remember(target.id) {
        mutableStateOf(if (target.pidsLimit > 0) target.pidsLimit.toString() else "")
    }
    var updateCpuPeriod by remember(target.id) {
        mutableStateOf(if (target.cpuPeriod > 0) target.cpuPeriod.toString() else "")
    }
    var updateCpuQuota by remember(target.id) {
        mutableStateOf(if (target.cpuQuota != 0L) target.cpuQuota.toString() else "")
    }
    var updateCpusetCpus by remember(target.id) { mutableStateOf(target.cpusetCpus) }
    var updateCpusetMems by remember(target.id) { mutableStateOf(target.cpusetMems) }
    var updateBlkioWeight by remember(target.id) {
        mutableStateOf(if (target.blkioWeight > 0) target.blkioWeight.toString() else "")
    }
    var updateSwappiness by remember(target.id) {
        mutableStateOf(if (target.memorySwappiness >= 0) target.memorySwappiness.toString() else "")
    }
    var showCommit by remember(target.id) { mutableStateOf(false) }
    var commitRepo by remember(target.id) { mutableStateOf("") }
    var commitTag by remember(target.id) { mutableStateOf("latest") }
    var commitMessage by remember(target.id) { mutableStateOf("") }
    var commitAuthor by remember(target.id) { mutableStateOf("") }
    var commitPause by remember(target.id) { mutableStateOf(true) }
    var showExec by remember(target.id) { mutableStateOf(false) }
    var showChanges by remember(target.id) { mutableStateOf(false) }
    var showNetworks by remember(target.id) { mutableStateOf(false) }
    var showRemove by remember(target.id) { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-tar")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val engine = api
        if (engine == null) {
            actionError = "Start the engine first"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busyAction = "export"
            actionError = null
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open the destination file")
                    output.use { engine.exportContainer(target.id, it) }
                }
                val destination = displayNameForUri(context, uri) ?: "selected file"
                actionNotice = "Exported ${target.name} to $destination"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                actionError = e.message ?: e.toString()
            } finally {
                busyAction = null
            }
        }
    }

    fun runAction(
        key: String,
        notice: String? = null,
        block: suspend (EngineApi) -> Unit,
    ) {
        if (api == null) {
            actionError = "Start the engine first"
            return
        }
        scope.launch {
            busyAction = key
            actionError = null
            try {
                withContext(Dispatchers.IO) { block(api) }
                if (notice != null) actionNotice = notice
                refreshTick++
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                actionError = e.message ?: e.toString()
            } finally {
                busyAction = null
            }
        }
    }

    LaunchedEffect(target.id, target.isRunning, api?.handshake) {
        if (!target.isRunning || api == null) {
            monitorLoading = false
            return@LaunchedEffect
        }
        var previous: ContainerStats? = null
        var lastSampleAt = 0L
        monitorLoading = true
        try {
            while (true) {
                val startedAt = SystemClock.elapsedRealtime()
                try {
                    val current = withContext(Dispatchers.IO) { api.containerStats(target.id) }
                    val elapsed = if (lastSampleAt == 0L) 0L else startedAt - lastSampleAt
                    val point = statsPoint(previous, current, elapsed)
                    previous = current
                    lastSampleAt = startedAt
                    monitorSamples = appendStatsPoint(monitorSamples, point)
                    monitorError = null
                    try {
                        monitorProcesses = withContext(Dispatchers.IO) {
                            api.containerProcesses(target.id)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    monitorError = e.message ?: e.toString()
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
                    if (target.health.isNotBlank()) {
                        SmallTag(
                            text = target.health,
                            color = when (target.health.lowercase()) {
                                "healthy" -> OkGreen
                                "unhealthy" -> ErrRed
                                else -> WarnAmber
                            },
                        )
                    }
                    Text(
                        text = target.status,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (busyAction != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                actionNotice?.let { NoticeBanner(it, OkGreen) }
                actionError?.let { NoticeBanner(it, ErrRed) }
                ActionBar(
                    actions = listOf(
                        ActionItem(label = "Logs", onClick = onLogs),
                    ),
                    overflow = buildList {
                        add(ActionItem(
                            label = "Copy info",
                            color = AccentBlue,
                            onClick = {
                                copyTextToClipboard(
                                    context,
                                    "Container ${target.name}",
                                    containerInfoText(target),
                                )
                            },
                        ))
                        if (target.isRunning && openablePorts.isNotEmpty()) {
                            add(ActionItem(
                                label = "Open port",
                                color = AccentBlue,
                                onClick = {
                                    openPublishedPorts(context, openablePorts) { showPorts = true }
                                },
                            ))
                        }
                        if (onDuplicate != null) {
                            add(ActionItem(
                                label = "Duplicate",
                                color = AccentBlue,
                                onClick = { onDuplicate(target) },
                            ))
                        }
                        if (onAssistant != null) {
                            add(ActionItem(
                                label = "Assistant",
                                color = AccentBlue,
                                onClick = onAssistant,
                            ))
                        }
                        if (target.isRunning) {
                            add(ActionItem(label = "Shell", color = AccentBlue, onClick = onShell))
                            add(ActionItem(
                                label = "Files",
                                color = AccentBlue,
                                onClick = onFiles,
                            ))
                        }
                        if (api != null && target.isRunning) {
                            add(ActionItem(
                                label = "Exec",
                                color = AccentBlue,
                                enabled = busyAction == null,
                                onClick = { showExec = true },
                            ))
                        }
                        if (api != null) {
                            add(ActionItem(
                                label = "Changes",
                                color = AccentBlue,
                                enabled = busyAction == null,
                                onClick = { showChanges = true },
                            ))
                            add(ActionItem(
                                label = "Export",
                                enabled = busyAction == null,
                                onClick = {
                                    actionError = null
                                    exportLauncher.launch(archiveFileName("container", target.name))
                                },
                            ))
                            add(ActionItem(
                                label = "Manage networks",
                                color = AccentBlue,
                                enabled = busyAction == null,
                                onClick = {
                                    actionError = null
                                    showNetworks = true
                                },
                            ))
                            if (onRemoved != null) {
                                add(ActionItem(
                                    label = "Remove",
                                    color = ErrRed,
                                    enabled = busyAction == null,
                                    onClick = {
                                        actionError = null
                                        showRemove = true
                                    },
                                ))
                            }
                        }
                    },
                    overflowLabel = "Tools",
                )
                if (api != null) {
                    ActionBar(
                        actions = buildList {
                            if (!target.isRunning && !target.isPaused) {
                                add(ActionItem(
                                    label = "Start",
                                    color = OkGreen,
                                    enabled = busyAction == null,
                                    onClick = {
                                        runAction("start", "Started ${target.name}") { engine ->
                                            engine.startContainer(target.id)
                                        }
                                    },
                                ))
                            }
                            if (target.isRunning) {
                                add(ActionItem(
                                    label = "Stop",
                                    color = WarnAmber,
                                    enabled = busyAction == null,
                                    onClick = {
                                        runAction("stop", "Stopped ${target.name}") { engine ->
                                            engine.stopContainer(target.id, stopTimeoutFor(target))
                                        }
                                    },
                                ))
                            }
                            if (target.isPaused) {
                                add(ActionItem(
                                    label = "Unpause",
                                    color = OkGreen,
                                    enabled = busyAction == null,
                                    onClick = {
                                        runAction("unpause", "Unpaused ${target.name}") { engine ->
                                            engine.unpauseContainer(target.id)
                                        }
                                    },
                                ))
                            }
                        },
                        overflow = buildList {
                            if (target.isRunning) {
                                add(ActionItem(
                                    label = "Pause",
                                    color = WarnAmber,
                                    enabled = busyAction == null,
                                    onClick = {
                                        runAction("pause", "Paused ${target.name}") { engine ->
                                            engine.pauseContainer(target.id)
                                        }
                                    },
                                ))
                            }
                            if (!target.isPaused) {
                                add(ActionItem(
                                    label = "Restart",
                                    enabled = busyAction == null,
                                    onClick = {
                                        runAction("restart", "Restarted ${target.name}") { engine ->
                                            engine.restartContainer(target.id, stopTimeoutFor(target))
                                        }
                                    },
                                ))
                            }
                            if (target.isRunning || target.isPaused) {
                                add(ActionItem(
                                    label = "Kill",
                                    color = ErrRed,
                                    enabled = busyAction == null,
                                    onClick = { confirmKill = true },
                                ))
                            }
                            add(ActionItem(
                                label = "Rename",
                                enabled = busyAction == null,
                                onClick = {
                                    renameValue = target.name
                                    actionError = null
                                    showRename = true
                                },
                            ))
                            add(ActionItem(
                                label = "Limits",
                                enabled = busyAction == null,
                                onClick = {
                                    actionError = null
                                    updatePolicy = target.restartPolicy.substringBefore(":").ifBlank { "no" }
                                    updateRetries = target.restartPolicy
                                        .substringAfter(":", "")
                                        .takeIf { ":" in target.restartPolicy }
                                        .orEmpty()
                                    updateMemory = if (target.memoryBytes > 0) {
                                        (target.memoryBytes / (1024 * 1024)).toString()
                                    } else {
                                        ""
                                    }
                                    updateCpu = if (target.nanoCpus > 0) {
                                        String.format(Locale.US, "%.2f", target.cpuLimitCores)
                                            .trimEnd('0')
                                            .trimEnd('.')
                                    } else {
                                        ""
                                    }
                                    updateReservation = mbField(target.memoryReservationBytes)
                                    updateSwap = when {
                                        target.memorySwapBytes == -1L -> "-1"
                                        else -> mbField(target.memorySwapBytes)
                                    }
                                    updateShares = if (target.cpuShares > 0) target.cpuShares.toString() else ""
                                    updatePids = if (target.pidsLimit > 0) target.pidsLimit.toString() else ""
                                    updateCpuPeriod = if (target.cpuPeriod > 0) target.cpuPeriod.toString() else ""
                                    updateCpuQuota = if (target.cpuQuota != 0L) target.cpuQuota.toString() else ""
                                    updateCpusetCpus = target.cpusetCpus
                                    updateCpusetMems = target.cpusetMems
                                    updateBlkioWeight = if (target.blkioWeight > 0) target.blkioWeight.toString() else ""
                                    updateSwappiness = if (target.memorySwappiness >= 0) {
                                        target.memorySwappiness.toString()
                                    } else {
                                        ""
                                    }
                                    showUpdate = true
                                },
                            ))
                            add(ActionItem(
                                label = "Commit",
                                color = AccentBlue,
                                enabled = busyAction == null,
                                onClick = {
                                    actionError = null
                                    commitRepo = ""
                                    commitTag = "latest"
                                    commitMessage = ""
                                    commitAuthor = ""
                                    commitPause = true
                                    showCommit = true
                                },
                            ))
                        },
                    )
                }
                if (target.isRunning && api != null) {
                    val latest = monitorSamples.lastOrNull()
                    CollapsibleCard(
                        title = "Monitor",
                        initiallyExpanded = true,
                        trailing = {
                            SmallTag(
                                text = latest?.let {
                                    String.format(Locale.US, "%.0f%% CPU", it.cpuPercent)
                                } ?: if (monitorLoading) "Starting" else "Live",
                                color = AccentBlue,
                            )
                        },
                    ) {
                        MonitorGraphs(
                            samples = monitorSamples,
                            loading = monitorLoading,
                            error = monitorError,
                            processes = monitorProcesses,
                        )
                    }
                }
                DetailLine("ID", target.id, mono = true)
                DetailLine("Image", target.image)
                if (target.imageId.isNotBlank()) DetailLine("Image ID", target.imageId, mono = true)
                val healthcheckConfig = healthcheckConfigText(target)
                if (healthcheckConfig.isNotBlank()) {
                    DetailLine("Healthcheck", healthcheckConfig, mono = true)
                }
                val healthLog = healthLogText(target.healthLog)
                if (healthLog.isNotBlank()) {
                    DetailLine("Health log (${target.healthLog.size})", healthLog, mono = true)
                }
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
                if (target.hostname.isNotBlank()) DetailLine("Hostname", target.hostname)
                if (target.domainname.isNotBlank()) DetailLine("Domain name", target.domainname)
                if (target.macAddress.isNotBlank()) DetailLine("MAC address", target.macAddress, mono = true)
                if (target.user.isNotBlank()) DetailLine("User", target.user)
                if (target.workingDir.isNotBlank()) DetailLine("Working dir", target.workingDir, mono = true)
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
                if (target.pid > 0) DetailLine("PID", target.pid.toString())
                if (target.oomKilled) DetailLine("OOM killed", "yes")
                if (target.error.isNotBlank()) DetailLine("Error", target.error)
                if (target.memoryBytes > 0) {
                    DetailLine("Memory limit", formatBytes(target.memoryBytes))
                }
                if (target.memoryReservationBytes > 0) {
                    DetailLine("Memory reservation", formatBytes(target.memoryReservationBytes))
                }
                if (target.memorySwapBytes == -1L) {
                    DetailLine("Memory swap", "unlimited")
                } else if (target.memorySwapBytes > 0) {
                    DetailLine("Memory swap", formatBytes(target.memorySwapBytes))
                }
                if (target.nanoCpus > 0) {
                    DetailLine("CPU limit", String.format(Locale.US, "%.2f cores", target.cpuLimitCores))
                }
                if (target.cpuShares > 0) {
                    DetailLine("CPU shares", target.cpuShares.toString())
                }
                if (target.cpuPeriod > 0) {
                    DetailLine("CPU period", "${target.cpuPeriod}µs")
                }
                if (target.cpuQuota != 0L) {
                    DetailLine(
                        "CPU quota",
                        if (target.cpuQuota == -1L) "unlimited" else "${target.cpuQuota}µs",
                    )
                }
                if (target.cpusetCpus.isNotBlank()) DetailLine("CPU set", target.cpusetCpus, mono = true)
                if (target.cpusetMems.isNotBlank()) {
                    DetailLine("Memory nodes", target.cpusetMems, mono = true)
                }
                if (target.blkioWeight > 0) {
                    DetailLine("Block I/O weight", target.blkioWeight.toString())
                }
                if (target.memorySwappiness >= 0) {
                    DetailLine("Memory swappiness", target.memorySwappiness.toString())
                }
                if (target.pidsLimit > 0) {
                    DetailLine("PIDs limit", target.pidsLimit.toString())
                }
                val flags = buildList {
                    if (target.tty) add("tty")
                    if (target.openStdin) add("open stdin")
                    if (target.readOnlyRootfs) add("read-only rootfs")
                    if (target.autoRemove) add("auto-remove")
                    if (target.privileged) add("privileged")
                    if (target.init) add("docker-init")
                }
                if (flags.isNotEmpty()) DetailLine("Runtime flags", flags.joinToString(", "))
                if (target.capAdd.isNotEmpty()) DetailLine("Cap add", target.capAdd.joinToString(", "), mono = true)
                if (target.capDrop.isNotEmpty()) DetailLine("Cap drop", target.capDrop.joinToString(", "), mono = true)
                if (target.groupAdd.isNotEmpty()) {
                    DetailLine("Supplementary groups", target.groupAdd.joinToString(", "), mono = true)
                }
                if (target.logDriver.isNotBlank()) DetailLine("Log driver", target.logDriver, mono = true)
                if (target.logOptions.isNotEmpty()) {
                    DetailLine(
                        "Log options",
                        target.logOptions.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                        mono = true,
                    )
                }
                if (target.networkMode.isNotBlank()) DetailLine("Network mode", target.networkMode, mono = true)
                if (target.extraHosts.isNotEmpty()) {
                    DetailLine("Extra hosts", target.extraHosts.joinToString("\n"), mono = true)
                }
                if (target.dns.isNotEmpty()) {
                    DetailLine("DNS", target.dns.joinToString(", "), mono = true)
                }
                if (target.dnsSearch.isNotEmpty()) {
                    DetailLine("DNS search", target.dnsSearch.joinToString(", "), mono = true)
                }
                if (target.dnsOptions.isNotEmpty()) {
                    DetailLine("DNS options", target.dnsOptions.joinToString(", "), mono = true)
                }
                if (target.ulimits.isNotEmpty()) {
                    DetailLine(
                        "Ulimits",
                        target.ulimits.sortedBy { it.name }.joinToString("\n") { item ->
                            if (item.soft == item.hard) "${item.name}=${item.soft}"
                            else "${item.name}=${item.soft}:${item.hard}"
                        },
                        mono = true,
                    )
                }
                if (target.oomScoreAdj != 0) {
                    DetailLine("OOM score adjustment", target.oomScoreAdj.toString())
                }
                if (target.cgroupParent.isNotBlank()) {
                    DetailLine("Cgroup parent", target.cgroupParent, mono = true)
                }
                if (target.sysctls.isNotEmpty()) {
                    DetailLine(
                        "Sysctls",
                        target.sysctls.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                        mono = true,
                    )
                }
                if (target.tmpfs.isNotEmpty()) {
                    DetailLine(
                        "Tmpfs",
                        target.tmpfs.toSortedMap().entries.joinToString("\n") { (path, opts) ->
                            if (opts.isBlank()) path else "$path=$opts"
                        },
                        mono = true,
                    )
                }
                if (target.devices.isNotEmpty()) {
                    DetailLine("Devices", target.devices.joinToString("\n"), mono = true)
                }
                if (target.securityOpt.isNotEmpty()) {
                    DetailLine("Security options", target.securityOpt.joinToString("\n"), mono = true)
                }
                if (target.shmSizeBytes > 0) {
                    DetailLine("Shared memory", formatBytes(target.shmSizeBytes))
                }
                if (target.stopSignal.isNotBlank() || target.stopTimeout > 0) {
                    DetailLine(
                        "Stop behavior",
                        buildList {
                            if (target.stopSignal.isNotBlank()) add("signal ${target.stopSignal}")
                            if (target.stopTimeout > 0) add("timeout ${target.stopTimeout}s")
                        }.joinToString(" · "),
                        mono = true,
                    )
                }
                val namespaceModes = buildList {
                    if (target.ipcMode.isNotBlank()) add("IPC ${target.ipcMode}")
                    if (target.pidMode.isNotBlank()) add("PID ${target.pidMode}")
                    if (target.utsMode.isNotBlank()) add("UTS ${target.utsMode}")
                    if (target.cgroupnsMode.isNotBlank()) add("Cgroup ${target.cgroupnsMode}")
                }
                if (namespaceModes.isNotEmpty()) DetailLine("Namespaces", namespaceModes.joinToString("\n"), mono = true)
                val networkNames = (target.networks.keys + target.networkAliases.keys).toSortedSet()
                if (networkNames.isNotEmpty()) {
                    DetailLine(
                        "Networks",
                        networkNames.joinToString("\n") { name ->
                            val address = target.networks[name].orEmpty()
                            val aliases = target.networkAliases[name].orEmpty()
                            buildList {
                                add(name)
                                if (address.isNotBlank()) add(address)
                                if (aliases.isNotEmpty()) add("aliases: ${aliases.joinToString(", ")}")
                            }.joinToString(" · ")
                        },
                        mono = true,
                    )
                }
                if (target.exposedPorts.isNotEmpty()) {
                    DetailLine("Exposed ports", target.exposedPorts.joinToString(", "), mono = true)
                }
                if (target.ports.isNotEmpty()) {
                    DetailLine("Ports", target.ports.joinToString("\n"), mono = true)
                }
                if (target.volumesFrom.isNotEmpty()) {
                    DetailLine("Volumes from", target.volumesFrom.joinToString("\n"), mono = true)
                }
                if (target.mounts.isNotEmpty()) {
                    DetailLine(
                        "Mounts",
                        target.mounts.joinToString("\n") { it.summary },
                        mono = true,
                    )
                }
                if (target.env.isNotEmpty()) {
                    DetailLine("Environment", target.env.joinToString("\n"), mono = true)
                }
                if (target.labels.isNotEmpty()) {
                    DetailLine(
                        "Labels",
                        target.labels.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                        mono = true,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )

    if (showExec && api != null) {
        RunContainerCommandDialog(
            api = api,
            container = target,
            onDismiss = { showExec = false },
        )
    }

    if (showChanges && api != null) {
        ContainerChangesDialog(
            api = api,
            container = target,
            onDismiss = { showChanges = false },
        )
    }

    if (showNetworks && api != null) {
        ContainerNetworkDialog(
            api = api,
            container = target,
            onDismiss = { showNetworks = false },
            onChanged = {
                refreshTick++
                onChanged()
            },
        )
    }

    if (showRemove && api != null && onRemoved != null) {
        RemoveContainerDialog(
            api = api,
            container = target,
            onDismiss = { showRemove = false },
            onRemoved = { removed ->
                showRemove = false
                onRemoved(removed)
            },
        )
    }

    if (showPorts && openablePorts.isNotEmpty()) {
        PublishedPortsDialog(
            containerName = target.name,
            ports = openablePorts,
            onDismiss = { showPorts = false },
        )
    }

    if (confirmKill && api != null) {
        KillContainerDialog(
            api = api,
            container = target,
            onDismiss = { confirmKill = false },
            onKilled = { signal ->
                confirmKill = false
                actionError = null
                actionNotice = "Sent SIG$signal to ${target.name}"
                refreshTick++
                onChanged()
            },
        )
    }

    if (showRename) {
        CompactDialog(
            onDismissRequest = { if (busyAction == null) showRename = false },
            title = { Text("Rename container", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = renameValue,
                        onValueChange = { renameValue = it },
                        label = { Text("New name") },
                        singleLine = true,
                        enabled = busyAction == null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    actionError?.let { NoticeBanner(it, ErrRed) }
                }
            },
            confirmButton = {
                Button(
                    enabled = busyAction == null && renameValue.isNotBlank(),
                    onClick = {
                        val newName = renameValue.trim()
                        showRename = false
                        runAction("rename", "Renamed to $newName") { engine ->
                            engine.renameContainer(target.id, newName)
                        }
                    },
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { showRename = false }, enabled = busyAction == null) { Text("Cancel") }
            },
        )
    }

    if (showUpdate) {
        val memoryValid = updateMemory.isBlank() ||
            (updateMemory.trim().toLongOrNull()?.let { it >= 0L } == true)
        val reservationValid = updateReservation.isBlank() ||
            (updateReservation.trim().toLongOrNull()?.let { it >= 0L } == true)
        val swapText = updateSwap.trim()
        val swapValid = swapText.isBlank() || swapText == "-1" ||
            (swapText.toLongOrNull()?.let { it >= 0L } == true)
        val sharesValid = updateShares.isBlank() || updateShares.trim().toLongOrNull()
            ?.let { it == 0L || it in 2L..262144L } == true
        val cpuValid = updateCpu.isBlank() ||
            (updateCpu.trim().toDoubleOrNull()?.let { it >= 0.0 } == true)
        val pidsValid = updatePids.isBlank() ||
            (updatePids.trim().toLongOrNull()?.let { it > 0L } == true)
        val cpuPeriodValid = runCatching { validateCpuPeriodText(updateCpuPeriod) }.isSuccess
        val cpuQuotaValid = runCatching { validateCpuQuotaText(updateCpuQuota) }.isSuccess
        val cpusetCpusValid = runCatching { validateCpuset(updateCpusetCpus, "CPU set") }.isSuccess
        val cpusetMemsValid = runCatching { validateCpuset(updateCpusetMems, "memory node set") }.isSuccess
        val blkioWeightValid = runCatching { validateBlkioWeightText(updateBlkioWeight) }.isSuccess
        val swappinessValid = runCatching { parseMemorySwappinessText(updateSwappiness) }.isSuccess
        val parsedUpdate = runCatching {
            parseContainerUpdateInputs(
                restartPolicy = updatePolicy,
                restartRetries = updateRetries,
                memoryMb = updateMemory,
                memoryReservationMb = updateReservation,
                memorySwapMb = updateSwap,
                cpuShares = updateShares,
                cpuCores = updateCpu,
                pidsLimit = updatePids,
                cpuPeriod = updateCpuPeriod,
                cpuQuota = updateCpuQuota,
                cpusetCpus = updateCpusetCpus,
                cpusetMems = updateCpusetMems,
                blkioWeight = updateBlkioWeight,
                memorySwappiness = updateSwappiness,
            )
        }
        val updateInputs = parsedUpdate.getOrNull()
        val updateError = parsedUpdate.exceptionOrNull()?.message
        CompactDialog(
            onDismissRequest = { if (busyAction == null) showUpdate = false },
            title = { Text("Update container limits", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Applies to the running container. Leave limits blank to remove them; swap blank lets Docker derive it from memory.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Restart policy",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OverflowRow(spacing = 5.dp) {
                        listOf("no", "on-failure", "always", "unless-stopped").forEach { item ->
                            FilterChip(
                                selected = updatePolicy == item,
                                onClick = { updatePolicy = item },
                                label = { Text(item, fontSize = 11.sp) },
                            )
                        }
                    }
                    if (updatePolicy == "on-failure") {
                        OutlinedTextField(
                            value = updateRetries,
                            onValueChange = { updateRetries = it.filter(Char::isDigit).take(4) },
                            label = { Text("Max retries (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = updateMemory,
                            onValueChange = { updateMemory = it.filter(Char::isDigit).take(7) },
                            label = { Text("Memory MB") },
                            singleLine = true,
                            isError = !memoryValid,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = updateCpu,
                            onValueChange = { value ->
                                updateCpu = value.filter { it.isDigit() || it == '.' }.take(5)
                            },
                            label = { Text("CPUs") },
                            singleLine = true,
                            isError = !cpuValid,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = updateReservation,
                            onValueChange = { updateReservation = it.filter(Char::isDigit).take(7) },
                            label = { Text("Reservation MB") },
                            singleLine = true,
                            isError = !reservationValid,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = updateSwap,
                            onValueChange = { value ->
                                updateSwap = if (value.trim() == "-1") "-1"
                                else value.filter(Char::isDigit).take(7)
                            },
                            label = { Text("Swap MB (-1 unlimited)") },
                            placeholder = { Text("auto") },
                            singleLine = true,
                            isError = !swapValid,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = updateShares,
                            onValueChange = { updateShares = it.filter(Char::isDigit).take(6) },
                            label = { Text("CPU shares") },
                            placeholder = { Text("1024") },
                            singleLine = true,
                            isError = !sharesValid,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = updatePids,
                            onValueChange = { updatePids = it.filter(Char::isDigit).take(7) },
                            label = { Text("PIDs limit") },
                            placeholder = { Text("Blank = unlimited") },
                            singleLine = true,
                            isError = !pidsValid,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = updateCpuPeriod,
                            onValueChange = { updateCpuPeriod = it.filter(Char::isDigit).take(7) },
                            label = { Text("CPU period µs") },
                            placeholder = { Text("100000") },
                            singleLine = true,
                            isError = !cpuPeriodValid,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = updateCpuQuota,
                            onValueChange = { value ->
                                updateCpuQuota = if (value.trim() == "-1") "-1"
                                else value.filter(Char::isDigit).take(8)
                            },
                            label = { Text("CPU quota µs") },
                            placeholder = { Text("-1 unlimited") },
                            singleLine = true,
                            isError = !cpuQuotaValid,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = updateCpusetCpus,
                            onValueChange = { updateCpusetCpus = it },
                            label = { Text("CPUs allowed") },
                            placeholder = { Text("0-1,4") },
                            singleLine = true,
                            isError = !cpusetCpusValid,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = updateCpusetMems,
                            onValueChange = { updateCpusetMems = it },
                            label = { Text("Memory nodes allowed") },
                            placeholder = { Text("0") },
                            singleLine = true,
                            isError = !cpusetMemsValid,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = updateBlkioWeight,
                            onValueChange = { updateBlkioWeight = it.filter(Char::isDigit).take(4) },
                            label = { Text("Block I/O weight") },
                            placeholder = { Text("10–1000") },
                            singleLine = true,
                            isError = !blkioWeightValid,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = updateSwappiness,
                            onValueChange = { value ->
                                updateSwappiness = if (value.trim() == "-1") "-1"
                                else value.filter(Char::isDigit).take(3)
                            },
                            label = { Text("Memory swappiness") },
                            placeholder = { Text("-1 default, 0–100") },
                            singleLine = true,
                            isError = !swappinessValid,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (updateError != null) NoticeBanner(updateError, ErrRed)
                }
            },
            confirmButton = {
                Button(
                    enabled = busyAction == null && updateInputs != null,
                    onClick = {
                        val inputs = updateInputs ?: return@Button
                        showUpdate = false
                        runAction("update", "Updated ${target.name}") { engine ->
                            engine.updateContainer(
                                target.id,
                                restartPolicy = inputs.restartPolicy,
                                memoryBytes = inputs.memoryBytes,
                                memoryReservationBytes = inputs.memoryReservationBytes,
                                memorySwapBytes = inputs.memorySwapBytes,
                                cpuShares = inputs.cpuShares,
                                nanoCpus = inputs.nanoCpus,
                                pidsLimit = inputs.pidsLimit,
                                cpuPeriod = inputs.cpuPeriod,
                                cpuQuota = inputs.cpuQuota,
                                cpusetCpus = inputs.cpusetCpus,
                                cpusetMems = inputs.cpusetMems,
                                blkioWeight = inputs.blkioWeight,
                                memorySwappiness = inputs.memorySwappiness,
                            )
                        }
                    },
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { showUpdate = false }, enabled = busyAction == null) { Text("Cancel") }
            },
        )
    }

    if (showCommit) {
        CompactDialog(
            onDismissRequest = { if (busyAction == null) showCommit = false },
            title = { Text("Commit container to image", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = commitRepo,
                        onValueChange = { commitRepo = it },
                        label = { Text("Repository") },
                        placeholder = { Text("myapp/snapshot") },
                        singleLine = true,
                        enabled = busyAction == null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = commitTag,
                        onValueChange = { commitTag = it },
                        label = { Text("Tag") },
                        placeholder = { Text("latest") },
                        singleLine = true,
                        enabled = busyAction == null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = commitMessage,
                        onValueChange = { commitMessage = it },
                        label = { Text("Commit message (optional)") },
                        enabled = busyAction == null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = commitAuthor,
                        onValueChange = { commitAuthor = it },
                        label = { Text("Author (optional)") },
                        enabled = busyAction == null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = commitPause,
                            onCheckedChange = { commitPause = it },
                            enabled = busyAction == null,
                        )
                        Text("Pause container while committing", fontSize = 12.sp)
                    }
                    actionError?.let { NoticeBanner(it, ErrRed) }
                }
            },
            confirmButton = {
                Button(
                    enabled = busyAction == null && commitRepo.isNotBlank(),
                    onClick = {
                        val repo = commitRepo.trim()
                        val tag = commitTag.trim().ifBlank { "latest" }
                        showCommit = false
                        runAction("commit", "Committed ${target.name} as $repo:$tag") { engine ->
                            engine.commitContainer(
                                target.id,
                                repo = repo,
                                tag = tag,
                                message = commitMessage.trim(),
                                author = commitAuthor.trim(),
                                pause = commitPause,
                            )
                        }
                    },
                ) { Text("Commit") }
            },
            dismissButton = {
                TextButton(onClick = { showCommit = false }, enabled = busyAction == null) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun ComposeProjectDetailDialog(
    project: ComposeProject,
    containers: List<ContainerInfo>,
    api: EngineApi,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    onOpenShell: (ContainerInfo) -> Unit,
    onOpenLogs: (ContainerInfo) -> Unit,
    onOpenProjectLogs: () -> Unit = {},
    onOpenContainerDetail: (ContainerInfo) -> Unit,
    onOpenEditor: (String) -> Unit,
    onOutput: (String, String) -> Unit,
    onAssistant: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(project.name) { mutableStateOf<String?>(null) }
    var error by remember(project.name) { mutableStateOf<String?>(null) }
    var content by remember(project.name) { mutableStateOf<String?>(null) }
    var loadingContent by remember(project.name) { mutableStateOf(true) }
    var showConfig by remember(project.name) { mutableStateOf(false) }
    var confirmProjectKill by remember(project.name) { mutableStateOf(false) }
    var confirmDown by remember(project.name) { mutableStateOf(false) }
    var downRemoveVolumes by remember(project.name) { mutableStateOf(false) }
    var downRemoveImages by remember(project.name) { mutableStateOf("") }
    var resolvedConfig by remember(project.name) { mutableStateOf<String?>(null) }
    var showResolvedConfig by remember(project.name) { mutableStateOf(false) }
    var showBuildOptions by remember(project.name) { mutableStateOf(false) }
    var buildNoCache by remember(project.name) { mutableStateOf(false) }
    var buildPull by remember(project.name) { mutableStateOf(false) }
    var showUpOptions by remember(project.name) { mutableStateOf(false) }
    var upPull by remember(project.name) { mutableStateOf(false) }
    var upBuild by remember(project.name) { mutableStateOf(false) }
    var upForceRecreate by remember(project.name) { mutableStateOf(false) }
    var showScale by remember(project.name) { mutableStateOf(false) }
    var scaleService by remember(project.name) { mutableStateOf("") }
    var portChooserFor by remember(project.name) { mutableStateOf<ContainerInfo?>(null) }
    var execFor by remember(project.name) { mutableStateOf<ContainerInfo?>(null) }
    var killFor by remember(project.name) { mutableStateOf<ContainerInfo?>(null) }
    var removeFor by remember(project.name) { mutableStateOf<ContainerInfo?>(null) }
    var monitorSamples by remember(project.name) { mutableStateOf<List<StatsPoint>>(emptyList()) }
    var monitorContainers by remember(project.name) {
        mutableStateOf<List<Pair<String, ContainerStats>>>(emptyList())
    }
    var monitorError by remember(project.name) { mutableStateOf<String?>(null) }
    var monitorLoading by remember(project.name) { mutableStateOf(false) }

    val monitoredContainers = remember(containers) { containers.filter { it.isRunning } }
    val monitoredContainerIds = monitoredContainers.map { it.id }
    LaunchedEffect(project.name, monitoredContainerIds, api.handshake) {
        if (monitoredContainers.isEmpty()) {
            monitorLoading = false
            monitorError = null
            monitorContainers = emptyList()
            return@LaunchedEffect
        }
        var previous: ContainerStats? = null
        var lastSampleAt = 0L
        monitorLoading = true
        try {
            while (true) {
                val startedAt = SystemClock.elapsedRealtime()
                try {
                    val results = coroutineScope {
                        monitoredContainers.map { target ->
                            async(Dispatchers.IO) {
                                target to runCatching { api.containerStats(target.id) }
                            }
                        }.awaitAll()
                    }
                    val successful = results.mapNotNull { (target, result) ->
                        result.getOrNull()?.let { target to it }
                    }
                    if (successful.isEmpty()) {
                        val failure = results.firstNotNullOfOrNull { it.second.exceptionOrNull() }
                        throw failure ?: IllegalStateException("No stats available")
                    }
                    val aggregate = aggregateContainerStats(successful.map { it.second })
                    val elapsed = if (lastSampleAt == 0L) 0L else startedAt - lastSampleAt
                    val point = statsPoint(previous, aggregate, elapsed)
                    previous = aggregate
                    lastSampleAt = startedAt
                    monitorSamples = appendStatsPoint(monitorSamples, point)
                    monitorContainers = successful.map { (target, stats) ->
                        (target.composeService.ifBlank { target.name }) to stats
                    }
                    monitorError = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    monitorError = e.message ?: e.toString()
                }
                monitorLoading = false
                delay(3000)
            }
        } finally {
            monitorLoading = false
        }
    }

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

                ActionBar(
                    actions = buildList {
                        if (!project.isRunning && !project.isPaused &&
                            (project.configFile.isNotBlank() || project.hasContainers)
                        ) {
                            add(ActionItem(
                                label = "Start",
                                color = OkGreen,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("start", "Project ${project.name} started.") {
                                        if (project.hasContainers) {
                                            api.composeStart(project.name)
                                        } else {
                                            api.composeUp(project.name)
                                        }
                                    }
                                },
                            ))
                        }
                        if (project.paused > 0) {
                            add(ActionItem(
                                label = "Unpause",
                                color = OkGreen,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("unpause", "Project ${project.name} unpaused.") {
                                        api.composeUnpause(project.name)
                                    }
                                },
                            ))
                        }
                        if (project.activeCount > 0) {
                            add(ActionItem(
                                label = "Stop",
                                color = WarnAmber,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("stop", "Project ${project.name} stopped.") {
                                        api.composeStop(project.name)
                                    }
                                },
                            ))
                        }
                        add(ActionItem(
                            label = "Logs",
                            enabled = busy == null && project.hasContainers,
                            onClick = onOpenProjectLogs,
                        ))
                    },
                    overflow = buildList {
                        add(ActionItem(
                            label = "Copy info",
                            color = AccentBlue,
                            enabled = busy == null,
                            onClick = {
                                copyTextToClipboard(
                                    context,
                                    "Compose project ${project.name}",
                                    composeProjectInfoText(project, sortedContainers),
                                )
                            },
                        ))
                        if (project.running > 0) {
                            add(ActionItem(
                                label = "Pause",
                                color = WarnAmber,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("pause", "Project ${project.name} paused.") {
                                        api.composePause(project.name)
                                    }
                                },
                            ))
                        }
                        if (project.hasContainers) {
                            add(ActionItem(
                                label = "Restart",
                                enabled = busy == null && project.configFile.isNotBlank(),
                                onClick = {
                                    runProjectAction("restart", "Project ${project.name} restarted.") {
                                        api.composeRestart(project.name)
                                    }
                                },
                            ))
                        }
                        if (project.configFile.isNotBlank()) {
                            add(ActionItem(
                                label = "Pull",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("pull", "Project ${project.name} images pulled.") {
                                        api.composePull(project.name)
                                    }
                                },
                            ))
                            add(ActionItem(
                                label = "Build",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = {
                                    buildNoCache = false
                                    buildPull = false
                                    showBuildOptions = true
                                },
                            ))
                            add(ActionItem(
                                label = "Create",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("create", "Project ${project.name} containers created.") {
                                        api.composeCreate(project.name)
                                    }
                                },
                            ))
                            add(ActionItem(
                                label = "Pull & up",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = {
                                    runProjectAction("update", "Project ${project.name} pulled and started.") {
                                        api.composeUp(project.name, pull = true)
                                    }
                                },
                            ))
                            add(ActionItem(
                                label = "Up options",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = { showUpOptions = true },
                            ))
                            add(ActionItem(
                                label = "Scale",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = {
                                    scaleService = sortedContainers.firstOrNull { it.composeService.isNotBlank() }
                                        ?.composeService
                                        ?: project.services.firstOrNull().orEmpty()
                                    showScale = true
                                },
                            ))
                        }
                        if (project.hasContainers) {
                            if (project.activeCount > 0) {
                                add(ActionItem(
                                    label = "Kill all",
                                    color = ErrRed,
                                    enabled = busy == null,
                                    onClick = { confirmProjectKill = true },
                                ))
                            }
                            add(ActionItem(
                                label = "Top",
                                enabled = busy == null && project.configFile.isNotBlank(),
                                onClick = {
                                    runProjectAction("top", "No running processes for this project.") {
                                        api.composeTop(project.name)
                                    }
                                },
                            ))
                            add(ActionItem(
                                label = "Down",
                                color = WarnAmber,
                                enabled = busy == null,
                                onClick = { confirmDown = true },
                            ))
                        }
                        if (onAssistant != null) {
                            add(ActionItem(
                                label = "Assistant",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = onAssistant,
                            ))
                        }
                        if (project.managed && onDelete != null) {
                            add(ActionItem(
                                label = "Delete file",
                                color = ErrRed,
                                enabled = busy == null,
                                onClick = onDelete,
                            ))
                        }
                    },
                )

                if (monitoredContainers.isNotEmpty()) {
                    val latest = monitorSamples.lastOrNull()
                    CollapsibleCard(
                        title = "Monitor",
                        initiallyExpanded = true,
                        trailing = {
                            SmallTag(
                                text = latest?.let {
                                    String.format(Locale.US, "%.0f%% CPU", it.cpuPercent)
                                } ?: if (monitorLoading) "Starting" else "Live",
                                color = AccentBlue,
                            )
                        },
                    ) {
                        MonitorGraphs(
                            samples = monitorSamples,
                            loading = monitorLoading,
                            error = monitorError,
                            perContainer = monitorContainers,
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
                ActionBar(
                    actions = listOf(
                        ActionItem(
                            label = if (showConfig) "Hide" else "Preview",
                            enabled = configText.isNotBlank(),
                            onClick = { showConfig = !showConfig },
                        ),
                        ActionItem(
                            label = "Copy",
                            enabled = configText.isNotBlank(),
                            onClick = {
                                copyTextToClipboard(context, "${project.name}.yaml", configText)
                            },
                        ),
                    ),
                    overflow = listOf(
                        ActionItem(
                            label = "Share",
                            enabled = configText.isNotBlank(),
                            onClick = { shareText(context, "${project.name}.yaml", configText) },
                        ),
                        ActionItem(
                            label = "Edit",
                            enabled = configText.isNotBlank() && busy == null,
                            onClick = { onOpenEditor(configText) },
                        ),
                        ActionItem(
                            label = "Validate",
                            color = AccentBlue,
                            enabled = project.configFile.isNotBlank() && busy == null,
                            onClick = {
                                runProjectAction("validate", "Compose file is valid.") {
                                    api.composeValidate(project.name)
                                }
                            },
                        ),
                        ActionItem(
                            label = "Resolved",
                            color = AccentBlue,
                            enabled = project.configFile.isNotBlank() && busy == null,
                            onClick = {
                                scope.launch {
                                    busy = "resolved"
                                    error = null
                                    try {
                                        resolvedConfig = withContext(Dispatchers.IO) {
                                            api.composeConfig(project.name)
                                        }
                                        showResolvedConfig = true
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: e.toString()
                                    } finally {
                                        busy = null
                                    }
                                }
                            },
                        ),
                    ),
                )
                if (showResolvedConfig && !resolvedConfig.isNullOrBlank()) {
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
                                text = highlightYaml(resolvedConfig.orEmpty()),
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
                    val openablePorts = openablePublishedPorts(c.ports)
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
                            ActionBar(
                                actions = buildList {
                                    if (!c.isRunning && !c.isPaused) {
                                        add(ActionItem(
                                            label = "Start",
                                            color = OkGreen,
                                            enabled = busy == null,
                                            onClick = {
                                                runContainerAction(c, "start") { api.startContainer(c.id) }
                                            },
                                        ))
                                    }
                                    if (c.isRunning) {
                                        add(ActionItem(
                                            label = "Stop",
                                            color = WarnAmber,
                                            enabled = busy == null,
                                            onClick = {
                                                runContainerAction(c, "stop") {
                                                    api.stopContainer(c.id, stopTimeoutFor(c))
                                                }
                                            },
                                        ))
                                    }
                                    if (c.isPaused) {
                                        add(ActionItem(
                                            label = "Unpause",
                                            color = OkGreen,
                                            enabled = busy == null,
                                            onClick = {
                                                runContainerAction(c, "unpause") { api.unpauseContainer(c.id) }
                                            },
                                        ))
                                    }
                                    add(ActionItem(
                                        label = "Logs",
                                        enabled = busy == null,
                                        onClick = { onOpenLogs(c) },
                                    ))
                                },
                                overflow = buildList {
                                    if (c.isRunning) {
                                        add(ActionItem(
                                            label = "Pause",
                                            color = WarnAmber,
                                            enabled = busy == null,
                                            onClick = {
                                                runContainerAction(c, "pause") { api.pauseContainer(c.id) }
                                            },
                                        ))
                                        if (openablePorts.isNotEmpty()) {
                                            add(ActionItem(
                                                label = "Open port",
                                                color = AccentBlue,
                                                enabled = busy == null,
                                                onClick = {
                                                    openPublishedPorts(context, openablePorts) {
                                                        portChooserFor = c
                                                    }
                                                },
                                            ))
                                        }
                                        add(ActionItem(
                                            label = "Shell",
                                            color = AccentBlue,
                                            enabled = busy == null,
                                            onClick = { onOpenShell(c) },
                                        ))
                                        add(ActionItem(
                                            label = "Files",
                                            color = AccentBlue,
                                            enabled = busy == null,
                                            onClick = {
                                                openDockerFiles(
                                                    context = context,
                                                    rootId = "containers",
                                                    documentPath = "/containers/${c.name}",
                                                )
                                            },
                                        ))
                                        add(ActionItem(
                                            label = "Exec",
                                            color = AccentBlue,
                                            enabled = busy == null,
                                            onClick = { execFor = c },
                                        ))
                                    }
                                    if (!c.isPaused) {
                                        add(ActionItem(
                                            label = "Restart",
                                            enabled = busy == null,
                                            onClick = {
                                                runContainerAction(c, "restart") {
                                                    api.restartContainer(c.id, stopTimeoutFor(c))
                                                }
                                            },
                                        ))
                                    }
                                    if (c.isRunning || c.isPaused) {
                                        add(ActionItem(
                                            label = "Kill",
                                            color = ErrRed,
                                            enabled = busy == null,
                                            onClick = { killFor = c },
                                        ))
                                    }
                                    add(ActionItem(
                                        label = "Details",
                                        enabled = busy == null,
                                        onClick = { onOpenContainerDetail(c) },
                                    ))
                                    add(ActionItem(
                                        label = "Remove",
                                        color = ErrRed,
                                        enabled = busy == null,
                                        onClick = { removeFor = c },
                                    ))
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = busy == null) { Text("Close") }
        },
    )

    portChooserFor?.let { chooser ->
        PublishedPortsDialog(
            containerName = chooser.name,
            ports = openablePublishedPorts(chooser.ports),
            onDismiss = { portChooserFor = null },
        )
    }

    execFor?.let { target ->
        RunContainerCommandDialog(
            api = api,
            container = target,
            onDismiss = { execFor = null },
        )
    }

    killFor?.let { target ->
        KillContainerDialog(
            api = api,
            container = target,
            onDismiss = { killFor = null },
            onKilled = {
                killFor = null
                error = null
                onChanged()
            },
        )
    }

    removeFor?.let { target ->
        RemoveContainerDialog(
            api = api,
            container = target,
            onDismiss = { removeFor = null },
            onRemoved = {
                removeFor = null
                error = null
                onChanged()
            },
        )
    }

    if (confirmProjectKill) {
        ComposeKillDialog(
            projectName = project.name,
            enabled = busy == null,
            onDismiss = { confirmProjectKill = false },
            onKill = { signal ->
                confirmProjectKill = false
                runProjectAction("kill", "Signal sent to project ${project.name} containers.") {
                    api.composeKill(project.name, signal)
                }
            },
        )
    }

    if (confirmDown) {
        CompactDialog(
            onDismissRequest = { confirmDown = false },
            title = { Text("Take project down?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Stops and removes containers and networks for '${project.name}'.",
                        fontSize = 12.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = downRemoveVolumes,
                            onCheckedChange = { downRemoveVolumes = it },
                        )
                        Text("Also remove named volumes (deletes data)", fontSize = 12.sp, color = ErrRed)
                    }
                    Text(
                        text = "Remove service images",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    OverflowRow(spacing = 5.dp) {
                        listOf("" to "Keep images", "local" to "Local only", "all" to "All images").forEach { (value, label) ->
                            FilterChip(
                                selected = downRemoveImages == value,
                                onClick = { downRemoveImages = value },
                                label = { Text(label, fontSize = 11.sp) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDown = false
                        val removeVolumes = downRemoveVolumes
                        val removeImages = downRemoveImages
                        downRemoveVolumes = false
                        downRemoveImages = ""
                        runProjectAction("down", "Project ${project.name} stopped.") {
                            api.composeDown(
                                project.name,
                                removeVolumes = removeVolumes,
                                removeImages = removeImages,
                            )
                        }
                    },
                ) { Text("Down", color = ErrRed, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmDown = false
                    downRemoveVolumes = false
                    downRemoveImages = ""
                }) { Text("Cancel") }
            },
        )
    }

    if (showBuildOptions) {
        CompactDialog(
            onDismissRequest = { showBuildOptions = false },
            title = { Text("Build compose images", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = buildNoCache, onCheckedChange = { buildNoCache = it })
                        Text("Do not use build cache", fontSize = 12.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = buildPull, onCheckedChange = { buildPull = it })
                        Text("Always attempt to pull newer base images", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    showBuildOptions = false
                    val noCache = buildNoCache
                    val pull = buildPull
                    runProjectAction("build", "Project ${project.name} images built.") {
                        api.composeBuild(project.name, noCache = noCache, pull = pull)
                    }
                }) { Text("Build") }
            },
            dismissButton = {
                TextButton(onClick = { showBuildOptions = false }) { Text("Cancel") }
            },
        )
    }

    if (showUpOptions) {
        CompactDialog(
            onDismissRequest = { showUpOptions = false },
            title = { Text("Compose up options", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = upPull, onCheckedChange = { upPull = it })
                        Text("Pull newer images before starting", fontSize = 12.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = upBuild, onCheckedChange = { upBuild = it })
                        Text("Build images", fontSize = 12.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = upForceRecreate, onCheckedChange = { upForceRecreate = it })
                        Text("Force recreate containers", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    showUpOptions = false
                    val pull = upPull
                    val build = upBuild
                    val recreate = upForceRecreate
                    val label = buildList {
                        if (pull) add("pull")
                        if (build) add("build")
                        if (recreate) add("recreate")
                    }.joinToString("+").ifBlank { "started" }
                    runProjectAction("up", "Project ${project.name} $label.") {
                        api.composeUp(
                            project.name,
                            pull = pull,
                            build = build,
                            forceRecreate = recreate,
                        )
                    }
                }) { Text("Up") }
            },
            dismissButton = {
                TextButton(onClick = { showUpOptions = false }) { Text("Cancel") }
            },
        )
    }

    if (showScale) {
        val services = (project.services + sortedContainers.map { it.composeService })
            .filter { it.isNotBlank() }
            .distinct()
        val currentReplicas = sortedContainers
            .map { it.composeService }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
        ComposeScaleDialog(
            projectName = project.name,
            services = services,
            initialService = scaleService,
            currentReplicas = currentReplicas,
            enabled = busy == null,
            onDismiss = { showScale = false },
            onScale = { service, replicas ->
                showScale = false
                runProjectAction("scale", "Scaled ${project.name}/$service to $replicas.") {
                    api.composeScale(project.name, service, replicas)
                }
            },
        )
    }

}

private val composeScaleServiceRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")

@Composable
fun ComposeScaleDialog(
    projectName: String,
    services: List<String>,
    initialService: String,
    currentReplicas: Map<String, Int>,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onScale: (String, Int) -> Unit,
) {
    val availableServices = remember(services) {
        services.filter { it.isNotBlank() }.distinct()
    }
    fun replicasFor(service: String): String =
        (currentReplicas[service] ?: 0).takeIf { it > 0 }?.toString() ?: "1"
    var service by remember(projectName, initialService) { mutableStateOf(initialService) }
    var replicas by remember(projectName, initialService) { mutableStateOf(replicasFor(initialService)) }
    val trimmedService = service.trim()
    val serviceValid = composeScaleServiceRegex.matches(trimmedService)
    val parsedReplicas = replicas.trim().toIntOrNull()
    val replicasValid = parsedReplicas != null && parsedReplicas in 0..64
    val currentCount = currentReplicas[trimmedService]

    CompactDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        title = { Text("Scale service", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (availableServices.isNotEmpty()) {
                    OverflowRow(spacing = 5.dp) {
                        availableServices.forEach { item ->
                            FilterChip(
                                selected = service == item,
                                onClick = {
                                    service = item
                                    replicas = replicasFor(item)
                                },
                                label = { Text(item, fontSize = 11.sp) },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = service,
                    onValueChange = { service = it },
                    label = { Text("Service") },
                    singleLine = true,
                    enabled = enabled,
                    isError = service.isNotEmpty() && !serviceValid,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (service.isNotEmpty() && !serviceValid) {
                    Text(
                        "Start with a letter or digit; use letters, digits, '.', '-' or '_'.",
                        fontSize = 11.sp,
                        color = ErrRed,
                    )
                }
                OutlinedTextField(
                    value = replicas,
                    onValueChange = { replicas = it.filter(Char::isDigit).take(2) },
                    label = { Text("Replicas (0–64)") },
                    singleLine = true,
                    enabled = enabled,
                    isError = !replicasValid,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (currentCount != null && serviceValid) {
                    Text(
                        "Currently $currentCount container${if (currentCount == 1) "" else "s"} for this service.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "Uses docker compose scale; other services are left untouched.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = enabled && serviceValid && replicasValid,
                onClick = {
                    val target = parsedReplicas ?: return@Button
                    onScale(trimmedService, target)
                },
            ) { Text("Scale") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = enabled) { Text("Cancel") }
        },
    )
}
