package com.github.yeicor.dockerdroid

import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private fun notificationsEnabled(context: Context): Boolean =
    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
        ?.areNotificationsEnabled() ?: true

private fun isBatteryUnrestricted(context: Context): Boolean =
    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
        ?.isIgnoringBatteryOptimizations(context.packageName) ?: true

/**
 * Returns a trimmed version string only when it is actually known. Rootd and
 * diagnostics use "unknown" as a placeholder when an upstream probe fails;
 * version-like UI claims must be omitted instead of showing placeholders.
 */
internal fun knownVersion(value: String): String? {
    val trimmed = value.trim()
    if (trimmed.isEmpty() || trimmed.contains("unknown", ignoreCase = true)) return null
    return trimmed
}

internal fun engineDetailsText(handshake: Handshake, info: EngineInfo?): String = buildString {
    appendLine("DockerDroid engine")
    knownVersion(handshake.version)?.let { appendLine("Version: $it") }
    knownVersion(handshake.apiVersion)?.let { appendLine("API version: $it") }
    appendLine("Unix socket: ${handshake.unixSocket}")
    appendLine("Data dir: ${handshake.dataDir}")
    appendLine("PID: ${handshake.pid}")
    if (handshake.startedAt.isNotBlank()) appendLine("Started: ${handshake.startedAt}")
    if (info != null) {
        if (info.operatingSystem.isNotBlank()) appendLine("OS: ${info.operatingSystem}")
        if (info.architecture.isNotBlank()) appendLine("Architecture: ${info.architecture}")
        if (info.kernelVersion.isNotBlank()) appendLine("Kernel: ${info.kernelVersion}")
        if (info.ncpu > 0) appendLine("CPUs: ${info.ncpu}")
        if (info.memoryTotalBytes > 0) appendLine("Memory: ${formatBytes(info.memoryTotalBytes)}")
        if (info.apiVersion.isNotBlank()) appendLine("Engine API: ${info.apiVersion}")
        if (info.minApiVersion.isNotBlank()) appendLine("Min API: ${info.minApiVersion}")
        if (info.runtimeDir.isNotBlank()) appendLine("Runtime dir: ${info.runtimeDir}")
        if (info.storageDriver.isNotBlank()) appendLine("Storage driver: ${info.storageDriver}")
        if (info.loggingDriver.isNotBlank()) appendLine("Logging driver: ${info.loggingDriver}")
        if (info.cgroupDriver.isNotBlank() || info.cgroupVersion.isNotBlank()) {
            appendLine(
                "Cgroup: " + listOf(info.cgroupDriver, info.cgroupVersion)
                    .filter { it.isNotBlank() }
                    .joinToString(" v")
            )
        }
        if (info.defaultRuntime.isNotBlank()) appendLine("Default runtime: ${info.defaultRuntime}")
        if (info.securityOptions.isNotEmpty()) {
            appendLine("Security options: ${info.securityOptions.joinToString(", ")}")
        }
        if (info.serverName.isNotBlank()) appendLine("Server name: ${info.serverName}")
        if (info.engineId.isNotBlank()) appendLine("Engine ID: ${info.engineId}")
        if (info.containerdVersion.isNotBlank()) appendLine("containerd: ${info.containerdVersion}")
        if (info.runcVersion.isNotBlank()) appendLine("runc: ${info.runcVersion}")
        if (info.initVersion.isNotBlank()) appendLine("docker-init: ${info.initVersion}")
        if (info.liveRestoreEnabled) appendLine("Live restore: enabled")
        if (info.goVersion.isNotBlank()) appendLine("Go: ${info.goVersion}")
        if (info.gitCommit.isNotBlank()) appendLine("Git commit: ${info.gitCommit}")
        if (info.buildTime.isNotBlank()) appendLine("Build time: ${info.buildTime}")
        appendLine("Host networking: ${if (info.hostNetworking) "yes" else "no"}")
        if (info.pidNamespace.isNotBlank()) appendLine("PID namespace: ${info.pidNamespace}")
        if (info.emulation) appendLine("Emulation: yes")
        appendLine(
            "Containers: ${info.runningContainers} running, ${info.stoppedContainers} stopped"
        )
        appendLine("Images: ${info.images}")
        appendLine("Volumes: ${info.volumes}")
        appendLine(
            "Storage: ${formatBytes(info.storageFreeBytes)} free of ${formatBytes(info.storageTotalBytes)}"
        )
        if (info.features.isNotEmpty()) {
            appendLine("Features:")
            info.features.forEach { appendLine("  $it") }
        }
    }
}.trimEnd()

