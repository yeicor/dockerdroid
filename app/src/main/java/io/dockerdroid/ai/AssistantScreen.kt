package io.dockerdroid.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssistantScreen(status: EngineStatus, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = status as? EngineStatus.Running

    var provider by remember {
        mutableStateOf(AppPrefs.assistantProvider(context))
    }
    var image by remember {
        mutableStateOf(
            if (provider == AssistantProvider.NONE) ""
            else AppPrefs.assistantImage(context, provider)
        )
    }
    var name by remember {
        mutableStateOf(
            if (provider == AssistantProvider.NONE) ""
            else AppPrefs.assistantName(context, provider)
        )
    }
    var workspace by remember {
        mutableStateOf(
            if (provider == AssistantProvider.NONE) ""
            else AppPrefs.assistantWorkspace(context, provider)
        )
    }

    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmReprovision by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<AssistantUpdateInfo?>(null) }
    var confirmUpdate by remember { mutableStateOf<AssistantUpdateInfo?>(null) }
    var savedRevision by remember { mutableStateOf(0) }

    val preset = AssistantPresets.forProvider(provider)
    val presetLabel = preset?.provider?.label ?: "Assistant"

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

    val container = if (preset == null) null else containers.firstOrNull { it.name == name.trim() }
    val headerTag = when {
        preset == null -> "Off" to DimText
        running == null -> "Engine stopped" to DimText
        container == null -> "Not created" to DimText
        container.isRunning -> "Running" to OkGreen
        else -> container.state.replaceFirstChar { it.uppercase() } to stateColor(container.state)
    }

    LaunchedEffect(status, provider, image.trim(), container?.id, savedRevision) {
        val img = image.trim()
        updateInfo = null
        val currentPreset = preset
        if (currentPreset == null || running == null || img.isEmpty() || container == null) {
            return@LaunchedEffect
        }
        if (AppPrefs.assistantImage(context, provider) != img) return@LaunchedEffect
        val api = EngineApi(running.handshake)
        val repoDigests = try {
            withContext(Dispatchers.IO) { api.inspectImage(img).repoDigests }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@LaunchedEffect
        }
        val localKey = assistantLocalDigestKey(repoDigests)
        val cached = AppPrefs.assistantUpdateCache(context, provider)
        if (cached != null && cached.imageRef == img && cached.localKey == localKey) {
            val age = System.currentTimeMillis() - cached.checkedAt
            val ttl = if (cached.targetImage.isBlank()) {
                ASSISTANT_UPDATE_ERROR_TTL_MS
            } else {
                ASSISTANT_UPDATE_TTL_MS
            }
            if (age in 0..ttl) {
                updateInfo = cached.toUpdateInfo()
                return@LaunchedEffect
            }
        }
        val result = try {
            withContext(Dispatchers.IO) {
                checkAssistantUpdate(img, assistantLocalDigests(repoDigests))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        AppPrefs.setAssistantUpdateCache(
            context,
            provider,
            AssistantUpdateCache(
                imageRef = img,
                localKey = localKey,
                targetImage = result?.targetImage.orEmpty(),
                targetTag = result?.targetTag.orEmpty(),
                newTag = result?.newTag ?: false,
                remoteDigest = result?.remoteDigest.orEmpty(),
                checkedAt = System.currentTimeMillis(),
            ),
        )
        updateInfo = result
    }

    fun loadProviderFields(selected: AssistantProvider) {
        provider = selected
        if (selected == AssistantProvider.NONE) {
            image = ""
            name = ""
            workspace = ""
            return
        }
        image = AppPrefs.assistantImage(context, selected)
        name = AppPrefs.assistantName(context, selected)
        workspace = AppPrefs.assistantWorkspace(context, selected)
    }

    fun selectProvider(selected: AssistantProvider) {
        if (selected == provider) return
        AppPrefs.setAssistantProvider(context, selected)
        AssistantState.notifyChanged()
        loadProviderFields(selected)
        message = null
        error = null
        updateInfo = null
        confirmUpdate = null
    }

    fun persist() {
        val current = AssistantPresets.forProvider(provider) ?: return
        AppPrefs.setAssistantImage(context, current.provider, image)
        AppPrefs.setAssistantName(context, current.provider, name)
        AppPrefs.setAssistantWorkspace(context, current.provider, workspace)
        savedRevision++
    }

    fun launchTask(block: suspend (EngineApi) -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            message = null
            try {
                val r = status as? EngineStatus.Running
                    ?: throw IllegalStateException("Start the engine first")
                val api = EngineApi(r.handshake)
                block(api)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = null
                error = e.message ?: e.toString()
            } finally {
                busy = false
            }
        }
    }

    fun provision() {
        persist()
        val current = preset ?: return
        launchTask { api ->
            val img = image.trim()
            val cname = name.trim()
            if (img.isEmpty()) throw IllegalArgumentException("Image is required")
            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
            val ws = validateAssistantPath("Workspace", workspace)
            val root = AppPrefs.workspaceRoot(context)
            val ctxFile = withContext(Dispatchers.IO) {
                val dir = File(ws)
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create workspace directory $ws")
                if (!dir.isDirectory) throw IOException("Workspace path is not a directory: $ws")
                writeAssistantContext(current, ws, root, "")
            }
            message = "Pulling $img if needed and creating container '$cname'…"
            withContext(Dispatchers.IO) {
                provisionAssistant(api, current, img, cname, root, ws, ws, ctxFile)
            }
            message = "Container '$cname' is running."
        }
    }

    fun openProviderSession(
        task: String = "",
        useAuthCmd: Boolean = false,
        customCmd: List<String>? = null,
        customLabel: String? = null,
    ) {
        persist()
        val current = preset ?: return
        launchTask { api ->
            val img = image.trim()
            val cname = name.trim()
            if (img.isEmpty()) throw IllegalArgumentException("Image is required")
            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
            val ws = validateAssistantPath("Workspace", workspace)
            val root = AppPrefs.workspaceRoot(context)
            val ctxFile = withContext(Dispatchers.IO) {
                val dir = File(ws)
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create workspace directory $ws")
                if (!dir.isDirectory) throw IOException("Workspace path is not a directory: $ws")
                writeAssistantContext(current, ws, root, task)
            }
            val info = ensureAssistantRunning(api, current, img, cname, root, ws, ws, ctxFile)
            val cmd = customCmd ?: if (useAuthCmd) current.authCmd else current.tuiCmd
            val label = customLabel ?: if (useAuthCmd) {
                "${current.provider.label} ${current.authLabel.lowercase()}"
            } else {
                "${current.provider.label} · $cname"
            }
            openAssistantSession(api, info, ws, cmd, label)
            message = if (customCmd != null) "Opened $label" else "Opened ${current.provider.label}"
            onOpenTerminal()
        }
    }

    fun stopContainer() {
        persist()
        val current = preset ?: return
        launchTask { api ->
            val cname = name.trim()
            withContext(Dispatchers.IO) { api.stopContainer(cname, timeoutSeconds = 8) }
            message = "Stopped '$cname'"
        }
    }

    fun removeContainer() {
        persist()
        val current = preset ?: return
        launchTask { api ->
            val cname = name.trim()
            withContext(Dispatchers.IO) {
                api.removeContainer(cname, force = true, volumes = false)
            }
            message = "Removed '$cname' (volume ${current.volumeName} kept)"
        }
    }

    fun updateAssistant(target: AssistantUpdateInfo) {
        val current = preset ?: return
        persist()
        launchTask { api ->
            val cname = name.trim()
            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
            val ws = validateAssistantPath("Workspace", workspace)
            val root = AppPrefs.workspaceRoot(context)
            val ctxFile = withContext(Dispatchers.IO) {
                val dir = File(ws)
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create workspace directory $ws")
                if (!dir.isDirectory) throw IOException("Workspace path is not a directory: $ws")
                writeAssistantContext(current, ws, root, "")
            }
            message = "Pulling ${target.targetImage}…"
            val newDigests = withContext(Dispatchers.IO) {
                api.pullImage(target.targetImage)
                provisionAssistant(api, current, target.targetImage, cname, root, ws, ws, ctxFile)
                try {
                    api.inspectImage(target.targetImage).repoDigests
                } catch (_: Exception) {
                    emptyList()
                }
            }
            AppPrefs.setAssistantImage(context, current.provider, target.targetImage)
            image = target.targetImage
            AssistantState.notifyChanged()
            val localKey = assistantLocalDigestKey(newDigests)
            if (localKey.isNotEmpty()) {
                AppPrefs.setAssistantUpdateCache(
                    context,
                    current.provider,
                    AssistantUpdateCache(
                        imageRef = target.targetImage,
                        localKey = localKey,
                        targetImage = "",
                        targetTag = "",
                        newTag = false,
                        remoteDigest = "",
                        checkedAt = System.currentTimeMillis(),
                    ),
                )
            }
            updateInfo = null
            message = if (target.newTag) "Updated to ${target.targetTag}." else "Image updated."
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenHeader("Assistant") {
            SmallTag(headerTag.first, headerTag.second)
        }

        if (running == null) {
            EngineRequiredCard(
                status = status,
                onStart = { EngineService.start(context) },
            )
        }

        SectionCard("Provider") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AssistantPresets.selectable.forEach { item ->
                    CompactAction(
                        text = item.label,
                        color = if (item == provider) AccentBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = { selectProvider(item) },
                    )
                }
            }
            if (preset == null) {
                Text(
                    "Off. Docker works normally without an assistant.",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = DimText,
                )
            }
        }

        if (preset != null) {
            val basePreset = preset
            SectionCard("Session") {
                if (container?.isRunning == true) {
                    Button(
                        onClick = { openProviderSession() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 11.dp),
                    ) {
                        Text("Open ${basePreset.provider.label}")
                    }
                } else if (container == null) {
                    Button(
                        onClick = { provision() },
                        enabled = !busy && running != null,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 11.dp),
                    ) {
                        Text("Provision & start")
                    }
                } else {
                    Button(
                        onClick = { openProviderSession() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 11.dp),
                    ) {
                        Text("Start & open")
                    }
                }
                updateInfo?.let { update ->
                    OutlinedButton(
                        onClick = { confirmUpdate = update },
                        enabled = !busy && running != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(update.buttonLabel, color = AccentBlue)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { openProviderSession(useAuthCmd = true) },
                        enabled = !busy && container != null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(basePreset.authLabel)
                    }
                    OutlinedButton(
                        onClick = {
                            openProviderSession(
                                customCmd = listOf("/bin/sh"),
                                customLabel = "shell · ${name.trim()}",
                            )
                        },
                        enabled = !busy && container != null,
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
                            message = "Saved ${basePreset.provider.label} settings"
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
                    label = { Text("Default workspace path") },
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
                    KV("Volume", basePreset.volumeName)
                }
            }

            CollapsibleCard("How it works") {
                Text(
                    "Long-lived container with a sleep entrypoint; the session attaches through Docker exec. " +
                        "/root is stored in volume ${basePreset.volumeName}, and the workspace root is bind-mounted at the same host path. " +
                        "Docker CLI, Compose, Buildx and the host Docker socket are available inside the container.",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    basePreset.loginHint,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (confirmReprovision && preset != null) {
        ConfirmActionDialog(
            title = "Re-provision?",
            message = "Recreates '${container?.name ?: name.trim()}'. Workspace and volume ${preset.volumeName} are kept.",
            confirmLabel = "Re-provision",
            onDismiss = { confirmReprovision = false },
            onConfirm = {
                confirmReprovision = false
                provision()
            },
        )
    }
    if (confirmRemove && preset != null) {
        ConfirmActionDialog(
            title = "Remove container?",
            message = "Removes '${container?.name ?: name.trim()}'. Volume ${preset.volumeName} is kept.",
            confirmLabel = "Remove",
            onDismiss = { confirmRemove = false },
            onConfirm = {
                confirmRemove = false
                removeContainer()
            },
        )
    }
    val updateDialog = confirmUpdate
    if (updateDialog != null && preset != null) {
        ConfirmActionDialog(
            title = "Update assistant?",
            message = if (updateDialog.newTag) {
                "Pull ${updateDialog.targetImage} and recreate '${container?.name ?: name.trim()}'. " +
                    "Workspace and volume ${preset.volumeName} are kept."
            } else {
                "Pull the latest ${updateDialog.targetImage} image and recreate '${container?.name ?: name.trim()}'. " +
                    "Workspace and volume ${preset.volumeName} are kept."
            },
            confirmLabel = "Update",
            onDismiss = { confirmUpdate = null },
            onConfirm = {
                confirmUpdate = null
                updateAssistant(updateDialog)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssistantQuickDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenAssistant: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val provider = remember { AppPrefs.assistantProvider(context) }
    val preset = AssistantPresets.forProvider(provider)
    if (preset == null) return

    val workspaceRoot = remember { AppPrefs.workspaceRoot(context) }
    val defaultWorkspace = remember { AppPrefs.assistantWorkspace(context, provider) }
    val suggestions = remember(workspaceRoot, defaultWorkspace) {
        assistantWorkspaceSuggestions(workspaceRoot, defaultWorkspace)
    }
    var workdir by remember { mutableStateOf(defaultWorkspace) }
    var task by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("${provider.label} assistant", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = workdir,
                    onValueChange = { workdir = it },
                    label = { Text("Project / workdir") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (suggestions.size > 1) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        suggestions.forEach { path ->
                            val label = when (path) {
                                workspaceRoot -> "workspace"
                                defaultWorkspace -> "default"
                                else -> File(path).name
                            }
                            CompactAction(
                                text = label,
                                enabled = !busy,
                                color = if (path == workdir.trim()) AccentBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                                onClick = { workdir = path },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = task,
                    onValueChange = { task = it },
                    label = { Text("Task (optional)") },
                    singleLine = false,
                    maxLines = 4,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Writes .dockerdroid/assistant-context.md · Docker, Compose and Buildx available.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = DimText,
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
                            val ws = validateAssistantPath("Workdir", workdir)
                            val img = AppPrefs.assistantImage(context, provider).trim()
                            val cname = AppPrefs.assistantName(context, provider).trim()
                            if (img.isEmpty()) throw IllegalArgumentException("Image is required")
                            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
                            val ctx = withContext(Dispatchers.IO) {
                                val dir = File(ws)
                                if (!dir.exists() && !dir.mkdirs()) {
                                    throw IOException("Could not create workdir $ws")
                                }
                                if (!dir.isDirectory) throw IOException("Workdir is not a directory: $ws")
                                writeAssistantContext(preset, ws, workspaceRoot, task)
                            }
                            val info = withContext(Dispatchers.IO) {
                                ensureAssistantRunning(
                                    api, preset, img, cname, workspaceRoot, defaultWorkspace, ws, ctx,
                                )
                            }
                            openAssistantSession(api, info, ws, preset.tuiCmd, "${provider.label} · $cname")
                            onOpenTerminal()
                            onDismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Working…" else "Open") }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        onDismiss()
                        onOpenAssistant()
                    },
                    enabled = !busy,
                ) { Text("Configure") }
                TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
            }
        },
    )
}

@Composable
fun AssistantFab(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        tonalElevation = 3.dp,
        shadowElevation = 6.dp,
    ) {
        Box(
            modifier = Modifier.size(44.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_tab_opencode),
                contentDescription = "Assistant",
                modifier = Modifier.size(21.dp),
            )
        }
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
