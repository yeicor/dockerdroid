package io.dockerdroid.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

private fun buildOpenCodeRequest(
    image: String,
    name: String,
    workspace: String,
): JSONObject {
    val env = listOf(
        "HOME=/root",
        "TERM=xterm-256color",
        "COLORTERM=truecolor",
    )
    return JSONObject()
        .put("image", image)
        .put("name", name)
        .put("entrypoint", JSONArray())
        .put("overrideEntrypoint", true)
        .put("cmd", JSONArray(listOf("sh", "-c", "while true; do sleep 3600; done")))
        .put("overrideCmd", true)
        .put("workdir", workspace)
        .put("env", JSONArray(env))
        .put("binds", JSONArray(listOf("$workspace:$workspace", "opencode-root:/root")))
        .put("labels", JSONObject().put("dockerdroid.agent", "opencode"))
        .put("agent", "opencode")
        .put("pullIfMissing", true)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentScreen(status: EngineStatus, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = status as? EngineStatus.Running

    var image by remember { mutableStateOf(AppPrefs.openCodeImage(context)) }
    var name by remember { mutableStateOf(AppPrefs.openCodeName(context)) }
    var workspace by remember { mutableStateOf(AppPrefs.openCodeWorkspace(context)) }

    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmReprovision by remember { mutableStateOf(false) }

    LaunchedEffect(status) {
        if (running == null) {
            containers = emptyList()
            return@LaunchedEffect
        }
        val api = EngineApi(running.handshake)
        while (isActive) {
            try {
                containers = withContext(Dispatchers.IO) { api.listContainers(true) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            delay(2500)
        }
    }

    val container = containers.firstOrNull { it.name == name.trim() }
    val headerTag = when {
        running == null -> "Engine stopped" to DimText
        container == null -> "Not created" to DimText
        container.isRunning -> "Running" to OkGreen
        else -> container.state.replaceFirstChar { it.uppercase() } to stateColor(container.state)
    }

    fun persist() {
        AppPrefs.setOpenCodeImage(context, image)
        AppPrefs.setOpenCodeName(context, name)
        AppPrefs.setOpenCodeWorkspace(context, workspace)
    }

    fun launchTask(block: suspend (EngineApi) -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            try {
                val r = status as? EngineStatus.Running
                    ?: throw IllegalStateException("Start the engine first")
                val api = EngineApi(r.handshake)
                block(api)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busy = false
            }
        }
    }

    fun provision() {
        persist()
        launchTask { api ->
            val img = image.trim()
            val cname = name.trim()
            val ws = workspace.trim()
            if (img.isEmpty()) throw IllegalArgumentException("Image is required")
            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
            if (ws.isEmpty() || !ws.startsWith("/")) {
                throw IllegalArgumentException("Workspace must be an absolute host path")
            }
            val req = buildOpenCodeRequest(img, cname, ws)
            message = "Pulling $img if needed and creating container '$cname'…"
            withContext(Dispatchers.IO) {
                val dir = File(ws)
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create workspace directory $ws")
                if (!dir.isDirectory) throw IOException("Workspace path is not a directory: $ws")
                try {
                    api.removeContainer(cname, force = true, volumes = false)
                } catch (e: EngineApiException) {
                    if (e.statusCode != 404) throw e
                }
                val created = api.createContainer(req)
                api.startContainer(created.id)
            }
            message = "Container '$cname' is running."
        }
    }

    suspend fun openExecInContainer(
        api: EngineApi,
        cmd: List<String>,
        label: String,
        openedMessage: String,
    ) {
        val cname = name.trim()
        if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
        val session = withContext(Dispatchers.IO) {
            val c = api.listContainers(true).firstOrNull { it.name == cname }
                ?: throw IllegalStateException("Container '$cname' not found. Provision it first.")
            if (!c.isRunning) {
                throw IllegalStateException("Container '$cname' is ${c.state}. Provision and start it first.")
            }
            val stale = api.listSessions().filter { it.containerId == c.id && !it.running }
            stale.forEach { runCatching { api.killSession(it.id) } }
            api.exec(
                containerId = c.id,
                cmd = cmd,
                tty = true,
                openStdin = true,
                workdir = workspace.trim(),
            )
        }
        TerminalController.open(
            wsUrl = api.buildSessionWebSocketUrl(session.id),
            label = label,
            sessionId = session.id,
        )
        message = openedMessage
        onOpenTerminal()
    }

    fun openTui() {
        persist()
        launchTask { api ->
            openExecInContainer(api, listOf("opencode"), "OpenCode TUI", "Opened OpenCode TUI")
        }
    }

    fun openConnect() {
        persist()
        launchTask { api ->
            openExecInContainer(
                api,
                listOf("opencode", "auth", "login"),
                "OpenCode connect",
                "Opened OpenCode connect",
            )
        }
    }

    fun openShell() {
        persist()
        launchTask { api ->
            openExecInContainer(
                api,
                listOf("/bin/sh"),
                "shell · ${name.trim()}",
                "Opened container shell",
            )
        }
    }

    fun stopContainer() {
        persist()
        launchTask { api ->
            val cname = name.trim()
            withContext(Dispatchers.IO) { api.stopContainer(cname, timeoutSeconds = 8) }
            message = "Stopped '$cname'"
        }
    }

    fun removeContainer() {
        persist()
        launchTask { api ->
            val cname = name.trim()
            withContext(Dispatchers.IO) {
                api.removeContainer(cname, force = true, volumes = false)
            }
            message = "Removed '$cname' (volume opencode-root kept)"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenHeader("OpenCode") {
            SmallTag(headerTag.first, headerTag.second)
        }

        if (running == null) {
            EngineRequiredCard(
                status = status,
                onStart = { EngineService.start(context) },
            )
        }

        SectionCard("Session") {
            if (container?.isRunning == true) {
                Button(
                    onClick = { openTui() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 11.dp),
                ) {
                    Text("OpenCode TUI")
                }
            } else {
                Button(
                    onClick = { provision() },
                    enabled = !busy && running != null,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 11.dp),
                ) {
                    Text("Provision & start")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { openConnect() },
                    enabled = !busy && container?.isRunning == true,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Connect")
                }
                OutlinedButton(
                    onClick = { openShell() },
                    enabled = !busy && container?.isRunning == true,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Shell")
                }
            }
            if (container != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CompactAction(
                        text = "Re-provision",
                        enabled = !busy && running != null,
                        onClick = { confirmReprovision = true },
                    )
                    if (container.isRunning) {
                        CompactAction(
                            text = "Stop",
                            color = WarnAmber,
                            enabled = !busy,
                            onClick = { stopContainer() },
                        )
                    }
                    CompactAction(
                        text = "Remove",
                        color = ErrRed,
                        enabled = !busy && running != null,
                        onClick = { confirmRemove = true },
                    )
                }
            } else {
                Text(
                    if (running == null) "Start the engine first."
                    else "Container '${name.trim()}' is not created yet.",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = DimText,
                )
            }
            if (busy) {
                LinearProgressSpinnerRow()
            }
            message?.let {
                NoticeBanner(it, OkGreen)
            }
            error?.let {
                NoticeBanner(it, ErrRed)
            }
        }

        SectionCard(
            title = "Configuration",
            trailing = {
                CompactAction(
                    text = "Save",
                    enabled = !busy,
                    onClick = {
                        persist()
                        message = "Saved OpenCode settings"
                        error = null
                    },
                )
            },
        ) {
            OutlinedTextField(
                value = image,
                onValueChange = { image = it },
                label = { Text("Image") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Container name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = workspace,
                onValueChange = { workspace = it },
                label = { Text("Workspace path") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (container != null) {
            CollapsibleCard(
                title = "Container details",
                trailing = {
                    SmallTag(
                        text = container.state + if (container.state == "exited") " ${container.exitCode}" else "",
                        color = stateColor(container.state),
                    )
                },
            ) {
                KV("Name", container.name)
                KV("ID", container.shortId)
                KV("Image", container.image)
                if (container.command.isNotBlank()) KV("Command", container.command)
            }
        }

        CollapsibleCard("How it works") {
            Text(
                "Long-lived container with a sleep entrypoint; the TUI attaches through Docker exec. " +
                    "/root is stored in volume opencode-root and the workspace is bind-mounted at the same host path. " +
                    "Docker CLI and the host Docker socket are available inside the container.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Providers authenticate through Connect (`opencode auth login`) or the TUI. Credentials live under /root " +
                    "in the persistent volume; remove one with `opencode auth logout` from the shell.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (confirmReprovision) {
        ConfirmActionDialog(
            title = "Re-provision?",
            message = "Recreates '${container?.name ?: name.trim()}'. Workspace and volume are kept.",
            confirmLabel = "Re-provision",
            onDismiss = { confirmReprovision = false },
            onConfirm = {
                confirmReprovision = false
                provision()
            },
        )
    }
    if (confirmRemove) {
        ConfirmActionDialog(
            title = "Remove container?",
            message = "Removes '${container?.name ?: name.trim()}'. Volume opencode-root is kept.",
            confirmLabel = "Remove",
            onDismiss = { confirmRemove = false },
            onConfirm = {
                confirmRemove = false
                removeContainer()
            },
        )
    }
}

@Composable
private fun LinearProgressSpinnerRow() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(
            modifier = Modifier.padding(end = 8.dp).size(16.dp),
            strokeWidth = 2.dp,
        )
        Text(
            "Working…",
            style = MaterialTheme.typography.bodySmall,
            color = WarnAmber,
            fontWeight = FontWeight.Medium,
        )
    }
}
