package com.github.yeicor.dockerdroid

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun volumeArchiveFileName(volumeName: String): String = archiveFileName("volume", volumeName)

@Composable
fun VolumeBackupDialog(
    api: EngineApi,
    volume: VolumeInfo,
    onDismiss: () -> Unit,
    onBackedUp: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(volume.name) { mutableStateOf(false) }
    var error by remember(volume.name) { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-tar")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            error = null
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open the destination file")
                    output.use { api.downloadVolumeArchive(volume.name, it) }
                }
                val destination = displayNameForUri(context, uri) ?: "selected file"
                onBackedUp("Backed up ${volume.name} to $destination")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busy = false
            }
        }
    }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Back up volume", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Saves all data in the local volume '${volume.name}' as a tar archive in device storage. Stop writers first for a consistent snapshot.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    error = null
                    launcher.launch(volumeArchiveFileName(volume.name))
                },
            ) { Text(if (busy) "Backing up…" else "Save tar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@Composable
fun VolumeRestoreDialog(
    api: EngineApi,
    volume: VolumeInfo,
    onDismiss: () -> Unit,
    onRestored: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(volume.name) { mutableStateOf(false) }
    var error by remember(volume.name) { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            error = null
            try {
                withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open the selected archive")
                    input.use { api.uploadVolumeArchive(volume.name, it) }
                }
                val archive = displayNameForUri(context, uri) ?: "archive"
                onRestored("Restored $archive into ${volume.name}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busy = false
            }
        }
    }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Restore volume", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Selects a tar or tar.gz archive (maximum 4 GiB) and extracts it into the local volume '${volume.name}'. Existing files with the same names are replaced; other files stay in place.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        "Uploading and extracting archive…",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    error = null
                    launcher.launch(arrayOf("application/x-tar", "application/x-gzip", "application/octet-stream", "*/*"))
                },
            ) { Text(if (busy) "Restoring…" else "Choose tar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

/** Plain-text summary used by the volume/network detail Copy info actions. */
fun volumeInfoText(volume: VolumeInfo): String = buildString {
    appendLine("Volume: ${volume.name}")
    appendLine("Driver: ${volume.driver}")
    if (volume.scope.isNotBlank()) appendLine("Scope: ${volume.scope}")
    if (volume.project.isNotBlank()) appendLine("Compose project: ${volume.project}")
    appendLine("In use: ${if (volume.inUse) "yes" else "no"}")
    if (volume.usedBy.isNotEmpty()) appendLine("Used by: ${volume.usedBy.joinToString(", ")}")
    if (volume.createdAt.isNotBlank()) appendLine("Created: ${formatTimestamp(volume.createdAt)}")
    if (volume.mountpoint.isNotBlank()) appendLine("Mountpoint: ${volume.mountpoint}")
    if (volume.options.isNotEmpty()) {
        appendLine("Driver options:")
        volume.options.toSortedMap().forEach { (key, value) -> appendLine("  $key=$value") }
    }
    if (volume.labels.isNotEmpty()) {
        appendLine("Labels:")
        volume.labels.toSortedMap().forEach { (key, value) -> appendLine("  $key=$value") }
    }
}.trimEnd()

fun networkInfoText(network: NetworkInfo): String = buildString {
    appendLine("Network: ${network.name}")
    appendLine("ID: ${network.id}")
    appendLine("Driver: ${network.driver}")
    appendLine("Scope: ${network.scope}")
    if (network.createdAt.isNotBlank()) appendLine("Created: ${formatTimestamp(network.createdAt)}")
    val flags = buildList {
        if (network.internal) add("internal")
        if (network.attachable) add("attachable")
        if (network.ipv6) add("ipv6")
        if (network.builtin) add("built-in")
    }.joinToString(", ").ifBlank { "none" }
    appendLine("Flags: $flags")
    if (network.project.isNotBlank()) appendLine("Compose project: ${network.project}")
    if (network.ipam.isNotEmpty()) {
        appendLine("IPAM:")
        network.ipam.forEach { cfg ->
            val parts = listOfNotNull(
                cfg.subnet.takeIf { it.isNotBlank() },
                cfg.ipRange.takeIf { it.isNotBlank() }?.let { "range $it" },
                cfg.gateway.takeIf { it.isNotBlank() }?.let { "gateway $it" },
            ).joinToString(" · ").ifBlank { "(auto)" }
            appendLine("  $parts")
        }
    }
    if (network.endpoints.isNotEmpty()) {
        appendLine("Connected containers:")
        network.endpoints.forEach { ep ->
            val parts = listOfNotNull(
                ep.name.ifBlank { ep.id.take(12) },
                ep.ipv4.takeIf { it.isNotBlank() },
                ep.ipv6.takeIf { it.isNotBlank() },
                ep.aliases.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "aliases: $it" },
            ).joinToString(" · ")
            appendLine("  $parts")
        }
    }
    if (network.options.isNotEmpty()) {
        appendLine("Options:")
        network.options.toSortedMap().forEach { (key, value) -> appendLine("  $key=$value") }
    }
    if (network.labels.isNotEmpty()) {
        appendLine("Labels:")
        network.labels.toSortedMap().forEach { (key, value) -> appendLine("  $key=$value") }
    }
}.trimEnd()
