package com.github.yeicor.dockerdroid

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun BackupCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backupState by AppBackup.state.collectAsState()
    val engineStatus by EngineController.status.collectAsState()
    var includeWorkspace by remember { mutableStateOf(AppPrefs.backupIncludeWorkspace(context)) }
    LaunchedEffect(backupState.restoreGeneration) {
        includeWorkspace = AppPrefs.backupIncludeWorkspace(context)
    }
    var confirmCreate by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<Pair<Uri, BackupPreview>?>(null) }
    val running = backupState.running

    val createLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            AppBackup.startBackup(context, uri, AppPrefs.backupIncludeWorkspace(context))
        }
    }
    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            previewError = null
            pendingRestore = null
            previewLoading = true
            scope.launch {
                try {
                    val preview = withContext(Dispatchers.IO) {
                        AppBackup.inspectBackup(context, uri)
                    }
                    pendingRestore = uri to preview
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    previewError = e.message ?: e.toString()
                } finally {
                    previewLoading = false
                }
            }
        }
    }

    val lastBackupAt = AppPrefs.lastBackupAt(context)
    val lastBackupName = AppPrefs.lastBackupName(context)
    val lastRestoreAt = AppPrefs.lastRestoreAt(context)

    CollapsibleCard(
        title = "Backup & restore",
        trailing = {
            SmallTag(
                text = when {
                    running -> "Working…"
                    lastBackupAt > 0 -> "Backed up"
                    else -> "Full"
                },
                color = if (running) AccentBlue else DimText,
            )
        },
    ) {
        Text(
            "Saves app settings, Docker engine data (images, containers, volumes, networks, Compose files and registry credentials) and optionally workspace files into one zip. Use it to move everything to a new device.",
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Include workspace", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    AppPrefs.workspaceRoot(context),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = includeWorkspace,
                onCheckedChange = {
                    includeWorkspace = it
                    AppPrefs.setBackupIncludeWorkspace(context, it)
                },
            )
        }
        KV(
            "Last backup",
            if (lastBackupAt > 0) {
                listOfNotNull(
                    formatEpochMillis(lastBackupAt).takeIf { it.isNotBlank() },
                    lastBackupName.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
            } else {
                "Never"
            },
        )
        KV("Last restore", if (lastRestoreAt > 0) formatEpochMillis(lastRestoreAt) else "Never")
        ActionStrip(
            actions = listOf(
                ActionItem(
                    label = "Create backup",
                    enabled = !running,
                    primary = true,
                    onClick = { confirmCreate = true },
                ),
                ActionItem(
                    label = "Restore backup",
                    enabled = !running,
                    color = WarnAmber,
                    onClick = {
                        previewError = null
                        restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                ),
            ),
        )
        backupState.notice?.let { NoticeBanner(it, OkGreen) }
        backupState.warning?.let { NoticeBanner(it, WarnAmber) }
        backupState.error?.let { NoticeBanner(it, ErrRed) }
        previewError?.let { NoticeBanner(it, ErrRed) }
        Text(
            "Backups include registry credentials and workspace contents. Store backup files securely.",
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = DimText,
        )
    }

    if (confirmCreate) {
        val engineActive = engineStatus is EngineStatus.Running || engineStatus is EngineStatus.Starting
        ConfirmActionDialog(
            title = "Create full backup?",
            message = buildString {
                append("Saves app settings and Docker engine data")
                if (includeWorkspace) {
                    append(" plus workspace files from ${AppPrefs.workspaceRoot(context)}")
                }
                append(" into a zip file you choose.")
                if (engineActive) {
                    append("\n\nThe Docker engine will stop during the backup and restart afterwards.")
                }
            },
            confirmLabel = "Choose file",
            destructive = false,
            onDismiss = { confirmCreate = false },
            onConfirm = {
                confirmCreate = false
                createLauncher.launch(backupFileName())
            },
        )
    }

    if (previewLoading) {
        CompactDialog(
            onDismissRequest = {},
            title = { Text("Reading backup", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        "Checking the backup manifest and app settings…",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {},
        )
    }

    pendingRestore?.let { (uri, preview) ->
        val manifest = preview.manifest
        val engineActive = engineStatus is EngineStatus.Running || engineStatus is EngineStatus.Starting
        val fileName = displayNameForUri(context, uri) ?: "selected backup"
        ConfirmActionDialog(
            title = "Restore backup?",
            message = buildString {
                append("Archive: $fileName\n")
                append("Created: ${formatEpochMillis(manifest.createdAt).ifBlank { "Unknown" }}\n")
                if (manifest.appVersion.isNotBlank()) append("App version: v${manifest.appVersion}\n")
                append("Contents: settings")
                if (manifest.engineIncluded) append(", Docker engine")
                if (manifest.workspaceIncluded) append(", workspace")
                append(". Current Docker engine data, app settings")
                if (manifest.workspaceIncluded) {
                    append(" and workspace files at ${AppPrefs.workspaceRoot(context)}")
                }
                append(" will be overwritten and cannot be recovered.")
                if (engineActive) {
                    append("\n\nThe Docker engine will stop during restore and restart afterwards.")
                }
            },
            confirmLabel = "Restore",
            destructive = true,
            onDismiss = { pendingRestore = null },
            onConfirm = {
                pendingRestore = null
                AppBackup.startRestore(context, uri)
            },
        )
    }
}

@Composable
fun BackupProgressDialog() {
    val state by AppBackup.state.collectAsState()
    val operation = state.operation ?: return
    CompactDialog(
        onDismissRequest = {},
        title = {
            Text(
                if (operation == BackupOperation.BACKUP) "Creating backup" else "Restoring backup",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    state.stage.ifBlank { "Working…" },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (state.bytesDone > 0) {
                    Text(
                        "${formatBytes(state.bytesDone)} processed",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "Keep DockerDroid open. The engine stops during this operation and restarts afterwards if it was running.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = WarnAmber,
                )
            }
        },
        confirmButton = {},
    )
}