internal fun bundledProvenanceText(handshake: Handshake?, info: EngineInfo?): String = buildString {
    append(
        "Bundled userspace: patched Moby dockerd, containerd, runc, Docker CLI, " +
            "Docker Compose, Buildx, docker-proxy, docker-init, rootd and xterm.js (MIT)."
    )
    val versions = buildList {
        if (handshake != null) {
            knownVersion(handshake.apiVersion)?.let { add("Engine API $it") }
        }
        if (info != null) {
            if (info.containerdVersion.isNotBlank()) {
                add("containerd ${info.containerdVersion.take(12)}")
            }
            if (info.runcVersion.isNotBlank()) add("runc ${info.runcVersion.take(12)}")
            if (info.initVersion.isNotBlank()) {
                add("docker-init ${info.initVersion.take(12)}")
            }
        }
    }
    if (versions.isNotEmpty()) append("\nLive components: ${versions.joinToString(" · ")}")
    append(
        "\nBinaries, engine data, third-party notices and checksums live under " +
            "app-private filesDir/docker-engine; bundled terminal assets stay in app-private storage. " +
            "Legacy /data/local/tmp/dockerdroid data is migrated on first start."
    )
}

@Composable
fun SettingsScreen(
    status: EngineStatus,
    activity: MainActivity,
    onOpenTerminal: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val running = status as? EngineStatus.Running

    var notificationsOn by remember { mutableStateOf(notificationsEnabled(context)) }
    var batteryOk by remember { mutableStateOf(isBatteryUnrestricted(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsOn = notificationsEnabled(context)
                batteryOk = isBatteryUnrestricted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var workspaceRoot by remember { mutableStateOf(AppPrefs.workspaceRoot(context)) }
    var dns by remember { mutableStateOf(AppPrefs.dns(context)) }
    var registry by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var authCredentials by remember { mutableStateOf<List<AuthCredential>>(emptyList()) }
    var authLoading by remember { mutableStateOf(false) }
    var authError by remember { mutableStateOf<String?>(null) }
    var authReload by remember { mutableStateOf(0) }
    var autoStart by remember { mutableStateOf(AppPrefs.autoStart(context)) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }
    var pendingAuthRemoval by remember { mutableStateOf<String?>(null) }
    var pendingAuthRemovalFromForm by remember { mutableStateOf(false) }

    val developerModeRevision by AppPrefs.developerModeRevision.collectAsState()
    val backupState by AppBackup.state.collectAsState()
    var devMode by remember { mutableStateOf(AppPrefs.developerMode(context)) }
    LaunchedEffect(developerModeRevision) {
        devMode = AppPrefs.developerMode(context)
    }
    LaunchedEffect(backupState.restoreGeneration) {
        if (backupState.restoreGeneration > 0) {
            workspaceRoot = AppPrefs.workspaceRoot(context)
            dns = AppPrefs.dns(context)
            autoStart = AppPrefs.autoStart(context)
            devMode = AppPrefs.developerMode(context)
        }
    }
    var versionTaps by remember { mutableStateOf(0) }
    var engineInfo by remember { mutableStateOf<EngineInfo?>(null) }
    var engineInfoError by remember { mutableStateOf<String?>(null) }
    var engineInfoLoading by remember { mutableStateOf(false) }
    var engineInfoRefresh by remember { mutableStateOf(0) }
    var engineInfoHandshake by remember { mutableStateOf<Handshake?>(null) }
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }

    LaunchedEffect(running?.handshake, engineInfoRefresh) {
        val active = running
        if (active == null) {
            engineInfo = null
            engineInfoError = null
            engineInfoLoading = false
            engineInfoHandshake = null
            return@LaunchedEffect
        }
        if (engineInfoHandshake != active.handshake) {
            engineInfo = null
            engineInfoError = null
            engineInfoHandshake = active.handshake
        }
        engineInfoLoading = true
        engineInfoError = null
        try {
            engineInfo = withContext(Dispatchers.IO) {
                EngineApi(active.handshake).info()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            engineInfoError = e.message ?: e.toString()
        } finally {
            engineInfoLoading = false
        }
    }

    LaunchedEffect(running?.handshake, authReload) {
        val active = running
        if (active == null) {
            authCredentials = emptyList()
            authError = null
            authLoading = false
            return@LaunchedEffect
        }
        authLoading = true
        authError = null
        try {
            authCredentials = withContext(Dispatchers.IO) {
                EngineApi(active.handshake).listAuthCredentials()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            authError = e.message ?: e.toString()
        } finally {
            authLoading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ScreenHeader("Settings")

        message?.let { NoticeBanner(it, OkGreen) }
        error?.let { NoticeBanner(it, ErrRed) }
        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        CollapsibleCard(
            title = "Engine",
            initiallyExpanded = true,
            trailing = { StatusPill(status) },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Auto-start with app", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "Keep rootd and dockerd running.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = autoStart,
                    onCheckedChange = {
                        autoStart = it
                        AppPrefs.setAutoStart(context, it)
                    },
                )
            }
            AdaptiveActions(
                actions = listOf(
                    ActionItem(
                        label = if (status is EngineStatus.Error) "Retry" else "Start",
                        enabled = status is EngineStatus.Stopped || status is EngineStatus.Error,
                        primary = true,
                        onClick = { EngineService.start(context) },
                    ),
                    ActionItem(
                        label = "Restart",
                        enabled = status is EngineStatus.Running,
                        onClick = { confirmRestart = true },
                    ),
                    ActionItem(
                        label = "Stop",
                        enabled = status is EngineStatus.Running || status is EngineStatus.Starting,
                        color = ErrRed,
                        onClick = { EngineController.requestStopConfirmation() },
                    ),
                ),
                maxPerRow = 3,
            )
            if (status is EngineStatus.Error) {
                NoticeBanner(status.message.ifBlank { "Docker did not start." }, ErrRed)
            }
            EngineLogPreview(
                running = running != null,
                onOpenTerminal = onOpenTerminal,
            )
            InlineAccordion(
                title = "Engine details",
                trailing = {
                    SmallTag(
                        text = if (running != null) "Running" else "Stopped",
                        color = if (running != null) OkGreen else DimText,
                    )
                },
            ) {
                val handshake = running?.handshake
                if (handshake != null) {
                    val info = engineInfo
                    ActionBar(
                        actions = buildList {
                            add(
                                ActionItem(
                                    label = if (engineInfoLoading) "Refreshing…" else "Refresh",
                                    enabled = !engineInfoLoading,
                                    onClick = { engineInfoRefresh++ },
                                )
                            )
                            add(
                                ActionItem(
                                    label = "Copy details",
                                    color = AccentBlue,
                                    enabled = !engineInfoLoading,
                                    onClick = {
                                        copyTextToClipboard(
                                            context,
                                            "Engine details",
                                            engineDetailsText(handshake, info),
                                        )
                                    },
                                )
                            )
                        },
                        overflow = if (info != null) {
                            listOf(
                                ActionItem(
                                    label = "Share diagnostics",
                                    onClick = {
                                        shareText(context, "DockerDroid diagnostics", diagnosticsReport(info))
                                    },
                                )
                            )
                        } else {
                            emptyList()
                        },
                    )
                    if (engineInfoLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    engineInfoError?.let { NoticeBanner("Engine info unavailable: $it", WarnAmber) }
                    knownVersion(handshake.version)?.let { KV("Version", it) }
                    knownVersion(handshake.apiVersion)?.let { KV("API version", it) }
                    KV("Unix socket", handshake.unixSocket)
                    KV("Data dir", handshake.dataDir)
                    if (info != null) {
                        if (info.operatingSystem.isNotBlank()) KV("OS", info.operatingSystem)
                        if (info.architecture.isNotBlank()) KV("Architecture", info.architecture)
                        if (info.kernelVersion.isNotBlank()) KV("Kernel", info.kernelVersion)
                        if (info.ncpu > 0 || info.memoryTotalBytes > 0) {
                            KV(
                                "Host resources",
                                buildList {
                                    if (info.ncpu > 0) add("${info.ncpu} CPUs")
                                    if (info.memoryTotalBytes > 0) add(formatBytes(info.memoryTotalBytes) + " RAM")
                                }.joinToString(" · "),
                            )
                        }
                        val apiLabel = listOf(info.apiVersion, info.minApiVersion)
                            .filter { it.isNotBlank() }
                        if (apiLabel.isNotEmpty()) {
                            KV(
                                "Engine API",
                                if (apiLabel.size > 1) "${apiLabel[0]} (min ${apiLabel[1]})" else apiLabel[0],
                            )
                        }
                        if (info.runtimeDir.isNotBlank()) KV("Runtime dir", info.runtimeDir)
                        if (info.storageDriver.isNotBlank()) KV("Storage driver", info.storageDriver)
                        if (info.loggingDriver.isNotBlank()) KV("Logging driver", info.loggingDriver)
                        if (info.cgroupDriver.isNotBlank() || info.cgroupVersion.isNotBlank()) {
                            KV(
                                "Cgroup",
                                listOf(info.cgroupDriver, info.cgroupVersion)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" v"),
                            )
                        }
                        if (info.defaultRuntime.isNotBlank()) KV("Default runtime", info.defaultRuntime)
                        if (info.securityOptions.isNotEmpty()) {
                            KV("Security options", info.securityOptions.joinToString(", "))
                        }
                        if (info.serverName.isNotBlank()) KV("Server name", info.serverName)
                        if (info.engineId.isNotBlank()) KV("Engine ID", info.engineId)
                        if (info.containerdVersion.isNotBlank() ||
                            info.runcVersion.isNotBlank() ||
                            info.initVersion.isNotBlank()
                        ) {
                            KV(
                                "Runtime versions",
                                buildList {
                                    if (info.containerdVersion.isNotBlank()) add("containerd ${info.containerdVersion.take(12)}")
                                    if (info.runcVersion.isNotBlank()) add("runc ${info.runcVersion.take(12)}")
                                    if (info.initVersion.isNotBlank()) add("docker-init ${info.initVersion.take(12)}")
                                }.joinToString(" · "),
                            )
                        }
                        if (info.liveRestoreEnabled) KV("Live restore", "enabled")
                        if (info.goVersion.isNotBlank()) KV("Go version", info.goVersion)
                        if (info.gitCommit.isNotBlank()) KV("Git commit", info.gitCommit.take(12))
                        if (info.buildTime.isNotBlank()) KV("Build time", info.buildTime)
                        KV("Host networking", if (info.hostNetworking) "yes" else "no")
                        if (info.pidNamespace.isNotBlank()) KV("PID namespace", info.pidNamespace)
                        if (info.emulation) KV("Emulation", "yes")
                        KV(
                            "Containers",
                            "${info.runningContainers} running · ${info.stoppedContainers} stopped",
                        )
                        KV("Images", info.images.toString())
                        KV("Volumes", info.volumes.toString())
                        KV(
                            "Storage",
                            "${formatBytes(info.storageFreeBytes)} free of ${formatBytes(info.storageTotalBytes)}",
                        )
                        if (info.features.isNotEmpty()) {
                            Text(
                                "Features",
                                fontSize = 11.sp,
                                color = DimText,
                            )
                            Text(
                                text = info.features.joinToString("\n") { "• $it" },
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    KV("PID", handshake.pid.toString())
                } else {
                    Text(
                        "Start the engine to view engine details.",
                        fontSize = 12.sp,
                        color = DimText,
                    )
                }
            }
        }

        UpdatesCard()

        BackupCard()

        CollapsibleCard(
            title = "Workspace",
            trailing = {
                SmallTag(
                    text = if (workspaceRoot.isBlank()) "Unset" else "Configured",
                    color = if (workspaceRoot.isBlank()) DimText else AccentBlue,
                )
            },
        ) {
            OutlinedTextField(
                value = workspaceRoot,
                onValueChange = { workspaceRoot = it },
                label = { Text("Workspace root") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ActionButton(
                text = "Save workspace",
                enabled = !busy,
                primary = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val path = workspaceRoot.trim()
                    if (path.isEmpty() || !path.startsWith("/")) {
                        message = null
                        error = "Workspace root must be an absolute path"
                    } else {
                        val dir = File(path)
                        if (!dir.exists() && !dir.mkdirs()) {
                            message = null
                            error = "Could not create $path"
                        } else if (!dir.isDirectory) {
                            message = null
                            error = "$path is not a directory"
                        } else {
                            workspaceRoot = dir.absolutePath
                            AppPrefs.setWorkspaceRoot(context, workspaceRoot)
                            message = "Saved workspace root"
                            error = null
                        }
                    }
                },
            )
            ActionStrip(
                actions = listOf(
                    ActionItem(
                        label = "Browse workspace",
                        enabled = AppPrefs.workspaceRoot(context).isNotBlank(),
                        onClick = {
                            openDockerFiles(
                                context = context,
                                rootId = "workspace",
                                documentPath = "/workspace",
                            )
                        },
                    ),
                    ActionItem(
                        label = "Storage permission",
                        onClick = { activity.requestStoragePermissions() },
                    ),
                    ActionItem(
                        label = "All-files access",
                        onClick = { activity.openAllFilesAccessSettings() },
                    ),
                ),
            )
            Text(
                "Saved: ${AppPrefs.workspaceRoot(context)}",
                fontSize = 11.sp,
                color = DimText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        CollapsibleCard(
            title = "System",
            trailing = {
                SmallTag(
                    text = if (notificationsOn && batteryOk) "OK" else "Check",
                    color = if (notificationsOn && batteryOk) OkGreen else WarnAmber,
                )
            },
        ) {
            ActionBar(
                actions = listOf(
                    ActionItem(
                        label = "Browse files",
                        onClick = { openDockerFiles(context) },
                    ),
                ),
                overflow = listOf(
                    ActionItem(
                        label = "Pin widget",
                        onClick = { activity.pinEngineWidget() },
                    ),
                    ActionItem(
                        label = "Notifications",
                        onClick = { activity.openNotificationSettings() },
                    ),
                    ActionItem(
                        label = "Battery",
                        onClick = { activity.openBatterySettings() },
                    ),
                    ActionItem(
                        label = "App info",
                        onClick = { activity.openAppInfo() },
                    ),
                ),
            )
            Text(
                "${if (notificationsOn) "Notifications on" else "Notifications off"} · " +
                    if (batteryOk) "Battery unrestricted" else "Battery optimized",
                fontSize = 12.sp,
                color = if (notificationsOn && batteryOk) DimText else WarnAmber,
            )
        }

        CollapsibleCard(
            title = "Native integrations",
            trailing = { SmallTag("Built-in", DimText) },
        ) {
            Text(
                "Files provider: browse volumes, running containers and workspace with Android Files (SAF). /compose stays in the Compose editor.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Widget and Quick Settings tile: start; stop asks for confirmation.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Launcher shortcuts: Start engine, Assistant, Containers, Browse files.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Notification: persistent status with Stop confirmation.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Docker data stays in private app storage (filesDir/docker-engine).",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = DimText,
            )
        }

        CollapsibleCard(
            title = "DNS",
            trailing = {
                SmallTag(
                    text = if (dns.isBlank()) "System" else "Custom",
                    color = if (dns.isBlank()) DimText else AccentBlue,
                )
            },
        ) {
            OutlinedTextField(
                value = dns,
                onValueChange = { dns = it },
                label = { Text("Nameservers") },
                placeholder = { Text("1.1.1.1, 9.9.9.9") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ActionButton(
                text = "Apply DNS",
                enabled = !busy,
                primary = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    message = null
                    error = null
                    val servers = dns.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    AppPrefs.setDns(context, servers.joinToString(","))
                    if (running != null) {
                        scope.launch {
                            busy = true
                            try {
                                withContext(Dispatchers.IO) {
                                    EngineApi(running.handshake).setDns(servers)
                                }
                                message = if (servers.isEmpty()) {
                                    "Reset to system DNS for new containers"
                                } else {
                                    "DNS applied to new containers"
                                }
                                error = null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                message = null
                                error = e.message ?: e.toString()
                            } finally {
                                busy = false
                            }
                        }
                    } else {
                        message = if (servers.isEmpty()) {
                            "Cleared DNS; system DNS will be used on next engine start"
                        } else {
                            "Saved DNS for next engine start"
                        }
                        error = null
                    }
                },
            )
            Text("Empty = system DNS", fontSize = 11.sp, color = DimText)
        }

        CollapsibleCard(
            title = "Registry auth",
            trailing = {
                val tag = when {
                    running == null -> "Engine off"
                    authLoading -> "Loading…"
                    authCredentials.isEmpty() -> "None"
                    else -> "${authCredentials.size} saved"
                }
                SmallTag(
                    text = tag,
                    color = if (authCredentials.isNotEmpty()) AccentBlue else DimText,
                )
            },
        ) {
            OutlinedTextField(
                value = registry,
                onValueChange = { registry = it },
                label = { Text("Registry host") },
                placeholder = { Text("ghcr.io or docker.io") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password / token") },
                placeholder = { Text("Leave username and password blank to remove") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            ActionButton(
                text = "Save credentials",
                enabled = !busy,
                primary = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    message = null
                    error = null
                    if (running == null) {
                        error = "Start the engine before changing registry credentials"
                    } else if (registry.isBlank()) {
                        message = null
                        error = "Registry host is required"
                    } else if (username.isBlank() && password.isBlank()) {
                        pendingAuthRemoval = registry.trim()
                        pendingAuthRemovalFromForm = true
                    } else {
                        scope.launch {
                            busy = true
                            try {
                                withContext(Dispatchers.IO) {
                                    EngineApi(running.handshake).setAuth(registry.trim(), username, password)
                                }
                                password = ""
                                message = "Saved registry credentials"
                                error = null
                                authReload++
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
                },
            )
            Text(
                "Saved credentials (secrets hidden)",
                fontSize = 11.sp,
                color = DimText,
            )
            if (running == null) {
                Text(
                    "Start the engine to view or remove saved credentials.",
                    fontSize = 11.sp,
                    color = DimText,
                )
            } else {
                if (authLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                authError?.let { NoticeBanner(it, ErrRed) }
                if (!authLoading && authCredentials.isEmpty() && authError == null) {
                    Text(
                        "No saved registry credentials.",
                        fontSize = 11.sp,
                        color = DimText,
                    )
                }
                authCredentials.forEach { cred ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = cred.registry,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = cred.username.ifBlank { "(token)" },
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ActionButton(
                            text = "Remove",
                            color = ErrRed,
                            enabled = !busy,
                            onClick = {
                                pendingAuthRemoval = cred.registry
                                pendingAuthRemovalFromForm = false
                            },
                        )
                    }
                }
            }
        }

        CollapsibleCard(
            title = "About",
            trailing = {
                if (versionName.isNotBlank()) SmallTag("v$versionName", DimText)
            },
        ) {
            Text(
                "Bundled components",
                fontSize = 11.sp,
                color = DimText,
            )
            Text(
                bundledProvenanceText(running?.handshake, engineInfo),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Warnings",
                fontSize = 11.sp,
                color = DimText,
            )
            Text(
                "Requires root via su (Magisk, KernelSU or APatch). Containers run as root and share the host PID/IPC context, so they are not a security boundary. Uninstall or clear storage is detected by rootd, which stops Docker and removes runtime data, credentials and /data/resolv.conf. Stopping the engine stops containers and removes its network rules.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = WarnAmber,
            )
            if (versionName.isNotBlank()) {
                Text(
                    text = "Version $versionName",
                    fontSize = 11.sp,
                    color = DimText,
                    modifier = Modifier.clickable {
                        versionTaps += 1
                        if (versionTaps >= 7) {
                            versionTaps = 0
                            devMode = !devMode
                            AppPrefs.setDeveloperMode(context, devMode)
                            message = if (devMode) "Developer mode enabled" else "Developer mode disabled"
                            error = null
                        }
                    },
                )
            }
        }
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

    pendingAuthRemoval?.let { target ->
        ConfirmActionDialog(
            title = "Remove registry credentials?",
            message = "Removes saved credentials for '$target'. Future pulls and pushes will no longer authenticate with them; existing images and containers are unaffected.",
            confirmLabel = "Remove",
            onDismiss = {
                pendingAuthRemoval = null
                pendingAuthRemovalFromForm = false
            },
            onConfirm = {
                val fromForm = pendingAuthRemovalFromForm
                pendingAuthRemoval = null
                pendingAuthRemovalFromForm = false
                if (running == null) {
                    message = null
                    error = "Start the engine before changing registry credentials"
                } else {
                    scope.launch {
                        busy = true
                        try {
                            withContext(Dispatchers.IO) {
                                EngineApi(running.handshake).removeAuthCredential(target)
                            }
                            if (fromForm) {
                                username = ""
                                password = ""
                            }
                            message = "Removed registry credentials for $target"
                            error = null
                            authReload++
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
            },
        )
    }
}

@Composable
private fun EngineLogPreview(
    running: Boolean,
    onOpenTerminal: () -> Unit,
) {
    val context = LocalContext.current
    var preview by remember { mutableStateOf("") }
    LaunchedEffect(running) {
        while (true) {
            val raw = withContext(Dispatchers.IO) {
                EngineController.readLogTail(context, 16 * 1024).ifBlank { EngineController.lastLog }
            }
            preview = engineLogPreview(raw)
            delay(if (running) 1500L else 4000L)
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Live log", fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(
                "Recent engine output; open the ANSI-colored log in the terminal.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ActionButton(
            text = "Open",
            onClick = {
                TerminalController.openLogs(
                    TerminalLogSource(
                        kind = TerminalLogKind.ENGINE,
                        ref = "engine",
                        title = "Engine",
                        running = running,
                    )
                )
                onOpenTerminal()
            },
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
        ),
    ) {
        Text(
            text = preview.ifBlank { "No engine log output yet." },
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 14.sp,
            maxLines = 7,
            overflow = TextOverflow.Ellipsis,
            color = if (preview.isBlank()) DimText else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun InlineAccordion(
    title: String,
    trailing: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
        ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                trailing()
                Text(
                    text = if (expanded) "▾" else "▸",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content,
                )
            }
        }
    }
}
