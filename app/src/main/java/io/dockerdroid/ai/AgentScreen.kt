package io.dockerdroid.ai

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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

private fun parseEnvLines(text: String): List<String> {
    val out = ArrayList<String>()
    text.lines().forEachIndexed { index, raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val eq = line.indexOf('=')
        if (eq <= 0) {
            throw IllegalArgumentException("Invalid env line ${index + 1} (expected KEY=VALUE): $line")
        }
        out.add(line)
    }
    return out
}

private fun buildOpenCodeRequest(
    image: String,
    name: String,
    workspace: String,
    envText: String,
): JSONObject {
    val env = mutableListOf(
        "HOME=/root",
        "TERM=xterm-256color",
        "COLORTERM=truecolor",
    )
    env.addAll(parseEnvLines(envText))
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

@Composable
fun AgentScreen(status: EngineStatus, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = status as? EngineStatus.Running

    var image by remember { mutableStateOf(AppPrefs.openCodeImage(context)) }
    var name by remember { mutableStateOf(AppPrefs.openCodeName(context)) }
    var workspace by remember { mutableStateOf(AppPrefs.openCodeWorkspace(context)) }
    var envText by remember { mutableStateOf(AppPrefs.openCodeEnv(context)) }

    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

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

    fun persist() {
        AppPrefs.setOpenCodeImage(context, image)
        AppPrefs.setOpenCodeName(context, name)
        AppPrefs.setOpenCodeWorkspace(context, workspace)
        AppPrefs.setOpenCodeEnv(context, envText)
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
            val req = buildOpenCodeRequest(img, cname, ws, envText)
            message = "Pulling $img if needed and creating container '$cname'… (first pull can take minutes)"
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
            message = "Container '$cname' is running. Tap “OpenCode TUI” to attach."
        }
    }

    fun openTui() {
        persist()
        launchTask { api ->
            val cname = name.trim()
            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
            val session = withContext(Dispatchers.IO) {
                val c = api.listContainers(true).firstOrNull { it.name == cname }
                    ?: throw IllegalStateException("Container '$cname' not found. Provision and start it first.")
                if (!c.isRunning) {
                    throw IllegalStateException("Container '$cname' is ${c.state}. Provision and start it first.")
                }
                val stale = api.listSessions().filter { it.containerId == c.id && !it.running }
                stale.forEach { runCatching { api.killSession(it.id) } }
                api.exec(
                    containerId = c.id,
                    cmd = listOf("opencode"),
                    tty = true,
                    openStdin = true,
                    workdir = workspace.trim(),
                )
            }
            TerminalController.open(
                wsUrl = api.buildSessionWebSocketUrl(session.id),
                label = "OpenCode TUI",
                sessionId = session.id,
            )
            message = "Opened OpenCode TUI session ${session.id.take(8)}"
            onOpenTerminal()
        }
    }

    fun openShell() {
        persist()
        launchTask { api ->
            val cname = name.trim()
            val session = withContext(Dispatchers.IO) {
                val c = api.listContainers(true).firstOrNull { it.name == cname }
                    ?: throw IllegalStateException("Container '$cname' not found. Provision and start it first.")
                if (!c.isRunning) {
                    throw IllegalStateException("Container '$cname' is ${c.state}. Provision and start it first.")
                }
                api.exec(
                    containerId = c.id,
                    cmd = listOf("/bin/sh"),
                    tty = true,
                    openStdin = true,
                    workdir = workspace.trim(),
                )
            }
            TerminalController.open(
                wsUrl = api.buildSessionWebSocketUrl(session.id),
                label = "shell · $cname",
                sessionId = session.id,
            )
            message = "Opened shell session in '$cname'"
            onOpenTerminal()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionCard("Managed OpenCode container") {
            Text(
                "Runs ${AppPrefs.DEFAULT_OPENCODE_IMAGE} (native linux/arm64 alternative tags can be configured) as a real long-lived Docker container. " +
                    "The image's default entrypoint is cleared and replaced by a small sleep loop so the TUI can be attached with Docker exec sessions.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Inside this container:\n" +
                    "• /usr/local/bin/docker is the real static ARM64 Docker CLI bind-mounted by rootd.\n" +
                    "• /var/run/docker.sock is bind-mounted from the host Docker Engine socket (root-only 0600; containers run as root).\n" +
                    "• DOCKER_HOST=unix:///var/run/docker.sock is set automatically, so `docker ps`, `docker run`, `docker compose up -d` and nested builds work naturally.\n" +
                    "• The host workspace is mounted at the same absolute path inside the container, so nested bind mounts like -v \"\$PWD:/data\" resolve back to the same host paths. The persistent named volume opencode-root is mounted at /root.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("Configuration") {
            OutlinedTextField(
                value = image,
                onValueChange = { image = it },
                label = { Text("OpenCode image (native arm64)") },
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
                label = { Text("Host workspace directory (mounted at the same absolute path)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = envText,
                onValueChange = { envText = it },
                label = { Text("Environment (KEY=VALUE per line, optional)") },
                placeholder = { Text("OPENAI_API_KEY=...\nANTHROPIC_API_KEY=...") },
                minLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        persist()
                        message = "Saved OpenCode settings"
                        error = null
                    },
                    enabled = !busy,
                ) { Text("Save settings") }
            }
            Text(
                "Provider keys and other environment variables are stored in app-private SharedPreferences (not hardware-backed encryption) and written into the container environment. They are never sent anywhere except the configured container.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("Status") {
            if (container == null) {
                Text(
                    if (running == null) "Engine is stopped. Start it from the Dashboard."
                    else "Container '${name.trim()}' does not exist yet.",
                    fontSize = 13.sp,
                    color = DimText,
                )
            } else {
                KV("Name", container.name)
                KV("State", container.state + if (container.state == "exited") " (code ${container.exitCode})" else "")
                KV("ID", container.shortId)
                KV("Image", container.image)
                if (container.command.isNotBlank()) KV("Command", container.command)
            }
            if (busy) {
                LinearProgressSpinnerRow()
            }
            message?.let { Text(it, fontSize = 12.sp, color = OkGreen) }
            error?.let { Text(it, fontSize = 12.sp, color = ErrRed) }
        }

        SectionCard("Actions") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { provision() }, enabled = !busy) {
                    Text(if (container == null) "Provision & start" else "Re-provision")
                }
                Button(onClick = { openTui() }, enabled = !busy) {
                    Text("OpenCode TUI")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { openShell() }, enabled = !busy) {
                    Text("Shell in container")
                }
                OutlinedButton(
                    onClick = {
                        persist()
                        launchTask { api ->
                            val cname = name.trim()
                            withContext(Dispatchers.IO) { api.stopContainer(cname, timeoutSeconds = 8) }
                            message = "Stopped '$cname'"
                        }
                    },
                    enabled = !busy,
                ) { Text("Stop") }
                OutlinedButton(
                    onClick = {
                        persist()
                        launchTask { api ->
                            val cname = name.trim()
                            withContext(Dispatchers.IO) {
                                api.removeContainer(cname, force = true, volumes = false)
                            }
                            message = "Removed '$cname' (volume opencode-root kept)"
                        }
                    },
                    enabled = !busy,
                ) { Text("Remove") }
            }
            TextButton(
                onClick = {
                    message = null
                    error = null
                },
                enabled = !busy,
            ) { Text("Clear message", fontSize = 12.sp) }
        }
    }
}

@Composable
private fun LinearProgressSpinnerRow() {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        androidx.compose.material3.CircularProgressIndicator(
            modifier = Modifier.padding(end = 8.dp).size(18.dp),
            strokeWidth = 2.dp,
        )
        Text("Working…", fontSize = 12.sp, color = WarnAmber, fontWeight = FontWeight.Medium)
    }
}
