package io.dockerdroid.ai

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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

@Composable
fun ContainersScreen(status: EngineStatus, onOpenTerminal: () -> Unit) {
    val running = status as? EngineStatus.Running
    val api = running?.let { EngineApi(it.handshake) }
    val scope = rememberCoroutineScope()

    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var showCreate by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var logsFor by remember { mutableStateOf<ContainerInfo?>(null) }
    var logsText by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }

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
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (api == null) "Engine stopped" else "${containers.size} container(s)",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { showCreate = true }, enabled = api != null) {
                Text("New container")
            }
        }
        error?.let { Text(it, color = ErrRed, fontSize = 12.sp) }
        if (api == null) {
            Text(
                "Start the engine from the Dashboard to create or manage containers.",
                color = DimText,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 12.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (containers.isEmpty()) {
                    item {
                        Text(
                            "No containers yet. Use New container, or provision the OpenCode agent.",
                            color = DimText,
                            fontSize = 13.sp,
                        )
                    }
                }
                items(containers, key = { it.id }) { c ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = c.name,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = c.state + if (c.state == "exited") " (${c.exitCode})" else "",
                                    color = stateColor(c.state),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            Text(
                                text = "Image: ${c.image}",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (c.command.isNotBlank()) {
                                Text(
                                    text = "Command: ${c.command}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = "ID ${c.shortId}" + if (c.agent.isNotBlank()) " · agent ${c.agent}" else "",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (!c.isRunning) {
                                    TextButton(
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
                                        enabled = busyId == null,
                                    ) { Text("Start", fontSize = 12.sp) }
                                }
                                if (c.isRunning) {
                                    TextButton(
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
                                        enabled = busyId == null,
                                    ) { Text("Stop", fontSize = 12.sp) }
                                }
                                TextButton(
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
                                    enabled = busyId == null,
                                ) { Text("Restart", fontSize = 12.sp) }

                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            busyId = c.id
                                            error = null
                                            try {
                                                val text = withContext(Dispatchers.IO) { api.logs(c.id, 300) }
                                                logsFor = c
                                                logsText = text
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                error = e.message ?: e.toString()
                                            } finally {
                                                busyId = null
                                            }
                                        }
                                    },
                                    enabled = busyId == null,
                                ) { Text("Logs", fontSize = 12.sp) }

                                if (c.isRunning) {
                                    TextButton(
                                        onClick = { openShell(c) },
                                        enabled = busyId == null,
                                    ) { Text("Shell", fontSize = 12.sp) }
                                }

                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            busyId = c.id
                                            error = null
                                            try {
                                                withContext(Dispatchers.IO) {
                                                    api.removeContainer(c.id, force = true, volumes = false)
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
                                    },
                                    enabled = busyId == null,
                                ) { Text("Remove", fontSize = 12.sp, color = ErrRed) }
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
            title = { Text("Logs · ${target.name}") },
            text = {
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = logsText.ifBlank { "(no logs yet)" },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { logsFor = null }) { Text("Close") }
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
        title = { Text("New container") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = image,
                    onValueChange = { image = it },
                    label = { Text("Image (native linux/arm64)") },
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
                    label = { Text("Command (runs via /bin/sh -c, optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = binds,
                    onValueChange = { binds = it },
                    label = { Text("Binds (one per line: host:guest[:ro])") },
                    placeholder = { Text("/path/on/device:/workspace\nmyvol:/data") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = env,
                    onValueChange = { env = it },
                    label = { Text("Env (KEY=VALUE per line)") },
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
                error?.let { Text(it, color = ErrRed, fontSize = 12.sp) }
                Text(
                    "pullIfMissing is enabled: if the image is absent the engine pulls the native arm64 manifest from the registry. Non-arm64 images are rejected.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
