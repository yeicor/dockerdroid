package io.dockerdroid.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
    var showOpenCodeCleanup by remember { mutableStateOf(false) }

    val preset = AssistantPresets.forProvider(provider)
    val presetLabel = preset?.provider?.label ?: "Assistant"

    LaunchedEffect(status) {
        if (running == null) {
            containers = emptyList()
            showOpenCodeCleanup = false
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
            val cmd = customCmd ?: if (useAuthCmd) {
                current.authCmd
            } else {
                assistantTuiCommand(current, buildAssistantTuiPrompt(task, ctxFile))
            }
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
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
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
            AdaptiveActions(
                actions = AssistantPresets.selectable.map { item ->
                    ActionItem(
                        label = item.label,
                        color = if (item == provider) AccentBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = { selectProvider(item) },
                    )
                },
                maxPerRow = 4,
            )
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
                    ActionButton(
                        text = "Open ${basePreset.provider.label}",
                        onClick = { openProviderSession() },
                        enabled = !busy,
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (container == null) {
                    ActionButton(
                        text = "Provision & start",
                        onClick = { provision() },
                        enabled = !busy && running != null,
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    ActionButton(
                        text = "Start & open",
                        onClick = { openProviderSession() },
                        enabled = !busy,
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                updateInfo?.let { update ->
                    ActionButton(
                        text = update.buttonLabel,
                        color = AccentBlue,
                        onClick = { confirmUpdate = update },
                        enabled = !busy && running != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ActionButton(
                        text = basePreset.authLabel,
                        onClick = { openProviderSession(useAuthCmd = true) },
                        enabled = !busy && container != null,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        text = "Shell",
                        onClick = {
                            openProviderSession(
                                customCmd = listOf("/bin/sh"),
                                customLabel = "shell · ${name.trim()}",
                            )
                        },
                        enabled = !busy && container != null,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (container != null) {
                    val containerActions = buildList {
                        add(
                            ActionItem(
                                label = "Re-provision",
                                enabled = !busy && running != null,
                                onClick = { confirmReprovision = true },
                            )
                        )
                        if (basePreset.provider == AssistantProvider.OPENCODE) {
                            add(
                                ActionItem(
                                    label = "Cleanup sessions",
                                    enabled = !busy && running != null,
                                    onClick = { showOpenCodeCleanup = true },
                                )
                            )
                        }
                        if (container.isRunning) {
                            add(
                                ActionItem(
                                    label = "Stop",
                                    color = WarnAmber,
                                    enabled = !busy,
                                    onClick = { stopContainer() },
                                )
                            )
                        }
                        add(
                            ActionItem(
                                label = "Remove",
                                color = ErrRed,
                                enabled = !busy && running != null,
                                onClick = { confirmRemove = true },
                            )
                        )
                    }
                    AdaptiveActions(
                        actions = containerActions,
                        maxPerRow = if (containerActions.size <= 3) 3 else 2,
                    )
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

            SectionCard(title = "${basePreset.provider.label} settings") {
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
                ActionButton(
                    text = "Save settings",
                    enabled = !busy,
                    primary = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        persist()
                        message = "Saved ${basePreset.provider.label} settings"
                        error = null
                    },
                )
            }

            if (basePreset.provider == AssistantProvider.OPENCODE && AppPrefs.developerMode(context)) {
                OpenCodeDevSession(status)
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
                if (basePreset.provider == AssistantProvider.OPENCODE) {
                    Text(
                        "Cleanup sessions deletes old sessions through OpenCode's own API; " +
                            "credentials under /root stay in volume ${basePreset.volumeName}, and SQLite reuses freed space.",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
    if (showOpenCodeCleanup && preset?.provider == AssistantProvider.OPENCODE && container != null) {
        val active = running
        if (active != null) {
            OpenCodeCleanupDialog(
                api = EngineApi(active.handshake),
                containerId = container.id,
                containerName = container.name,
                onDismiss = { showOpenCodeCleanup = false },
                onCleaned = { deleted ->
                    if (deleted > 0) {
                        message = "Deleted $deleted old OpenCode session${if (deleted == 1) "" else "s"}."
                        error = null
                    }
                },
            )
        }
    }
}

@Composable
private fun OpenCodeCleanupDialog(
    api: EngineApi,
    containerId: String,
    containerName: String,
    onDismiss: () -> Unit,
    onCleaned: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var sessions by remember(containerId) { mutableStateOf<List<OpenCodeSessionSummary>>(emptyList()) }
    var loading by remember(containerId) { mutableStateOf(true) }
    var loadError by remember(containerId) { mutableStateOf<String?>(null) }
    var loadAttempt by remember(containerId) { mutableStateOf(0) }
    var age by remember(containerId) { mutableStateOf(OpenCodeCleanupAge.DAYS_30) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var deleteProgress by remember { mutableStateOf(0) }
    var deleteTotal by remember { mutableStateOf(0) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var resultError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(containerId, loadAttempt) {
        loading = true
        loadError = null
        val loaded = try {
            withContext(Dispatchers.IO) {
                val info = api.inspectContainer(containerId)
                if (info.isPaused) {
                    api.unpauseContainer(containerId)
                } else if (!info.isRunning) {
                    api.startContainer(containerId)
                }
                loadOpenCodeSessions(api, containerId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = e.message ?: e.toString()
            emptyList()
        }
        if (loadError == null) {
            sessions = topLevelOpenCodeSessions(loaded)
        }
        loading = false
    }

    val nowMillis = System.currentTimeMillis()
    val topCounts = OpenCodeCleanupAge.entries.associateWith { option ->
        filterOpenCodeSessionsForCleanup(sessions, option, nowMillis).size
    }
    val candidates = filterOpenCodeSessionsForCleanup(sessions, age, nowMillis)

    CompactDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = {
            Text(
                "Cleanup OpenCode sessions",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Deletes old OpenCode sessions from '$containerName' through its own API. " +
                        "Login credentials and configuration under /root are kept; SQLite reuses freed pages.",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("Loading sessions…", fontSize = 12.sp, color = DimText)
                    }
                }
                loadError?.let { NoticeBanner(it, ErrRed) }
                if (!loading && loadError == null) {
                    Text(
                        "${sessions.size} top-level session${if (sessions.size == 1) "" else "s"} found.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text("Delete sessions older than", fontSize = 11.sp, color = DimText)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OpenCodeCleanupAge.entries.forEach { option ->
                            FilterChip(
                                selected = age == option,
                                onClick = {
                                    age = option
                                    resultMessage = null
                                    resultError = null
                                },
                                enabled = !deleting,
                                label = {
                                    Text(
                                        "${option.label} (${topCounts[option] ?: 0})",
                                        fontSize = 11.sp,
                                    )
                                },
                            )
                        }
                    }
                    if (age == OpenCodeCleanupAge.ALL && sessions.isNotEmpty()) {
                        NoticeBanner(
                            "All top-level sessions will be deleted, including recent ones.",
                            WarnAmber,
                        )
                    }
                    if (candidates.isEmpty()) {
                        Text(
                            if (sessions.isEmpty()) "No top-level OpenCode sessions found."
                            else "No sessions match this cutoff.",
                            fontSize = 12.sp,
                            color = DimText,
                        )
                    } else {
                        Text(
                            "${candidates.size} session${if (candidates.size == 1) "" else "s"} selected" +
                                if (age.days != null) " (older than ${age.label})." else ".",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (deleting) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            "Deleting $deleteProgress/$deleteTotal…",
                            fontSize = 11.sp,
                            color = DimText,
                        )
                    }
                    resultMessage?.let { NoticeBanner(it, OkGreen) }
                    resultError?.let { NoticeBanner(it, ErrRed) }
                }
            }
        },
        confirmButton = {
            when {
                loadError != null -> {
                    TextButton(onClick = { loadAttempt++ }, enabled = !loading) { Text("Retry") }
                }
                loading -> {
                    TextButton(onClick = {}, enabled = false) { Text("Loading…") }
                }
                else -> {
                    val enabled = !deleting && candidates.isNotEmpty()
                    TextButton(
                        onClick = { confirmDelete = true },
                        enabled = enabled,
                    ) {
                        Text(
                            if (deleting) "Deleting…" else "Delete (${candidates.size})",
                            color = if (enabled) ErrRed else DimText,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !deleting) { Text("Close") }
        },
    )

    if (confirmDelete) {
        val ids = candidates.map { it.id }
        ConfirmActionDialog(
            title = "Delete ${ids.size} OpenCode session${if (ids.size == 1) "" else "s"}?",
            message = if (age.days != null) {
                "Deletes ${ids.size} top-level session${if (ids.size == 1) "" else "s"} older than ${age.label} " +
                    "from '$containerName'. Credentials under /root are kept; this cannot be undone."
            } else {
                "Deletes all ${ids.size} top-level OpenCode session${if (ids.size == 1) "" else "s"} " +
                    "from '$containerName'. Credentials under /root are kept; this cannot be undone."
            },
            confirmLabel = "Delete",
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                if (!deleting && ids.isNotEmpty()) {
                    deleting = true
                    deleteProgress = 0
                    deleteTotal = ids.size
                    resultMessage = null
                    resultError = null
                    scope.launch {
                        var deleted = 0
                        var firstError: String? = null
                        try {
                            for (id in ids) {
                                try {
                                    withContext(Dispatchers.IO) {
                                        deleteOpenCodeSession(api, containerId, id)
                                    }
                                    deleted++
                                    sessions = sessions.filterNot { it.id == id }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    if (firstError == null) firstError = e.message ?: e.toString()
                                }
                                deleteProgress++
                            }
                        } finally {
                            deleting = false
                        }
                        if (deleted > 0) {
                            resultMessage = "Deleted $deleted session${if (deleted == 1) "" else "s"}. " +
                                "Remaining top-level sessions: ${sessions.size}."
                            onCleaned(deleted)
                        }
                        if (firstError != null) {
                            val failed = ids.size - deleted
                            resultError = "$failed deletion${if (failed == 1) "" else "s"} failed: $firstError"
                        }
                    }
                }
            },
        )
    }
}

@Composable
fun AssistantQuickDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenAssistant: () -> Unit,
    resource: AssistantResource? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val provider = remember { AppPrefs.assistantProvider(context) }
    val preset = AssistantPresets.forProvider(provider)
    if (preset == null) return

    val workspaceRoot = remember { AppPrefs.workspaceRoot(context) }
    val defaultWorkspace = remember { AppPrefs.assistantWorkspace(context, provider) }
    var task by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                if (resource == null) "${provider.label} assistant" else "Assistant · ${resource.title}",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (resource != null) {
                    Text(
                        resource.summary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = task,
                    onValueChange = { task = it },
                    label = { Text(if (resource == null) "Task (optional)" else "Ask / request (optional)") },
                    singleLine = false,
                    maxLines = 4,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    if (resource == null) {
                        "Default workspace · Task opens in the TUI · Context saved to .dockerdroid/assistant-context.md"
                    } else {
                        "Default workspace · Request and resource context open in the TUI · Docker, Compose and Buildx available."
                    },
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
                            val ws = validateAssistantPath("Default workspace", defaultWorkspace)
                            val img = AppPrefs.assistantImage(context, provider).trim()
                            val cname = AppPrefs.assistantName(context, provider).trim()
                            if (img.isEmpty()) throw IllegalArgumentException("Image is required")
                            if (cname.isEmpty()) throw IllegalArgumentException("Container name is required")
                            val resourceContext = resource?.buildContext(api).orEmpty()
                            val ctx = withContext(Dispatchers.IO) {
                                val dir = File(ws)
                                if (!dir.exists() && !dir.mkdirs()) {
                                    throw IOException("Could not create workdir $ws")
                                }
                                if (!dir.isDirectory) throw IOException("Workdir is not a directory: $ws")
                                writeAssistantContext(preset, ws, workspaceRoot, task, resourceContext)
                            }
                            val info = withContext(Dispatchers.IO) {
                                ensureAssistantRunning(
                                    api, preset, img, cname, workspaceRoot, defaultWorkspace, ws, ctx,
                                )
                            }
                            val prompt = buildAssistantTuiPrompt(task, ctx, resourceContext)
                            val launchCmd = assistantTuiCommand(preset, prompt)
                            openAssistantSession(api, info, ws, launchCmd, "${provider.label} · $cname")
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
private fun OpenCodeDevSession(status: EngineStatus) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = status as? EngineStatus.Running

    var secureStatus by remember { mutableStateOf<SecureSessionStatus?>(null) }
    var secureFieldsLoaded by remember { mutableStateOf(false) }
    var secureEnabled by remember { mutableStateOf(AppPrefs.secureSessionEnabled(context)) }
    var secureRepo by remember { mutableStateOf(AppPrefs.secureSessionRepository(context)) }
    var secureWorkflow by remember { mutableStateOf(AppPrefs.secureSessionWorkflow(context)) }
    var secureRef by remember { mutableStateOf(AppPrefs.secureSessionRef(context)) }
    var securePort by remember { mutableStateOf(AppPrefs.secureSessionProxyPort(context).toString()) }
    var secureToken by remember { mutableStateOf("") }
    var secureVaultKey by remember { mutableStateOf("") }
    var sessionMessage by remember { mutableStateOf<String?>(null) }
    var sessionError by remember { mutableStateOf<String?>(null) }
    var sessionBusy by remember { mutableStateOf(false) }

    LaunchedEffect(status) {
        val active = status as? EngineStatus.Running
        if (active == null) {
            secureStatus = null
            secureFieldsLoaded = false
            return@LaunchedEffect
        }
        val api = EngineApi(active.handshake)
        while (isActive) {
            try {
                val st = withContext(Dispatchers.IO) { api.secureSessionStatus() }
                secureStatus = st
                if (!secureFieldsLoaded) {
                    secureRepo = st.repository
                    secureWorkflow = st.workflow
                    secureRef = st.ref
                    securePort = st.proxyPort.toString()
                    secureEnabled = st.enabled
                    secureFieldsLoaded = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            delay(3000)
        }
    }

    val secureTag = when {
        secureEnabled && secureStatus?.state == "active" -> "active" to OkGreen
        secureEnabled && running == null -> "stopped" to DimText
        secureEnabled -> (secureStatus?.state?.ifBlank { "starting" } ?: "starting") to WarnAmber
        secureStatus?.configured == true -> "disabled" to DimText
        else -> "off" to DimText
    }

    CollapsibleCard(
        title = "Dev session",
        initiallyExpanded = false,
        trailing = { SmallTag(secureTag.first, secureTag.second) },
    ) {
        val st = secureStatus
        OutlinedTextField(
            value = secureRepo,
            onValueChange = { secureRepo = it },
            label = { Text("Repository") },
            placeholder = { Text("owner/repo") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = secureWorkflow,
                onValueChange = { secureWorkflow = it },
                label = { Text("Workflow") },
                singleLine = true,
                modifier = Modifier.weight(1.3f),
            )
            OutlinedTextField(
                value = secureRef,
                onValueChange = { secureRef = it },
                label = { Text("Ref") },
                singleLine = true,
                modifier = Modifier.weight(0.9f),
            )
        }
        OutlinedTextField(
            value = securePort,
            onValueChange = { securePort = it.filter(Char::isDigit) },
            label = { Text("Port") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = secureToken,
            onValueChange = { secureToken = it },
            label = { Text("GitHub token") },
            placeholder = {
                Text(if (st?.hasGithubToken == true) "Configured" else "github_pat_…")
            },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = secureVaultKey,
            onValueChange = { secureVaultKey = it },
            label = { Text("Vault key") },
            placeholder = {
                Text(if (st?.hasVaultKey == true) "Configured" else "Base64url key")
            },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Enabled",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = secureEnabled,
                onCheckedChange = { secureEnabled = it },
                enabled = !sessionBusy,
            )
        }
        AdaptiveActions(
            actions = listOf(
                ActionItem(
                    label = "Save",
                    enabled = !sessionBusy,
                    primary = true,
                    onClick = {
                        val api = running?.let { EngineApi(it.handshake) }
                        if (api == null) {
                            sessionError = "Start the engine first"
                            sessionMessage = null
                        } else {
                            val port = securePort.trim().toIntOrNull()
                            val repo = secureRepo.trim()
                            val tokenInput = secureToken.trim()
                            val keyInput = secureVaultKey.trim()
                            val containerName = AppPrefs.openCodeName(context)
                            val workflowName = secureWorkflow.trim().ifBlank { "session.yml" }
                            val gitRef = secureRef.trim().ifBlank { "main" }
                            when {
                                repo.isEmpty() || !repo.contains('/') -> {
                                    sessionError = "Invalid repository"
                                    sessionMessage = null
                                }
                                port == null || port !in 1024..65535 -> {
                                    sessionError = "Port 1024–65535"
                                    sessionMessage = null
                                }
                                secureEnabled && tokenInput.isEmpty() && st?.hasGithubToken != true -> {
                                    sessionError = "Token required"
                                    sessionMessage = null
                                }
                                secureEnabled && keyInput.isEmpty() && st?.hasVaultKey != true -> {
                                    sessionError = "Vault key required"
                                    sessionMessage = null
                                }
                                else -> {
                                    scope.launch {
                                        sessionBusy = true
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                api.configureSecureSession(
                                                    enabled = secureEnabled,
                                                    repository = repo,
                                                    workflow = workflowName,
                                                    ref = gitRef,
                                                    container = containerName,
                                                    githubToken = tokenInput,
                                                    vaultKey = keyInput,
                                                    proxyPort = port,
                                                )
                                            }
                                            AppPrefs.setSecureSessionEnabled(context, secureEnabled)
                                            AppPrefs.setSecureSessionRepository(context, repo)
                                            AppPrefs.setSecureSessionWorkflow(context, workflowName)
                                            AppPrefs.setSecureSessionRef(context, gitRef)
                                            AppPrefs.setSecureSessionProxyPort(context, port)
                                            secureStatus = result
                                            secureToken = ""
                                            secureVaultKey = ""
                                            secureFieldsLoaded = true
                                            try {
                                                secureStatus = withContext(Dispatchers.IO) { api.secureSessionStatus() }
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                            }
                                            sessionMessage = if (secureEnabled) "Saved" else "Disabled"
                                            sessionError = null
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            sessionError = e.message ?: e.toString()
                                        } finally {
                                            sessionBusy = false
                                        }
                                    }
                                }
                            }
                        }
                    },
                ),
                ActionItem(
                    label = "Restart",
                    enabled = !sessionBusy && running != null && st?.configured == true,
                    primary = false,
                    onClick = {
                        val api = running?.let { EngineApi(it.handshake) }
                        if (api == null) {
                            sessionError = "Start the engine first"
                        } else {
                            scope.launch {
                                sessionBusy = true
                                try {
                                    val result = withContext(Dispatchers.IO) { api.restartSecureSession() }
                                    secureStatus = result
                                    sessionMessage = "Restart requested"
                                    sessionError = null
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    sessionError = e.message ?: e.toString()
                                } finally {
                                    sessionBusy = false
                                }
                            }
                        }
                    },
                ),
                ActionItem(
                    label = "Disable & forget",
                    enabled = !sessionBusy && running != null,
                    primary = false,
                    onClick = {
                        val api = running?.let { EngineApi(it.handshake) }
                        if (api == null) {
                            sessionError = "Start the engine first"
                        } else {
                            val port = securePort.trim().toIntOrNull() ?: AppPrefs.secureSessionProxyPort(context)
                            val containerName = AppPrefs.openCodeName(context)
                            val workflowName = secureWorkflow.trim().ifBlank { "session.yml" }
                            val gitRef = secureRef.trim().ifBlank { "main" }
                            scope.launch {
                                sessionBusy = true
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        api.configureSecureSession(
                                            enabled = false,
                                            repository = secureRepo.trim(),
                                            workflow = workflowName,
                                            ref = gitRef,
                                            container = containerName,
                                            proxyPort = port,
                                            clearCredentials = true,
                                        )
                                    }
                                    secureStatus = result
                                    secureEnabled = false
                                    secureToken = ""
                                    secureVaultKey = ""
                                    AppPrefs.setSecureSessionEnabled(context, false)
                                    sessionMessage = "Disabled; credentials cleared"
                                    sessionError = null
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    sessionError = e.message ?: e.toString()
                                } finally {
                                    sessionBusy = false
                                }
                            }
                        }
                    },
                ),
            ),
            maxPerRow = 2,
        )
        sessionMessage?.let { NoticeBanner(it, OkGreen) }
        sessionError?.let { NoticeBanner(it, ErrRed) }
        st?.let { current ->
            Text(
                "${current.state.ifBlank { "unknown" }}${if (current.enabled) " · enabled" else " · disabled"} · " +
                    "token ${if (current.hasGithubToken) "yes" else "no"} · vault ${if (current.hasVaultKey) "yes" else "no"} · " +
                    "${current.container.ifBlank { AppPrefs.openCodeName(context) }}${if (current.containerRunning) " (running)" else ""}" +
                    (if (current.proxyId.isNotBlank()) " · ${current.proxyId}" else ""),
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (current.detail.isNotBlank()) {
                Text(current.detail, fontSize = 11.sp, lineHeight = 16.sp, color = WarnAmber)
            }
            Text(
                text = current.log.ifBlank { "(no output)" },
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState()),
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
