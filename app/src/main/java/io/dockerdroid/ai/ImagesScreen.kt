package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImagesScreen(status: EngineStatus) {
    val context = LocalContext.current
    val running = status as? EngineStatus.Running
    val api = running?.let { EngineApi(it.handshake) }
    val scope = rememberCoroutineScope()

    val assistantRevision by AssistantState.revision.collectAsState()
    val assistantProvider = remember(assistantRevision) { AppPrefs.assistantProvider(context) }
    val quickImage = AppPrefs.assistantImage(context, assistantProvider)
    var images by remember { mutableStateOf<List<ImageInfo>>(emptyList()) }
    var pullRef by remember { mutableStateOf(quickImage) }
    var pulling by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var pendingRemove by remember { mutableStateOf<ImageInfo?>(null) }
    var detailsFor by remember { mutableStateOf<ImageInfo?>(null) }
    var tagFor by remember { mutableStateOf<ImageInfo?>(null) }
    var showBuild by remember { mutableStateOf(false) }
    var showPrune by remember { mutableStateOf(false) }

    LaunchedEffect(assistantProvider) {
        pullRef = AppPrefs.assistantImage(context, assistantProvider)
    }

    LaunchedEffect(status, refreshTick) {
        if (api == null) {
            images = emptyList()
            return@LaunchedEffect
        }
        while (isActive) {
            try {
                val list = withContext(Dispatchers.IO) { api.listImages() }
                images = list.sortedByDescending { it.created }
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(3000)
        }
    }

    fun refresh() {
        refreshTick++
    }

    fun doPull() {
        val ref = pullRef.trim()
        if (ref.isEmpty()) {
            error = "Enter an image reference"
            return
        }
        if (api == null) {
            error = "Start the engine first"
            return
        }
        scope.launch {
            pulling = true
            error = null
            message = "Pulling $ref…"
            try {
                val img = withContext(Dispatchers.IO) { api.pullImage(ref) }
                message = "Pulled ${img.repoTags.firstOrNull() ?: img.shortId}"
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                message = null
            } finally {
                pulling = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenHeader("Images") {
            if (api != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmallTag("${images.size}", AccentBlue)
                    CompactAction("Prune", onClick = { showPrune = true })
                    CompactAction("Build", onClick = { showBuild = true })
                }
            }
        }

        if (api == null) {
            EngineRequiredCard(
                status = status,
                onStart = { EngineService.start(context) },
            )
        } else {
            SectionCard("Pull image") {
                OutlinedTextField(
                    value = pullRef,
                    onValueChange = { pullRef = it },
                    placeholder = { Text("Image reference") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = { doPull() }, enabled = !pulling) {
                        Text(if (pulling) "Pulling…" else "Pull")
                    }
                    CompactAction(
                        text = if (assistantProvider == AssistantProvider.NONE) "OpenCode image"
                        else "${assistantProvider.label} image",
                        onClick = { pullRef = AppPrefs.assistantImage(context, assistantProvider) },
                        enabled = !pulling,
                    )
                }
                if (pulling) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            message?.let { NoticeBanner(it, OkGreen) }
            error?.let { NoticeBanner(it, ErrRed) }

            if (images.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    EmptyState(
                        title = "No images",
                        subtitle = "Pull an image to get started.",
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(images, key = { it.id }) { img ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = img.repoTags.firstOrNull() ?: "<none>",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp,
                                        lineHeight = 19.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    SmallTag(img.platform, AccentBlue)
                                }
                                Text(
                                    text = "ID ${img.shortId} · ${formatBytes(img.size)}" +
                                        if (img.source.isNotBlank()) " · ${img.source}" else "",
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (img.repoTags.size > 1) {
                                    Text(
                                        text = "Also: ${img.repoTags.drop(1).joinToString(", ")}",
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    CompactAction(
                                        text = "Details",
                                        color = AccentBlue,
                                        onClick = { detailsFor = img },
                                    )
                                    CompactAction(
                                        text = "Tag",
                                        color = AccentBlue,
                                        onClick = { tagFor = img },
                                    )
                                    CompactAction(
                                        text = "Remove",
                                        color = ErrRed,
                                        onClick = { pendingRemove = img },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBuild && api != null) {
        BuildImageDialog(
            api = api,
            onDismiss = { showBuild = false },
            onBuilt = { tags ->
                message = "Built ${tags.joinToString(", ")}"
                error = null
                refresh()
            },
        )
    }

    if (showPrune && api != null) {
        PruneImagesDialog(
            api = api,
            onDismiss = { showPrune = false },
            onPruned = { result ->
                showPrune = false
                message = if (result.deleted.isEmpty()) {
                    "No unused images to prune"
                } else {
                    val count = result.deleted.size
                    "Pruned $count image${if (count == 1) "" else "s"} · reclaimed ${formatBytes(result.reclaimedBytes)}"
                }
                error = null
                refresh()
            },
        )
    }

    detailsFor?.let { img ->
        if (api != null) {
            ImageDetailsDialog(
                api = api,
                image = img,
                onDismiss = { detailsFor = null },
            )
        }
    }

    tagFor?.let { img ->
        if (api != null) {
            TagImageDialog(
                api = api,
                image = img,
                onDismiss = { tagFor = null },
                onTagged = { target ->
                    tagFor = null
                    message = "Tagged ${img.displayName} as $target"
                    error = null
                    refresh()
                },
            )
        }
    }

    pendingRemove?.let { img ->
        ConfirmActionDialog(
            title = "Remove image?",
            message = "Removes ${img.repoTags.firstOrNull() ?: img.shortId}.",
            confirmLabel = "Remove",
            onDismiss = { pendingRemove = null },
            onConfirm = {
                pendingRemove = null
                if (api == null) {
                    error = "Engine is stopped"
                    message = null
                } else {
                    scope.launch {
                        error = null
                        val ref = img.repoTags.firstOrNull() ?: img.id
                        try {
                            val removed = withContext(Dispatchers.IO) {
                                api.removeImages(listOf(ref), force = false)
                            }
                            message = "Removed ${removed.joinToString(", ").ifBlank { img.displayName }}"
                            refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                            message = null
                        }
                    }
                }
            },
        )
    }
}
