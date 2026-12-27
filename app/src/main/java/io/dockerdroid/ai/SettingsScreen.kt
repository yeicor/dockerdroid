package io.dockerdroid.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun SettingsScreen(status: EngineStatus, activity: MainActivity) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionCard("Engine service") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Start engine automatically with the app", fontSize = 13.sp)
                    Text(
                        "Runs the daemon in a foreground service with a persistent notification.",
                        fontSize = 11.sp,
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { EngineService.start(context) }) { Text("Start engine") }
                OutlinedButton(onClick = { EngineService.stop(context) }) { Text("Stop engine") }
            }
        }

        SectionCard("Storage & workspaces") {
            OutlinedTextField(
                value = workspaceRoot,
                onValueChange = { workspaceRoot = it },
                label = { Text("Default workspace root (host path)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                ) { Text("Save workspace root") }
                OutlinedButton(onClick = { activity.requestStoragePermissions() }) {
                    Text("Request storage permission")
                }
            }
            OutlinedButton(onClick = { activity.openAllFilesAccessSettings() }) {
                Text("All-files access settings")
            }
            Text(
                "Default workspace: ${AppPrefs.workspaceRoot(context)}\n" +
                    "The default lives under Android/data/<package>/files so it is accessible over USB/adb without extra permissions. " +
                    "To bind arbitrary /storage/emulated/0 paths, grant storage / all-files access. Remember PRoot bind mounts are writable even when marked :ro and are not a security boundary.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("DNS") {
            OutlinedTextField(
                value = dns,
                onValueChange = { dns = it },
                label = { Text("Nameservers (comma or space separated)") },
                placeholder = { Text("1.1.1.1, 9.9.9.9") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = !busy,
                onClick = {
                    val servers = dns.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                    if (servers.isEmpty()) {
                        error = "Enter at least one DNS server"
                    } else {
                        AppPrefs.setDns(context, servers.joinToString(","))
                        val running = status as? EngineStatus.Running
                        if (running != null) {
                            scope.launch {
                                busy = true
                                try {
                                    withContext(Dispatchers.IO) {
                                        EngineApi(running.handshake).setDns(servers)
                                    }
                                    message = "DNS applied to engine resolv.conf"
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
            ) { Text("Apply DNS") }
            Text(
                "If left empty, the engine reads Android net.dns* properties (or falls back to 1.1.1.1 / 8.8.8.8) and writes container /etc/resolv.conf.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("Registry authentication") {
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
                label = { Text("Password / token (leave both blank to remove)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = !busy,
                onClick = {
                    val running = status as? EngineStatus.Running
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
                                message = "Saved registry credentials in engine config.json (app-private)"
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

        SectionCard("Engine log") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Last daemon output (tail). Full log: engine-data/engine.log",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { logText = EngineController.lastLog }) { Text("Reload") }
            }
            Text(
                text = logText.ifBlank { "(no engine output captured yet)" },
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }

        message?.let { Text(it, color = OkGreen, fontSize = 12.sp) }
        error?.let { Text(it, color = ErrRed, fontSize = 12.sp) }

        SectionCard("About & verification status") {
            Text(
                "DockerDroid AI bundles a static Go ARM64 engine with the Termux PRoot runtime (GPL-2.0), libtalloc (GPL-3.0) and libandroid-shmem (BSD-3-Clause). " +
                    "Third-party notices and checksums are extracted to the app's runtime directory; xterm.js (MIT) is bundled offline for the terminal UI.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "This environment could not run adb against a physical ARM64 Android device and had no Android emulator/system image installed. " +
                    "Go unit/integration tests and the Gradle APK build were executed, but PRoot execution, registry networking and OpenCode TUI behavior on-device remain unverified until installed and checked on the phone.",
                fontSize = 12.sp,
                color = WarnAmber,
            )
        }
    }
}
