package com.github.yeicor.dockerdroid

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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

fun diagnosticsReport(info: EngineInfo): String = buildString {
    appendLine("DockerDroid diagnostics")
    appendLine("Engine: ${info.version}")
    appendLine("OS/arch: ${info.operatingSystem}/${info.architecture}")
    appendLine(
        "Containers: ${info.runningContainers} running, ${info.stoppedContainers} stopped · " +
            "${formatCount(info.images, "image")} · ${formatCount(info.volumes, "volume")}"
    )
    appendLine(
        "Storage: ${formatBytes(info.storageFreeBytes)} free of ${formatBytes(info.storageTotalBytes)}"
    )
    for (check in info.checks) {
        val tag = when {
            check.isFailure -> "[fail]"
            check.isWarning -> "[warn]"
            else -> "[ok]"
        }
        appendLine("$tag ${check.name}: ${check.detail}")
        if (check.isFailure && check.fix.isNotBlank()) {
            appendLine("  fix: ${check.fix}")
        } else if (check.isWarning && check.fix.isNotBlank()) {
            appendLine("  note: ${check.fix}")
        }
    }
}

private fun engineStatusColor(status: EngineStatus): Color = when (status) {
    is EngineStatus.Running -> OkGreen
    is EngineStatus.Starting, is EngineStatus.Stopping -> WarnAmber
    is EngineStatus.Error -> ErrRed
    EngineStatus.Stopped -> DimText
}

