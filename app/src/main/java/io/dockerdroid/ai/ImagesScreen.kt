package io.dockerdroid.ai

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
import androidx.compose.ui.text.font.FontWeight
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
            message = "Pulling $ref … (native linux/arm64 only; other platforms are rejected)"
            try {
                val img = withContext(Dispatchers.IO) { api.pullImage(ref) }
                message = "Pulled ${img.repoTags.firstOrNull() ?: img.shortId} (${img.platform})"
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
        OutlinedTextField(
            value = pullRef,
            onValueChange = { pullRef = it },
            label = { Text("Image reference") },
            placeholder = { Text("ghcr.io/anomalyco/opencode:latest") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { doPull() }, enabled = !pulling) {
                Text(if (pulling) "Pulling…" else "Pull image")
            }
            TextButton(onClick = { pullRef = AppPrefs.DEFAULT_OPENCODE_IMAGE }) {
                Text("OpenCode image")
            }
        }
        if (pulling) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                "Pulls stream layers in-app and only accept native linux/arm64 manifests.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        message?.let { Text(it, fontSize = 12.sp, color = OkGreen) }
        error?.let { Text(it, fontSize = 12.sp, color = ErrRed) }

        if (api == null) {
            Text(
                "Engine is not running. Start it from the Dashboard to list or pull images.",
                color = DimText,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 12.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (images.isEmpty()) {
                    item {
                        Text(
                            "No images yet. Pull ${AppPrefs.DEFAULT_OPENCODE_IMAGE} to get started.",
                            color = DimText,
                            fontSize = 13.sp,
                        )
                    }
                }
                items(images, key = { it.id }) { img ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = img.repoTags.firstOrNull() ?: "<none>",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = img.platform,
                                    fontSize = 11.sp,
                                    color = AccentBlue,
                                )
                            }
                            Text(
                                text = "ID ${img.shortId} · ${formatBytes(img.size)} · ${img.source.ifBlank { "local build" }}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (img.repoTags.size > 1) {
                                Text(
                                    text = "Also tagged: ${img.repoTags.drop(1).joinToString(", ")}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (img.created.isNotBlank()) {
                                Text(
                                    text = "Created ${formatTimestamp(img.created)}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(
                                onClick = {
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
                            ) {
                                Text("Remove", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
