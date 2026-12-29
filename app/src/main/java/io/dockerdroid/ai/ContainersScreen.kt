package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ContainersScreen(status: EngineStatus, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val running = status as? EngineStatus.Running
    val api = running?.let { EngineApi(it.handshake) }
    val scope = rememberCoroutineScope()

    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var showCreate by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var logsFor by remember { mutableStateOf<ContainerInfo?>(null) }
    var logsText by remember { mutableStateOf("") }
    var logsError by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var pendingRemove by remember { mutableStateOf<ContainerInfo?>(null) }

    LaunchedEffect(status, refreshTick) {
        if (api == null) {
            containers = emptyList()
            return@LaunchedEffect
        }
        while (isActive) {
            try {
                containers = withContext(Dispatchers.IO) { api.listContainers(true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(2500)
        }
    }

    fun refresh() {
        refreshTick++
    }

    fun openShell(c: ContainerInfo) {
        if (api == null) return
        scope.launch {
            busyId = c.id
            error = null
            try {
                val session = withContext(Dispatchers.IO) {
                    api.exec(
                        containerId = c.id,
                        cmd = listOf("/bin/sh"),
                        tty = true,
                        openStdin = true,
                        workdir = "/",
                    )
                }
                TerminalController.open(
                    wsUrl = api.buildSessionWebSocketUrl(session.id),
                    label = "shell · ${c.name}",
                    sessionId = session.id,
                )
                onOpenTerminal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busyId = null
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenHeader("Containers") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (api != null) {
                    SmallTag("${containers.size}", AccentBlue)
                }
                Button(onClick = { showCreate = true }, enabled = api != null) {
                    Text("New")
                }
            }
        }
        error?.let { NoticeBanner(it, ErrRed) }
        if (api == null) {
            EngineRequiredCard(
                status = status,
                onStart = { EngineService.start(context) },
            )
        } else if (containers.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                EmptyState(
                    title = "No containers",
                    subtitle = "Tap New to create one from an image.",
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(containers, key = { it.id }) { c ->
                    val tagColor = stateColor(c.state)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(tagColor),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = c.name,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp,
                                        lineHeight = 20.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = c.image,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                SmallTag(
                                    text = c.state + if (c.state == "exited") " ${c.exitCode}" else "",
                                    color = tagColor,
                                )
                            }
                            if (c.command.isNotBlank()) {
                                Text(
                                    text = c.command,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "ID ${c.shortId}" + if (c.agent.isNotBlank()) " · ${c.agent}" else "",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (busyId == c.id) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (!c.isRunning) {
                                    CompactAction(
                                        text = "Start",
                                        color = OkGreen,
                                        enabled = busyId == null,
                                        onClick = {
                                            scope.launch {
                                                busyId = c.id
                                                error = null
                                                try {
                                                    withContext(Dispatchers.IO) { api.startContainer(c.id) }
                                                    refresh()
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = e.message ?: e.toString()
                                                } finally {
                                                    busyId = null
                                                }
                                            }
                                        },
                                    )
                                }
                                if (c.isRunning) {
                                    CompactAction(
                                        text = "Stop",
                                        color = WarnAmber,
                                        enabled = busyId == null,
                                        onClick = {
                                            scope.launch {
                                                busyId = c.id
                                                error = null
                                                try {
                                                    withContext(Dispatchers.IO) { api.stopContainer(c.id, 8) }
                                                    refresh()
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = e.message ?: e.toString()
                                                } finally {
                                                    busyId = null
                                                }
                                            }
                                        },
                                    )
                                }
                                CompactAction(
                                    text = "Restart",
                                    enabled = busyId == null,
                                    onClick = {
                                        scope.launch {
                                            busyId = c.id
                                            error = null
                                            try {
                                                withContext(Dispatchers.IO) { api.restartContainer(c.id, 8) }
                                                refresh()
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                error = e.message ?: e.toString()
                                            } finally {
                                                busyId = null
                                            }
                                        }
                                    },
                                )
                                CompactAction(
                                    text = "Logs",
                                    enabled = busyId == null,
                                    onClick = {
                                        scope.launch {
                                            busyId = c.id
                                            error = null
                                            try {
                                                val text = withContext(Dispatchers.IO) { api.logs(c.id, 300) }
                                                logsFor = c
                                                logsText = text
                                                logsError = null
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                error = e.message ?: e.toString()
                                            } finally {
                                                busyId = null
                                            }
                                        }
                                    },
                                )
                                if (c.isRunning) {
                                    CompactAction(
                                        text = "Shell",
                                        color = AccentBlue,
                                        enabled = busyId == null,
                                        onClick = { openShell(c) },
                                    )
                                }
                                CompactAction(
                                    text = "Remove",
                                    color = ErrRed,
                                    enabled = busyId == null,
                                    onClick = { pendingRemove = c },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreate && api != null) {
        CreateContainerDialog(
            api = api,
            onDismiss = { showCreate = false },
            onCreated = {
                showCreate = false
                refresh()
            },
        )
    }

    logsFor?.let { target ->
        AlertDialog(
            onDismissRequest = { logsFor = null },
            title = { Text("Logs · ${target.name}", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactAction(
                            text = "Copy",
                            onClick = { copyTextToClipboard(context, "Docker logs", logsText) },
                        )
                        CompactAction(
                            text = "Share",
                            onClick = { shareText(context, "Logs · ${target.name}", logsText) },
                        )
                        CompactAction(
                            text = "Refresh",
                            enabled = busyId == null,
                            onClick = {
                                if (api == null) {
                                    logsError = "Engine is stopped"
                                } else {
                                    scope.launch {
                                        busyId = target.id
                                        logsError = null
                                        try {
                                            logsText = withContext(Dispatchers.IO) { api.logs(target.id, 300) }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            logsError = e.message ?: e.toString()
                                        } finally {
                                            busyId = null
                                        }
                                    }
                                }
                            },
                        )
                    }
                    logsError?.let { NoticeBanner(it, ErrRed) }
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                text = logsText.ifBlank { "(no logs yet)" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { logsFor = null }) { Text("Close") }
            },
        )
    }

    pendingRemove?.let { target ->
        ConfirmActionDialog(
            title = "Remove container?",
            message = "Force-removes '${target.name}'. Volumes are kept.",
            confirmLabel = "Remove",
            onDismiss = { pendingRemove = null },
            onConfirm = {
                pendingRemove = null
                if (api == null) {
                    error = "Engine is stopped"
                } else {
                    scope.launch {
                        busyId = target.id
                        error = null
                        try {
                            withContext(Dispatchers.IO) {
                                api.removeContainer(target.id, force = true, volumes = false)
                            }
                            refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busyId = null
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun CreateContainerDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var binds by remember { mutableStateOf("") }
    var env by remember { mutableStateOf("") }
    var workdir by remember { mutableStateOf("") }
    var tty by remember { mutableStateOf(false) }
    var startNow by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("New container", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = image,
                    onValueChange = { image = it },
                    label = { Text("Image") },
                    placeholder = { Text("alpine:latest") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = { Text("Command (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = binds,
                    onValueChange = { binds = it },
                    label = { Text("Binds (host:guest[:ro])") },
                    placeholder = { Text("/path/on/device:/data\nmyvol:/workspace") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = env,
                    onValueChange = { env = it },
                    label = { Text("Environment (KEY=VALUE)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = workdir,
                    onValueChange = { workdir = it },
                    label = { Text("Workdir (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = tty, onCheckedChange = { tty = it })
                    Text("Allocate TTY", fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = startNow, onCheckedChange = { startNow = it })
                    Text("Start after create", fontSize = 13.sp)
                }
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && image.isNotBlank(),
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val req = JSONObject()
                                .put("image", image.trim())
                                .put("pullIfMissing", true)
                                .put("tty", tty)
                                .put("openStdin", tty)
                            if (name.isNotBlank()) req.put("name", name.trim())
                            if (workdir.isNotBlank()) req.put("workdir", workdir.trim())
                            val bindList = binds.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            if (bindList.isNotEmpty()) req.put("binds", JSONArray(bindList))
                            val envList = env.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            if (envList.isNotEmpty()) req.put("env", JSONArray(envList))
                            if (command.isNotBlank()) {
                                req.put("overrideEntrypoint", true)
                                req.put("entrypoint", JSONArray())
                                req.put("overrideCmd", true)
                                req.put("cmd", JSONArray(listOf("/bin/sh", "-c", command)))
                            }
                            withContext(Dispatchers.IO) {
                                val c = api.createContainer(req)
                                if (startNow) api.startContainer(c.id)
                            }
                            onCreated()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Working…" else "Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}