@Composable
private fun EngineHeroCard(
    status: EngineStatus,
    versionMeta: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit = {},
) {
    val color = engineStatusColor(status)
    val title = when (status) {
        is EngineStatus.Running -> "Running"
        is EngineStatus.Starting -> "Starting…"
        is EngineStatus.Stopping -> "Stopping…"
        is EngineStatus.Error -> "Error"
        EngineStatus.Stopped -> "Stopped"
    }
    val detail = when (status) {
        is EngineStatus.Running -> ""
        is EngineStatus.Starting -> "Launching the Docker daemon…"
        is EngineStatus.Stopping -> "Stopping containers and the Docker daemon…"
        is EngineStatus.Error -> status.message.ifBlank { "Docker failed to start." }
        EngineStatus.Stopped -> "Start the engine to run containers and tools."
    }
    val transitioning = status is EngineStatus.Starting || status is EngineStatus.Stopping

    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier.background(
                Brush.linearGradient(
                    listOf(
                        color.copy(alpha = 0.16f),
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.surface,
                    )
                )
            )
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(color.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (transitioning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = color,
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(color),
                            )
                        }
                    }
                    Text(
                        text = "Docker Engine",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = title,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (status is EngineStatus.Stopped) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            color
                        },
                    )
                }
                if (versionMeta.isNotBlank()) {
                    Text(
                        text = versionMeta,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = if (status is EngineStatus.Error) ErrRed else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when (status) {
                    EngineStatus.Stopped, is EngineStatus.Error -> ActionButton(
                        text = if (status is EngineStatus.Error) "Retry engine" else "Start engine",
                        onClick = onStart,
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    is EngineStatus.Running, is EngineStatus.Starting -> Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (status is EngineStatus.Running) {
                            ActionButton(
                                text = "Restart",
                                onClick = onRestart,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        ActionButton(
                            text = "Stop engine",
                            onClick = onStop,
                            color = ErrRed,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    is EngineStatus.Stopping -> ActionButton(
                        text = "Stopping…",
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
fun DashboardScreen(
    status: EngineStatus,
    onOpenImages: () -> Unit = {},
    onOpenContainers: (ResourceSection) -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updateState by AppUpdater.state.collectAsState()
    var info by remember { mutableStateOf<EngineInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var usage by remember { mutableStateOf<SystemUsage?>(null) }
    var usageError by remember { mutableStateOf<String?>(null) }
    var usageLoading by remember { mutableStateOf(false) }
    var usageHandshake by remember { mutableStateOf<Handshake?>(null) }
    var usageRefresh by remember { mutableStateOf(0) }
    var showPruneBuild by remember { mutableStateOf(false) }
    var pruneBuildAll by remember { mutableStateOf(false) }
    var pruneKeepMb by remember { mutableStateOf("") }
    var pruneBusy by remember { mutableStateOf(false) }
    var pruneError by remember { mutableStateOf<String?>(null) }
    var pruneNotice by remember { mutableStateOf<String?>(null) }
    var confirmRestart by remember { mutableStateOf(false) }
    var showSystemPrune by remember { mutableStateOf(false) }
    var pruneContainers by remember { mutableStateOf(true) }
    var pruneImages by remember { mutableStateOf(true) }
    var pruneNetworks by remember { mutableStateOf(true) }
    var pruneBuild by remember { mutableStateOf(true) }
    var pruneVolumes by remember { mutableStateOf(false) }
    var systemPruneBusy by remember { mutableStateOf(false) }
    var systemPruneError by remember { mutableStateOf<String?>(null) }
    var events by remember { mutableStateOf<List<DockerEvent>>(emptyList()) }
    var eventsError by remember { mutableStateOf<String?>(null) }
    var eventsLoading by remember { mutableStateOf(false) }
    var eventsRefresh by remember { mutableStateOf(0) }
    var activityWindowMinutes by remember { mutableStateOf(60) }
    var showActivity by remember { mutableStateOf(false) }

    LaunchedEffect(status, usageRefresh) {
        val running = status as? EngineStatus.Running
        if (running == null) {
            usage = null
            usageError = null
            usageLoading = false
            usageHandshake = null
            return@LaunchedEffect
        }
        if (usageHandshake != running.handshake) {
            usage = null
            usageError = null
            usageHandshake = running.handshake
        }
        usageLoading = true
        val api = EngineApi(running.handshake)
        while (isActive) {
            try {
                usage = withContext(Dispatchers.IO) { api.systemDf() }
                usageError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                usageError = e.message ?: e.toString()
            } finally {
                usageLoading = false
            }
            delay(15000)
        }
    }

    LaunchedEffect(status) {
        pruneNotice = null
        val running = status as? EngineStatus.Running
        if (running == null) {
            info = null
            error = null
            return@LaunchedEffect
        }
        info = null
        error = null
        val api = EngineApi(running.handshake)
        while (isActive) {
            try {
                val value = withContext(Dispatchers.IO) { api.info() }
                info = value
                EngineController.cachedInfo = value
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(3000)
        }
    }

    LaunchedEffect(status, eventsRefresh, activityWindowMinutes) {
        val running = status as? EngineStatus.Running
        if (running == null) {
            events = emptyList()
            eventsError = null
            eventsLoading = false
            return@LaunchedEffect
        }
        val api = EngineApi(running.handshake)
        eventsLoading = true
        while (isActive) {
            try {
                val since = System.currentTimeMillis() / 1000L - activityWindowMinutes * 60L
                val loaded = withContext(Dispatchers.IO) {
                    api.events(sinceSeconds = since, limit = 200)
                }
                events = loaded
                eventsError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                eventsError = e.message ?: e.toString()
            } finally {
                eventsLoading = false
            }
            delay(5000)
        }
    }

    val appVersion = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }
    val versionMeta = buildList {
        if (appVersion.isNotBlank()) add("App $appVersion")
        val handshake = (status as? EngineStatus.Running)?.handshake
        if (handshake != null) {
            val docker = knownVersion(handshake.version)
                ?.substringBefore(" (")
                ?.substringBefore(" ·")
                ?.substringBefore(" -")
                ?.trim()
                .orEmpty()
            if (docker.isNotBlank()) {
                add(if (docker.startsWith("Docker", ignoreCase = true)) docker else "Docker $docker")
            }
            knownVersion(handshake.apiVersion)?.let { add("API $it") }
        }
        info?.let { i ->
            val arch = i.architecture.trim().substringBefore(" (")
            if (arch.isNotBlank()) add(arch)
        }
    }.joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ScreenHeader("DockerDroid Engine")

        val updateRelease = updateState.release
        if (updateRelease != null &&
            (updateState.phase == UpdatePhase.AVAILABLE || updateState.phase == UpdatePhase.READY)
        ) {
            val updateText = if (updateState.phase == UpdatePhase.READY) {
                "DockerDroid ${updateRelease.tag} downloaded — open Settings → Updates to install"
            } else {
                "DockerDroid ${updateRelease.tag} is available — open Settings → Updates"
            }
            NoticeBanner(
                text = updateText,
                color = WarnAmber,
                modifier = Modifier.clickable(onClick = onOpenSettings),
            )
        }

        EngineHeroCard(
            status = status,
            versionMeta = versionMeta,
            onStart = { EngineService.start(context) },
            onStop = { EngineController.requestStopConfirmation() },
            onRestart = { confirmRestart = true },
        )

        error?.let {
            NoticeBanner("Refresh error: $it", ErrRed)
        }

        pruneNotice?.let { NoticeBanner(it, OkGreen) }
        usageError?.let { NoticeBanner("Disk usage unavailable: $it", ErrRed) }

        if (status is EngineStatus.Running) {
            info?.let { i ->
                SectionCard("Overview") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatTile(
                            label = "Containers",
                            value = "${i.runningContainers}/${i.runningContainers + i.stoppedContainers} running",
                            modifier = Modifier.weight(1f),
                            onClick = { onOpenContainers(ResourceSection.Containers) },
                        )
                        StatTile(
                            label = "Images",
                            value = i.images.toString(),
                            modifier = Modifier.weight(1f),
                            onClick = onOpenImages,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatTile(
                            label = "Volumes",
                            value = i.volumes.toString(),
                            modifier = Modifier.weight(1f),
                            onClick = { onOpenContainers(ResourceSection.Volumes) },
                        )
                        StatTile(
                            label = "Free storage",
                            value = formatBytes(i.storageFreeBytes),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            } ?: SectionCard("Overview") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        "Reading Docker state…",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            CollapsibleCard(
                title = "Recent activity",
                trailing = {
                    when {
                        eventsError != null -> SmallTag("error", ErrRed)
                        events.isNotEmpty() -> SmallTag(
                            text = "${events.size} event${if (events.size == 1) "" else "s"}",
                            color = AccentBlue,
                        )
                        else -> SmallTag("idle", DimText)
                    }
                },
            ) {
                ActionStrip(
                    actions = listOf(
                        ActionItem(
                            label = if (eventsLoading) "Refreshing…" else "Refresh",
                            enabled = !eventsLoading,
                            onClick = { eventsRefresh++ },
                        ),
                        ActionItem(
                            label = "View all",
                            color = AccentBlue,
                            onClick = { showActivity = true },
                        ),
                        ActionItem(
                            label = "Share",
                            enabled = events.isNotEmpty(),
                            onClick = {
                                shareText(context, "Docker activity", dockerEventsReport(events))
                            },
                        ),
                    ),
                )
                if (eventsLoading && events.isEmpty()) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                eventsError?.let {
                    NoticeBanner("Activity unavailable: $it", ErrRed)
                }
                if (events.isEmpty()) {
                    Text(
                        text = "No events in the last ${eventWindowLabel(activityWindowMinutes)}.",
                        fontSize = 12.sp,
                        color = DimText,
                    )
                } else {
                    events.take(5).forEach { event -> DockerEventRow(event) }
                    if (events.size > 5) {
                        Text(
                            text = "Showing 5 of ${events.size}. Use View all for filters and more.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (usage == null && usageLoading) {
                SectionCard("Disk usage") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            "Checking disk usage…",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            usage?.let { u ->
                SectionCard(
                    title = "Disk usage",
                    trailing = {
                        SmallTag(
                            text = if (usageLoading) "Refreshing…" else "${formatBytes(u.totalBytes)} used",
                            color = AccentBlue,
                        )
                    },
                ) {
                    if (usageLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatTile(
                            label = "Images (${u.images})",
                            value = formatBytes(u.imageBytes),
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            label = "Containers (${u.containers})",
                            value = formatBytes(u.containerBytes),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatTile(
                            label = "Volumes (${u.volumes})",
                            value = formatBytes(u.volumeBytes),
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            label = "Build cache (${u.buildCache})",
                            value = formatBytes(u.buildCacheBytes),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (u.layersSize > 0) {
                        KV("Image layers", formatBytes(u.layersSize))
                    }
                    ActionBar(
                        actions = listOf(
                            ActionItem(
                                label = if (usageLoading) "Refreshing…" else "Refresh",
                                enabled = !usageLoading,
                                onClick = { usageRefresh++ },
                            ),
                            ActionItem(
                                label = "Browse files",
                                color = AccentBlue,
                                onClick = { openDockerFiles(context) },
                            ),
                        ),
                        overflow = listOf(
                            ActionItem(
                                label = "Prune unused",
                                color = WarnAmber,
                                onClick = {
                                    systemPruneError = null
                                    pruneContainers = true
                                    pruneImages = true
                                    pruneNetworks = true
                                    pruneBuild = true
                                    pruneVolumes = false
                                    showSystemPrune = true
                                },
                            ),
                            ActionItem(
                                label = "Prune build cache",
                                color = WarnAmber,
                                onClick = {
                                    pruneError = null
                                    pruneKeepMb = ""
                                    showPruneBuild = true
                                },
                            ),
                            ActionItem(
                                label = "Share usage",
                                onClick = {
                                    shareText(
                                        context,
                                        "Docker disk usage",
                                        buildString {
                                            appendLine("Images: ${u.images} · ${formatBytes(u.imageBytes)}")
                                            appendLine("Containers: ${u.containers} · ${formatBytes(u.containerBytes)}")
                                            appendLine("Volumes: ${u.volumes} · ${formatBytes(u.volumeBytes)}")
                                            appendLine("Build cache: ${u.buildCache} · ${formatBytes(u.buildCacheBytes)}")
                                            appendLine("Image layers: ${formatBytes(u.layersSize)}")
                                        },
                                    )
                                },
                            ),
                        ),
                    )
                }
            }

            info?.let { i ->
                val failures = i.checks.filter { it.isFailure }
                val warnings = i.checks.filter { it.isWarning }
                CollapsibleCard(
                    title = "Diagnostics",
                    initiallyExpanded = failures.isNotEmpty(),
                    trailing = {
                        if (i.checks.isNotEmpty()) {
                            val warningLabel =
                                "${warnings.size} warning${if (warnings.size == 1) "" else "s"}"
                            val label = when {
                                failures.isNotEmpty() && warnings.isNotEmpty() ->
                                    "${failures.size} failed · $warningLabel"
                                failures.isNotEmpty() -> "${failures.size} failed"
                                warnings.isNotEmpty() -> warningLabel
                                else -> "${i.checks.size}/${i.checks.size}"
                            }
                            val color = when {
                                failures.isNotEmpty() -> ErrRed
                                warnings.isNotEmpty() -> WarnAmber
                                else -> OkGreen
                            }
                            SmallTag(text = label, color = color)
                        }
                    },
                ) {
                    ActionStrip(
                        actions = listOf(
                            ActionItem(
                                label = "Share diagnostics",
                                onClick = {
                                    shareText(context, "DockerDroid diagnostics", diagnosticsReport(i))
                                },
                            ),
                        ),
                    )
                    if (i.checks.isEmpty()) {
                        Text(
                            "No diagnostics returned.",
                            fontSize = 12.sp,
                            color = DimText,
                        )
                    }
                    i.checks.sortedBy {
                        when {
                            it.isFailure -> 0
                            it.isWarning -> 1
                            else -> 2
                        }
                    }.forEach { check ->
                        val color = when {
                            check.isFailure -> ErrRed
                            check.isWarning -> WarnAmber
                            else -> OkGreen
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = when {
                                        check.isFailure -> "✗"
                                        check.isWarning -> "!"
                                        else -> "✓"
                                    },
                                    color = color,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                )
                                Text(
                                    text = check.name,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                            Text(
                                text = check.detail,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                maxLines = if (check.isFailure || check.isWarning) 10 else 2,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!check.ok && check.fix.isNotBlank()) {
                                Text(
                                    text = (if (check.isWarning) "Note: " else "Fix: ") + check.fix,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = WarnAmber,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showActivity) {
            DockerActivityDialog(
                events = events,
                loading = eventsLoading,
                error = eventsError,
                windowMinutes = activityWindowMinutes,
                onWindowChange = { activityWindowMinutes = it },
                onRefresh = { eventsRefresh++ },
                onDismiss = { showActivity = false },
            )
        }

        if (confirmRestart) {
            ConfirmActionDialog(
                title = "Restart engine?",
                message = "Stops running containers, then restarts dockerd and rootd. Containers with a restart policy will start again.",
                confirmLabel = "Restart",
                onDismiss = { confirmRestart = false },
                onConfirm = {
                    confirmRestart = false
                    EngineService.restart(context)
                },
            )
        }

        if (showSystemPrune) {
            val anySelected = pruneContainers || pruneImages || pruneNetworks || pruneBuild || pruneVolumes
            CompactDialog(
                onDismissRequest = { if (!systemPruneBusy) showSystemPrune = false },
                title = { Text("Prune unused resources", style = MaterialTheme.typography.titleMedium) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "Removes stopped containers, unused images, networks and build cache. Running containers are never removed.",
                            fontSize = 12.sp,
                        )
                        listOf(
                            Triple("Stopped containers", pruneContainers) { v: Boolean -> pruneContainers = v },
                            Triple("Unused images", pruneImages) { v: Boolean -> pruneImages = v },
                            Triple("Unused networks", pruneNetworks) { v: Boolean -> pruneNetworks = v },
                            Triple("Build cache", pruneBuild) { v: Boolean -> pruneBuild = v },
                        ).forEach { (label, checked, setter) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = setter,
                                    enabled = !systemPruneBusy,
                                )
                                Text(label, fontSize = 12.sp)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = pruneVolumes,
                                onCheckedChange = { pruneVolumes = it },
                                enabled = !systemPruneBusy,
                            )
                            Text(
                                "Unused volumes (deletes data permanently)",
                                fontSize = 12.sp,
                                color = ErrRed,
                            )
                        }
                        if (systemPruneBusy) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        systemPruneError?.let { NoticeBanner(it, ErrRed) }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !systemPruneBusy && anySelected,
                        onClick = {
                            val running = status as? EngineStatus.Running
                            if (running == null) {
                                systemPruneError = "Start the engine first"
                            } else {
                                val doContainers = pruneContainers
                                val doImages = pruneImages
                                val doNetworks = pruneNetworks
                                val doBuild = pruneBuild
                                val doVolumes = pruneVolumes
                                pruneNotice = null
                                systemPruneBusy = true
                                systemPruneError = null
                                scope.launch {
                                    try {
                                        val summary = withContext(Dispatchers.IO) {
                                            val api = EngineApi(running.handshake)
                                            var bytes = 0L
                                            val parts = mutableListOf<String>()
                                            if (doContainers) {
                                                val r = api.pruneContainers()
                                                bytes += r.reclaimedBytes
                                                parts += "${r.deleted.size} containers"
                                            }
                                            if (doImages) {
                                                val r = api.pruneImages(danglingOnly = false)
                                                bytes += r.reclaimedBytes
                                                parts += "${r.deleted.size} images"
                                            }
                                            if (doNetworks) {
                                                val r = api.pruneNetworks()
                                                parts += "${r.deleted.size} networks"
                                            }
                                            if (doVolumes) {
                                                val r = api.pruneVolumes()
                                                bytes += r.reclaimedBytes
                                                parts += "${r.deleted.size} volumes"
                                            }
                                            if (doBuild) {
                                                val r = api.pruneBuildCache()
                                                bytes += r.reclaimedBytes
                                                parts += "${r.deleted.size} cache entries"
                                            }
                                            "Pruned ${parts.joinToString(", ")} · reclaimed ${formatBytes(bytes)}"
                                        }
                                        showSystemPrune = false
                                        pruneNotice = summary
                                        usageRefresh++
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        systemPruneError = e.message ?: e.toString()
                                    } finally {
                                        systemPruneBusy = false
                                    }
                                }
                            }
                        },
                    ) { Text(if (systemPruneBusy) "Pruning…" else "Prune") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showSystemPrune = false },
                        enabled = !systemPruneBusy,
                    ) { Text("Cancel") }
                },
            )
        }

        if (showPruneBuild) {
            val keepMb = pruneKeepMb.trim().toLongOrNull()
            val keepValid = pruneKeepMb.isBlank() || (keepMb != null && keepMb >= 0)
            CompactDialog(
                onDismissRequest = { if (!pruneBusy) showPruneBuild = false },
                title = { Text("Prune build cache", style = MaterialTheme.typography.titleMedium) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "Removes unused build cache entries. Images, containers and volumes are kept.",
                            fontSize = 12.sp,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = pruneBuildAll,
                                onCheckedChange = { pruneBuildAll = it },
                                enabled = !pruneBusy,
                            )
                            Text("Remove all build cache (not just dangling)", fontSize = 12.sp)
                        }
                        OutlinedTextField(
                            value = pruneKeepMb,
                            onValueChange = { pruneKeepMb = it.filter(Char::isDigit).take(8) },
                            label = { Text("Keep storage MB (optional)") },
                            placeholder = { Text("0 = keep none") },
                            singleLine = true,
                            isError = !keepValid,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (pruneBusy) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        pruneError?.let { NoticeBanner(it, ErrRed) }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !pruneBusy && keepValid,
                        onClick = {
                            val running = status as? EngineStatus.Running
                            if (running == null) {
                                pruneError = "Start the engine first"
                            } else {
                                pruneNotice = null
                                pruneBusy = true
                                pruneError = null
                                scope.launch {
                                    try {
                                        val all = pruneBuildAll
                                        val keepBytes = (keepMb ?: 0L) * 1024 * 1024
                                        val result = withContext(Dispatchers.IO) {
                                            EngineApi(running.handshake).pruneBuildCache(all, keepBytes)
                                        }
                                        showPruneBuild = false
                                        pruneNotice = "Reclaimed ${formatBytes(result.reclaimedBytes)} " +
                                            "(${result.deleted.size} entries)"
                                        usageRefresh++
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        pruneError = e.message ?: e.toString()
                                    } finally {
                                        pruneBusy = false
                                    }
                                }
                            }
                        },
                    ) { Text(if (pruneBusy) "Pruning…" else "Prune") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showPruneBuild = false },
                        enabled = !pruneBusy,
                    ) { Text("Cancel") }
                },
            )
        }
    }
}
