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
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun containerArchiveFileName(containerName: String, containerPath: String): String {
    fun sanitize(value: String, fallback: String): String = value
        .map { ch -> if (ch.isLetterOrDigit() || ch == '.' || ch == '-' || ch == '_') ch else '_' }
        .joinToString("")
        .trim('_', '.', '-')
        .take(40)
        .ifBlank { fallback }
    val base = containerPath.trimEnd('/').substringAfterLast('/').ifBlank { "root" }
    return "${sanitize(containerName, "container")}-${sanitize(base, "root")}.tar"
}

@Composable
fun ContainerCopyOutDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
    onCopied: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var containerPath by remember(container.id) { mutableStateOf("/") }
    var busy by remember(container.id) { mutableStateOf(false) }
    var error by remember(container.id) { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-tar")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val sourcePath = containerPath.trim()
        scope.launch {
            busy = true
            error = null
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open the destination file")
                    output.use { api.downloadContainerArchive(container.id, sourcePath, it) }
                }
                onCopied("Copied $sourcePath from ${container.name} to ${displayNameForUri(context, uri) ?: "selected file"}")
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
        title = { Text("Copy from container", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Saves a file or directory from ${container.name} as a tar archive in device storage. Works for running and stopped containers.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = containerPath,
                    onValueChange = { containerPath = it },
                    label = { Text("Path inside container") },
                    placeholder = { Text("/etc/hosts") },
                    singleLine = true,
                    enabled = !busy,
                    isError = containerPath.trim().let { it.isEmpty() || !it.startsWith("/") },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && containerPath.trim().let { it.isNotEmpty() && it.startsWith("/") },
                onClick = {
                    error = null
                    launcher.launch(containerArchiveFileName(container.name, containerPath.trim()))
                },
            ) { Text(if (busy) "Copying…" else "Save tar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@Composable
fun ContainerCopyInDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
    onCopied: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var containerPath by remember(container.id) { mutableStateOf("/") }
    var pendingPath by remember(container.id) { mutableStateOf("/") }
    var busy by remember(container.id) { mutableStateOf(false) }
    var error by remember(container.id) { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val destinationPath = pendingPath
        scope.launch {
            busy = true
            error = null
            try {
                withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open the selected archive")
                    input.use { api.uploadContainerArchive(container.id, destinationPath, it) }
                }
                onCopied(
                    "Extracted ${displayNameForUri(context, uri) ?: "archive"} into " +
                        "${container.name}:$destinationPath"
                )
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
        title = { Text("Copy to container", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Selects a tar archive from device storage and extracts it into a directory inside ${container.name}. Works for running and stopped containers.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = containerPath,
                    onValueChange = { containerPath = it },
                    label = { Text("Destination directory in container") },
                    placeholder = { Text("/") },
                    singleLine = true,
                    enabled = !busy,
                    isError = containerPath.trim().let { it.isEmpty() || !it.startsWith("/") },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth(),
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
                enabled = !busy && containerPath.trim().let { it.isNotEmpty() && it.startsWith("/") },
                onClick = {
                    error = null
                    pendingPath = containerPath.trim()
                    launcher.launch(arrayOf("application/x-tar", "application/x-gzip", "application/octet-stream", "*/*"))
                },
            ) { Text(if (busy) "Copying…" else "Choose tar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}
