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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    var authCredentials by remember { mutableStateOf<List<AuthCredential>>(emptyList()) }
    var authLoading by remember { mutableStateOf(false) }
    var authError by remember { mutableStateOf<String?>(null) }
    var authReload by remember { mutableStateOf(0) }
    var autoStart by remember { mutableStateOf(AppPrefs.autoStart(context)) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var logText by remember { mutableStateOf(EngineController.lastLog) }
    var busy by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }

    var devMode by remember { mutableStateOf(AppPrefs.developerMode(context)) }
    var versionTaps by remember { mutableStateOf(0) }
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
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
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(
                    onClick = { EngineService.start(context) },
                    enabled = status is EngineStatus.Stopped || status is EngineStatus.Error,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = if (status is EngineStatus.Error) "Retry" else "Start",
                        maxLines = 1,
                    )
                }
                OutlinedButton(
                    onClick = { confirmRestart = true },
                    enabled = status is EngineStatus.Running,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                ) {
                    Text("Restart", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { EngineController.requestStopConfirmation() },
                    enabled = status is EngineStatus.Running || status is EngineStatus.Starting,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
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
                    Text("Stop", maxLines = 1)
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
                                val removing = username.isBlank() && password.isBlank()
                                withContext(Dispatchers.IO) {
                                    EngineApi(running.handshake).setAuth(registry.trim(), username, password)
                                }
                                password = ""
                                message = if (removing) {
                                    "Removed registry credentials for ${registry.trim()}"
                                } else {
                                    "Saved registry credentials"
                                }
                                error = null
                                authReload++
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
                        CompactAction(
                            text = "Remove",
                            color = ErrRed,
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    try {
                                        withContext(Dispatchers.IO) {
                                            EngineApi(running.handshake)
                                                .removeAuthCredential(cred.registry)
                                        }
                                        message = "Removed registry credentials for ${cred.registry}"
                                        error = null
                                        authReload++
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: e.toString()
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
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
                        message = if (devMode) "Developer mode enabled" else "Developer mode disabled"
                        error = null
                    }
                },
            )
        }
    }
}
