package com.github.yeicor.dockerdroid

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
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

enum class ResourceSection(val label: String, val filterHint: String, val iconRes: Int) {
    Images("Images", "Filter images", R.drawable.ic_tab_images),
    Containers("Containers", "Filter containers", R.drawable.ic_tab_containers),
    Compose("Compose", "Filter compose projects", R.drawable.ic_resource_compose),
    Volumes("Volumes", "Filter volumes", R.drawable.ic_resource_volumes),
    Networks("Networks", "Filter networks", R.drawable.ic_resource_networks),
}

private fun ResourceSection.accentColor(): Color = AccentBlue

private data class OutputDialogData(
    val title: String,
    val text: String,
)

private enum class ContainerStateFilter(val label: String) {
    All("All"),
    Running("Running"),
    Paused("Paused"),
    Exited("Exited"),
}

private data class LoadedResources(
    val containers: List<ContainerInfo>,
    val projects: List<ComposeProject>,
    val volumes: List<VolumeInfo>,
    val networks: List<NetworkInfo>,
    val images: List<ImageInfo>,
)

private val volumeNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")
private val networkNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")

@Composable
fun ResourcesScreen(
    status: EngineStatus,
    onOpenTerminal: () -> Unit,
) {
    val context = LocalContext.current
    val running = status as? EngineStatus.Running
    val api = running?.let { EngineApi(it.handshake) }
    val scope = rememberCoroutineScope()

    val assistantRevision by AssistantState.revision.collectAsState()
    val assistantReady = remember(assistantRevision) { assistantConfigured(context) }
    var assistantBusy by remember { mutableStateOf(false) }

    var section by rememberSaveable { mutableStateOf(ResourceSection.Containers) }
    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var projects by remember { mutableStateOf<List<ComposeProject>>(emptyList()) }
    var volumes by remember { mutableStateOf<List<VolumeInfo>>(emptyList()) }
    var networks by remember { mutableStateOf<List<NetworkInfo>>(emptyList()) }
    var images by remember { mutableStateOf<List<ImageInfo>>(emptyList()) }
    var pullRef by remember { mutableStateOf("") }
    var pulling by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var showBuild by remember { mutableStateOf(false) }
    var showPrune by remember { mutableStateOf(false) }
    var showImagePull by remember { mutableStateOf(false) }
    var pendingImageImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingImageImportName by remember { mutableStateOf("rootfs.tar") }
    var imageTransferBusy by remember { mutableStateOf(false) }
    var pendingImageSave by remember { mutableStateOf<ImageInfo?>(null) }
    var imageDetailsFor by remember { mutableStateOf<ImageInfo?>(null) }
    var tagForImage by remember { mutableStateOf<ImageInfo?>(null) }
    var pushImageFor by remember { mutableStateOf<ImageInfo?>(null) }
    var pendingImageRemove by remember { mutableStateOf<ImageInfo?>(null) }
    var imageRemoveBusy by remember { mutableStateOf(false) }
    var imageRemoveError by remember { mutableStateOf<String?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var createSeed by remember { mutableStateOf("") }
    var createFrom by remember { mutableStateOf<ContainerInfo?>(null) }
    var portChooserFor by remember { mutableStateOf<ContainerInfo?>(null) }
    var detailInspect by remember { mutableStateOf<ContainerInfo?>(null) }
    var showCreateVolume by remember { mutableStateOf(false) }
    var showCreateNetwork by remember { mutableStateOf(false) }
    var connectionsFor by remember { mutableStateOf<NetworkInfo?>(null) }
    var filterQuery by rememberSaveable { mutableStateOf("") }
    var containerFilter by rememberSaveable { mutableStateOf(ContainerStateFilter.All) }
    var error by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var busyProject by remember { mutableStateOf<String?>(null) }
    var busyVolume by remember { mutableStateOf<String?>(null) }
    var busyNetwork by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var pendingRemove by remember { mutableStateOf<ContainerInfo?>(null) }
    var pendingImageForce by remember { mutableStateOf(false) }
    var pendingKill by remember { mutableStateOf<ContainerInfo?>(null) }
    var editorState by remember { mutableStateOf<ComposeEditorState?>(null) }
    var pendingComposeDown by remember { mutableStateOf<ComposeProject?>(null) }
    var composeDownRemoveVolumes by remember { mutableStateOf(false) }
    var composeDownRemoveImages by remember { mutableStateOf("") }
    var pendingComposeBuild by remember { mutableStateOf<ComposeProject?>(null) }
    var pendingComposeScale by remember { mutableStateOf<ComposeProject?>(null) }
    var pendingComposeKill by remember { mutableStateOf<ComposeProject?>(null) }
    var composeBuildNoCache by remember { mutableStateOf(false) }
    var composeBuildPull by remember { mutableStateOf(false) }
    var pendingComposeDelete by remember { mutableStateOf<ComposeProject?>(null) }
    var pendingVolumeRemove by remember { mutableStateOf<VolumeInfo?>(null) }
    var pendingVolumeForce by remember { mutableStateOf(false) }
    var pendingNetworkRemove by remember { mutableStateOf<NetworkInfo?>(null) }
    var confirmPruneVolumes by remember { mutableStateOf(false) }
    var confirmPruneNetworks by remember { mutableStateOf(false) }
    var confirmPruneContainers by remember { mutableStateOf(false) }
    var outputDialog by remember { mutableStateOf<OutputDialogData?>(null) }
    var detailFor by remember { mutableStateOf<ContainerInfo?>(null) }
    var detailVolume by remember { mutableStateOf<VolumeInfo?>(null) }
    var detailNetwork by remember { mutableStateOf<NetworkInfo?>(null) }
    var volumeBackupFor by remember { mutableStateOf<VolumeInfo?>(null) }
    var volumeRestoreFor by remember { mutableStateOf<VolumeInfo?>(null) }
    var detailProjectName by remember { mutableStateOf<String?>(null) }
    var shellFor by remember { mutableStateOf<ContainerInfo?>(null) }

    val sectionRequest by AppNavigation.resourceSectionRequest.collectAsState()
    LaunchedEffect(sectionRequest) {
        val requested = sectionRequest ?: return@LaunchedEffect
        section = requested
        filterQuery = ""
        containerFilter = ContainerStateFilter.All
        message = null
        error = null
        AppNavigation.consumeResourceSection()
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
            images = emptyList()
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
                        images = api.listImages().sortedByDescending { it.created },
                    )
                }
                containers = loaded.containers
                projects = loaded.projects
                volumes = loaded.volumes
                networks = loaded.networks
                images = loaded.images
                loadError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadError = e.message ?: e.toString()
            }
            delay(3000)
        }
    }

    LaunchedEffect(detailFor?.id, refreshTick, api) {
        val active = api ?: return@LaunchedEffect
        val ref = detailFor?.id ?: return@LaunchedEffect
        try {
            val inspected = withContext(Dispatchers.IO) { active.inspectContainer(ref) }
            if (detailFor?.id == ref) detailInspect = inspected
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the list summary visible if inspect fails transiently.
        }
    }

    fun refresh() {
        refreshTick++
    }

    fun pullImageRef(rawRef: String) {
        val ref = rawRef.trim()
        if (ref.isEmpty()) {
            message = null
            error = "Enter an image reference"
            return
        }
        val active = api
        if (active == null) {
            message = null
            error = "Start the engine first"
            return
        }
        scope.launch {
            pulling = true
            error = null
            message = "Pulling $ref…"
            try {
                val img = withContext(Dispatchers.IO) { active.pullImage(ref) }
                error = null
                message = "Pulled ${img.repoTags.firstOrNull() ?: img.shortId}"
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                message = null
            } finally {
                pulling = false
            }
        }
    }

    fun doPull() = pullImageRef(pullRef)

    fun launchResourceAssistant(resource: AssistantResource) {
        if (assistantBusy) return
        val active = api
        if (active == null) {
            message = null
            error = "Start the engine first"
            return
        }
        scope.launch {
            assistantBusy = true
            error = null
            message = "Opening assistant…"
            try {
                openResourceAssistant(active, context, resource)
                message = null
                onOpenTerminal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                message = null
            } finally {
                assistantBusy = false
            }
        }
    }

    val loadImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val active = api
        if (active == null) {
            message = null
            error = "Start the engine first"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            imageTransferBusy = true
            error = null
            message = "Loading image archive…"
            try {
                val result = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open the selected archive")
                    input.use { active.loadImage(it) }
                }
                val loaded = result.loaded.joinToString(", ")
                error = null
                message = if (loaded.isNotBlank()) "Loaded $loaded" else "Image archive loaded"
                if (result.output.isNotBlank()) {
                    outputDialog = OutputDialogData("Image load", result.output)
                }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                message = null
            } finally {
                imageTransferBusy = false
            }
        }
    }

    val importImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        pendingImageImportUri = uri
        pendingImageImportName = displayNameForUri(context, uri) ?: "rootfs.tar"
    }

    val saveImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-tar")
    ) { uri ->
        val img = pendingImageSave
        pendingImageSave = null
        if (uri == null || img == null) return@rememberLauncherForActivityResult
        val active = api
        if (active == null) {
            message = null
            error = "Start the engine first"
            return@rememberLauncherForActivityResult
        }
        val ref = img.repoTags.firstOrNull() ?: img.id
        scope.launch {
            imageTransferBusy = true
            error = null
            message = "Saving $ref…"
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open the destination file")
                    output.use { active.saveImage(ref, it) }
                }
                val destination = displayNameForUri(context, uri) ?: "selected file"
                error = null
                message = "Saved $ref to $destination"
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                message = null
            } finally {
                imageTransferBusy = false
            }
        }
    }

    fun openLogs(c: ContainerInfo) {
        if (api == null) return
        TerminalController.openLogs(
            TerminalLogSource(
                kind = TerminalLogKind.CONTAINER,
                ref = c.id,
                title = c.name,
                running = c.isRunning || c.isPaused,
            )
        )
        onOpenTerminal()
    }

    fun openComposeLogs(project: ComposeProject) {
        if (api == null) return
        TerminalController.openLogs(
            TerminalLogSource(
                kind = TerminalLogKind.COMPOSE,
                ref = project.name,
                title = project.name,
                running = project.isRunning || project.isPaused,
            )
        )
        onOpenTerminal()
    }

    fun openShell(c: ContainerInfo) {
        if (api == null) return
        shellFor = c
    }

    fun runContainerAction(
        c: ContainerInfo,
        successMessage: String,
        block: suspend (EngineApi) -> Unit,
    ) {
        if (api == null) return
        scope.launch {
            busyId = c.id
            error = null
            message = null
            try {
                withContext(Dispatchers.IO) { block(api) }
                message = successMessage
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
            message = null
            try {
                val output = withContext(Dispatchers.IO) { block(api) }
                error = null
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

    fun runBulkContainerAction(
        doneLabel: String,
        targets: List<ContainerInfo>,
        action: suspend (EngineApi, ContainerInfo) -> Unit,
    ) {
        if (api == null || targets.isEmpty()) return
        scope.launch {
            busyId = "*"
            error = null
            message = null
            try {
                withContext(Dispatchers.IO) {
                    targets.forEach { action(api, it) }
                }
                message = "$doneLabel ${formatCount(targets.size, "container")}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busyId = null
                refresh()
            }
        }
    }

    fun runBulkComposeAction(
        doneLabel: String,
        targets: List<ComposeProject>,
        action: suspend (EngineApi, ComposeProject) -> Unit,
    ) {
        if (api == null || targets.isEmpty()) return
        scope.launch {
            busyProject = "*"
            error = null
            message = null
            try {
                withContext(Dispatchers.IO) {
                    targets.forEach { action(api, it) }
                }
                message = "$doneLabel ${formatCount(targets.size, "project")}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busyProject = null
                refresh()
            }
        }
    }

    val query = filterQuery.trim().lowercase()
    val queryMatchedContainers = remember(containers, query) {
        if (query.isEmpty()) {
            containers
        } else {
            containers.filter { c ->
                c.id.lowercase().contains(query) ||
                    c.imageId.lowercase().contains(query) ||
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
    val containerCounts = remember(queryMatchedContainers) {
        mapOf(
            ContainerStateFilter.All to queryMatchedContainers.size,
            ContainerStateFilter.Running to queryMatchedContainers.count { it.isRunning },
            ContainerStateFilter.Paused to queryMatchedContainers.count { it.isPaused },
            ContainerStateFilter.Exited to queryMatchedContainers.count { !it.isRunning && !it.isPaused },
        )
    }
    val filteredContainers = remember(queryMatchedContainers, containerFilter) {
        when (containerFilter) {
            ContainerStateFilter.All -> queryMatchedContainers
            ContainerStateFilter.Running -> queryMatchedContainers.filter { it.isRunning }
            ContainerStateFilter.Paused -> queryMatchedContainers.filter { it.isPaused }
            ContainerStateFilter.Exited -> queryMatchedContainers.filter { !it.isRunning && !it.isPaused }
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
                    v.scope.lowercase().contains(query) ||
                    v.project.lowercase().contains(query) ||
                    v.mountpoint.lowercase().contains(query) ||
                    v.usedBy.any { it.lowercase().contains(query) } ||
                    v.labels.any { (k, value) ->
                        k.lowercase().contains(query) || value.lowercase().contains(query)
                    } ||
                    v.options.any { (k, value) ->
                        k.lowercase().contains(query) || value.lowercase().contains(query)
                    }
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
                        it.subnet.lowercase().contains(query) ||
                            it.gateway.lowercase().contains(query) ||
                            it.ipRange.lowercase().contains(query)
                    } ||
                    n.labels.any { (k, value) ->
                        k.lowercase().contains(query) || value.lowercase().contains(query)
                    } ||
                    n.options.any { (k, value) ->
                        k.lowercase().contains(query) || value.lowercase().contains(query)
                    } ||
                    n.usedBy.any { it.lowercase().contains(query) } ||
                    n.endpoints.any {
                        it.name.lowercase().contains(query) ||
                            it.ipv4.lowercase().contains(query) ||
                            it.ipv6.lowercase().contains(query) ||
                            it.aliases.any { alias -> alias.lowercase().contains(query) }
                    }
            }
        }
    }
    val filteredImages = remember(images, query) {
        if (query.isEmpty()) {
            images
        } else {
            images.filter { img ->
                img.repoTags.any { it.lowercase().contains(query) } ||
                    img.shortId.lowercase().contains(query) ||
                    img.id.lowercase().contains(query) ||
                    img.platform.lowercase().contains(query) ||
                    img.source.lowercase().contains(query)
            }
        }
    }
    val totalCount = when (section) {
        ResourceSection.Images -> images.size
        ResourceSection.Containers -> containers.size
        ResourceSection.Compose -> projects.size
        ResourceSection.Volumes -> volumes.size
        ResourceSection.Networks -> networks.size
    }
    val shownCount = when (section) {
        ResourceSection.Images -> filteredImages.size
        ResourceSection.Containers -> filteredContainers.size
        ResourceSection.Compose -> filteredProjects.size
        ResourceSection.Volumes -> filteredVolumes.size
        ResourceSection.Networks -> filteredNetworks.size
    }
    val narrowed = query.isNotEmpty() ||
        (section == ResourceSection.Containers && containerFilter != ContainerStateFilter.All)
    val countLabel = if (narrowed && shownCount != totalCount) {
        "$shownCount/$totalCount"
    } else {
        shownCount.toString()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ScreenHeader("Resources") {
            if (api != null) {
                SmallTag(countLabel, AccentBlue)
            }
        }
        if (api == null) {
            (loadError ?: error)?.let { NoticeBanner(it, ErrRed) }
            message?.let { NoticeBanner(it, OkGreen) }
            EngineRequiredCard(
                status = status,
                onStart = { EngineService.start(context) },
            )
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ResourceSection.values().forEach { item ->
                val selected = item == section
                val accent = item.accentColor()
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (selected) {
                                accent.copy(alpha = 0.20f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f)
                            }
                        )
                        .border(
                            width = 1.dp,
                            color = if (selected) accent.copy(alpha = 0.60f) else Color.Transparent,
                            shape = RoundedCornerShape(12.dp),
                        )
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = {
                                section = item
                                filterQuery = ""
                                containerFilter = ContainerStateFilter.All
                                message = null
                                error = null
                            },
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        painter = painterResource(item.iconRes),
                        contentDescription = null,
                        tint = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = item.label,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompactTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                placeholder = section.filterHint,
                modifier = Modifier.weight(1f),
                trailing = if (filterQuery.isNotEmpty()) {
                    {
                        TextButton(
                            onClick = { filterQuery = "" },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) { Text("Clear", fontSize = 11.sp) }
                    }
                } else {
                    null
                },
            )
            when (section) {
                ResourceSection.Images -> {
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_pull,
                        contentDescription = "Pull or load image",
                        color = AccentBlue,
                        onClick = {
                            pullRef = ""
                            error = null
                            message = null
                            showImagePull = true
                        },
                    )
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_build,
                        contentDescription = "Build image",
                        color = AccentBlue,
                        onClick = { showBuild = true },
                    )
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_prune,
                        contentDescription = "Prune images",
                        onClick = { showPrune = true },
                    )
                }
                ResourceSection.Containers -> {
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_add,
                        contentDescription = "New container",
                        color = AccentBlue,
                        onClick = {
                            createSeed = ""
                            createFrom = null
                            showCreate = true
                        },
                    )
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_prune,
                        contentDescription = "Prune containers",
                        enabled = busyId == null && containers.any { it.state != "running" },
                        onClick = { confirmPruneContainers = true },
                    )
                }
                ResourceSection.Compose -> {
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_add,
                        contentDescription = "New compose project",
                        color = AccentBlue,
                        onClick = { editorState = ComposeEditorState("", "", editing = false) },
                    )
                }
                ResourceSection.Volumes -> {
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_add,
                        contentDescription = "New volume",
                        color = AccentBlue,
                        onClick = { showCreateVolume = true },
                    )
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_prune,
                        contentDescription = "Prune volumes",
                        enabled = busyVolume == null && volumes.any { !it.inUse },
                        onClick = { confirmPruneVolumes = true },
                    )
                }
                ResourceSection.Networks -> {
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_add,
                        contentDescription = "New network",
                        color = AccentBlue,
                        onClick = { showCreateNetwork = true },
                    )
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_prune,
                        contentDescription = "Prune networks",
                        enabled = busyNetwork == null &&
                            networks.any { !it.builtin && it.usedBy.isEmpty() },
                        onClick = { confirmPruneNetworks = true },
                    )
                }
            }
        }

        (loadError ?: error)?.let { NoticeBanner(it, ErrRed) }
        message?.let { NoticeBanner(it, OkGreen) }

        if (section == ResourceSection.Containers && containers.isNotEmpty()) {
            OverflowRow(spacing = 6.dp) {
                ContainerStateFilter.values().forEach { stateFilter ->
                    FilterChip(
                        selected = containerFilter == stateFilter,
                        onClick = { containerFilter = stateFilter },
                        label = {
                            Text(
                                text = "${stateFilter.label} (${containerCounts[stateFilter] ?: 0})",
                                fontSize = 12.sp,
                            )
                        },
                    )
                }
            }
            val startable = filteredContainers.filter { !it.isRunning && !it.isPaused }
            val stoppable = filteredContainers.filter { it.isRunning }
            val restartable = filteredContainers.filter { it.isRunning }
            val pausable = filteredContainers.filter { it.isRunning }
            val unpausable = filteredContainers.filter { it.isPaused }
            val hasBulkAction = startable.isNotEmpty() || stoppable.isNotEmpty() ||
                restartable.isNotEmpty() || pausable.isNotEmpty() || unpausable.isNotEmpty()
            CompactMenuButton(
                label = "Bulk actions",
                enabled = busyId == null && hasBulkAction,
            ) { dismiss ->
                if (startable.isNotEmpty()) {
                    MenuActionItem(
                        text = "Start all (${startable.size})",
                        color = OkGreen,
                        onClick = {
                            dismiss()
                            runBulkContainerAction("Started", startable) { engine, c ->
                                engine.startContainer(c.id)
                            }
                        },
                    )
                }
                if (stoppable.isNotEmpty()) {
                    MenuActionItem(
                        text = "Stop all (${stoppable.size})",
                        color = WarnAmber,
                        onClick = {
                            dismiss()
                            runBulkContainerAction("Stopped", stoppable) { engine, c ->
                                engine.stopContainer(c.id, stopTimeoutFor(c))
                            }
                        },
                    )
                }
                if (restartable.isNotEmpty()) {
                    MenuActionItem(
                        text = "Restart all (${restartable.size})",
                        onClick = {
                            dismiss()
                            runBulkContainerAction("Restarted", restartable) { engine, c ->
                                engine.restartContainer(c.id, stopTimeoutFor(c))
                            }
                        },
                    )
                }
                if (pausable.isNotEmpty()) {
                    MenuActionItem(
                        text = "Pause all (${pausable.size})",
                        color = WarnAmber,
                        onClick = {
                            dismiss()
                            runBulkContainerAction("Paused", pausable) { engine, c ->
                                engine.pauseContainer(c.id)
                            }
                        },
                    )
                }
                if (unpausable.isNotEmpty()) {
                    MenuActionItem(
                        text = "Unpause all (${unpausable.size})",
                        color = OkGreen,
                        onClick = {
                            dismiss()
                            runBulkContainerAction("Unpaused", unpausable) { engine, c ->
                                engine.unpauseContainer(c.id)
                            }
                        },
                    )
                }
            }
            if (busyId == "*") {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        if (section == ResourceSection.Compose && projects.isNotEmpty()) {
            val startableProjects = filteredProjects.filter {
                !it.isRunning && !it.isPaused && (it.configFile.isNotBlank() || it.hasContainers)
            }
            val stoppableProjects = filteredProjects.filter { it.activeCount > 0 }
            val restartableProjects = filteredProjects.filter {
                it.hasContainers && it.configFile.isNotBlank()
            }
            val pausableProjects = filteredProjects.filter { it.running > 0 }
            val unpausableProjects = filteredProjects.filter { it.paused > 0 }
            val hasBulkAction = startableProjects.isNotEmpty() || stoppableProjects.isNotEmpty() ||
                restartableProjects.isNotEmpty() || pausableProjects.isNotEmpty() ||
                unpausableProjects.isNotEmpty()
            CompactMenuButton(
                label = "Bulk actions",
                enabled = busyProject == null && hasBulkAction,
            ) { dismiss ->
                if (startableProjects.isNotEmpty()) {
                    MenuActionItem(
                        text = "Start all (${startableProjects.size})",
                        color = OkGreen,
                        onClick = {
                            dismiss()
                            runBulkComposeAction("Started", startableProjects) { engine, project ->
                                if (project.hasContainers) {
                                    engine.composeStart(project.name)
                                } else {
                                    engine.composeUp(project.name)
                                }
                            }
                        },
                    )
                }
                if (stoppableProjects.isNotEmpty()) {
                    MenuActionItem(
                        text = "Stop all (${stoppableProjects.size})",
                        color = WarnAmber,
                        onClick = {
                            dismiss()
                            runBulkComposeAction("Stopped", stoppableProjects) { engine, project ->
                                engine.composeStop(project.name)
                            }
                        },
                    )
                }
                if (restartableProjects.isNotEmpty()) {
                    MenuActionItem(
                        text = "Restart all (${restartableProjects.size})",
                        onClick = {
                            dismiss()
                            runBulkComposeAction("Restarted", restartableProjects) { engine, project ->
                                engine.composeRestart(project.name)
                            }
                        },
                    )
                }
                if (pausableProjects.isNotEmpty()) {
                    MenuActionItem(
                        text = "Pause all (${pausableProjects.size})",
                        color = WarnAmber,
                        onClick = {
                            dismiss()
                            runBulkComposeAction("Paused", pausableProjects) { engine, project ->
                                engine.composePause(project.name)
                            }
                        },
                    )
                }
                if (unpausableProjects.isNotEmpty()) {
                    MenuActionItem(
                        text = "Unpause all (${unpausableProjects.size})",
                        color = OkGreen,
                        onClick = {
                            dismiss()
                            runBulkComposeAction("Unpaused", unpausableProjects) { engine, project ->
                                engine.composeUnpause(project.name)
                            }
                        },
                    )
                }
            }
            if (busyProject == "*") {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        when (section) {
            ResourceSection.Images -> {
                if (filteredImages.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            title = if (query.isNotEmpty()) "No matching images" else "No images",
                            subtitle = if (query.isNotEmpty()) {
                                "Try a different filter."
                            } else {
                                "Pull an image to get started."
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredImages, key = { it.id }) { img ->
                            val accent = ResourceSection.Images.accentColor()
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.large,
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = img.repoTags.firstOrNull() ?: "<none>",
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 15.sp,
                                            lineHeight = 20.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        SmallTag(img.platform, accent)
                                    }
                                    Text(
                                        text = "ID ${img.shortId} · ${formatBytes(img.size)}" +
                                            if (img.source.isNotBlank()) " · ${img.source}" else "",
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (img.repoTags.size > 1) {
                                        Text(
                                            text = "Also: ${img.repoTags.drop(1).joinToString(", ")}",
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    ActionBar(
                                        actions = listOf(
                                            ActionItem(
                                                label = "Run",
                                                color = OkGreen,
                                                onClick = {
                                                    createSeed = img.repoTags.firstOrNull() ?: img.id
                                                    createFrom = null
                                                    showCreate = true
                                                },
                                            ),
                                            ActionItem(
                                                label = "Details",
                                                color = AccentBlue,
                                                onClick = { imageDetailsFor = img },
                                            ),
                                        ),
                                        overflow = buildList {
                                            add(
                                                ActionItem(
                                                    label = "Tag",
                                                    color = AccentBlue,
                                                    onClick = { tagForImage = img },
                                                )
                                            )
                                            add(
                                                ActionItem(
                                                    label = "Save tar",
                                                    color = AccentBlue,
                                                    enabled = !imageTransferBusy && !imageRemoveBusy,
                                                    onClick = {
                                                        pendingImageSave = img
                                                        val ref = img.repoTags.firstOrNull() ?: img.id
                                                        saveImageLauncher.launch(archiveFileName("image", ref))
                                                    },
                                                )
                                            )
                                            if (img.repoTags.isNotEmpty()) {
                                                add(
                                                    ActionItem(
                                                        label = "Push",
                                                        color = WarnAmber,
                                                        enabled = !pulling && !imageTransferBusy,
                                                        onClick = { pushImageFor = img },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Pull latest",
                                                        color = AccentBlue,
                                                        enabled = !pulling && !imageTransferBusy,
                                                        onClick = { pullImageRef(img.repoTags.first()) },
                                                    )
                                                )
                                            }
                                            if (assistantReady) {
                                                add(
                                                    ActionItem(
                                                        label = "Assistant",
                                                        color = AccentBlue,
                                                        enabled = !assistantBusy,
                                                        onClick = { launchResourceAssistant(AssistantResource.Image(img)) },
                                                    )
                                                )
                                            }
                                            add(
                                                ActionItem(
                                                    label = "Remove",
                                                    color = ErrRed,
                                                    enabled = !pulling && !imageTransferBusy && !imageRemoveBusy,
                                                    onClick = {
                                                        pendingImageForce = false
                                                        imageRemoveError = null
                                                        imageRemoveBusy = false
                                                        pendingImageRemove = img
                                                    },
                                                )
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ResourceSection.Containers -> {
                if (filteredContainers.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        val containersFiltered = query.isNotEmpty() || containerFilter != ContainerStateFilter.All
                        EmptyState(
                            title = if (containersFiltered) "No matching containers" else "No containers",
                            subtitle = if (containersFiltered) {
                                "Try a different search or state filter."
                            } else {
                                "Tap New to create one from an image."
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredContainers, key = { it.id }) { c ->
                            val tagColor = stateColor(c.state)
                            val openablePorts = openablePublishedPorts(c.ports)
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.large,
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(
                                    1.dp,
                                    if (c.isRunning) tagColor.copy(alpha = 0.42f)
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(tagColor),
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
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
                                            text = c.state +
                                                if (c.state == "exited") " ${c.exitCode}" else "",
                                            color = tagColor,
                                        )
                                    }
                                    if (c.command.isNotBlank()) {
                                        Text(
                                            text = c.command,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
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
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (c.ports.isNotEmpty()) {
                                        Text(
                                            text = c.ports.joinToString(" · "),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (busyId == c.id) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    ActionBar(
                                        actions = buildList {
                                            if (!c.isRunning && !c.isPaused) {
                                                add(
                                                    ActionItem(
                                                        label = "Start",
                                                        color = OkGreen,
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            runContainerAction(c, "Started ${c.name}") {
                                                                it.startContainer(c.id)
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (c.isRunning) {
                                                add(
                                                    ActionItem(
                                                        label = "Stop",
                                                        color = WarnAmber,
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            runContainerAction(c, "Stopped ${c.name}") {
                                                                it.stopContainer(c.id, stopTimeoutFor(c))
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (c.isPaused) {
                                                add(
                                                    ActionItem(
                                                        label = "Unpause",
                                                        color = OkGreen,
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            runContainerAction(c, "Unpaused ${c.name}") {
                                                                it.unpauseContainer(c.id)
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            add(
                                                ActionItem(
                                                    label = "Logs",
                                                    enabled = busyId == null,
                                                    onClick = { openLogs(c) },
                                                )
                                            )
                                            add(
                                                ActionItem(
                                                    label = "Details",
                                                    color = AccentBlue,
                                                    enabled = busyId == null,
                                                    onClick = {
                                                        detailInspect = null
                                                        detailFor = c
                                                    },
                                                )
                                            )
                                        },
                                        overflow = buildList {
                                            if (c.isRunning) {
                                                add(
                                                    ActionItem(
                                                        label = "Pause",
                                                        color = WarnAmber,
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            runContainerAction(c, "Paused ${c.name}") {
                                                                it.pauseContainer(c.id)
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (!c.isPaused) {
                                                add(
                                                    ActionItem(
                                                        label = "Restart",
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            runContainerAction(c, "Restarted ${c.name}") {
                                                                it.restartContainer(c.id, stopTimeoutFor(c))
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (c.isRunning && openablePorts.isNotEmpty()) {
                                                add(
                                                    ActionItem(
                                                        label = "Open port",
                                                        color = AccentBlue,
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            openPublishedPorts(context, openablePorts) {
                                                                portChooserFor = c
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (c.isRunning) {
                                                add(
                                                    ActionItem(
                                                        label = "Shell",
                                                        color = AccentBlue,
                                                        enabled = busyId == null,
                                                        onClick = { openShell(c) },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Files",
                                                        color = AccentBlue,
                                                        enabled = busyId == null,
                                                        onClick = {
                                                            openDockerFiles(
                                                                context = context,
                                                                rootId = "containers",
                                                                documentPath = "/containers/${c.name}",
                                                            )
                                                        },
                                                    )
                                                )
                                            }
                                            if (c.isRunning || c.isPaused) {
                                                add(
                                                    ActionItem(
                                                        label = "Kill",
                                                        color = ErrRed,
                                                        enabled = busyId == null,
                                                        onClick = { pendingKill = c },
                                                    )
                                                )
                                            }
                                            if (assistantReady) {
                                                add(
                                                    ActionItem(
                                                        label = "Assistant",
                                                        color = AccentBlue,
                                                        enabled = busyId == null && !assistantBusy,
                                                        onClick = { launchResourceAssistant(AssistantResource.Container(c)) },
                                                    )
                                                )
                                            }
                                            add(
                                                ActionItem(
                                                    label = "Remove",
                                                    color = ErrRed,
                                                    enabled = busyId == null,
                                                    onClick = { pendingRemove = c },
                                                )
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ResourceSection.Compose -> {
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
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredProjects, key = { it.name }) { project ->
                            val tagColor = composeStatusColor(project.status)
                            val statusLabel = composeStatusLabel(project.status)
                            val accent = ResourceSection.Compose.accentColor()
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.large,
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(tagColor),
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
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
                                        text = buildString {
                                            append("${project.running}/${project.total} running")
                                            if (project.paused > 0) append(" · ${project.paused} paused")
                                            append(" · $services")
                                        },
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (busyProject == project.name) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    ActionBar(
                                        actions = buildList {
                                            if (!project.isRunning && !project.isPaused) {
                                                add(
                                                    ActionItem(
                                                        label = "Start",
                                                        color = OkGreen,
                                                        enabled = busyProject == null &&
                                                            (project.configFile.isNotBlank() || project.hasContainers),
                                                        onClick = {
                                                            runComposeAction(project, "Project ${project.name} started.") {
                                                                if (project.hasContainers) {
                                                                    it.composeStart(project.name)
                                                                } else {
                                                                    it.composeUp(project.name)
                                                                }
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (project.paused > 0) {
                                                add(
                                                    ActionItem(
                                                        label = "Unpause",
                                                        color = OkGreen,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            runComposeAction(project, "Project ${project.name} unpaused.") {
                                                                it.composeUnpause(project.name)
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (project.activeCount > 0) {
                                                add(
                                                    ActionItem(
                                                        label = "Stop",
                                                        color = WarnAmber,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            runComposeAction(project, "Project ${project.name} stopped.") {
                                                                it.composeStop(project.name)
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (project.hasContainers) {
                                                add(
                                                    ActionItem(
                                                        label = "Logs",
                                                        enabled = busyProject == null,
                                                        onClick = { openComposeLogs(project) },
                                                    )
                                                )
                                            }
                                        },
                                        overflow = buildList {
                                            if (project.running > 0) {
                                                add(
                                                    ActionItem(
                                                        label = "Pause",
                                                        color = WarnAmber,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            runComposeAction(project, "Project ${project.name} paused.") {
                                                                it.composePause(project.name)
                                                            }
                                                        },
                                                    )
                                                )
                                            }
                                            if (project.configFile.isNotBlank()) {
                                                add(
                                                    ActionItem(
                                                        label = "Pull",
                                                        color = AccentBlue,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            runComposeAction(project, "Images pulled.") {
                                                                it.composePull(project.name)
                                                            }
                                                        },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Build",
                                                        color = AccentBlue,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            composeBuildNoCache = false
                                                            composeBuildPull = false
                                                            pendingComposeBuild = project
                                                        },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Create",
                                                        color = AccentBlue,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            runComposeAction(
                                                                project,
                                                                "Project ${project.name} containers created.",
                                                            ) {
                                                                it.composeCreate(project.name)
                                                            }
                                                        },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Pull & up",
                                                        color = AccentBlue,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            runComposeAction(project, "Project ${project.name} pulled and started.") {
                                                                it.composeUp(project.name, pull = true)
                                                            }
                                                        },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Scale",
                                                        color = AccentBlue,
                                                        enabled = busyProject == null,
                                                        onClick = { pendingComposeScale = project },
                                                    )
                                                )
                                            }
                                            if (project.hasContainers) {
                                                add(
                                                    ActionItem(
                                                        label = "Restart",
                                                        enabled = busyProject == null && project.configFile.isNotBlank(),
                                                        onClick = {
                                                            runComposeAction(project, "Project ${project.name} restarted.") {
                                                                it.composeRestart(project.name)
                                                            }
                                                        },
                                                    )
                                                )
                                                if (project.activeCount > 0) {
                                                    add(
                                                        ActionItem(
                                                            label = "Kill all",
                                                            color = ErrRed,
                                                            enabled = busyProject == null,
                                                            onClick = { pendingComposeKill = project },
                                                        )
                                                    )
                                                }
                                                add(
                                                    ActionItem(
                                                        label = "Down",
                                                        color = WarnAmber,
                                                        enabled = busyProject == null,
                                                        onClick = {
                                                            composeDownRemoveVolumes = false
                                                            composeDownRemoveImages = ""
                                                            pendingComposeDown = project
                                                        },
                                                    )
                                                )
                                            }
                                            add(
                                                ActionItem(
                                                    label = "Manage",
                                                    color = AccentBlue,
                                                    enabled = busyProject == null,
                                                    onClick = { detailProjectName = project.name },
                                                )
                                            )
                                            if (assistantReady) {
                                                add(
                                                    ActionItem(
                                                        label = "Assistant",
                                                        color = AccentBlue,
                                                        enabled = busyProject == null && !assistantBusy,
                                                        onClick = {
                                                            launchResourceAssistant(
                                                                AssistantResource.Compose(
                                                                    project = project,
                                                                    containers = containers.filter {
                                                                        it.composeProject == project.name
                                                                    },
                                                                )
                                                            )
                                                        },
                                                    )
                                                )
                                            }
                                            if (project.managed) {
                                                add(
                                                    ActionItem(
                                                        label = "Edit",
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
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Delete file",
                                                        color = ErrRed,
                                                        enabled = busyProject == null,
                                                        onClick = { pendingComposeDelete = project },
                                                    )
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ResourceSection.Volumes -> {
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
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredVolumes, key = { it.name }) { volume ->
                            val accent = ResourceSection.Volumes.accentColor()
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.large,
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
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
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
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
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (busyVolume == volume.name) {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    ActionBar(
                                        actions = listOf(
                                            ActionItem(
                                                label = "Details",
                                                color = AccentBlue,
                                                enabled = busyVolume == null,
                                                onClick = { detailVolume = volume },
                                            ),
                                        ),
                                        overflow = buildList {
                                            if (volume.driver == "local") {
                                                add(
                                                    ActionItem(
                                                        label = "Back up",
                                                        color = AccentBlue,
                                                        enabled = busyVolume == null,
                                                        onClick = { volumeBackupFor = volume },
                                                    )
                                                )
                                                add(
                                                    ActionItem(
                                                        label = "Restore",
                                                        color = AccentBlue,
                                                        enabled = busyVolume == null,
                                                        onClick = { volumeRestoreFor = volume },
                                                    )
                                                )
                                            }
                                            add(
                                                ActionItem(
                                                    label = "Open in Files",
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
                                            )
                                            if (assistantReady) {
                                                add(
                                                    ActionItem(
                                                        label = "Assistant",
                                                        color = AccentBlue,
                                                        enabled = busyVolume == null && !assistantBusy,
                                                        onClick = { launchResourceAssistant(AssistantResource.Volume(volume)) },
                                                    )
                                                )
                                            }
                                            add(
                                                ActionItem(
                                                    label = "Remove",
                                                    color = ErrRed,
                                                    enabled = busyVolume == null,
                                                    onClick = {
                                                        pendingVolumeForce = false
                                                        pendingVolumeRemove = volume
                                                    },
                                                )
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ResourceSection.Networks -> {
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
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredNetworks, key = { it.id.ifBlank { it.name } }) { network ->
                            val accent = ResourceSection.Networks.accentColor()
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.large,
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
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
                                        SmallTag(network.driver, accent)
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
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    network.ipam.forEach { cfg ->
                                        val text = listOfNotNull(
                                            cfg.subnet.takeIf { it.isNotBlank() },
                                            cfg.ipRange.takeIf { it.isNotBlank() }?.let { "range $it" },
                                            cfg.gateway.takeIf { it.isNotBlank() }?.let { "gateway $it" },
                                        ).joinToString(" · ")
                                        if (text.isNotBlank()) {
                                            Text(
                                                text = text,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 12.sp,
                                                lineHeight = 16.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    if (network.options.isNotEmpty()) {
                                        Text(
                                            text = network.options.entries.joinToString(" · ") {
                                                "${it.key}=${it.value}"
                                            },
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (network.endpoints.isNotEmpty()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            network.endpoints.forEach { ep ->
                                                val address = ep.ipv4.ifBlank { ep.ipv6 }
                                                val details = listOfNotNull(
                                                    address.takeIf { it.isNotBlank() },
                                                    ep.aliases.takeIf { it.isNotEmpty() }
                                                        ?.joinToString(", ")
                                                        ?.let { "aliases: $it" },
                                                ).joinToString(" · ")
                                                Text(
                                                    text = ep.name +
                                                        if (details.isNotBlank()) " · $details" else "",
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 12.sp,
                                                    lineHeight = 16.sp,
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
                                    ActionBar(
                                        actions = listOf(
                                            ActionItem(
                                                label = "Details",
                                                color = AccentBlue,
                                                enabled = busyNetwork == null,
                                                onClick = { detailNetwork = network },
                                            ),
                                        ),
                                        overflow = buildList {
                                            add(
                                                ActionItem(
                                                    label = "Manage connections",
                                                    color = AccentBlue,
                                                    enabled = busyNetwork == null,
                                                    onClick = { connectionsFor = network },
                                                )
                                            )
                                            if (assistantReady) {
                                                add(
                                                    ActionItem(
                                                        label = "Assistant",
                                                        color = AccentBlue,
                                                        enabled = busyNetwork == null && !assistantBusy,
                                                        onClick = {
                                                            launchResourceAssistant(AssistantResource.Network(network))
                                                        },
                                                    )
                                                )
                                            }
                                            if (!network.builtin) {
                                                add(
                                                    ActionItem(
                                                        label = "Remove",
                                                        color = ErrRed,
                                                        enabled = busyNetwork == null && network.usedBy.isEmpty(),
                                                        onClick = { pendingNetworkRemove = network },
                                                    )
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    shellFor?.let { target ->
        if (api != null) {
            ContainerShellDialog(
                api = api,
                container = target,
                onDismiss = { shellFor = null },
                onOpened = {
                    shellFor = null
                    onOpenTerminal()
                },
            )
        }
    }

    if (showBuild && api != null) {
        BuildImageDialog(
            api = api,
            onDismiss = { showBuild = false },
            onBuilt = { tags ->
                message = "Built ${tags.joinToString(", ")}"
                error = null
                refresh()
            },
        )
    }

    if (showImagePull && api != null) {
        CompactDialog(
            onDismissRequest = { showImagePull = false },
            title = { Text("Pull or load image", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pullRef,
                        onValueChange = { pullRef = it },
                        placeholder = { Text("ubuntu:latest") },
                        singleLine = true,
                        enabled = !pulling && !imageTransferBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "DockerDroid runs native linux/arm64 images only; other platforms are rejected (no emulation). Load accepts docker save tar archives.",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ActionBar(
                        actions = listOf(
                            ActionItem(
                                label = if (pulling) "Pulling…" else "Pull",
                                primary = true,
                                enabled = !pulling && !imageTransferBusy,
                                onClick = { doPull() },
                            ),
                            ActionItem(
                                label = "Load tar",
                                color = AccentBlue,
                                enabled = !pulling && !imageTransferBusy,
                                onClick = {
                                    loadImageLauncher.launch(
                                        arrayOf("application/x-tar", "application/octet-stream", "*/*")
                                    )
                                },
                            ),
                        ),
                        overflow = listOf(
                            ActionItem(
                                label = "Import rootfs",
                                color = AccentBlue,
                                enabled = !pulling && !imageTransferBusy,
                                onClick = {
                                    showImagePull = false
                                    importImageLauncher.launch(
                                        arrayOf("application/x-tar", "application/octet-stream", "*/*")
                                    )
                                },
                            ),
                        ),
                    )
                    if (pulling || imageTransferBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    error?.let { NoticeBanner(it, ErrRed) }
                    message?.let { NoticeBanner(it, OkGreen) }
                }
            },
            confirmButton = {
                TextButton(onClick = { showImagePull = false }) { Text("Close") }
            },
        )
    }

    pendingImageImportUri?.let { uri ->
        if (api != null) {
            ImageImportDialog(
                api = api,
                archiveName = pendingImageImportName,
                uri = uri,
                onDismiss = { pendingImageImportUri = null },
                onImported = { result ->
                    pendingImageImportUri = null
                    message = "Imported ${result.image.displayName}"
                    error = null
                    refresh()
                },
            )
        }
    }

    if (showPrune && api != null) {
        PruneImagesDialog(
            api = api,
            onDismiss = { showPrune = false },
            onPruned = { result ->
                showPrune = false
                message = if (result.deleted.isEmpty()) {
                    "No unused images to prune"
                } else {
                    "Pruned ${formatCount(result.deleted.size, "image")} · reclaimed ${formatBytes(result.reclaimedBytes)}"
                }
                error = null
                refresh()
            },
        )
    }

    imageDetailsFor?.let { img ->
        if (api != null) {
            ImageDetailsDialog(
                api = api,
                image = img,
                onDismiss = { imageDetailsFor = null },
                onRun = {
                    imageDetailsFor = null
                    createSeed = img.repoTags.firstOrNull() ?: img.id
                    createFrom = null
                    showCreate = true
                },
                onTag = {
                    imageDetailsFor = null
                    tagForImage = img
                },
                onRemove = {
                    imageDetailsFor = null
                    pendingImageForce = false
                    imageRemoveError = null
                    imageRemoveBusy = false
                    pendingImageRemove = img
                },
                onAssistant = if (assistantReady) {
                    {
                        imageDetailsFor = null
                        launchResourceAssistant(AssistantResource.Image(img))
                    }
                } else {
                    null
                },
                onPullLatest = img.repoTags.firstOrNull()?.let { tag ->
                    {
                        imageDetailsFor = null
                        pullImageRef(tag)
                    }
                },
            )
        }
    }

    tagForImage?.let { img ->
        if (api != null) {
            TagImageDialog(
                api = api,
                image = img,
                onDismiss = { tagForImage = null },
                onTagged = { target ->
                    tagForImage = null
                    message = "Tagged ${img.displayName} as $target"
                    error = null
                    refresh()
                },
            )
        }
    }

    pushImageFor?.let { img ->
        if (api != null) {
            PushImageDialog(
                api = api,
                ref = img.repoTags.firstOrNull() ?: img.id,
                onDismiss = { pushImageFor = null },
            )
        }
    }

    pendingImageRemove?.let { img ->
        CompactDialog(
            onDismissRequest = { if (!imageRemoveBusy) pendingImageRemove = null },
            title = { Text("Remove image?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Removes ${img.repoTags.firstOrNull() ?: img.shortId}.",
                        fontSize = 12.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = pendingImageForce,
                            onCheckedChange = { pendingImageForce = it },
                            enabled = !imageRemoveBusy,
                        )
                        Text("Force remove (may remove dependent images)", fontSize = 12.sp, color = WarnAmber)
                    }
                    if (imageRemoveBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    imageRemoveError?.let { NoticeBanner(it, ErrRed) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !imageRemoveBusy,
                    onClick = {
                        val force = pendingImageForce
                        val active = api
                        if (active == null) {
                            pendingImageRemove = null
                            error = "Start the engine first"
                            message = null
                        } else {
                            imageRemoveBusy = true
                            imageRemoveError = null
                            scope.launch {
                                error = null
                                val ref = img.repoTags.firstOrNull() ?: img.id
                                try {
                                    val removed = withContext(Dispatchers.IO) {
                                        active.removeImages(listOf(ref), force = force)
                                    }
                                    pendingImageRemove = null
                                    error = null
                                    message = "Removed ${removed.joinToString(", ").ifBlank { img.displayName }}"
                                    refresh()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    imageRemoveError = e.message ?: e.toString()
                                    message = null
                                } finally {
                                    imageRemoveBusy = false
                                }
                            }
                        }
                    },
                ) { Text(if (imageRemoveBusy) "Removing…" else "Remove", color = ErrRed, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingImageRemove = null }, enabled = !imageRemoveBusy) { Text("Cancel") }
            },
        )
    }

    if (showCreate && api != null) {
        CreateContainerDialog(
            api = api,
            networks = networks,
            initialImage = createSeed,
            initialContainer = createFrom,
            onDismiss = {
                showCreate = false
                createSeed = ""
                createFrom = null
            },
            onCreated = { createdName ->
                showCreate = false
                createSeed = ""
                createFrom = null
                error = null
                message = "Created container '$createdName'"
                refresh()
            },
        )
    }

    if (showCreateVolume && api != null) {
        CreateVolumeDialog(
            api = api,
            onDismiss = { showCreateVolume = false },
            onCreated = { createdName ->
                showCreateVolume = false
                error = null
                message = "Created volume '$createdName'"
                refresh()
            },
        )
    }

    if (showCreateNetwork && api != null) {
        CreateNetworkDialog(
            api = api,
            onDismiss = { showCreateNetwork = false },
            onCreated = { createdName ->
                showCreateNetwork = false
                error = null
                message = "Created network '$createdName'"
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
        val latestTarget = detailInspect?.takeIf { it.id == target.id }
            ?: containers.firstOrNull { it.id == target.id }
            ?: target
        ContainerDetailDialog(
            target = latestTarget,
            api = api,
            onDismiss = {
                detailFor = null
                detailInspect = null
            },
            onChanged = { refresh() },
            onLogs = {
                detailFor = null
                detailInspect = null
                openLogs(latestTarget)
            },
            onShell = {
                detailFor = null
                detailInspect = null
                openShell(latestTarget)
            },
            onFiles = {
                detailFor = null
                detailInspect = null
                openDockerFiles(
                    context = context,
                    rootId = "containers",
                    documentPath = "/containers/${latestTarget.name}",
                )
            },
            onAssistant = if (assistantReady) {
                {
                    detailFor = null
                    detailInspect = null
                    launchResourceAssistant(AssistantResource.Container(latestTarget))
                }
            } else {
                null
            },
            onDuplicate = {
                val source = latestTarget
                val inspectedSource = detailInspect?.takeIf { it.id == source.id }
                detailFor = null
                detailInspect = null
                createSeed = ""
                val active = api
                if (inspectedSource != null || active == null) {
                    createFrom = inspectedSource ?: source
                    showCreate = true
                } else {
                    scope.launch {
                        val inspected = try {
                            withContext(Dispatchers.IO) { active.inspectContainer(source.id) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            source
                        }
                        createFrom = inspected
                        showCreate = true
                    }
                }
            },
            onRemoved = { removed ->
                detailFor = null
                detailInspect = null
                error = null
                message = "Removed ${removed.name}"
                refresh()
            },
        )
    }

    portChooserFor?.let { chooser ->
        PublishedPortsDialog(
            containerName = chooser.name,
            ports = openablePublishedPorts(chooser.ports),
            onDismiss = { portChooserFor = null },
        )
    }

    volumeBackupFor?.let { volume ->
        api?.let { active ->
            VolumeBackupDialog(
                api = active,
                volume = volume,
                onDismiss = { volumeBackupFor = null },
                onBackedUp = { notice ->
                    volumeBackupFor = null
                    message = notice
                    error = null
                },
            )
        }
    }

    volumeRestoreFor?.let { volume ->
        api?.let { active ->
            VolumeRestoreDialog(
                api = active,
                volume = volume,
                onDismiss = { volumeRestoreFor = null },
                onRestored = { notice ->
                    volumeRestoreFor = null
                    message = notice
                    error = null
                    refresh()
                },
            )
        }
    }

    detailVolume?.let { volume ->
        CompactDialog(
            onDismissRequest = { detailVolume = null },
            title = {
                Text(
                    text = "Volume · ${volume.name}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    AdaptiveActions(
                        actions = buildList {
                            if (volume.driver == "local") {
                                add(
                                    ActionItem(
                                        label = "Back up",
                                        color = AccentBlue,
                                        enabled = busyVolume == null,
                                        onClick = {
                                            detailVolume = null
                                            volumeBackupFor = volume
                                        },
                                    )
                                )
                                add(
                                    ActionItem(
                                        label = "Restore",
                                        color = AccentBlue,
                                        enabled = busyVolume == null,
                                        onClick = {
                                            detailVolume = null
                                            volumeRestoreFor = volume
                                        },
                                    )
                                )
                            }
                            add(
                                ActionItem(
                                    label = "Open in Files",
                                    color = AccentBlue,
                                    onClick = {
                                        detailVolume = null
                                        openDockerFiles(
                                            context = context,
                                            rootId = "volumes",
                                            documentPath = "/volumes/${volume.name}",
                                        )
                                    },
                                )
                            )
                            add(
                                ActionItem(
                                    label = "Copy info",
                                    color = AccentBlue,
                                    onClick = {
                                        copyTextToClipboard(
                                            context,
                                            "Volume ${volume.name}",
                                            volumeInfoText(volume),
                                        )
                                    },
                                )
                            )
                            if (assistantReady) {
                                add(
                                    ActionItem(
                                        label = "Assistant",
                                        color = AccentBlue,
                                        enabled = !assistantBusy,
                                        onClick = {
                                            detailVolume = null
                                            launchResourceAssistant(AssistantResource.Volume(volume))
                                        },
                                    )
                                )
                            }
                            add(
                                ActionItem(
                                    label = "Remove",
                                    color = ErrRed,
                                    enabled = busyVolume == null,
                                    onClick = {
                                        detailVolume = null
                                        pendingVolumeForce = false
                                        pendingVolumeRemove = volume
                                    },
                                )
                            )
                        },
                    )
                    KV("Name", volume.name)
                    KV("Driver", volume.driver)
                    if (volume.scope.isNotBlank()) KV("Scope", volume.scope)
                    if (volume.project.isNotBlank()) KV("Compose project", volume.project)
                    KV("In use", if (volume.inUse) "yes" else "no")
                    if (volume.usedBy.isNotEmpty()) KV("Used by", volume.usedBy.joinToString(", "))
                    if (volume.createdAt.isNotBlank()) KV("Created", formatTimestamp(volume.createdAt))
                    if (volume.mountpoint.isNotBlank()) {
                        Text("Mountpoint", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                volume.mountpoint,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                    if (volume.options.isNotEmpty()) {
                        Text("Driver options", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                volume.options.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                    if (volume.labels.isNotEmpty()) {
                        Text("Labels", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                volume.labels.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { detailVolume = null }) { Text("Close") }
            },
        )
    }

    detailNetwork?.let { network ->
        CompactDialog(
            onDismissRequest = { detailNetwork = null },
            title = {
                Text(
                    text = "Network · ${network.name}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    AdaptiveActions(
                        actions = buildList {
                            add(
                                ActionItem(
                                    label = "Manage connections",
                                    color = AccentBlue,
                                    onClick = {
                                        detailNetwork = null
                                        connectionsFor = network
                                    },
                                )
                            )
                            add(
                                ActionItem(
                                    label = "Copy info",
                                    color = AccentBlue,
                                    onClick = {
                                        copyTextToClipboard(
                                            context,
                                            "Network ${network.name}",
                                            networkInfoText(network),
                                        )
                                    },
                                )
                            )
                            if (assistantReady) {
                                add(
                                    ActionItem(
                                        label = "Assistant",
                                        color = AccentBlue,
                                        enabled = !assistantBusy,
                                        onClick = {
                                            detailNetwork = null
                                            launchResourceAssistant(AssistantResource.Network(network))
                                        },
                                    )
                                )
                            }
                            if (!network.builtin) {
                                add(
                                    ActionItem(
                                        label = "Remove",
                                        color = ErrRed,
                                        enabled = busyNetwork == null && network.usedBy.isEmpty(),
                                        onClick = {
                                            detailNetwork = null
                                            pendingNetworkRemove = network
                                        },
                                    )
                                )
                            }
                        },
                    )
                    KV("Name", network.name)
                    KV("ID", network.id)
                    KV("Driver", network.driver)
                    KV("Scope", network.scope)
                    if (network.createdAt.isNotBlank()) KV("Created", formatTimestamp(network.createdAt))
                    KV(
                        "Flags",
                        buildList {
                            if (network.internal) add("internal")
                            if (network.attachable) add("attachable")
                            if (network.ipv6) add("ipv6")
                            if (network.builtin) add("built-in")
                        }.joinToString(", ").ifBlank { "none" },
                    )
                    if (network.project.isNotBlank()) KV("Compose project", network.project)
                    if (network.ipam.isNotEmpty()) {
                        Text("IPAM", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                network.ipam.joinToString("\n") { cfg ->
                                    listOfNotNull(
                                        cfg.subnet.takeIf { it.isNotBlank() },
                                        cfg.ipRange.takeIf { it.isNotBlank() }?.let { "range $it" },
                                        cfg.gateway.takeIf { it.isNotBlank() }?.let { "gateway $it" },
                                    ).joinToString(" · ").ifBlank { "(auto)" }
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                    if (network.endpoints.isNotEmpty()) {
                        Text("Connected containers", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                network.endpoints.joinToString("\n") { ep ->
                                    listOfNotNull(
                                        ep.name.ifBlank { ep.id.take(12) },
                                        ep.ipv4.takeIf { it.isNotBlank() },
                                        ep.ipv6.takeIf { it.isNotBlank() },
                                        ep.aliases.takeIf { it.isNotEmpty() }?.joinToString(", ")
                                            ?.let { "aliases: $it" },
                                    ).joinToString(" · ")
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                    if (network.options.isNotEmpty()) {
                        Text("Options", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                network.options.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                    if (network.labels.isNotEmpty()) {
                        Text("Labels", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(
                                network.labels.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { detailNetwork = null }) { Text("Close") }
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
            onOpenProjectLogs = {
                detailProjectName = null
                openComposeLogs(activeDetailProject)
            },
            onOpenContainerDetail = { target ->
                detailProjectName = null
                detailInspect = null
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
            onAssistant = if (assistantReady) {
                {
                    val name = activeDetailProject.name
                    detailProjectName = null
                    launchResourceAssistant(
                        AssistantResource.Compose(
                            project = activeDetailProject,
                            containers = containers.filter { it.composeProject == name },
                        )
                    )
                }
            } else {
                null
            },
            onDelete = if (activeDetailProject.managed) {
                {
                    detailProjectName = null
                    pendingComposeDelete = activeDetailProject
                }
            } else {
                null
            },
        )
    }

    pendingComposeDown?.let { project ->
        CompactDialog(
            onDismissRequest = { pendingComposeDown = null },
            title = { Text("Take project down?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Stops and removes containers and networks for '${project.name}'.",
                        fontSize = 12.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = composeDownRemoveVolumes,
                            onCheckedChange = { composeDownRemoveVolumes = it },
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
                                selected = composeDownRemoveImages == value,
                                onClick = { composeDownRemoveImages = value },
                                label = { Text(label, fontSize = 11.sp) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val removeVolumes = composeDownRemoveVolumes
                        val removeImages = composeDownRemoveImages
                        pendingComposeDown = null
                        composeDownRemoveVolumes = false
                        composeDownRemoveImages = ""
                        runComposeAction(project, "Project ${project.name} stopped.") {
                            it.composeDown(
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
                    pendingComposeDown = null
                    composeDownRemoveVolumes = false
                    composeDownRemoveImages = ""
                }) { Text("Cancel") }
            },
        )
    }

    pendingComposeKill?.let { project ->
        ComposeKillDialog(
            projectName = project.name,
            enabled = busyProject == null,
            onDismiss = { pendingComposeKill = null },
            onKill = { signal ->
                pendingComposeKill = null
                runComposeAction(project, "Signal sent to project ${project.name} containers.") {
                    it.composeKill(project.name, signal)
                }
            },
        )
    }

    pendingComposeScale?.let { project ->
        val related = containers.filter { it.composeProject == project.name }
        val services = (project.services + related.map { it.composeService })
            .filter { it.isNotBlank() }
            .distinct()
        val currentReplicas = related
            .map { it.composeService }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
        ComposeScaleDialog(
            projectName = project.name,
            services = services,
            initialService = services.firstOrNull().orEmpty(),
            currentReplicas = currentReplicas,
            enabled = busyProject == null,
            onDismiss = { pendingComposeScale = null },
            onScale = { service, replicas ->
                pendingComposeScale = null
                runComposeAction(project, "Scaled ${project.name}/$service to $replicas.") {
                    it.composeScale(project.name, service, replicas)
                }
            },
        )
    }

    pendingComposeBuild?.let { project ->
        CompactDialog(
            onDismissRequest = { pendingComposeBuild = null },
            title = { Text("Build compose images", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = composeBuildNoCache,
                            onCheckedChange = { composeBuildNoCache = it },
                        )
                        Text("Do not use build cache", fontSize = 12.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = composeBuildPull,
                            onCheckedChange = { composeBuildPull = it },
                        )
                        Text("Always attempt to pull newer base images", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val noCache = composeBuildNoCache
                    val pull = composeBuildPull
                    pendingComposeBuild = null
                    runComposeAction(project, "Project ${project.name} images built.") {
                        it.composeBuild(project.name, noCache = noCache, pull = pull)
                    }
                }) { Text("Build") }
            },
            dismissButton = {
                TextButton(onClick = { pendingComposeBuild = null }) { Text("Cancel") }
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
                    message = null
                    error = "Start the engine first"
                } else {
                    scope.launch {
                        busyProject = project.name
                        error = null
                        message = null
                        try {
                            withContext(Dispatchers.IO) { api.deleteComposeProject(project.name) }
                            error = null
                            message = "Deleted compose file for ${project.name}"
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
        CompactDialog(
            onDismissRequest = { pendingVolumeRemove = null },
            title = { Text("Remove volume?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (volume.inUse) {
                            "Volume '${volume.name}' is used by a container. Removing it permanently deletes its data and may fail while in use."
                        } else {
                            "Permanently deletes volume '${volume.name}' and its data."
                        },
                        fontSize = 12.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = pendingVolumeForce,
                            onCheckedChange = { pendingVolumeForce = it },
                        )
                        Text("Force remove (ignore in-use checks)", fontSize = 12.sp, color = WarnAmber)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val force = pendingVolumeForce
                        pendingVolumeRemove = null
                        if (api == null) {
                            message = null
                            error = "Start the engine first"
                        } else {
                            scope.launch {
                                busyVolume = volume.name
                                error = null
                                message = null
                                try {
                                    withContext(Dispatchers.IO) {
                                        api.removeVolume(volume.name, force = force)
                                    }
                                    error = null
                                    message = "Removed volume ${volume.name}"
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
                ) { Text("Remove", color = ErrRed, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingVolumeRemove = null }) { Text("Cancel") }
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
                    message = null
                    error = "Start the engine first"
                } else {
                    scope.launch {
                        busyNetwork = network.name
                        error = null
                        message = null
                        try {
                            withContext(Dispatchers.IO) { api.removeNetwork(network.name) }
                            error = null
                            message = "Removed network ${network.name}"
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
                    error = "Start the engine first"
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
        CompactDialog(
            onDismissRequest = { outputDialog = null },
            title = { Text(data.title, style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AdaptiveActions(
                        actions = listOf(
                            ActionItem(
                                label = "Copy",
                                onClick = { copyTextToClipboard(context, data.title, data.text) },
                            ),
                            ActionItem(
                                label = "Share",
                                onClick = { shareText(context, data.title, data.text) },
                            ),
                        ),
                    )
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

    pendingRemove?.let { target ->
        val active = api
        if (active != null) {
            RemoveContainerDialog(
                api = active,
                container = target,
                onDismiss = { pendingRemove = null },
                onRemoved = { removed ->
                    pendingRemove = null
                    error = null
                    message = "Removed ${removed.name}"
                    refresh()
                },
            )
        }
    }

    pendingKill?.let { target ->
        if (api != null) {
            KillContainerDialog(
                api = api,
                container = target,
                onDismiss = { pendingKill = null },
                onKilled = { signal ->
                    pendingKill = null
                    error = null
                    message = "Sent SIG$signal to ${target.name}"
                    refresh()
                },
            )
        }
    }

    connectionsFor?.let { selected ->
        if (api != null) {
            val latest = networks.firstOrNull { it.name == selected.name } ?: selected
            NetworkConnectionDialog(
                api = api,
                network = latest,
                containers = containers,
                onDismiss = { connectionsFor = null },
                onChanged = { refresh() },
            )
        }
    }

    if (confirmPruneNetworks) {
        ConfirmActionDialog(
            title = "Prune unused networks?",
            message = "Removes every unused non-built-in network. Compose networks for stopped projects may be removed.",
            confirmLabel = "Prune",
            onDismiss = { confirmPruneNetworks = false },
            onConfirm = {
                confirmPruneNetworks = false
                if (api == null) {
                    error = "Start the engine first"
                } else {
                    scope.launch {
                        busyNetwork = "*"
                        error = null
                        try {
                            val result = withContext(Dispatchers.IO) { api.pruneNetworks() }
                            val text = if (result.deleted.isEmpty()) {
                                "No unused networks."
                            } else {
                                "Deleted ${formatCount(result.deleted.size, "network")}\n\n" +
                                    result.deleted.joinToString("\n")
                            }
                            outputDialog = OutputDialogData("Networks pruned", text)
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

    if (confirmPruneContainers) {
        ConfirmActionDialog(
            title = "Prune stopped containers?",
            message = "Removes every stopped container. Images, networks and volumes are kept.",
            confirmLabel = "Prune",
            onDismiss = { confirmPruneContainers = false },
            onConfirm = {
                confirmPruneContainers = false
                if (api == null) {
                    error = "Start the engine first"
                } else {
                    scope.launch {
                        busyId = "*"
                        error = null
                        try {
                            val result = withContext(Dispatchers.IO) { api.pruneContainers() }
                            val text = if (result.deleted.isEmpty()) {
                                "No stopped containers."
                            } else {
                                "Deleted ${formatCount(result.deleted.size, "container")} · reclaimed ${formatBytes(result.reclaimedBytes)}\n\n" +
                                    result.deleted.joinToString("\n")
                            }
                            outputDialog = OutputDialogData("Containers pruned", text)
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
    networks: List<NetworkInfo>,
    initialImage: String = "",
    initialContainer: ContainerInfo? = null,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val prefill = remember(initialContainer?.id, initialContainer?.name, initialImage) {
        initialContainer?.let { containerCreatePrefill(it) }
    }
    var image by remember(initialImage, prefill) { mutableStateOf(prefill?.image ?: initialImage) }
    var name by remember(prefill) { mutableStateOf(prefill?.name.orEmpty()) }
    var entrypoint by remember(prefill) { mutableStateOf(prefill?.entrypoint.orEmpty()) }
    var command by remember(prefill) { mutableStateOf(prefill?.command.orEmpty()) }
    var commandShell by remember(prefill) { mutableStateOf(prefill == null) }
    var binds by remember(prefill) { mutableStateOf(prefill?.binds.orEmpty()) }
    var ports by remember(prefill) { mutableStateOf(prefill?.ports.orEmpty()) }
    var env by remember(prefill) { mutableStateOf(prefill?.env.orEmpty()) }
    var labels by remember(prefill) { mutableStateOf(prefill?.labels.orEmpty()) }
    var workdir by remember(prefill) { mutableStateOf(prefill?.workdir.orEmpty()) }
    var hostname by remember(prefill) { mutableStateOf(prefill?.hostname.orEmpty()) }
    var user by remember(prefill) { mutableStateOf(prefill?.user.orEmpty()) }
    var memoryMb by remember(prefill) { mutableStateOf(prefill?.memoryMb.orEmpty()) }
    var cpuCores by remember(prefill) { mutableStateOf(prefill?.cpuCores.orEmpty()) }
    var capAdd by remember(prefill) { mutableStateOf(prefill?.capAdd.orEmpty()) }
    var capDrop by remember(prefill) { mutableStateOf(prefill?.capDrop.orEmpty()) }
    var pidsLimit by remember(prefill) { mutableStateOf(prefill?.pidsLimit.orEmpty()) }
    var extraHosts by remember(prefill) { mutableStateOf(prefill?.extraHosts.orEmpty()) }
    var dns by remember(prefill) { mutableStateOf(prefill?.dns.orEmpty()) }
    var sysctls by remember(prefill) { mutableStateOf(prefill?.sysctls.orEmpty()) }
    var tmpfs by remember(prefill) { mutableStateOf(prefill?.tmpfs.orEmpty()) }
    var devices by remember(prefill) { mutableStateOf(prefill?.devices.orEmpty()) }
    var securityOpt by remember(prefill) { mutableStateOf(prefill?.securityOpt.orEmpty()) }
    var ipcMode by remember(prefill) { mutableStateOf(prefill?.ipcMode.orEmpty()) }
    var pidMode by remember(prefill) { mutableStateOf(prefill?.pidMode.orEmpty()) }
    var utsMode by remember(prefill) { mutableStateOf(prefill?.utsMode.orEmpty()) }
    var shmMb by remember(prefill) { mutableStateOf(prefill?.shmMb.orEmpty()) }
    var stopSignal by remember(prefill) { mutableStateOf(prefill?.stopSignal.orEmpty()) }
    var stopTimeout by remember(prefill) { mutableStateOf(prefill?.stopTimeout.orEmpty()) }
    var memoryReservationMb by remember(prefill) { mutableStateOf(prefill?.memoryReservationMb.orEmpty()) }
    var memorySwapMb by remember(prefill) { mutableStateOf(prefill?.memorySwapMb.orEmpty()) }
    var cpuShares by remember(prefill) { mutableStateOf(prefill?.cpuShares.orEmpty()) }
    var groupAdd by remember(prefill) { mutableStateOf(prefill?.groupAdd.orEmpty()) }
    var logDriver by remember(prefill) { mutableStateOf(prefill?.logDriver.orEmpty()) }
    var logOptions by remember(prefill) { mutableStateOf(prefill?.logOptions.orEmpty()) }
    var healthcheckCommand by remember(prefill) { mutableStateOf(prefill?.healthcheckCommand.orEmpty()) }
    var healthcheckShell by remember(prefill) { mutableStateOf(prefill?.healthcheckShell ?: true) }
    var healthcheckInterval by remember(prefill) { mutableStateOf(prefill?.healthcheckInterval.orEmpty()) }
    var healthcheckTimeout by remember(prefill) { mutableStateOf(prefill?.healthcheckTimeout.orEmpty()) }
    var healthcheckStartPeriod by remember(prefill) { mutableStateOf(prefill?.healthcheckStartPeriod.orEmpty()) }
    var healthcheckRetries by remember(prefill) { mutableStateOf(prefill?.healthcheckRetries.orEmpty()) }
    var networkAliases by remember(prefill) { mutableStateOf(prefill?.networkAliases.orEmpty()) }
    var ipv4Address by remember(prefill) { mutableStateOf(prefill?.ipv4Address.orEmpty()) }
    var tty by remember(prefill) { mutableStateOf(prefill?.tty ?: false) }
    var openStdin by remember(prefill) { mutableStateOf(prefill?.openStdin ?: false) }
    var domainname by remember(prefill) { mutableStateOf(prefill?.domainname.orEmpty()) }
    var macAddress by remember(prefill) { mutableStateOf(prefill?.macAddress.orEmpty()) }
    var exposePorts by remember(prefill) { mutableStateOf(prefill?.exposePorts.orEmpty()) }
    var volumesFrom by remember(prefill) { mutableStateOf(prefill?.volumesFrom.orEmpty()) }
    var cgroupnsMode by remember(prefill) { mutableStateOf(prefill?.cgroupnsMode.orEmpty()) }
    var cpuPeriod by remember(prefill) { mutableStateOf(prefill?.cpuPeriod.orEmpty()) }
    var cpuQuota by remember(prefill) { mutableStateOf(prefill?.cpuQuota.orEmpty()) }
    var cpusetCpus by remember(prefill) { mutableStateOf(prefill?.cpusetCpus.orEmpty()) }
    var cpusetMems by remember(prefill) { mutableStateOf(prefill?.cpusetMems.orEmpty()) }
    var blkioWeight by remember(prefill) { mutableStateOf(prefill?.blkioWeight.orEmpty()) }
    var memorySwappiness by remember(prefill) { mutableStateOf(prefill?.memorySwappiness.orEmpty()) }
    var ulimits by remember(prefill) { mutableStateOf(prefill?.ulimits.orEmpty()) }
    var oomScoreAdj by remember(prefill) { mutableStateOf(prefill?.oomScoreAdj.orEmpty()) }
    var cgroupParent by remember(prefill) { mutableStateOf(prefill?.cgroupParent.orEmpty()) }
    var dnsSearch by remember(prefill) { mutableStateOf(prefill?.dnsSearch.orEmpty()) }
    var dnsOptions by remember(prefill) { mutableStateOf(prefill?.dnsOptions.orEmpty()) }
    var readOnly by remember(prefill) { mutableStateOf(prefill?.readOnly ?: false) }
    var autoRemove by remember(prefill) { mutableStateOf(prefill?.autoRemove ?: false) }
    var privileged by remember(prefill) { mutableStateOf(prefill?.privileged ?: false) }
    var initProcess by remember(prefill) { mutableStateOf(prefill?.initProcess ?: false) }
    var pullIfMissing by remember { mutableStateOf(true) }
    var showAdvanced by remember(prefill) { mutableStateOf(prefill?.hasAdvancedOptions ?: false) }
    var networkMode by remember(prefill) { mutableStateOf(prefill?.networkMode.orEmpty()) }
    var restartPolicy by remember(prefill) { mutableStateOf(prefill?.restartPolicy.orEmpty()) }
    var restartRetries by remember(prefill) { mutableStateOf(prefill?.restartRetries.orEmpty()) }
    var startNow by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val userNetworkSelected = networkMode.isNotBlank() &&
        networkMode != "host" && networkMode != "none" && networkMode != "bridge"
    val reservationValid = memoryReservationMb.isBlank() ||
        ((memoryReservationMb.trim().toLongOrNull() ?: -1L) >= 0L)
    val swapText = memorySwapMb.trim()
    val swapParsed = swapText.toLongOrNull()
    val swapValid = swapText.isBlank() || swapText == "-1" || (swapParsed != null && swapParsed >= 0L)
    val sharesValid = cpuShares.isBlank() ||
        (cpuShares.trim().toLongOrNull()?.let { it == 0L || it in 2L..262144L } == true)
    val intervalValid = healthcheckInterval.isBlank() ||
        ((healthcheckInterval.trim().toIntOrNull() ?: -1) in 0..86400)
    val timeoutValid = healthcheckTimeout.isBlank() ||
        ((healthcheckTimeout.trim().toIntOrNull() ?: -1) in 0..86400)
    val startPeriodValid = healthcheckStartPeriod.isBlank() ||
        ((healthcheckStartPeriod.trim().toIntOrNull() ?: -1) in 0..86400)
    val retriesValid = healthcheckRetries.isBlank() ||
        ((healthcheckRetries.trim().toIntOrNull() ?: -1) in 0..1000)
    val aliasesError = runCatching { parseNetworkAliases(networkAliases) }.exceptionOrNull()?.message
    val aliasesValid = aliasesError == null
    val ipv4Valid = ipv4Address.isBlank() || isValidIpv4Address(ipv4Address)
    val domainnameValid = isValidDomainname(domainname)
    val macValid = isValidMacAddress(macAddress)
    val exposeError = runCatching { parseExposePorts(exposePorts) }.exceptionOrNull()?.message
    val exposeValid = exposeError == null
    val volumesFromError = runCatching { parseVolumesFrom(volumesFrom) }.exceptionOrNull()?.message
    val volumesFromValid = volumesFromError == null
    val cpuPeriodError = runCatching { validateCpuPeriodText(cpuPeriod) }.exceptionOrNull()?.message
    val cpuPeriodValid = cpuPeriodError == null
    val cpuQuotaError = runCatching { validateCpuQuotaText(cpuQuota) }.exceptionOrNull()?.message
    val cpuQuotaValid = cpuQuotaError == null
    val cpusetCpusError = runCatching { validateCpuset(cpusetCpus, "CPU set") }.exceptionOrNull()?.message
    val cpusetCpusValid = cpusetCpusError == null
    val cpusetMemsError = runCatching { validateCpuset(cpusetMems, "memory node set") }.exceptionOrNull()?.message
    val cpusetMemsValid = cpusetMemsError == null
    val blkioWeightError = runCatching { validateBlkioWeightText(blkioWeight) }.exceptionOrNull()?.message
    val blkioWeightValid = blkioWeightError == null
    val swappinessError = runCatching { parseMemorySwappinessText(memorySwappiness) }.exceptionOrNull()?.message
    val swappinessValid = swappinessError == null
    val ulimitsError = runCatching { parseUlimits(ulimits) }.exceptionOrNull()?.message
    val ulimitsValid = ulimitsError == null
    val oomError = runCatching { validateOomScoreAdjText(oomScoreAdj) }.exceptionOrNull()?.message
    val oomValid = oomError == null
    val cgroupParentError = runCatching { validateCgroupParent(cgroupParent) }.exceptionOrNull()?.message
    val cgroupParentValid = cgroupParentError == null
    val dnsSearchError = runCatching { parseDnsSearch(dnsSearch) }.exceptionOrNull()?.message
    val dnsSearchValid = dnsSearchError == null
    val dnsOptionsError = runCatching { parseDnsOptions(dnsOptions) }.exceptionOrNull()?.message
    val dnsOptionsValid = dnsOptionsError == null
    val networkAllowsMac = networkMode != "host" && networkMode != "none" &&
        !networkMode.startsWith("container:")
    val healthcheckHasTiming = healthcheckInterval.isNotBlank() || healthcheckTimeout.isNotBlank() ||
        healthcheckStartPeriod.isNotBlank() || healthcheckRetries.isNotBlank()

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (initialContainer != null) "Duplicate container" else "New container",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (initialContainer != null) {
                    Text(
                        text = "Prefilled from ${initialContainer.name}. Review before creating; " +
                            "DockerDroid-injected mounts and DOCKER_HOST are omitted.",
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { NoticeBanner(it, ErrRed) }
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
                        value = entrypoint,
                        onValueChange = { entrypoint = it },
                        label = { Text("Entrypoint override (optional)") },
                        placeholder = { Text("/usr/bin/my-app --flag") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("Command (optional)") },
                        placeholder = { Text(if (commandShell) "echo hello && sleep 30" else "/app/serve --port 8080") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OverflowRow(spacing = 6.dp) {
                        FilterChip(
                            selected = commandShell,
                            onClick = { commandShell = true },
                            label = { Text("Shell (/bin/sh -c)", fontSize = 12.sp) },
                        )
                        FilterChip(
                            selected = !commandShell,
                            onClick = { commandShell = false },
                            label = { Text("Exec / argv", fontSize = 12.sp) },
                        )
                    }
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
                        label = { Text("Environment (KEY=VALUE per line)") },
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
                    OverflowRow(spacing = 6.dp) {
                        FilterChip(
                            selected = networkMode.isEmpty(),
                            onClick = {
                                networkMode = ""
                                networkAliases = ""
                                ipv4Address = ""
                            },
                            label = { Text("default", fontSize = 12.sp) },
                        )
                        val networkNames = (
                            networks.filter { it.name != "bridge" }.map { it.name } +
                                listOfNotNull(networkMode.takeIf { it.isNotBlank() })
                            ).distinct()
                        networkNames.forEach { netName ->
                            FilterChip(
                                selected = networkMode == netName,
                                onClick = {
                                    networkMode = netName
                                    if (netName == "host" || netName == "none" || netName == "bridge") {
                                        networkAliases = ""
                                        ipv4Address = ""
                                    }
                                    if (netName == "host" || netName == "none") {
                                        macAddress = ""
                                    }
                                },
                                label = { Text(netName, fontSize = 12.sp) },
                            )
                        }
                    }
                    if (userNetworkSelected) {
                        val subnetHint = networks.firstOrNull { it.name == networkMode }
                            ?.ipam
                            ?.firstOrNull { it.subnet.isNotBlank() }
                            ?.subnet
                            .orEmpty()
                        OutlinedTextField(
                            value = networkAliases,
                            onValueChange = { networkAliases = it },
                            label = { Text("Network aliases (comma separated)") },
                            placeholder = { Text("web, api.local") },
                            singleLine = true,
                            isError = !aliasesValid,
                            supportingText = if (!aliasesValid) {
                                { Text(aliasesError.orEmpty(), fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = ipv4Address,
                            onValueChange = { ipv4Address = it.trim() },
                            label = { Text("Static IPv4 (optional)") },
                            placeholder = { Text("172.20.0.10") },
                            supportingText = {
                                Text(
                                    text = when {
                                        !ipv4Valid -> "Enter a valid IPv4 address without a prefix length."
                                        subnetHint.isNotBlank() -> "Leave blank for automatic IPAM · subnet $subnetHint"
                                        else -> "Leave blank for automatic IPAM."
                                    },
                                    fontSize = 10.sp,
                                    color = if (!ipv4Valid) ErrRed else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            singleLine = true,
                            isError = !ipv4Valid,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (networkAllowsMac) {
                        OutlinedTextField(
                            value = macAddress,
                            onValueChange = { macAddress = it },
                            label = { Text("MAC address (optional)") },
                            placeholder = { Text("02:42:ac:11:00:02") },
                            singleLine = true,
                            isError = !macValid,
                            supportingText = if (!macValid) {
                                { Text("Use six colon-separated hex pairs.", fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        text = "Restart policy",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OverflowRow(spacing = 6.dp) {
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
                        Checkbox(checked = openStdin, onCheckedChange = { openStdin = it })
                        Text("Keep STDIN open", fontSize = 13.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = startNow, onCheckedChange = { startNow = it })
                        Text("Start after create", fontSize = 13.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = showAdvanced, onCheckedChange = { showAdvanced = it })
                        Text("Advanced options", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    if (showAdvanced) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = hostname,
                                onValueChange = { hostname = it },
                                label = { Text("Hostname") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = domainname,
                                onValueChange = { domainname = it },
                                label = { Text("Domain name") },
                                placeholder = { Text("example.local") },
                                singleLine = true,
                                isError = !domainnameValid,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OutlinedTextField(
                            value = user,
                            onValueChange = { user = it },
                            label = { Text("User / uid:gid (optional)") },
                            placeholder = { Text("1000:1000") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = exposePorts,
                            onValueChange = { exposePorts = it },
                            label = { Text("Expose ports (guest only, comma separated)") },
                            placeholder = { Text("80, 8000-8002/udp") },
                            isError = !exposeValid,
                            supportingText = if (!exposeValid) {
                                { Text(exposeError.orEmpty(), fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = volumesFrom,
                            onValueChange = { volumesFrom = it },
                            label = { Text("Volumes from (container[:ro|rw] per line)") },
                            placeholder = { Text("data\nbackup:ro") },
                            isError = !volumesFromValid,
                            supportingText = if (!volumesFromValid) {
                                { Text(volumesFromError.orEmpty(), fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = labels,
                            onValueChange = { labels = it },
                            label = { Text("Labels (KEY=VALUE per line)") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = memoryMb,
                                onValueChange = { memoryMb = it.filter(Char::isDigit).take(7) },
                                label = { Text("Memory MB") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = cpuCores,
                                onValueChange = { value ->
                                    cpuCores = value.filter { it.isDigit() || it == '.' }.take(5)
                                },
                                label = { Text("CPUs") },
                                placeholder = { Text("0.5") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = memoryReservationMb,
                                onValueChange = { memoryReservationMb = it.filter(Char::isDigit).take(7) },
                                label = { Text("Reservation MB") },
                                singleLine = true,
                                isError = !reservationValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = memorySwapMb,
                                onValueChange = { value ->
                                    memorySwapMb = if (value.trim() == "-1") "-1"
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
                                value = cpuShares,
                                onValueChange = { cpuShares = it.filter(Char::isDigit).take(6) },
                                label = { Text("CPU shares") },
                                placeholder = { Text("1024") },
                                singleLine = true,
                                isError = !sharesValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = cpuPeriod,
                                onValueChange = { cpuPeriod = it.filter(Char::isDigit).take(7) },
                                label = { Text("CPU period µs") },
                                placeholder = { Text("100000") },
                                singleLine = true,
                                isError = !cpuPeriodValid,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = cpuQuota,
                                onValueChange = { value ->
                                    cpuQuota = if (value.trim() == "-1") "-1"
                                    else value.filter(Char::isDigit).take(8)
                                },
                                label = { Text("CPU quota µs") },
                                placeholder = { Text("-1 unlimited") },
                                singleLine = true,
                                isError = !cpuQuotaValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = blkioWeight,
                                onValueChange = { blkioWeight = it.filter(Char::isDigit).take(4) },
                                label = { Text("Block I/O weight") },
                                placeholder = { Text("10–1000") },
                                singleLine = true,
                                isError = !blkioWeightValid,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = cpusetCpus,
                                onValueChange = { cpusetCpus = it },
                                label = { Text("CPUs allowed") },
                                placeholder = { Text("0-1,4") },
                                singleLine = true,
                                isError = !cpusetCpusValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = cpusetMems,
                                onValueChange = { cpusetMems = it },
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
                                value = memorySwappiness,
                                onValueChange = { value ->
                                    memorySwappiness = if (value.trim() == "-1") "-1"
                                    else value.filter(Char::isDigit).take(3)
                                },
                                label = { Text("Memory swappiness") },
                                placeholder = { Text("-1 default, 0–100") },
                                singleLine = true,
                                isError = !swappinessValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = groupAdd,
                                onValueChange = { groupAdd = it },
                                label = { Text("Supplementary groups") },
                                placeholder = { Text("audio, 1000") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = oomScoreAdj,
                                onValueChange = { value ->
                                    val trimmed = value.trim()
                                    oomScoreAdj = if (trimmed == "-") {
                                        "-"
                                    } else if (trimmed.startsWith("-")) {
                                        "-" + trimmed.drop(1).filter(Char::isDigit).take(4)
                                    } else {
                                        trimmed.filter(Char::isDigit).take(4)
                                    }
                                },
                                label = { Text("OOM score adj") },
                                placeholder = { Text("-1000 to 1000") },
                                singleLine = true,
                                isError = !oomValid,
                                supportingText = if (!oomValid) {
                                    { Text(oomError.orEmpty(), fontSize = 10.sp) }
                                } else {
                                    null
                                },
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = cgroupParent,
                                onValueChange = { cgroupParent = it },
                                label = { Text("Cgroup parent (optional)") },
                                placeholder = { Text("docker.slice") },
                                singleLine = true,
                                isError = !cgroupParentValid,
                                supportingText = if (!cgroupParentValid) {
                                    { Text(cgroupParentError.orEmpty(), fontSize = 10.sp) }
                                } else {
                                    null
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OutlinedTextField(
                            value = ulimits,
                            onValueChange = { ulimits = it },
                            label = { Text("Ulimits (name=soft[:hard] per line)") },
                            placeholder = { Text("nofile=1024:2048\nnproc=512") },
                            isError = !ulimitsValid,
                            supportingText = if (!ulimitsValid) {
                                { Text(ulimitsError.orEmpty(), fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = logDriver,
                            onValueChange = { logDriver = it },
                            label = { Text("Log driver (optional)") },
                            placeholder = { Text("json-file, local, journald") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = logOptions,
                            onValueChange = { logOptions = it },
                            label = { Text("Log options (KEY=VALUE per line)") },
                            placeholder = { Text("max-size=10m\nmax-file=3") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "Healthcheck",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = healthcheckCommand,
                            onValueChange = { healthcheckCommand = it },
                            label = { Text("Healthcheck command (optional)") },
                            placeholder = { Text("curl -f http://localhost/ || exit 1") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OverflowRow(spacing = 6.dp) {
                            FilterChip(
                                selected = healthcheckShell,
                                onClick = { healthcheckShell = true },
                                label = { Text("CMD-SHELL", fontSize = 12.sp) },
                            )
                            FilterChip(
                                selected = !healthcheckShell,
                                onClick = { healthcheckShell = false },
                                label = { Text("CMD / argv", fontSize = 12.sp) },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = healthcheckInterval,
                                onValueChange = { healthcheckInterval = it.filter(Char::isDigit).take(5) },
                                label = { Text("Interval s") },
                                placeholder = { Text("30") },
                                singleLine = true,
                                isError = !intervalValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = healthcheckTimeout,
                                onValueChange = { healthcheckTimeout = it.filter(Char::isDigit).take(5) },
                                label = { Text("Timeout s") },
                                placeholder = { Text("5") },
                                singleLine = true,
                                isError = !timeoutValid,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = healthcheckStartPeriod,
                                onValueChange = { healthcheckStartPeriod = it.filter(Char::isDigit).take(5) },
                                label = { Text("Start period s") },
                                placeholder = { Text("10") },
                                singleLine = true,
                                isError = !startPeriodValid,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = healthcheckRetries,
                                onValueChange = { healthcheckRetries = it.filter(Char::isDigit).take(4) },
                                label = { Text("Retries") },
                                placeholder = { Text("3") },
                                singleLine = true,
                                isError = !retriesValid,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OutlinedTextField(
                            value = capAdd,
                            onValueChange = { capAdd = it },
                            label = { Text("Add capabilities (comma separated)") },
                            placeholder = { Text("NET_ADMIN, SYS_TIME") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = capDrop,
                            onValueChange = { capDrop = it },
                            label = { Text("Drop capabilities (comma separated)") },
                            placeholder = { Text("ALL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = pidsLimit,
                            onValueChange = { pidsLimit = it.filter(Char::isDigit).take(7) },
                            label = { Text("PIDs limit (optional)") },
                            placeholder = { Text("256") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = extraHosts,
                            onValueChange = { extraHosts = it },
                            label = { Text("Extra hosts (host:ip per line)") },
                            placeholder = { Text("api.local:10.0.0.5\nhost.docker.internal:host-gateway") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = dns,
                            onValueChange = { dns = it },
                            label = { Text("DNS servers (comma separated)") },
                            placeholder = { Text("1.1.1.1, 8.8.8.8") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = dnsSearch,
                            onValueChange = { dnsSearch = it },
                            label = { Text("DNS search domains (comma separated)") },
                            placeholder = { Text("example.local, corp.internal") },
                            singleLine = true,
                            isError = !dnsSearchValid,
                            supportingText = if (!dnsSearchValid) {
                                { Text(dnsSearchError.orEmpty(), fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = dnsOptions,
                            onValueChange = { dnsOptions = it },
                            label = { Text("DNS options (comma separated)") },
                            placeholder = { Text("ndots:2, edns0") },
                            singleLine = true,
                            isError = !dnsOptionsValid,
                            supportingText = if (!dnsOptionsValid) {
                                { Text(dnsOptionsError.orEmpty(), fontSize = 10.sp) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sysctls,
                            onValueChange = { sysctls = it },
                            label = { Text("Sysctls (KEY=VALUE per line)") },
                            placeholder = { Text("net.ipv4.ip_forward=1") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = tmpfs,
                            onValueChange = { tmpfs = it },
                            label = { Text("Tmpfs mounts (path[=options] per line)") },
                            placeholder = { Text("/tmp=size=64m,rw") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = devices,
                            onValueChange = { devices = it },
                            label = { Text("Devices (host:container[:rwm] per line)") },
                            placeholder = { Text("/dev/ttyUSB0:/dev/ttyUSB0:rw") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = securityOpt,
                            onValueChange = { securityOpt = it },
                            label = { Text("Security options (comma or newline separated)") },
                            placeholder = { Text("no-new-privileges:true") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "Cgroup namespace",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OverflowRow(spacing = 6.dp) {
                            listOf("" to "default", "private" to "private", "host" to "host").forEach { (value, label) ->
                                FilterChip(
                                    selected = cgroupnsMode == value,
                                    onClick = { cgroupnsMode = value },
                                    label = { Text(label, fontSize = 12.sp) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = ipcMode,
                            onValueChange = { ipcMode = it },
                            label = { Text("IPC mode (optional)") },
                            placeholder = { Text("host, private, shareable, container:name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = pidMode,
                            onValueChange = { pidMode = it },
                            label = { Text("PID mode (optional)") },
                            placeholder = { Text("host, container:name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = utsMode,
                            onValueChange = { utsMode = it },
                            label = { Text("UTS mode (optional)") },
                            placeholder = { Text("host") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = shmMb,
                            onValueChange = { shmMb = it.filter(Char::isDigit).take(7) },
                            label = { Text("Shared memory MB (optional)") },
                            placeholder = { Text("64") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = stopSignal,
                                onValueChange = { stopSignal = it },
                                label = { Text("Stop signal") },
                                placeholder = { Text("SIGTERM") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = stopTimeout,
                                onValueChange = { stopTimeout = it.filter(Char::isDigit).take(5) },
                                label = { Text("Stop timeout s") },
                                placeholder = { Text("10") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = pullIfMissing, onCheckedChange = { pullIfMissing = it })
                            Text("Pull image if missing", fontSize = 13.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = readOnly, onCheckedChange = { readOnly = it })
                            Text("Read-only root filesystem", fontSize = 13.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = autoRemove, onCheckedChange = { autoRemove = it })
                            Text("Auto-remove when stopped", fontSize = 13.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = initProcess, onCheckedChange = { initProcess = it })
                            Text("Run docker-init as PID 1", fontSize = 13.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = privileged, onCheckedChange = { privileged = it })
                            Text("Privileged (full host devices/capabilities)", fontSize = 13.sp, color = ErrRed)
                        }
                    }
                }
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
                            if ((memoryMb.isNotBlank() && memoryMb.toLongOrNull() == null) ||
                                (cpuCores.isNotBlank() && cpuCores.toDoubleOrNull() == null)
                            ) {
                                throw IllegalArgumentException("Invalid memory or CPU limit")
                            }
                            if (!reservationValid) throw IllegalArgumentException("Invalid memory reservation")
                            if (!swapValid) throw IllegalArgumentException("Invalid memory swap")
                            if (!sharesValid) {
                                throw IllegalArgumentException("CPU shares must be 0 or between 2 and 262144")
                            }
                            if (!intervalValid || !timeoutValid || !startPeriodValid || !retriesValid) {
                                throw IllegalArgumentException(
                                    "Healthcheck timing must use 0-86400 seconds and 0-1000 retries"
                                )
                            }
                            if (!aliasesValid) {
                                throw IllegalArgumentException(aliasesError.orEmpty())
                            }
                            if (!ipv4Valid) throw IllegalArgumentException("Invalid static IPv4 address")
                            if (!domainnameValid) {
                                throw IllegalArgumentException(
                                    "Domain name must start with a letter or digit and use letters, digits, '.' or '-'"
                                )
                            }
                            if (!macValid) {
                                throw IllegalArgumentException(
                                    "MAC address must use six colon-separated hex pairs (for example 02:42:ac:11:00:02)"
                                )
                            }
                            val exposeList = parseExposePorts(exposePorts)
                            val volumesFromList = parseVolumesFrom(volumesFrom)
                            val parsedCpuPeriod = validateCpuPeriodText(cpuPeriod)
                            val parsedCpuQuota = validateCpuQuotaText(cpuQuota)
                            val normalizedCpusetCpus = validateCpuset(cpusetCpus, "CPU set")
                            val normalizedCpusetMems = validateCpuset(cpusetMems, "memory node set")
                            val parsedBlkioWeight = validateBlkioWeightText(blkioWeight)
                            val parsedSwappiness = parseMemorySwappinessText(memorySwappiness)
                            val ulimitList = parseUlimits(ulimits)
                            val parsedOomScoreAdj = validateOomScoreAdjText(oomScoreAdj)
                            val normalizedCgroupParent = validateCgroupParent(cgroupParent)
                            val dnsSearchList = parseDnsSearch(dnsSearch)
                            val dnsOptionsList = parseDnsOptions(dnsOptions)
                            if (pidsLimit.isNotBlank() && (pidsLimit.toLongOrNull() ?: 0L) <= 0L) {
                                throw IllegalArgumentException("PIDs limit must be a positive number")
                            }
                            val memoryLimitMb = memoryMb.toLongOrNull() ?: 0L
                            val reservationMb = memoryReservationMb.toLongOrNull() ?: 0L
                            if (memoryLimitMb > 0 && reservationMb > memoryLimitMb) {
                                throw IllegalArgumentException("Memory reservation cannot exceed the memory limit")
                            }
                            val swapMb = swapText.toLongOrNull() ?: 0L
                            if (swapMb > 0 && memoryLimitMb == 0L) {
                                throw IllegalArgumentException("Set a memory limit when setting memory swap")
                            }
                            if (swapMb > 0 && memoryLimitMb > 0 && swapMb < memoryLimitMb) {
                                throw IllegalArgumentException(
                                    "Memory swap must be at least the memory limit (or -1 for unlimited)"
                                )
                            }
                            val healthcheckTest = buildHealthcheckTest(healthcheckCommand, healthcheckShell)
                            if (healthcheckCommand.isBlank() && healthcheckHasTiming) {
                                throw IllegalArgumentException("Add a healthcheck command or clear its timing fields")
                            }
                            val logOptionMap = parseKeyValueLines(logOptions, "Log options")
                            if (logDriver.isBlank() && logOptionMap.isNotEmpty()) {
                                throw IllegalArgumentException("Set a log driver before adding log options")
                            }
                            val groupList = parseStringList(groupAdd)
                            val aliasList = parseNetworkAliases(networkAliases)
                            val staticIp = ipv4Address.trim()
                            val entryTokens = if (entrypoint.isBlank()) emptyList() else splitCommandTokens(entrypoint.trim())
                            val commandTokens = if (command.isBlank()) {
                                emptyList()
                            } else if (commandShell) {
                                listOf("/bin/sh", "-c", command)
                            } else {
                                splitCommandTokens(command.trim())
                            }
                            val labelMap = parseKeyValueLines(labels, "Labels")
                            val envList = parseKeyValueLines(env, "Environment").entries
                                .map { "${it.key}=${it.value}" }
                            val req = JSONObject()
                                .put("image", image.trim())
                                .put("pullIfMissing", pullIfMissing)
                                .put("tty", tty)
                                .put("openStdin", openStdin)
                            if (name.isNotBlank()) req.put("name", name.trim())
                            if (workdir.isNotBlank()) req.put("workdir", workdir.trim())
                            if (hostname.isNotBlank()) req.put("hostname", hostname.trim())
                            if (domainname.isNotBlank()) req.put("domainname", domainname.trim())
                            if (user.isNotBlank()) req.put("user", user.trim())
                            if (networkMode.isNotBlank()) req.put("networkMode", networkMode)
                            if (networkAllowsMac && macAddress.isNotBlank()) {
                                req.put("macAddress", macAddress.trim())
                            }
                            if (exposeList.isNotEmpty()) req.put("expose", JSONArray(exposeList))
                            if (volumesFromList.isNotEmpty()) req.put("volumesFrom", JSONArray(volumesFromList))
                            if (cgroupnsMode.isNotBlank()) req.put("cgroupnsMode", cgroupnsMode)
                            if (parsedCpuPeriod > 0) req.put("cpuPeriod", parsedCpuPeriod)
                            if (parsedCpuQuota != 0L) req.put("cpuQuota", parsedCpuQuota)
                            if (normalizedCpusetCpus.isNotEmpty()) req.put("cpusetCpus", normalizedCpusetCpus)
                            if (normalizedCpusetMems.isNotEmpty()) req.put("cpusetMems", normalizedCpusetMems)
                            if (parsedBlkioWeight > 0) req.put("blkioWeight", parsedBlkioWeight)
                            if (parsedSwappiness != null) req.put("memorySwappiness", parsedSwappiness)
                            if (ulimitList.isNotEmpty()) {
                                val arr = JSONArray()
                                ulimitList.forEach { item ->
                                    arr.put(
                                        JSONObject()
                                            .put("name", item.name)
                                            .put("soft", item.soft)
                                            .put("hard", item.hard)
                                    )
                                }
                                req.put("ulimits", arr)
                            }
                            if (parsedOomScoreAdj != null) req.put("oomScoreAdj", parsedOomScoreAdj)
                            if (normalizedCgroupParent.isNotEmpty()) {
                                req.put("cgroupParent", normalizedCgroupParent)
                            }
                            if (restartPolicy.isNotBlank()) {
                                val policy = if (restartPolicy == "on-failure" && restartRetries.isNotBlank()) {
                                    "on-failure:${restartRetries.trim()}"
                                } else {
                                    restartPolicy
                                }
                                req.put("restartPolicy", policy)
                            }
                            if (readOnly) req.put("readOnlyRootfs", true)
                            if (autoRemove) req.put("autoRemove", true)
                            if (privileged) req.put("privileged", true)
                            if (initProcess) req.put("init", true)
                            memoryMb.toLongOrNull()?.let { if (it > 0) req.put("memoryBytes", it * 1024 * 1024) }
                            cpuCores.toDoubleOrNull()?.let { cores ->
                                if (cores > 0) req.put("nanoCpus", (cores * 1_000_000_000.0).toLong())
                            }
                            val addedCaps = parseStringList(capAdd)
                            if (addedCaps.isNotEmpty()) req.put("capAdd", JSONArray(addedCaps))
                            val droppedCaps = parseStringList(capDrop)
                            if (droppedCaps.isNotEmpty()) req.put("capDrop", JSONArray(droppedCaps))
                            pidsLimit.toLongOrNull()?.let { if (it > 0) req.put("pidsLimit", it) }
                            val hostEntries = parseStringList(extraHosts)
                            if (hostEntries.isNotEmpty()) req.put("extraHosts", JSONArray(hostEntries))
                            val dnsServers = parseStringList(dns)
                            if (dnsServers.isNotEmpty()) req.put("dns", JSONArray(dnsServers))
                            if (dnsSearchList.isNotEmpty()) req.put("dnsSearch", JSONArray(dnsSearchList))
                            if (dnsOptionsList.isNotEmpty()) req.put("dnsOptions", JSONArray(dnsOptionsList))
                            val sysctlMap = parseKeyValueLines(sysctls, "Sysctls")
                            if (sysctlMap.isNotEmpty()) req.put("sysctls", JSONObject(sysctlMap))
                            val tmpfsMap = parseTmpfsLines(tmpfs)
                            if (tmpfsMap.isNotEmpty()) req.put("tmpfs", JSONObject(tmpfsMap))
                            val deviceList = parseStringList(devices)
                            if (deviceList.isNotEmpty()) req.put("devices", JSONArray(deviceList))
                            val securityList = parseStringList(securityOpt)
                            if (securityList.isNotEmpty()) req.put("securityOpt", JSONArray(securityList))
                            if (ipcMode.isNotBlank()) req.put("ipcMode", ipcMode.trim())
                            if (pidMode.isNotBlank()) req.put("pidMode", pidMode.trim())
                            if (utsMode.isNotBlank()) req.put("utsMode", utsMode.trim())
                            shmMb.toLongOrNull()?.let { if (it > 0) req.put("shmSizeBytes", it * 1024 * 1024) }
                            if (reservationMb > 0) req.put("memoryReservationBytes", reservationMb * 1024 * 1024)
                            when {
                                swapMb == -1L -> req.put("memorySwapBytes", -1L)
                                swapMb > 0 -> req.put("memorySwapBytes", swapMb * 1024 * 1024)
                            }
                            cpuShares.toLongOrNull()?.let { if (it >= 2) req.put("cpuShares", it) }
                            if (groupList.isNotEmpty()) req.put("groupAdd", JSONArray(groupList))
                            if (logDriver.isNotBlank()) req.put("logDriver", logDriver.trim())
                            if (logOptionMap.isNotEmpty()) req.put("logOptions", JSONObject(logOptionMap))
                            if (healthcheckTest.isNotEmpty()) {
                                val hc = JSONObject().put("test", JSONArray(healthcheckTest))
                                healthcheckInterval.toIntOrNull()?.let { if (it > 0) hc.put("intervalSeconds", it) }
                                healthcheckTimeout.toIntOrNull()?.let { if (it > 0) hc.put("timeoutSeconds", it) }
                                healthcheckStartPeriod.toIntOrNull()?.let { if (it > 0) hc.put("startPeriodSeconds", it) }
                                healthcheckRetries.toIntOrNull()?.let { if (it > 0) hc.put("retries", it) }
                                req.put("healthcheck", hc)
                            }
                            if (aliasList.isNotEmpty()) req.put("networkAliases", JSONArray(aliasList))
                            if (staticIp.isNotBlank()) req.put("ipv4Address", staticIp)
                            if (stopSignal.isNotBlank()) req.put("stopSignal", stopSignal.trim())
                            stopTimeout.toIntOrNull()?.let { if (it > 0) req.put("stopTimeout", it) }
                            val bindList = binds.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            if (bindList.isNotEmpty()) req.put("binds", JSONArray(bindList))
                            val portList = ports.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            if (portList.isNotEmpty()) req.put("ports", JSONArray(portList))
                            if (envList.isNotEmpty()) req.put("env", JSONArray(envList))
                            if (labelMap.isNotEmpty()) req.put("labels", JSONObject(labelMap))
                            if (entryTokens.isNotEmpty()) {
                                req.put("overrideEntrypoint", true)
                                req.put("entrypoint", JSONArray(entryTokens))
                            }
                            if (commandTokens.isNotEmpty()) {
                                req.put("overrideCmd", true)
                                req.put("cmd", JSONArray(commandTokens))
                            }
                            val createdName = withContext(Dispatchers.IO) {
                                val c = api.createContainer(req)
                                if (startNow) api.startContainer(c.id)
                                c.name
                            }
                            onCreated(createdName.ifBlank { name.trim().ifBlank { image.trim() } })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Creating…" else "Create") }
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
    onCreated: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var driver by remember { mutableStateOf("local") }
    var options by remember { mutableStateOf("") }
    var labels by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val trimmedName = name.trim()
    val nameValid = volumeNameRegex.matches(trimmedName)

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("New volume", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { NoticeBanner(it, ErrRed) }
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = showAdvanced, onCheckedChange = { showAdvanced = it })
                        Text("Driver options & labels", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    if (showAdvanced) {
                        OutlinedTextField(
                            value = options,
                            onValueChange = { options = it },
                            label = { Text("Driver options (KEY=VALUE per line)") },
                            placeholder = { Text("type=nfs\no=addr=10.0.0.2") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = labels,
                            onValueChange = { labels = it },
                            label = { Text("Labels (KEY=VALUE per line)") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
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
                            val optionMap = parseKeyValueLines(options, "Driver options")
                            val labelMap = parseKeyValueLines(labels, "Labels")
                            withContext(Dispatchers.IO) {
                                api.createVolume(
                                    name = trimmedName,
                                    driver = driver.trim().ifBlank { "local" },
                                    options = optionMap,
                                    labels = labelMap,
                                )
                            }
                            onCreated(trimmedName)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Creating…" else "Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@Composable
private fun CreateNetworkDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var driver by remember { mutableStateOf("bridge") }
    var subnet by remember { mutableStateOf("") }
    var gateway by remember { mutableStateOf("") }
    var ipRange by remember { mutableStateOf("") }
    var options by remember { mutableStateOf("") }
    var labels by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var internal by remember { mutableStateOf(false) }
    var attachable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val trimmedName = name.trim()
    val trimmedSubnet = subnet.trim()
    val trimmedGateway = gateway.trim()
    val trimmedIpRange = ipRange.trim()
    val nameValid = networkNameRegex.matches(trimmedName)
    val needsSubnet = (trimmedGateway.isNotEmpty() || trimmedIpRange.isNotEmpty()) && trimmedSubnet.isEmpty()

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("New network", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { NoticeBanner(it, ErrRed) }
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
                    OverflowRow(spacing = 6.dp) {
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
                        isError = needsSubnet,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = gateway,
                        onValueChange = { gateway = it },
                        label = { Text("Gateway (optional)") },
                        placeholder = { Text("172.20.0.1") },
                        singleLine = true,
                        isError = needsSubnet,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ipRange,
                        onValueChange = { ipRange = it },
                        label = { Text("IP range (optional)") },
                        placeholder = { Text("172.20.5.0/24") },
                        singleLine = true,
                        isError = needsSubnet,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (needsSubnet) {
                        Text(
                            text = "Set a subnet to use a custom gateway or IP range.",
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = showAdvanced, onCheckedChange = { showAdvanced = it })
                        Text("Driver options & labels", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    if (showAdvanced) {
                        OutlinedTextField(
                            value = options,
                            onValueChange = { options = it },
                            label = { Text("Options (KEY=VALUE per line)") },
                            placeholder = {
                                Text(
                                    if (driver == "macvlan") {
                                        "parent=wlan0"
                                    } else {
                                        "com.docker.network.bridge.name=br-app"
                                    }
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = labels,
                            onValueChange = { labels = it },
                            label = { Text("Labels (KEY=VALUE per line)") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && nameValid && !needsSubnet,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val optionMap = parseKeyValueLines(options, "Options")
                            val labelMap = parseKeyValueLines(labels, "Labels")
                            withContext(Dispatchers.IO) {
                                api.createNetwork(
                                    name = trimmedName,
                                    driver = driver,
                                    internal = internal,
                                    attachable = attachable,
                                    subnet = trimmedSubnet,
                                    gateway = trimmedGateway,
                                    ipRange = trimmedIpRange,
                                    options = optionMap,
                                    labels = labelMap,
                                )
                            }
                            onCreated(trimmedName)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Creating…" else "Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}
