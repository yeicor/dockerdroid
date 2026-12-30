package io.dockerdroid.ai

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Tag image", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Prune images", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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

@Composable
fun PushImageDialog(
    api: EngineApi,
    ref: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(ref) { mutableStateOf(false) }
    var error by remember(ref) { mutableStateOf<String?>(null) }
    var result by remember(ref) { mutableStateOf<ImagePushResult?>(null) }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Push image", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val pushed = result
                if (pushed == null) {
                    Text(
                        "Pushes $ref to its configured registry using saved credentials. Only native linux/arm64 image content is pushed.",
                        fontSize = 12.sp,
                    )
                    if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    error?.let { NoticeBanner(it, ErrRed) }
                } else {
                    Text(
                        "Pushed ${pushed.ref}",
                        fontSize = 12.sp,
                        color = OkGreen,
                    )
                    SelectionContainer {
                        Text(
                            text = pushed.output.ifBlank { "Push completed." },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (result == null) {
                Button(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                result = withContext(Dispatchers.IO) { api.pushImage(ref) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: e.toString()
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "Pushing…" else "Push") }
            } else {
                Button(onClick = onDismiss) { Text("Close") }
            }
        },
        dismissButton = {
            if (result == null) {
                TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
            }
        },
    )
}

@Composable
fun ImageDetailsDialog(
    api: EngineApi,
    image: ImageInfo,
    onDismiss: () -> Unit,
    onRun: (() -> Unit)? = null,
    onTag: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
    onAssistant: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ref = image.repoTags.firstOrNull() ?: image.id
    var detail by remember(image.id) { mutableStateOf<ImageDetail?>(null) }
    var loading by remember(image.id) { mutableStateOf(true) }
    var error by remember(image.id) { mutableStateOf<String?>(null) }
    var history by remember(image.id) { mutableStateOf<List<ImageHistoryEntry>?>(null) }
    var historyBusy by remember(image.id) { mutableStateOf(false) }
    var historyError by remember(image.id) { mutableStateOf<String?>(null) }
    var showHistory by remember(image.id) { mutableStateOf(false) }
    var showPush by remember(image.id) { mutableStateOf(false) }
    var saveBusy by remember(image.id) { mutableStateOf(false) }
    var saveError by remember(image.id) { mutableStateOf<String?>(null) }
    var saveNotice by remember(image.id) { mutableStateOf<String?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-tar")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            saveBusy = true
            saveError = null
            saveNotice = null
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open the destination file")
                    output.use { api.saveImage(ref, it) }
                }
                saveNotice = "Saved $ref to ${displayNameForUri(context, uri) ?: "selected file"}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                saveError = e.message ?: e.toString()
            } finally {
                saveBusy = false
            }
        }
    }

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

    CompactDialog(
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
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
                detail?.let { d ->
                    ActionBar(
                        actions = buildList {
                            if (onRun != null) {
                                add(ActionItem(
                                    label = "Run",
                                    color = OkGreen,
                                    onClick = onRun,
                                ))
                            }
                            add(ActionItem(
                                label = "Copy",
                                onClick = {
                                    copyTextToClipboard(context, "Image inspect", imageDetailText(d))
                                },
                            ))
                        },
                        overflow = buildList {
                            if (onTag != null) {
                                add(ActionItem(
                                    label = "Tag",
                                    color = AccentBlue,
                                    onClick = onTag,
                                ))
                            }
                            add(ActionItem(
                                label = if (showHistory) "Hide history" else "History",
                                enabled = !historyBusy,
                                onClick = {
                                    if (showHistory) {
                                        showHistory = false
                                    } else {
                                        showHistory = true
                                        if (history == null) {
                                            historyBusy = true
                                            historyError = null
                                            scope.launch {
                                                try {
                                                    history = withContext(Dispatchers.IO) { api.imageHistory(ref) }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    historyError = e.message ?: e.toString()
                                                } finally {
                                                    historyBusy = false
                                                }
                                            }
                                        }
                                    }
                                },
                            ))
                            if (image.repoTags.isNotEmpty()) {
                                add(ActionItem(
                                    label = "Push",
                                    color = WarnAmber,
                                    onClick = { showPush = true },
                                ))
                            }
                            add(ActionItem(
                                label = if (saveBusy) "Saving…" else "Save tar",
                                color = AccentBlue,
                                enabled = !saveBusy,
                                onClick = { saveLauncher.launch(archiveFileName("image", ref)) },
                            ))
                            if (onAssistant != null) {
                                add(ActionItem(
                                    label = "Assistant",
                                    color = AccentBlue,
                                    onClick = onAssistant,
                                ))
                            }
                            if (onRemove != null) {
                                add(ActionItem(
                                    label = "Remove",
                                    color = ErrRed,
                                    onClick = onRemove,
                                ))
                            }
                        },
                    )
                    if (saveBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    saveError?.let { NoticeBanner(it, ErrRed) }
                    saveNotice?.let { NoticeBanner(it, OkGreen) }
                    if (showHistory) {
                        if (historyBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        historyError?.let { NoticeBanner(it, ErrRed) }
                        history?.let { entries ->
                            if (entries.isEmpty()) {
                                Text(
                                    "No image history.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                SelectionContainer {
                                    Text(
                                        text = entries.joinToString("\n") { h ->
                                            val whenText = if (h.createdAt.isNotBlank()) formatTimestamp(h.createdAt) else ""
                                            val tags = if (h.tags.isEmpty()) "" else " [${h.tags.joinToString(", ")}]"
                                            "${h.id.removePrefix("sha256:").take(12)}  $whenText${tags}\n  ${h.createdBy.ifBlank { h.comment }}"
                                        },
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                    )
                                }
                            }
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
    if (showPush) {
        PushImageDialog(
            api = api,
            ref = ref,
            onDismiss = { showPush = false },
        )
    }
}

@Composable
fun ImageSearchDialog(
    api: EngineApi,
    initialQuery: String = "",
    onDismiss: () -> Unit,
    onPulled: (String) -> Unit,
    onRun: ((String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var term by remember(initialQuery) { mutableStateOf(initialQuery.trim()) }
    var searching by remember { mutableStateOf(false) }
    var pullingName by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<ImageSearchResult>>(emptyList()) }
    var hasSearched by remember { mutableStateOf(false) }

    fun runSearch() {
        val query = term.trim()
        if (query.isEmpty()) {
            error = "Enter a Docker Hub search term"
            return
        }
        scope.launch {
            searching = true
            error = null
            notice = null
            try {
                results = withContext(Dispatchers.IO) { api.searchImages(query) }
                hasSearched = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                searching = false
            }
        }
    }

    fun pullResult(result: ImageSearchResult, runAfter: Boolean) {
        scope.launch {
            pullingName = result.name
            error = null
            notice = null
            try {
                withContext(Dispatchers.IO) { api.pullImage(result.name) }
                val ref = result.name
                onPulled(ref)
                if (runAfter && onRun != null) {
                    onDismiss()
                    onRun(ref)
                } else {
                    notice = "Pulled $ref:latest"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                pullingName = null
            }
        }
    }

    CompactDialog(
        onDismissRequest = { if (!searching && pullingName == null) onDismiss() },
        title = { Text("Search Docker Hub", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = term,
                    onValueChange = { term = it },
                    label = { Text("Search term") },
                    placeholder = { Text("alpine, postgres, nginx") },
                    singleLine = true,
                    enabled = !searching && pullingName == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                AdaptiveActions(
                    actions = listOf(
                        ActionItem(
                            label = if (searching) "Searching…" else "Search",
                            primary = true,
                            enabled = !searching && pullingName == null && term.isNotBlank(),
                            onClick = { runSearch() },
                        ),
                    ),
                )
                if (searching || pullingName != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                error?.let { NoticeBanner(it, ErrRed) }
                notice?.let { NoticeBanner(it, OkGreen) }
                Text(
                    "Results are official Docker Hub images and community repositories. Pulls stay native linux/arm64.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (hasSearched && results.isEmpty() && !searching) {
                    Text(
                        "No repositories found.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (results.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        results.forEach { result ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = result.name,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (result.isOfficial) {
                                            SmallTag("Official", AccentBlue)
                                        } else if (result.isAutomated) {
                                            SmallTag("Automated", OkGreen)
                                        }
                                    }
                                    if (result.description.isNotBlank()) {
                                        Text(
                                            text = result.description,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = if (result.starCount > 0) "★ ${result.starCount}" else "",
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f),
                                        )
                                        CompactAction(
                                            text = if (pullingName == result.name) "Pulling…" else "Pull",
                                            color = OkGreen,
                                            enabled = pullingName == null && !searching,
                                            onClick = { pullResult(result, runAfter = false) },
                                        )
                                        if (onRun != null) {
                                            CompactAction(
                                                text = "Pull & run",
                                                color = AccentBlue,
                                                enabled = pullingName == null && !searching,
                                                onClick = { pullResult(result, runAfter = true) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !searching && pullingName == null,
            ) { Text("Close") }
        },
    )
}

@Composable
fun ImageImportDialog(
    api: EngineApi,
    archiveName: String,
    uri: Uri,
    onDismiss: () -> Unit,
    onImported: (ImageImportResult) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var repo by remember { mutableStateOf("") }
    var tag by remember { mutableStateOf("latest") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val trimmedRepo = repo.trim()
    val trimmedTag = tag.trim().ifBlank { "latest" }
    val repoValid = trimmedRepo.isNotEmpty() &&
        trimmedRepo.none { it.isWhitespace() } &&
        !trimmedRepo.contains('@')
    val tagValid = trimmedTag.isNotEmpty() && trimmedTag.none { it.isWhitespace() } && !trimmedTag.contains(':')

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Import rootfs tar", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Creates a native linux/arm64 image from the selected rootfs tar archive.",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
                Text(
                    text = "Archive: $archiveName",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = repo,
                    onValueChange = { repo = it },
                    label = { Text("Repository") },
                    placeholder = { Text("my-rootfs") },
                    singleLine = true,
                    enabled = !busy,
                    isError = repo.isNotBlank() && !repoValid,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tag,
                    onValueChange = { tag = it },
                    label = { Text("Tag") },
                    placeholder = { Text("latest") },
                    singleLine = true,
                    enabled = !busy,
                    isError = !tagValid,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Message (optional)") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && repoValid && tagValid,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val input = context.contentResolver.openInputStream(uri)
                                    ?: throw IllegalStateException("Could not open the selected archive")
                                input.use {
                                    api.importImage(
                                        repo = trimmedRepo,
                                        tag = trimmedTag,
                                        message = message.trim(),
                                        input = it,
                                    )
                                }
                            }
                            onImported(result)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Importing…" else "Import") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}
