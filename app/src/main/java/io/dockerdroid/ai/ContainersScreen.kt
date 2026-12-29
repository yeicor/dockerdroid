package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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

enum class ContainerSection(val label: String) {
    Containers("Containers"),
    Compose("Compose"),
    Volumes("Volumes"),
    Networks("Networks"),
}

private data class OutputDialogData(
    val title: String,
    val text: String,
)

private data class LoadedResources(
    val containers: List<ContainerInfo>,
    val projects: List<ComposeProject>,
    val volumes: List<VolumeInfo>,
    val networks: List<NetworkInfo>,
)

private val volumeNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")
private val networkNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ContainersScreen(status: EngineStatus, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val running = status as? EngineStatus.Running
    val api = running?.let { EngineApi(it.handshake) }
    val scope = rememberCoroutineScope()

    var section by remember { mutableStateOf(ContainerSection.Containers) }
    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var projects by remember { mutableStateOf<List<ComposeProject>>(emptyList()) }
    var volumes by remember { mutableStateOf<List<VolumeInfo>>(emptyList()) }
    var networks by remember { mutableStateOf<List<NetworkInfo>>(emptyList()) }
    var showCreate by remember { mutableStateOf(false) }
    var showCreateVolume by remember { mutableStateOf(false) }
    var showCreateNetwork by remember { mutableStateOf(false) }
    var filterQuery by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var busyProject by remember { mutableStateOf<String?>(null) }
    var busyVolume by remember { mutableStateOf<String?>(null) }
    var busyNetwork by remember { mutableStateOf<String?>(null) }
    var logsFor by remember { mutableStateOf<ContainerInfo?>(null) }
    var logsText by remember { mutableStateOf("") }
    var logsError by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var pendingRemove by remember { mutableStateOf<ContainerInfo?>(null) }
    var editorState by remember { mutableStateOf<ComposeEditorState?>(null) }
    var pendingComposeDown by remember { mutableStateOf<ComposeProject?>(null) }
    var pendingComposeDelete by remember { mutableStateOf<ComposeProject?>(null) }
    var pendingVolumeRemove by remember { mutableStateOf<VolumeInfo?>(null) }
    var pendingNetworkRemove by remember { mutableStateOf<NetworkInfo?>(null) }
    var confirmPruneVolumes by remember { mutableStateOf(false) }
    var outputDialog by remember { mutableStateOf<OutputDialogData?>(null) }
    var detailFor by remember { mutableStateOf<ContainerInfo?>(null) }
    var detailProjectName by remember { mutableStateOf<String?>(null) }

    val sectionRequest by AppNavigation.containerSectionRequest.collectAsState()
    LaunchedEffect(sectionRequest) {
        val requested = sectionRequest ?: return@LaunchedEffect
        section = requested
        filterQuery = ""
        AppNavigation.consumeContainerSection()
    }

    val composeImportDraft by AppNavigation.composeImportDraft.collectAsState()
    LaunchedEffect(composeImportDraft, status, editorState) {
        val draft = composeImportDraft ?: return@LaunchedEffect
        if (api == null || editorState != null) return@LaunchedEffect
        AppNavigation.consumeComposeImportDraft()
        editorState = ComposeEditorState(
            name = draft.suggestedName,
            content = draft.content,
            editing = false,
        )
    }

    LaunchedEffect(status, refreshTick) {
        if (api == null) {
            containers = emptyList()
            projects = emptyList()
            volumes = emptyList()
            networks = emptyList()
            error = null
            loadError = null
            return@LaunchedEffect
        }
        while (isActive) {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    LoadedResources(
                        containers = api.listContainers(true),
                        projects = api.listComposeProjects(),
                        volumes = api.listVolumes(),
                        networks = api.listNetworks(),
                    )
                }
                containers = loaded.containers
                projects = loaded.projects
                volumes = loaded.volumes
                networks = loaded.networks
                loadError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadError = e.message ?: e.toString()
            }
            delay(3000)
        }
    }

    fun refresh() {
        refreshTick++
    }

    fun openLogs(c: ContainerInfo) {
        if (api == null) return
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

    fun runContainerAction(c: ContainerInfo, block: suspend (EngineApi) -> Unit) {
        if (api == null) return
        scope.launch {
            busyId = c.id
            error = null
            try {
                withContext(Dispatchers.IO) { block(api) }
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

    fun runComposeAction(
        project: ComposeProject,
        successFallback: String,
        block: suspend (EngineApi) -> String,
    ) {
        if (api == null) return
        scope.launch {
            busyProject = project.name
            error = null
            try {
                val output = withContext(Dispatchers.IO) { block(api) }
                outputDialog = OutputDialogData(
                    title = "Compose · ${project.name}",
                    text = output.ifBlank { successFallback },
                )
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busyProject = null
            }
        }
    }

    val query = filterQuery.trim().lowercase()
    val filteredContainers = remember(containers, query) {
        if (query.isEmpty()) {
            containers
        } else {
            containers.filter { c ->
                c.name.lowercase().contains(query) ||
                    c.image.lowercase().contains(query) ||
                    c.command.lowercase().contains(query) ||
                    c.state.lowercase().contains(query) ||
                    c.agent.lowercase().contains(query) ||
                    c.composeProject.lowercase().contains(query) ||
                    c.composeService.lowercase().contains(query) ||
                    c.ports.any { it.lowercase().contains(query) }
            }
        }
    }
    val filteredProjects = remember(projects, query) {
        if (query.isEmpty()) {
            projects
        } else {
            projects.filter { p ->
                p.name.lowercase().contains(query) ||
                    p.status.lowercase().contains(query) ||
                    p.configFile.lowercase().contains(query) ||
                    p.services.any { it.lowercase().contains(query) }
            }
        }
    }
    val filteredVolumes = remember(volumes, query) {
        if (query.isEmpty()) {
            volumes
        } else {
            volumes.filter { v ->
                v.name.lowercase().contains(query) ||
                    v.driver.lowercase().contains(query) ||
                    v.project.lowercase().contains(query) ||
                    v.mountpoint.lowercase().contains(query) ||
                    v.usedBy.any { it.lowercase().contains(query) }
            }
        }
    }
    val filteredNetworks = remember(networks, query) {
        if (query.isEmpty()) {
            networks
        } else {
            networks.filter { n ->
                n.name.lowercase().contains(query) ||
                    n.driver.lowercase().contains(query) ||
                    n.project.lowercase().contains(query) ||
                    n.id.lowercase().contains(query) ||
                    n.ipam.any {
                        it.subnet.lowercase().contains(query) || it.gateway.lowercase().contains(query)
                    } ||
                    n.endpoints.any {
                        it.name.lowercase().contains(query) ||
                            it.ipv4.lowercase().contains(query) ||
                            it.ipv6.lowercase().contains(query)
                    }
            }
        }
    }
    val totalCount = when (section) {
        ContainerSection.Containers -> containers.size
        ContainerSection.Compose -> projects.size
        ContainerSection.Volumes -> volumes.size
        ContainerSection.Networks -> networks.size
    }
    val shownCount = when (section) {
        ContainerSection.Containers -> filteredContainers.size
        ContainerSection.Compose -> filteredProjects.size
        ContainerSection.Volumes -> filteredVolumes.size
        ContainerSection.Networks -> filteredNetworks.size
    }
    val countLabel = if (query.isNotEmpty() && shownCount != totalCount) {
        "$shownCount/$totalCount"
    } else {
        shownCount.toString()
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
                    SmallTag(countLabel, AccentBlue)
                }
                when (section) {
                    ContainerSection.Containers -> Button(onClick = { showCreate = true }, enabled = api != null) {
                        Text("New")
                    }
                    ContainerSection.Compose -> Button(
                        onClick = { editorState = ComposeEditorState("", "", editing = false) },
                        enabled = api != null,
                    ) { Text("New") }
                    ContainerSection.Volumes -> {
                        Button(onClick = { showCreateVolume = true }, enabled = api != null) {
                            Text("New")
                        }
                        CompactAction(
                            text = "Prune",
                            enabled = api != null && busyVolume == null && volumes.any { !it.inUse },
                            onClick = { confirmPruneVolumes = true },
                        )
                    }
                    ContainerSection.Networks -> Button(
                        onClick = { showCreateNetwork = true },
                        enabled = api != null,
                    ) { Text("New") }
                }
            }
        }
        (loadError ?: error)?.let { NoticeBanner(it, ErrRed) }
        if (api == null) {
            EngineRequiredCard(
                status = status,
                onStart = { EngineService.start(context) },
            )
            return@Column
        }

        PrimaryTabRow(
            selectedTabIndex = section.ordinal,
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.primary,
            divider = {},
            modifier = Modifier.fillMaxWidth(),
        ) {
            ContainerSection.values().forEach { item ->
                val selected = item == section
                Tab(
                    selected = selected,
                    onClick = {
                        section = item
                        filterQuery = ""
                    },
                    text = {
                        Text(
                            text = item.label,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    },
                    selectedContentColor = MaterialTheme.colorScheme.primary,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        OutlinedTextField(
            value = filterQuery,
            onValueChange = { filterQuery = it },
            singleLine = true,
            placeholder = {
                Text(
                    text = when (section) {
                        ContainerSection.Containers -> "Filter containers"
                        ContainerSection.Compose -> "Filter projects"
                        ContainerSection.Volumes -> "Filter volumes"
                        ContainerSection.Networks -> "Filter networks"
                    },
                    fontSize = 13.sp,
                )
            },
            textStyle = MaterialTheme.typography.bodyMedium,
            shape = MaterialTheme.shapes.medium,
            trailingIcon = if (filterQuery.isNotEmpty()) {
                {
                    TextButton(
                        onClick = { filterQuery = "" },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) { Text("Clear", fontSize = 11.sp) }
                }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )

        when (section) {
            ContainerSection.Containers -> {
                if (filteredContainers.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            title = if (query.isNotEmpty()) "No matching containers" else "No containers",
                            subtitle = if (query.isNotEmpty()) {
                                "Try a different filter."
                            } else {
                                "Tap New to create one from an image."
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(filteredContainers, key = { it.id }) { c ->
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
                                    val meta = buildList {
                                        add("ID ${c.shortId}")
                                        if (c.composeProject.isNotBlank()) {
                                            add(
                                                "compose ${c.composeProject}" +
                                                    if (c.composeService.isNotBlank()) "/${c.composeService}" else ""
                                            )
                                        }
                                        if (c.agent.isNotBlank()) add(c.agent)
                                    }.joinToString(" · ")
                                    Text(
                                        text = meta,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (c.ports.isNotEmpty()) {
                                        Text(
                                            text = c.ports.joinToString(" · "),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (busyId == c.id) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (!c.isRunning && !c.isPaused) {
                                            CompactAction(
                                                text = "Start",
                                                color = OkGreen,
                                                enabled = busyId == null,
                                                onClick = {
                                                    runContainerAction(c) { it.startContainer(c.id) }
                                                },
                                            )
                                        }
                                        if (c.isRunning) {
                                            CompactAction(
                                                text = "Stop",
                                                color = WarnAmber,
                                                enabled = busyId == null,
                                                onClick = {
                                                    runContainerAction(c) { it.stopContainer(c.id, 8) }
                                                },
                                            )
                                            CompactAction(
                                                text = "Pause",
                                                color = WarnAmber,
                                                enabled = busyId == null,
                                                onClick = {
                                                    runContainerAction(c) { it.pauseContainer(c.id) }
                                                },
                                            )
                                        }
                                        if (c.isPaused) {
                                            CompactAction(
                                                text = "Unpause",
                                                color = OkGreen,
                                                enabled = busyId == null,
                                                onClick = {
                                                    runContainerAction(c) { it.unpauseContainer(c.id) }
                                                },
                                            )
                                        }
                                        if (!c.isPaused) {
                                            CompactAction(
                                                text = "Restart",
                                                enabled = busyId == null,
                                                onClick = {
                                                    runContainerAction(c) { it.restartContainer(c.id, 8) }
                                                },
                                            )
                                        }
                                        CompactAction(
                                            text = "Logs",
                                            enabled = busyId == null,
                                            onClick = { openLogs(c) },
                                        )
                                        CompactAction(
                                            text = "Details",
                                            enabled = busyId == null,
                                            onClick = { detailFor = c },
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

            ContainerSection.Compose -> {
                if (filteredProjects.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            title = if (query.isNotEmpty()) "No matching projects" else "No Compose projects",
                            subtitle = if (query.isNotEmpty()) {
                                "Try a different filter."
                            } else {
                                "Tap New to write a compose.yaml and start it."
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(filteredProjects, key = { it.name }) { project ->
                            val tagColor = composeStatusColor(project.status)
                            val statusLabel = composeStatusLabel(project.status)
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
                                                text = project.name,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 15.sp,
                                                lineHeight = 20.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = when {
                                                    project.configFile.isBlank() -> "Config file unknown"
                                                    project.managed -> "Managed · ${project.fileName}"
                                                    else -> project.fileName
                                                },
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        SmallTag(statusLabel, tagColor)
                                    }
                                    val services = if (project.services.isEmpty()) {
                                        "No services"
                                    } else {
                                        project.services.joinToString(", ")
                                    }
                                    Text(
                                        text = "${project.running}/${project.total} running · $services",
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (busyProject == project.name) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (!project.isRunning) {
                                            CompactAction(
                                                text = "Start",
                                                color = OkGreen,
                                                enabled = busyProject == null && project.configFile.isNotBlank(),
                                                onClick = {
                                                    runComposeAction(project, "Project ${project.name} started.") {
                                                        it.composeUp(project.name)
                                                    }
                                                },
                                            )
                                        }
                                        if (project.configFile.isNotBlank()) {
                                            CompactAction(
                                                text = "Update",
                                                color = AccentBlue,
                                                enabled = busyProject == null,
                                                onClick = {
                                                    runComposeAction(project, "Project ${project.name} updated.") {
                                                        it.composeUp(project.name, pull = true)
                                                    }
                                                },
                                            )
                                        }
                                        if (project.hasContainers) {
                                            CompactAction(
                                                text = "Restart",
                                                enabled = busyProject == null && project.configFile.isNotBlank(),
                                                onClick = {
                                                    runComposeAction(project, "Project ${project.name} restarted.") {
                                                        it.composeRestart(project.name)
                                                    }
                                                },
                                            )
                                            CompactAction(
                                                text = "Down",
                                                color = WarnAmber,
                                                enabled = busyProject == null,
                                                onClick = { pendingComposeDown = project },
                                            )
                                        }
                                        CompactAction(
                                            text = "Manage",
                                            color = AccentBlue,
                                            enabled = busyProject == null,
                                            onClick = { detailProjectName = project.name },
                                        )
                                        if (project.managed) {
                                            CompactAction(
                                                text = "Edit",
                                                enabled = busyProject == null,
                                                onClick = {
                                                    scope.launch {
                                                        busyProject = project.name
                                                        error = null
                                                        try {
                                                            val detail = withContext(Dispatchers.IO) {
                                                                api.getComposeProject(project.name)
                                                            }
                                                            editorState = ComposeEditorState(
                                                                name = project.name,
                                                                content = detail.content,
                                                                editing = true,
                                                            )
                                                        } catch (e: CancellationException) {
                                                            throw e
                                                        } catch (e: Exception) {
                                                            error = e.message ?: e.toString()
                                                        } finally {
                                                            busyProject = null
                                                        }
                                                    }
                                                },
                                            )
                                            CompactAction(
                                                text = "Delete",
                                                color = ErrRed,
                                                enabled = busyProject == null,
                                                onClick = { pendingComposeDelete = project },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ContainerSection.Volumes -> {
                if (filteredVolumes.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            title = if (query.isNotEmpty()) "No matching volumes" else "No volumes",
                            subtitle = if (query.isNotEmpty()) {
                                "Try a different filter."
                            } else {
                                "Tap New to create one, or start a container with a named volume."
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(filteredVolumes, key = { it.name }) { volume ->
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
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = volume.name,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 15.sp,
                                            lineHeight = 20.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        SmallTag(
                                            text = if (volume.inUse) "in use" else "unused",
                                            color = if (volume.inUse) WarnAmber else DimText,
                                        )
                                    }
                                    val detail = buildList {
                                        add(volume.driver)
                                        if (volume.project.isNotBlank()) add("compose ${volume.project}")
                                        val created = formatTimestamp(volume.createdAt)
                                        if (created.isNotBlank()) add(created)
                                    }.joinToString(" · ")
                                    Text(
                                        text = detail,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (volume.usedBy.isNotEmpty()) {
                                        Text(
                                            text = "Used by ${volume.usedBy.joinToString(", ")}",
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (volume.mountpoint.isNotBlank()) {
                                        Text(
                                            text = volume.mountpoint,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            lineHeight = 14.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (busyVolume == volume.name) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        CompactAction(
                                            text = "Open in Files",
                                            color = AccentBlue,
                                            enabled = busyVolume == null,
                                            onClick = {
                                                openDockerFiles(
                                                    context = context,
                                                    rootId = "volumes",
                                                    documentPath = "/volumes/${volume.name}",
                                                )
                                            },
                                        )
                                        CompactAction(
                                            text = "Remove",
                                            color = ErrRed,
                                            enabled = busyVolume == null,
                                            onClick = { pendingVolumeRemove = volume },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ContainerSection.Networks -> {
                if (filteredNetworks.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            title = if (query.isNotEmpty()) "No matching networks" else "No networks",
                            subtitle = if (query.isNotEmpty()) {
                                "Try a different filter."
                            } else {
                                "Tap New to create a bridge, macvlan or ipvlan network."
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(filteredNetworks, key = { it.id.ifBlank { it.name } }) { network ->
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
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = network.name,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 15.sp,
                                            lineHeight = 20.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        SmallTag(network.driver, AccentBlue)
                                        if (network.builtin) SmallTag("built-in", DimText)
                                    }
                                    val meta = buildList {
                                        add("ID ${network.shortId}")
                                        if (network.scope.isNotBlank()) add(network.scope)
                                        if (network.project.isNotBlank()) add("compose ${network.project}")
                                        if (network.internal) add("internal")
                                        if (network.attachable) add("attachable")
                                        val created = formatTimestamp(network.createdAt)
                                        if (created.isNotBlank()) add(created)
                                    }.joinToString(" · ")
                                    Text(
                                        text = meta,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    network.ipam.forEach { cfg ->
                                        val text = listOfNotNull(
                                            cfg.subnet.takeIf { it.isNotBlank() },
                                            cfg.gateway.takeIf { it.isNotBlank() }?.let { "gateway $it" },
                                        ).joinToString(" · ")
                                        if (text.isNotBlank()) {
                                            Text(
                                                text = text,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                                lineHeight = 15.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    if (network.endpoints.isNotEmpty()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            network.endpoints.forEach { ep ->
                                                val address = ep.ipv4.ifBlank { ep.ipv6 }
                                                Text(
                                                    text = ep.name +
                                                        if (address.isNotBlank()) " · $address" else "",
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    lineHeight = 15.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                    if (busyNetwork == network.name) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    if (!network.builtin) {
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            CompactAction(
                                                text = "Remove",
                                                color = ErrRed,
                                                enabled = busyNetwork == null && network.usedBy.isEmpty(),
                                                onClick = { pendingNetworkRemove = network },
                                            )
                                        }
                                    }
                                }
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
            networks = networks,
            onDismiss = { showCreate = false },
            onCreated = {
                showCreate = false
                refresh()
            },
        )
    }

    if (showCreateVolume && api != null) {
        CreateVolumeDialog(
            api = api,
            onDismiss = { showCreateVolume = false },
            onCreated = {
                showCreateVolume = false
                refresh()
            },
        )
    }

    if (showCreateNetwork && api != null) {
        CreateNetworkDialog(
            api = api,
            onDismiss = { showCreateNetwork = false },
            onCreated = {
                showCreateNetwork = false
                refresh()
            },
        )
    }

    editorState?.let { state ->
        if (api != null) {
            ComposeEditorDialog(
                api = api,
                state = state,
                onDismiss = { editorState = null },
                onDone = { name, output ->
                    editorState = null
                    if (output != null) {
                        outputDialog = OutputDialogData(
                            title = "Compose · $name",
                            text = output.ifBlank { "Project $name started." },
                        )
                    }
                    refresh()
                },
            )
        }
    }

    detailFor?.let { target ->
        ContainerDetailDialog(
            target = target,
            api = api,
            onDismiss = { detailFor = null },
            onLogs = {
                detailFor = null
                openLogs(target)
            },
            onShell = {
                detailFor = null
                openShell(target)
            },
            onFiles = {
                detailFor = null
                openDockerFiles(
                    context = context,
                    rootId = "containers",
                    documentPath = "/containers/${target.name}",
                )
            },
        )
    }

    val activeDetailProject = detailProjectName?.let { name ->
        projects.firstOrNull { it.name == name }
    }
    if (activeDetailProject != null && api != null) {
        ComposeProjectDetailDialog(
            project = activeDetailProject,
            containers = containers.filter { it.composeProject == activeDetailProject.name },
            api = api,
            onDismiss = { detailProjectName = null },
            onChanged = { refresh() },
            onOpenShell = { target ->
                detailProjectName = null
                openShell(target)
            },
            onOpenLogs = { target ->
                detailProjectName = null
                openLogs(target)
            },
            onOpenContainerDetail = { target ->
                detailProjectName = null
                detailFor = target
            },
            onOpenEditor = { content ->
                val name = activeDetailProject.name
                detailProjectName = null
                editorState = ComposeEditorState(
                    name = name,
                    content = content,
                    editing = true,
                )
            },
            onOutput = { title, text ->
                outputDialog = OutputDialogData(title, text)
            },
            onOpenFiles = { path ->
                openDockerFiles(
                    context = context,
                    rootId = "compose",
                    documentPath = path,
                )
            },
        )
    }

    pendingComposeDown?.let { project ->
        ConfirmActionDialog(
            title = "Take project down?",
            message = "Stops and removes containers and networks for '${project.name}'. Named volumes are kept.",
            confirmLabel = "Down",
            onDismiss = { pendingComposeDown = null },
            onConfirm = {
                pendingComposeDown = null
                runComposeAction(project, "Project ${project.name} stopped.") {
                    it.composeDown(project.name, removeVolumes = false)
                }
            },
        )
    }

    pendingComposeDelete?.let { project ->
        ConfirmActionDialog(
            title = "Delete compose file?",
            message = "Removes the saved compose file for '${project.name}'. Running containers are not changed.",
            confirmLabel = "Delete",
            onDismiss = { pendingComposeDelete = null },
            onConfirm = {
                pendingComposeDelete = null
                if (api == null) {
                    error = "Engine is stopped"
                } else {
                    scope.launch {
                        busyProject = project.name
                        error = null
                        try {
                            withContext(Dispatchers.IO) { api.deleteComposeProject(project.name) }
                            refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busyProject = null
                        }
                    }
                }
            },
        )
    }

    pendingVolumeRemove?.let { volume ->
        ConfirmActionDialog(
            title = "Remove volume?",
            message = if (volume.inUse) {
                "Volume '${volume.name}' is used by a container. Removing it permanently deletes its data and may fail while in use."
            } else {
                "Permanently deletes volume '${volume.name}' and its data."
            },
            confirmLabel = "Remove",
            onDismiss = { pendingVolumeRemove = null },
            onConfirm = {
                pendingVolumeRemove = null
                if (api == null) {
                    error = "Engine is stopped"
                } else {
                    scope.launch {
                        busyVolume = volume.name
                        error = null
                        try {
                            withContext(Dispatchers.IO) { api.removeVolume(volume.name, force = false) }
                            refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busyVolume = null
                        }
                    }
                }
            },
        )
    }

    pendingNetworkRemove?.let { network ->
        ConfirmActionDialog(
            title = "Remove network?",
            message = "Removes network '${network.name}'. Containers connected to it must be disconnected or removed first.",
            confirmLabel = "Remove",
            onDismiss = { pendingNetworkRemove = null },
            onConfirm = {
                pendingNetworkRemove = null
                if (api == null) {
                    error = "Engine is stopped"
                } else {
                    scope.launch {
                        busyNetwork = network.name
                        error = null
                        try {
                            withContext(Dispatchers.IO) { api.removeNetwork(network.name) }
                            refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busyNetwork = null
                        }
                    }
                }
            },
        )
    }

    if (confirmPruneVolumes) {
        ConfirmActionDialog(
            title = "Prune unused volumes?",
            message = "Permanently deletes every volume not used by a container.",
            confirmLabel = "Prune",
            onDismiss = { confirmPruneVolumes = false },
            onConfirm = {
                confirmPruneVolumes = false
                if (api == null) {
                    error = "Engine is stopped"
                } else {
                    scope.launch {
                        busyVolume = "*"
                        error = null
                        try {
                            val result = withContext(Dispatchers.IO) { api.pruneVolumes() }
                            val text = if (result.deleted.isEmpty()) {
                                "No unused volumes."
                            } else {
                                "Deleted ${formatCount(result.deleted.size, "volume")} · reclaimed ${formatBytes(result.reclaimedBytes)}\n\n" +
                                    result.deleted.joinToString("\n")
                            }
                            outputDialog = OutputDialogData("Volumes pruned", text)
                            refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busyVolume = null
                        }
                    }
                }
            },
        )
    }

    outputDialog?.let { data ->
        AlertDialog(
            onDismissRequest = { outputDialog = null },
            title = { Text(data.title, style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactAction(
                            text = "Copy",
                            onClick = { copyTextToClipboard(context, data.title, data.text) },
                        )
                        CompactAction(
                            text = "Share",
                            onClick = { shareText(context, data.title, data.text) },
                        )
                    }
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                text = data.text,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { outputDialog = null }) { Text("Close") }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateContainerDialog(
    api: EngineApi,
    networks: List<NetworkInfo>,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var binds by remember { mutableStateOf("") }
    var ports by remember { mutableStateOf("") }
    var env by remember { mutableStateOf("") }
    var workdir by remember { mutableStateOf("") }
    var networkMode by remember { mutableStateOf("") }
    var restartPolicy by remember { mutableStateOf("") }
    var restartRetries by remember { mutableStateOf("") }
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
                    value = ports,
                    onValueChange = { ports = it },
                    label = { Text("Ports (host:guest[/proto])") },
                    placeholder = { Text("8080:80\n127.0.0.1:5353:53/udp") },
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
                Text(
                    text = "Network",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    FilterChip(
                        selected = networkMode.isEmpty(),
                        onClick = { networkMode = "" },
                        label = { Text("default", fontSize = 12.sp) },
                    )
                    networks.filter { it.name != "bridge" }.forEach { net ->
                        FilterChip(
                            selected = networkMode == net.name,
                            onClick = { networkMode = net.name },
                            label = { Text(net.name, fontSize = 12.sp) },
                        )
                    }
                }
                Text(
                    text = "Restart policy",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    listOf("" to "no", "on-failure" to "on-failure", "always" to "always", "unless-stopped" to "unless-stopped").forEach { (value, label) ->
                        FilterChip(
                            selected = restartPolicy == value,
                            onClick = { restartPolicy = value },
                            label = { Text(label, fontSize = 12.sp) },
                        )
                    }
                }
                if (restartPolicy == "on-failure") {
                    OutlinedTextField(
                        value = restartRetries,
                        onValueChange = { restartRetries = it.filter(Char::isDigit).take(4) },
                        label = { Text("Max retries (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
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
                            if (networkMode.isNotBlank()) req.put("networkMode", networkMode)
                            if (restartPolicy.isNotBlank()) {
                                val policy = if (restartPolicy == "on-failure" && restartRetries.isNotBlank()) {
                                    "on-failure:${restartRetries.trim()}"
                                } else {
                                    restartPolicy
                                }
                                req.put("restartPolicy", policy)
                            }
                            val bindList = binds.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            if (bindList.isNotEmpty()) req.put("binds", JSONArray(bindList))
                            val portList = ports.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            if (portList.isNotEmpty()) req.put("ports", JSONArray(portList))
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

@Composable
private fun CreateVolumeDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var driver by remember { mutableStateOf("local") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val trimmedName = name.trim()
    val nameValid = volumeNameRegex.matches(trimmedName)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("New volume", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    placeholder = { Text("myvol") },
                    singleLine = true,
                    isError = name.isNotEmpty() && !nameValid,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (name.isNotEmpty() && !nameValid) {
                    Text(
                        text = "Start with a letter or digit; use letters, digits, '.', '-' or '_'.",
                        fontSize = 11.sp,
                        color = ErrRed,
                    )
                }
                OutlinedTextField(
                    value = driver,
                    onValueChange = { driver = it },
                    label = { Text("Driver") },
                    placeholder = { Text("local") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && nameValid,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            withContext(Dispatchers.IO) {
                                api.createVolume(trimmedName, driver.trim().ifBlank { "local" })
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateNetworkDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var driver by remember { mutableStateOf("bridge") }
    var subnet by remember { mutableStateOf("") }
    var gateway by remember { mutableStateOf("") }
    var internal by remember { mutableStateOf(false) }
    var attachable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val trimmedName = name.trim()
    val trimmedSubnet = subnet.trim()
    val trimmedGateway = gateway.trim()
    val nameValid = networkNameRegex.matches(trimmedName)
    val gatewayNeedsSubnet = trimmedGateway.isNotEmpty() && trimmedSubnet.isEmpty()

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("New network", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    placeholder = { Text("app-net") },
                    singleLine = true,
                    isError = name.isNotEmpty() && !nameValid,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (name.isNotEmpty() && !nameValid) {
                    Text(
                        text = "Start with a letter or digit; use letters, digits, '.', '-' or '_'.",
                        fontSize = 11.sp,
                        color = ErrRed,
                    )
                }
                Text(
                    text = "Driver",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    listOf("bridge", "macvlan", "ipvlan").forEach { item ->
                        FilterChip(
                            selected = driver == item,
                            onClick = { driver = item },
                            label = { Text(item, fontSize = 12.sp) },
                        )
                    }
                }
                OutlinedTextField(
                    value = subnet,
                    onValueChange = { subnet = it },
                    label = { Text("Subnet (optional)") },
                    placeholder = { Text("172.20.0.0/16") },
                    supportingText = { Text("IPv4 inside 172.16.0.0/12", fontSize = 10.sp) },
                    singleLine = true,
                    isError = gatewayNeedsSubnet,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = gateway,
                    onValueChange = { gateway = it },
                    label = { Text("Gateway (optional)") },
                    placeholder = { Text("172.20.0.1") },
                    singleLine = true,
                    isError = gatewayNeedsSubnet,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (gatewayNeedsSubnet) {
                    Text(
                        text = "Set a subnet to use a custom gateway.",
                        fontSize = 11.sp,
                        color = ErrRed,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = internal, onCheckedChange = { internal = it })
                    Text("Internal (no outbound access)", fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = attachable, onCheckedChange = { attachable = it })
                    Text("Attachable", fontSize = 13.sp)
                }
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && nameValid && !gatewayNeedsSubnet,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            withContext(Dispatchers.IO) {
                                api.createNetwork(
                                    name = trimmedName,
                                    driver = driver,
                                    internal = internal,
                                    attachable = attachable,
                                    subnet = trimmedSubnet,
                                    gateway = trimmedGateway,
                                )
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
