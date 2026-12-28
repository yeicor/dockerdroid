package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

@Composable
fun ImagesScreen(status: EngineStatus) {
    val running = status as? EngineStatus.Running
    val api = running?.let { EngineApi(it.handshake) }
    val scope = rememberCoroutineScope()

    var images by remember { mutableStateOf<List<ImageInfo>>(emptyList()) }
    var pullRef by remember { mutableStateOf(AppPrefs.DEFAULT_OPENCODE_IMAGE) }
    var pulling by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var pendingRemove by remember { mutableStateOf<ImageInfo?>(null) }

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
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ScreenHeader("Images") {
            if (api != null) {
                Text(
                    "${images.size}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedTextField(
                value = pullRef,
                onValueChange = { pullRef = it },
                placeholder = { Text("Image reference", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { doPull() }, enabled = !pulling) {
                Text(if (pulling) "…" else "Pull")
            }
        }
        CompactAction(
            text = "OpenCode image",
            onClick = { pullRef = AppPrefs.DEFAULT_OPENCODE_IMAGE },
            enabled = !pulling,
        )
        if (pulling) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        message?.let { Text(it, fontSize = 11.sp, color = OkGreen) }
        error?.let { Text(it, fontSize = 11.sp, color = ErrRed) }

        if (api == null) {
            Text(
                "Engine is stopped.",
                color = DimText,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (images.isEmpty()) {
                    item {
                        Text(
                            "No images yet.",
                            color = DimText,
                            fontSize = 12.sp,
                        )
                    }
                }
                items(images, key = { it.id }) { img ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = img.repoTags.firstOrNull() ?: "<none>",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                SmallTag(img.platform, AccentBlue)
                            }
                            Text(
                                text = "ID ${img.shortId} · ${formatBytes(img.size)}" +
                                    if (img.source.isNotBlank()) " · ${img.source}" else "",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (img.repoTags.size > 1) {
                                Text(
                                    text = "Also: ${img.repoTags.drop(1).joinToString(", ")}",
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
