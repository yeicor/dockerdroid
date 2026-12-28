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
                        "Runs rootd, real dockerd and containerd as root (via su: Magisk, KernelSU or APatch) in a foreground service with a persistent notification.",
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
                    "To create or pick arbitrary /storage/emulated/0 paths, grant storage / all-files access. Workspaces are real host bind mounts; containers run as root in the host user namespace and share the host PID/IPC context, so they are not a hostile-code sandbox.",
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
                                    message = "DNS saved; new or restarted containers use the updated nameservers"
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
                "If left empty, rootd reads Android net.dns* properties (or falls back to 1.1.1.1 / 8.8.8.8) and writes /data/resolv.cfg, which the patched dockerd/Go resolver and container /etc/resolv.conf use.",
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
                                message = "Saved registry credentials for rootd (root-only storage in /data/local/tmp/dockerdroid/auth.json)"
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
                    "Last rootd/dockerd output (tail). Full log: engine-data/engine.log",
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

        SectionCard("About & runtime provenance") {
            Text(
                "DockerDroid AI bundles real ARM64 Docker/Linux userspace: a source-patched Moby dockerd, containerd, containerd-shim-runc-v2, runc, Docker CLI, Docker Compose v5, docker-proxy, docker-init and the rootd helper. " +
                    "Binaries are gzip-compressed in the APK and extracted by rootd to /data/local/tmp/dockerdroid/bin; no CPU emulation is included. " +
                    "Third-party notices and checksums are under assets/docker in the APK and repo; xterm.js (MIT) is bundled offline for the terminal UI.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "This app requires root via su (Magisk, KernelSU or APatch). Magisk/KernelSU prompt for access; on APatch enable DockerDroid AI in the APatch Superuser package list (APatch has no interactive prompt). " +
                    "Tested on a rooted ARM64 Android device running LineageOS; the stock kernel lacks PID/IPC namespaces and container seccomp profiles are disabled with --seccomp-profile=unconfined, so containers share the host PID/IPC context and are not a security sandbox. " +
                    "Images/containers are stored under /data/local/tmp/dockerdroid and persist across engine restarts; stopping the engine kills running containers and removes its networking rules.",
                fontSize = 12.sp,
                color = WarnAmber,
            )
        }
    }
}
