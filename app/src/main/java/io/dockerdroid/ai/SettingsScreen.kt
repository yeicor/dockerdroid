package io.dockerdroid.ai

import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private fun notificationsEnabled(context: Context): Boolean =
    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
        ?.areNotificationsEnabled() ?: true

private fun isBatteryUnrestricted(context: Context): Boolean =
    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
        ?.isIgnoringBatteryOptimizations(context.packageName) ?: true

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(status: EngineStatus, activity: MainActivity) {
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
    var autoStart by remember { mutableStateOf(AppPrefs.autoStart(context)) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var logText by remember { mutableStateOf(EngineController.lastLog) }
    var busy by remember { mutableStateOf(false) }

    var devMode by remember { mutableStateOf(AppPrefs.developerMode(context)) }
    var versionTaps by remember { mutableStateOf(0) }
    val assistantProvider = AppPrefs.assistantProvider(context)
    val showDevSession = devMode && assistantProvider == AssistantProvider.OPENCODE
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }

    var secureStatus by remember { mutableStateOf<SecureSessionStatus?>(null) }
    var secureFieldsLoaded by remember { mutableStateOf(false) }
    var secureEnabled by remember { mutableStateOf(AppPrefs.secureSessionEnabled(context)) }
    var secureRepo by remember { mutableStateOf(AppPrefs.secureSessionRepository(context)) }
    var secureWorkflow by remember { mutableStateOf(AppPrefs.secureSessionWorkflow(context)) }
    var secureRef by remember { mutableStateOf(AppPrefs.secureSessionRef(context)) }
    var securePort by remember { mutableStateOf(AppPrefs.secureSessionProxyPort(context).toString()) }
    var secureToken by remember { mutableStateOf("") }
    var secureVaultKey by remember { mutableStateOf("") }

    LaunchedEffect(status, showDevSession) {
        val active = status as? EngineStatus.Running
        if (!showDevSession || active == null) {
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenHeader("Settings")

        message?.let { NoticeBanner(it, OkGreen) }
        error?.let { NoticeBanner(it, ErrRed) }
        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        SectionCard(
            title = "Engine",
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { EngineService.start(context) },
                    enabled = status is EngineStatus.Stopped || status is EngineStatus.Error,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (status is EngineStatus.Error) "Retry engine" else "Start engine")
                }
                OutlinedButton(
                    onClick = { EngineController.requestStopConfirmation() },
                    enabled = status is EngineStatus.Running || status is EngineStatus.Starting,
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(
                        1.dp,
                        if (status is EngineStatus.Running || status is EngineStatus.Starting) {
                            ErrRed.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (status is EngineStatus.Running || status is EngineStatus.Starting) {
                            ErrRed
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                    ),
                ) {
                    Text("Stop engine")
                }
            }
            if (status is EngineStatus.Error) {
                NoticeBanner(status.message.ifBlank { "Docker did not start." }, ErrRed)
            }
        }

        SectionCard("Workspace") {
            OutlinedTextField(
                value = workspaceRoot,
                onValueChange = { workspaceRoot = it },
                label = { Text("Workspace root") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = !busy,
                    onClick = {
                        val path = workspaceRoot.trim()
                        if (path.isEmpty() || !path.startsWith("/")) {
                            error = "Workspace root must be an absolute path"
                        } else {
                            val dir = File(path)
                            if (!dir.exists() && !dir.mkdirs()) {
                                error = "Could not create $path"
                            } else if (!dir.isDirectory) {
                                error = "$path is not a directory"
                            } else {
                                workspaceRoot = dir.absolutePath
                                AppPrefs.setWorkspaceRoot(context, workspaceRoot)
                                message = "Saved workspace root"
                                error = null
                            }
                        }
                    },
                ) { Text("Save") }
                CompactAction(
                    text = "Storage permission",
                    onClick = { activity.requestStoragePermissions() },
                )
                CompactAction(
                    text = "All-files access",
                    onClick = { activity.openAllFilesAccessSettings() },
                )
            }
            Text(
                "Saved: ${AppPrefs.workspaceRoot(context)}",
                fontSize = 11.sp,
                color = DimText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        SectionCard("System") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = { activity.openDockerFiles() }) { Text("Browse files") }
                CompactAction(
                    text = "Pin widget",
                    onClick = { activity.pinEngineWidget() },
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                CompactAction(
                    text = "Notifications",
                    onClick = { activity.openNotificationSettings() },
                )
                CompactAction(
                    text = "Battery",
                    onClick = { activity.openBatterySettings() },
                )
                CompactAction(
                    text = "App info",
                    onClick = { activity.openAppInfo() },
                )
            }
            Text(
                "${if (notificationsOn) "Notifications on" else "Notifications off"} · " +
                    if (batteryOk) "Battery unrestricted" else "Battery optimized",
                fontSize = 11.sp,
                color = if (notificationsOn && batteryOk) DimText else WarnAmber,
            )
        }

        CollapsibleCard("Native integrations", initiallyExpanded = false) {
            Text(
                "Files provider: volumes, running containers and workspace on demand.",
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

        if (showDevSession) {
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
                        enabled = !busy,
                    )
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            val api = running?.let { EngineApi(it.handshake) }
                            if (api == null) {
                                error = "Start the engine first"
                                message = null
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
                                        error = "Invalid repository"
                                        message = null
                                    }
                                    port == null || port !in 1024..65535 -> {
                                        error = "Port 1024–65535"
                                        message = null
                                    }
                                    secureEnabled && tokenInput.isEmpty() && st?.hasGithubToken != true -> {
                                        error = "Token required"
                                        message = null
                                    }
                                    secureEnabled && keyInput.isEmpty() && st?.hasVaultKey != true -> {
                                        error = "Vault key required"
                                        message = null
                                    }
                                    else -> {
                                        scope.launch {
                                            busy = true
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
                                                message = if (secureEnabled) "Saved" else "Disabled"
                                                error = null
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                error = e.message ?: e.toString()
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                }
                            }
                        },
                    ) { Text("Save") }
                    OutlinedButton(
                        enabled = !busy && running != null && st?.configured == true,
                        onClick = {
                            val api = running?.let { EngineApi(it.handshake) }
                            if (api == null) {
                                error = "Start the engine first"
                            } else {
                                scope.launch {
                                    busy = true
                                    try {
                                        val result = withContext(Dispatchers.IO) { api.restartSecureSession() }
                                        secureStatus = result
                                        message = "Restart requested"
                                        error = null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: e.toString()
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        },
                    ) { Text("Restart") }
                    OutlinedButton(
                        enabled = !busy && running != null,
                        onClick = {
                            val api = running?.let { EngineApi(it.handshake) }
                            if (api == null) {
                                error = "Start the engine first"
                            } else {
                                val port = securePort.trim().toIntOrNull() ?: AppPrefs.secureSessionProxyPort(context)
                                val containerName = AppPrefs.openCodeName(context)
                                val workflowName = secureWorkflow.trim().ifBlank { "session.yml" }
                                val gitRef = secureRef.trim().ifBlank { "main" }
                                scope.launch {
                                    busy = true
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
                                        message = "Disabled; credentials cleared"
                                        error = null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: e.toString()
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        },
                    ) { Text("Disable & forget") }
                }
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

        CollapsibleCard("DNS", initiallyExpanded = false) {
            OutlinedTextField(
                value = dns,
                onValueChange = { dns = it },
                label = { Text("Nameservers") },
                placeholder = { Text("1.1.1.1, 9.9.9.9") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    enabled = !busy,
                    onClick = {
                        val servers = dns.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                        if (servers.isEmpty()) {
                            error = "Enter at least one DNS server"
                        } else {
                            AppPrefs.setDns(context, servers.joinToString(","))
                            if (running != null) {
                                scope.launch {
                                    busy = true
                                    try {
                                        withContext(Dispatchers.IO) {
                                            EngineApi(running.handshake).setDns(servers)
                                        }
                                        message = "DNS applied to new containers"
                                        error = null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: e.toString()
                                    } finally {
                                        busy = false
                                    }
                                }
                            } else {
                                message = "Saved DNS for next engine start"
                                error = null
                            }
                        }
                    },
                ) { Text("Apply") }
                Text("Empty = system DNS", fontSize = 11.sp, color = DimText)
            }
        }

        CollapsibleCard("Registry auth", initiallyExpanded = false) {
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
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = !busy,
                onClick = {
                    if (running == null) {
                        error = "Start the engine before changing registry credentials"
                    } else if (registry.isBlank()) {
                        error = "Registry host is required"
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
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: e.toString()
                            } finally {
                                busy = false
                            }
                        }
                    }
                },
            ) { Text("Save credentials") }
        }

        CollapsibleCard("Engine log", initiallyExpanded = false) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CompactAction(
                    text = "Reload",
                    onClick = { logText = EngineController.lastLog },
                )
                CompactAction(
                    text = "Copy",
                    onClick = { copyTextToClipboard(context, "DockerDroid engine log", logText) },
                )
                CompactAction(
                    text = "Share",
                    onClick = { shareText(context, "DockerDroid engine log", logText) },
                )
            }
            Text(
                text = logText.ifBlank { "(no engine output captured yet)" },
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 190.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }

        CollapsibleCard("About", initiallyExpanded = false) {
            Text(
                "Bundled userspace: patched Moby dockerd, containerd, runc, Docker CLI/Compose, docker-proxy, docker-init and rootd. Docker binaries and engine data live under app-private filesDir/docker-engine; xterm.js (MIT) and bundled assets live in the same app-private storage. Legacy /data/local/tmp/dockerdroid data is migrated on first start.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Requires root via su (Magisk, KernelSU or APatch). Containers run as root and share the host PID/IPC context, so they are not a security boundary. Uninstall or clear storage is detected by rootd, which stops Docker and removes runtime data, credentials and /data/resolv.conf. Stopping the engine stops containers and removes its network rules.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = WarnAmber,
            )
            Text(
                text = "Version ${versionName.ifBlank { "?" }}",
                fontSize = 11.sp,
                color = DimText,
                modifier = Modifier.clickable {
                    versionTaps += 1
                    if (versionTaps >= 7) {
                        versionTaps = 0
                        devMode = !devMode
                        AppPrefs.setDeveloperMode(context, devMode)
                        if (!devMode) {
                            secureStatus = null
                            secureFieldsLoaded = false
                            secureToken = ""
                            secureVaultKey = ""
                        }
                        message = if (devMode) "Developer mode enabled" else "Developer mode disabled"
                        error = null
                    }
                },
            )
        }
    }
}
