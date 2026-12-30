package io.dockerdroid.ai

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatFileTime(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
}

private fun safeUploadName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
    return if (base.isEmpty() || base == "." || base == ".." || base.contains('\u0000')) {
        "upload.bin"
    } else {
        base
    }
}

private fun validEntryName(name: String): Boolean {
    val trimmed = name.trim()
    return trimmed.isNotEmpty() && trimmed != "." && trimmed != ".." &&
        !trimmed.contains('/') && !trimmed.contains('\u0000')
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DockerFilesBrowserDialog(
    api: EngineApi?,
    initialPath: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val normalizedInitial = remember(initialPath) {
        val trimmed = initialPath.trim()
        when {
            trimmed.isEmpty() || trimmed == "/" -> "/"
            trimmed.startsWith("/") -> trimmed.trimEnd('/').ifEmpty { "/" }
            else -> "/${trimmed.trimEnd('/')}"
        }
    }
    var currentPath by remember(normalizedInitial) { mutableStateOf(normalizedInitial) }
    var pathReady by remember(normalizedInitial) { mutableStateOf(false) }
    var roots by remember { mutableStateOf<List<DockerFileRoot>>(emptyList()) }
    var entries by remember { mutableStateOf<List<DockerFileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var showNewFolder by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<DockerFileEntry?>(null) }
    var deleteTarget by remember { mutableStateOf<DockerFileEntry?>(null) }
    var previewTarget by remember { mutableStateOf<DockerFileEntry?>(null) }
    var pendingUploadDir by remember { mutableStateOf<String?>(null) }
    var pendingExport by remember { mutableStateOf<DockerFileEntry?>(null) }

    val childDialogOpen = showNewFolder || renameTarget != null ||
        deleteTarget != null || previewTarget != null

    fun openDirectory(path: String) {
        if (busy != null) return
        currentPath = path
        notice = null
        error = null
    }

    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val targetDir = pendingUploadDir
        pendingUploadDir = null
        if (uri == null || targetDir == null) return@rememberLauncherForActivityResult
        val active = api
        if (active == null) {
            error = "Engine is stopped"
            return@rememberLauncherForActivityResult
        }
        val rawName = displayNameForUri(context, uri) ?: uri.lastPathSegment ?: "upload.bin"
        val fileName = safeUploadName(rawName)
        scope.launch {
            busy = "Uploading $fileName…"
            error = null
            notice = null
            var temp: File? = null
            try {
                val uploaded = withContext(Dispatchers.IO) {
                    val tmp = File.createTempFile("dd-upload-", ".tmp", context.cacheDir)
                    temp = tmp
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open the selected file")
                    input.use { source ->
                        tmp.outputStream().use { out -> source.copyTo(out, 64 * 1024) }
                    }
                    active.uploadFile(joinDockerFilePath(targetDir, fileName), tmp)
                }
                notice = "Uploaded ${uploaded.name} to $targetDir"
                refreshTick++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                temp?.delete()
                busy = null
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val target = pendingExport
        pendingExport = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        val active = api
        if (active == null) {
            error = "Engine is stopped"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = "Exporting ${target.name}…"
            error = null
            notice = null
            var temp: File? = null
            try {
                withContext(Dispatchers.IO) {
                    val tmp = File.createTempFile("dd-export-", ".tmp", context.cacheDir)
                    temp = tmp
                    active.downloadFile(target.path, tmp)
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open the destination file")
                    output.use { dest ->
                        tmp.inputStream().use { source -> source.copyTo(dest, 64 * 1024) }
                    }
                }
                val destination = displayNameForUri(context, uri) ?: "selected file"
                notice = "Exported ${target.name} to $destination"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                temp?.delete()
                busy = null
            }
        }
    }

    LaunchedEffect(api, normalizedInitial) {
        pathReady = false
        val active = api
        if (active == null) {
            currentPath = normalizedInitial
            pathReady = true
            return@LaunchedEffect
        }
        val stat = withContext(Dispatchers.IO) {
            runCatching { active.statFile(normalizedInitial) }.getOrNull()
        }
        if (stat != null && !stat.isDir) {
            currentPath = dockerFileParentPath(normalizedInitial)
            previewTarget = stat
        } else if (currentPath != normalizedInitial) {
            currentPath = normalizedInitial
        }
        pathReady = true
    }

    LaunchedEffect(api, currentPath, refreshTick, pathReady) {
        if (!pathReady) return@LaunchedEffect
        val active = api
        if (active == null) {
            roots = emptyList()
            entries = emptyList()
            loading = false
            return@LaunchedEffect
        }
        loading = true
        try {
            val loadedEntries = withContext(Dispatchers.IO) { active.listFiles(currentPath) }
            val loadedRoots = withContext(Dispatchers.IO) {
                runCatching { active.fileRoots() }.getOrDefault(emptyList())
            }
            entries = loadedEntries
            if (loadedRoots.isNotEmpty()) roots = loadedRoots
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            entries = emptyList()
            error = e.message ?: e.toString()
        } finally {
            loading = false
        }
    }

    Dialog(
        onDismissRequest = { if (busy == null && !childDialogOpen) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ScreenHeader("Docker files") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ActionButton(
                            text = "Android Files",
                            enabled = busy == null,
                            onClick = {
                                val safPath = currentPath.takeUnless {
                                    it == "/" || it == "/compose" || it.startsWith("/compose/")
                                }
                                context.findMainActivity()?.openDockerFiles(
                                    documentPath = safPath,
                                )
                            },
                        )
                        ActionButton(
                            text = "Close",
                            primary = true,
                            enabled = busy == null,
                            onClick = onDismiss,
                        )
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = "Current path",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = currentPath,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        CompactAction(
                            text = "Up",
                            color = AccentBlue,
                            enabled = busy == null && currentPath != "/",
                            onClick = { openDirectory(dockerFileParentPath(currentPath)) },
                        )
                    }
                }

                if (roots.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = currentPath == "/",
                            onClick = { openDirectory("/") },
                            label = { Text("All roots", fontSize = 11.sp) },
                        )
                        roots.forEach { root ->
                            val selected = currentPath == root.documentId ||
                                currentPath.startsWith(root.documentId.trimEnd('/') + "/")
                            FilterChip(
                                selected = selected,
                                onClick = { openDirectory(root.documentId) },
                                label = { Text(root.title, fontSize = 11.sp) },
                            )
                        }
                    }
                }

                if (api == null) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            title = "Engine stopped",
                            subtitle = "Start Docker to browse volumes, container files, Compose files and the workspace.",
                        )
                    }
                } else {
                    AdaptiveActions(
                        actions = listOf(
                            ActionItem(
                                label = "New folder",
                                color = AccentBlue,
                                enabled = busy == null && !loading,
                                onClick = { showNewFolder = true },
                            ),
                            ActionItem(
                                label = "Upload",
                                color = AccentBlue,
                                enabled = busy == null,
                                onClick = {
                                    pendingUploadDir = currentPath
                                    uploadLauncher.launch(arrayOf("*/*"))
                                },
                            ),
                            ActionItem(
                                label = "Refresh",
                                enabled = busy == null,
                                onClick = {
                                    error = null
                                    refreshTick++
                                },
                            ),
                        ),
                        maxPerRow = 3,
                    )
                }

                val busyLabel = busy
                if (busyLabel != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = busyLabel,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                error?.let { NoticeBanner(it, ErrRed) }
                notice?.let { NoticeBanner(it, OkGreen) }

                if (api != null) {
                    if (entries.isEmpty() && !loading) {
                        Box(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            EmptyState(
                                title = if (error != null) "Could not read folder" else "Empty folder",
                                subtitle = if (error != null) {
                                    "Use Up or a root chip to navigate elsewhere."
                                } else {
                                    "Upload a file or create a new folder here."
                                },
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(entries, key = { it.path }) { entry ->
                                DockerFileEntryCard(
                                    entry = entry,
                                    busy = busy != null,
                                    protectedRoot = isDockerFileVirtualRoot(entry.path),
                                    onOpen = {
                                        if (entry.isDir) {
                                            openDirectory(entry.path)
                                        } else {
                                            previewTarget = entry
                                        }
                                    },
                                    onExport = {
                                        pendingExport = entry
                                        exportLauncher.launch(entry.name)
                                    },
                                    onRename = { renameTarget = entry },
                                    onDelete = { deleteTarget = entry },
                                )
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f))
                }
            }
        }
    }

    if (showNewFolder && api != null) {
        NewFolderDialog(
            api = api,
            directory = currentPath,
            onDismiss = { showNewFolder = false },
            onCreated = { entry ->
                showNewFolder = false
                notice = "Created folder ${entry.name}"
                error = null
                refreshTick++
            },
        )
    }

    renameTarget?.let { entry ->
        if (api != null) {
            RenameFileDialog(
                api = api,
                entry = entry,
                onDismiss = { renameTarget = null },
                onRenamed = { renamed ->
                    renameTarget = null
                    notice = "Renamed to ${renamed.name}"
                    error = null
                    refreshTick++
                },
            )
        }
    }

    deleteTarget?.let { entry ->
        if (api != null) {
            DeleteFileDialog(
                api = api,
                entry = entry,
                onDismiss = { deleteTarget = null },
                onDeleted = {
                    deleteTarget = null
                    notice = "Deleted ${entry.name}"
                    error = null
                    refreshTick++
                },
            )
        }
    }

    previewTarget?.let { entry ->
        if (api != null) {
            DockerFileViewerDialog(
                api = api,
                entry = entry,
                onDismiss = { previewTarget = null },
                onUpdated = { message ->
                    notice = message
                    error = null
                    refreshTick++
                },
                onExport = {
                    pendingExport = entry
                    exportLauncher.launch(entry.name)
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DockerFileEntryCard(
    entry: DockerFileEntry,
    busy: Boolean,
    protectedRoot: Boolean,
    onOpen: () -> Unit,
    onExport: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                            RoundedCornerShape(8.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (entry.isDir) "DIR" else "FILE",
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (entry.isDir) AccentBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = entry.name,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildList {
                        if (entry.isDir) {
                            add("Folder")
                        } else {
                            add(formatBytes(entry.size))
                        }
                        val time = formatFileTime(entry.mtime)
                        if (time.isNotBlank()) add(time)
                    }.joinToString(" · ")
                    Text(
                        text = meta,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                SmallTag(
                    text = if (entry.isDir) "folder" else "file",
                    color = if (entry.isDir) AccentBlue else DimText,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                CompactAction(
                    text = "Open",
                    color = AccentBlue,
                    enabled = !busy,
                    onClick = onOpen,
                )
                if (!entry.isDir) {
                    CompactAction(
                        text = "Export",
                        color = AccentBlue,
                        enabled = !busy,
                        onClick = onExport,
                    )
                }
                if (!protectedRoot) {
                    CompactAction(
                        text = "Rename",
                        enabled = !busy,
                        onClick = onRename,
                    )
                    CompactAction(
                        text = "Delete",
                        color = ErrRed,
                        enabled = !busy,
                        onClick = onDelete,
                    )
                }
            }
        }
    }
}

@Composable
private fun NewFolderDialog(
    api: EngineApi,
    directory: String,
    onDismiss: () -> Unit,
    onCreated: (DockerFileEntry) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(directory) { mutableStateOf("") }
    var busy by remember(directory) { mutableStateOf(false) }
    var error by remember(directory) { mutableStateOf<String?>(null) }
    val valid = validEntryName(name)
    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("New folder", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Create inside $directory",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Folder name") },
                    singleLine = true,
                    enabled = !busy,
                    isError = name.isNotEmpty() && !valid,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && valid,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val target = joinDockerFilePath(directory, name.trim())
                            val created = withContext(Dispatchers.IO) { api.makeDirectory(target) }
                            onCreated(created)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Creating…" else "Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@Composable
private fun RenameFileDialog(
    api: EngineApi,
    entry: DockerFileEntry,
    onDismiss: () -> Unit,
    onRenamed: (DockerFileEntry) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(entry.path) { mutableStateOf(entry.name) }
    var busy by remember(entry.path) { mutableStateOf(false) }
    var error by remember(entry.path) { mutableStateOf<String?>(null) }
    val valid = validEntryName(name) && name.trim() != entry.name
    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Rename", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = entry.path,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("New name") },
                    singleLine = true,
                    enabled = !busy,
                    isError = name.isNotBlank() && !validEntryName(name),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && valid,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val target = joinDockerFilePath(
                                dockerFileParentPath(entry.path),
                                name.trim(),
                            )
                            val renamed = withContext(Dispatchers.IO) {
                                api.renameFile(entry.path, target)
                            }
                            onRenamed(renamed)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Renaming…" else "Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@Composable
private fun DeleteFileDialog(
    api: EngineApi,
    entry: DockerFileEntry,
    onDismiss: () -> Unit,
    onDeleted: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(entry.path) { mutableStateOf(false) }
    var error by remember(entry.path) { mutableStateOf<String?>(null) }
    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Delete ${if (entry.isDir) "folder" else "file"}?", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (entry.isDir) {
                        "Permanently deletes '${entry.name}' and everything inside it."
                    } else {
                        "Permanently deletes '${entry.name}'."
                    },
                    fontSize = 12.sp,
                )
                Text(
                    text = entry.path,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                error?.let { NoticeBanner(it, ErrRed) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            withContext(Dispatchers.IO) { api.deleteFile(entry.path) }
                            onDeleted()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Deleting…" else "Delete", color = ErrRed, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DockerFileViewerDialog(
    api: EngineApi,
    entry: DockerFileEntry,
    onDismiss: () -> Unit,
    onUpdated: (String) -> Unit,
    onExport: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember(entry.path) { mutableStateOf(true) }
    var busy by remember(entry.path) { mutableStateOf(false) }
    var error by remember(entry.path) { mutableStateOf<String?>(null) }
    var content by remember(entry.path) { mutableStateOf("") }
    var original by remember(entry.path) { mutableStateOf("") }
    var editing by remember(entry.path) { mutableStateOf(false) }
    var canEdit by remember(entry.path) { mutableStateOf(false) }

    LaunchedEffect(entry.path, api) {
        loading = true
        error = null
        canEdit = false
        try {
            if (entry.size > 2L * 1024 * 1024) {
                error = "File is too large to preview (${formatBytes(entry.size)}). Export it to device storage."
            } else {
                val loaded = withContext(Dispatchers.IO) {
                    val tmp = File.createTempFile("dd-preview-", ".tmp", context.cacheDir)
                    try {
                        api.downloadFile(entry.path, tmp)
                        tmp.readBytes()
                    } finally {
                        tmp.delete()
                    }
                }
                if (loaded.take(8192).any { it == 0.toByte() }) {
                    error = "Binary file. Preview is unavailable; export it to device storage."
                } else {
                    val text = String(loaded, Charsets.UTF_8)
                    content = text
                    original = text
                    canEdit = loaded.size <= 512 * 1024
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        } finally {
            loading = false
        }
    }

    CompactDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${formatBytes(entry.size)} · ${entry.path}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (loading || busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                error?.let { NoticeBanner(it, ErrRed) }
                if (!loading && error == null) {
                    if (editing) {
                        OutlinedTextField(
                            value = content,
                            onValueChange = { content = it },
                            enabled = !busy,
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 180.dp, max = 360.dp),
                        )
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            CompactAction(
                                text = "Copy",
                                enabled = !busy,
                                onClick = {
                                    copyTextToClipboard(context, entry.name, content)
                                },
                            )
                            if (canEdit) {
                                CompactAction(
                                    text = "Edit",
                                    color = AccentBlue,
                                    enabled = !busy,
                                    onClick = {
                                        original = content
                                        editing = true
                                    },
                                )
                            }
                            CompactAction(
                                text = "Export",
                                color = AccentBlue,
                                enabled = !busy,
                                onClick = onExport,
                            )
                        }
                        SelectionContainer {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = content.ifEmpty { "(empty file)" },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 340.dp)
                                        .verticalScroll(rememberScrollState())
                                        .padding(8.dp),
                                )
                            }
                        }
                        if (!canEdit) {
                            Text(
                                text = "Editing is limited to text files up to 512 KiB.",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (editing) {
                Button(
                    enabled = !busy && !loading,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            var temp: File? = null
                            try {
                                val saved = withContext(Dispatchers.IO) {
                                    val tmp = File.createTempFile("dd-edit-", ".tmp", context.cacheDir)
                                    temp = tmp
                                    tmp.writeBytes(content.toByteArray(Charsets.UTF_8))
                                    api.uploadFile(entry.path, tmp)
                                }
                                editing = false
                                onUpdated("Saved ${saved.name}")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: e.toString()
                            } finally {
                                temp?.delete()
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "Saving…" else "Save") }
            } else {
                TextButton(
                    enabled = !busy,
                    onClick = onDismiss,
                ) { Text("Close") }
            }
        },
        dismissButton = {
            if (editing) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        content = original
                        editing = false
                        error = null
                    },
                ) { Text("Cancel") }
            }
        },
    )
}
