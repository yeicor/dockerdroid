package io.dockerdroid.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun imageDetailText(d: ImageDetail): String = buildString {
    appendLine("ID: ${d.id}")
    appendLine("Tags: ${if (d.repoTags.isEmpty()) "<none>" else d.repoTags.joinToString(", ")}")
    if (d.repoDigests.isNotEmpty()) {
        appendLine("Digests:")
        d.repoDigests.forEach { appendLine("  $it") }
    }
    if (d.created.isNotBlank()) appendLine("Created: ${formatTimestamp(d.created)}")
    appendLine("Size: ${formatBytes(d.size)}")
    val platform = listOf(d.os, d.architecture, d.variant).filter { it.isNotBlank() }.joinToString("/")
    if (platform.isNotBlank()) appendLine("Platform: $platform")
    if (d.author.isNotBlank()) appendLine("Author: ${d.author}")
    if (d.comment.isNotBlank()) appendLine("Comment: ${d.comment}")
    if (d.workingDir.isNotBlank()) appendLine("WorkDir: ${d.workingDir}")
    if (d.user.isNotBlank()) appendLine("User: ${d.user}")
    if (d.entrypoint.isNotEmpty()) appendLine("Entrypoint: ${d.entrypoint.joinToString(" ")}")
    if (d.cmd.isNotEmpty()) appendLine("Cmd: ${d.cmd.joinToString(" ")}")
    if (d.exposedPorts.isNotEmpty()) appendLine("Exposed: ${d.exposedPorts.joinToString(", ")}")
    if (d.labels.isNotEmpty()) {
        appendLine("Labels:")
        d.labels.toSortedMap().forEach { (k, v) -> appendLine("  $k=$v") }
    }
}

@Composable
fun TagImageDialog(
    api: EngineApi,
    image: ImageInfo,
    onDismiss: () -> Unit,
    onTagged: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sourceRef = image.repoTags.firstOrNull() ?: image.id
    var target by remember(image.id) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Tag image", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Source: $sourceRef",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("New reference") },
                    placeholder = { Text("repo:tag") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && target.isNotBlank(),
                onClick = {
                    val trimmed = target.trim()
                    if (trimmed == sourceRef) {
                        error = "Target must differ from the source reference"
                        return@Button
                    }
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            withContext(Dispatchers.IO) { api.tagImage(sourceRef, trimmed) }
                            onTagged(trimmed)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Tagging…" else "Tag") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@Composable
fun PruneImagesDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onPruned: (ImagePruneResult) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var danglingOnly by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Prune images", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Checkbox(
                        checked = danglingOnly,
                        onCheckedChange = { danglingOnly = it },
                        enabled = !busy,
                    )
                    Text("Dangling only", fontSize = 12.sp)
                }
                Text(
                    text = if (danglingOnly) "Removes untagged images." else "Removes all unused images.",
                    fontSize = 12.sp,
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
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val result = withContext(Dispatchers.IO) { api.pruneImages(danglingOnly) }
                            onPruned(result)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Pruning…" else "Prune") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImageDetailsDialog(
    api: EngineApi,
    image: ImageInfo,
    onDismiss: () -> Unit,
    onAssistant: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val ref = image.repoTags.firstOrNull() ?: image.id
    var detail by remember(image.id) { mutableStateOf<ImageDetail?>(null) }
    var loading by remember(image.id) { mutableStateOf(true) }
    var error by remember(image.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(image.id) {
        loading = true
        error = null
        try {
            detail = withContext(Dispatchers.IO) { api.inspectImage(ref) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        } finally {
            loading = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Image · ${image.displayName}",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
                detail?.let { d ->
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactAction(
                            text = "Copy",
                            onClick = {
                                copyTextToClipboard(context, "Image inspect", imageDetailText(d))
                            },
                        )
                        if (onAssistant != null) {
                            CompactAction(
                                text = "Assistant",
                                color = AccentBlue,
                                onClick = onAssistant,
                            )
                        }
                    }
                    SelectionContainer {
                        Text(
                            text = imageDetailText(d),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
