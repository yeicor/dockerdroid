package com.github.yeicor.dockerdroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val buildTagRegex = Regex("^[A-Za-z0-9][A-Za-z0-9._/:@-]{0,511}$")
private val buildArgNameRegex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
private val buildNetworkRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$")

private fun parseBuildTags(text: String): List<String> =
    text.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

private fun parseBuildArgs(text: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (raw in text.lines()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val eq = line.indexOf('=')
        require(eq > 0) { "Build arg must be KEY=value: $line" }
        val key = line.substring(0, eq).trim()
        require(buildArgNameRegex.matches(key)) { "Invalid build arg name: $key" }
        out[key] = line.substring(eq + 1)
    }
    return out
}

@Composable
fun BuildImageDialog(
    api: EngineApi,
    onDismiss: () -> Unit,
    onBuilt: (List<String>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var context by remember { mutableStateOf("/workspace") }
    var dockerfile by remember { mutableStateOf("Dockerfile") }
    var tagsText by remember { mutableStateOf("") }
    var argsText by remember { mutableStateOf("") }
    var labelsText by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var network by remember { mutableStateOf("") }
    var extraHosts by remember { mutableStateOf("") }
    var shmMb by remember { mutableStateOf("") }
    var noCache by remember { mutableStateOf(false) }
    var pull by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var output by remember { mutableStateOf("") }
    var builtTags by remember { mutableStateOf<List<String>?>(null) }

    fun startBuild() {
        val tags = parseBuildTags(tagsText)
        if (tags.isEmpty()) {
            error = "Enter at least one image tag"
            return
        }
        val invalidTag = tags.firstOrNull { !buildTagRegex.matches(it) }
        if (invalidTag != null) {
            error = "Invalid image tag: $invalidTag"
            return
        }
        val contextPath = context.trim().ifEmpty { "/workspace" }
        val dockerfilePath = dockerfile.trim().ifEmpty { "Dockerfile" }
        val buildArgs = try {
            parseBuildArgs(argsText)
        } catch (e: IllegalArgumentException) {
            error = e.message ?: "Invalid build args"
            return
        }
        val buildLabels = try {
            parseKeyValueLines(labelsText, "Build labels")
        } catch (e: IllegalArgumentException) {
            error = e.message ?: "Invalid build labels"
            return
        }
        val buildNetwork = network.trim()
        if (buildNetwork.isNotEmpty() && !buildNetworkRegex.matches(buildNetwork)) {
            error = "Invalid build network: $buildNetwork"
            return
        }
        val buildExtraHosts = parseStringList(extraHosts)
        val shmText = shmMb.trim()
        val shmSizeBytes = if (shmText.isEmpty()) {
            0L
        } else {
            val value = shmText.toLongOrNull()
            if (value == null || value < 0L || value > 1_048_576L) {
                error = "Shared memory must be a whole number of MB between 0 and 1048576"
                return
            }
            value * 1024L * 1024L
        }
        scope.launch {
            busy = true
            error = null
            output = ""
            builtTags = null
            try {
                val text = withContext(Dispatchers.IO) {
                    api.buildImage(
                        tags = tags,
                        context = contextPath,
                        dockerfile = dockerfilePath,
                        buildArgs = buildArgs,
                        labels = buildLabels,
                        target = target.trim(),
                        network = buildNetwork,
                        extraHosts = buildExtraHosts,
                        shmSizeBytes = shmSizeBytes,
                        noCache = noCache,
                        pull = pull,
                        load = true,
                    )
                }
                output = text
                builtTags = tags
                onBuilt(tags)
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
        title = { Text("Build image", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = context,
                    onValueChange = { context = it },
                    label = { Text("Context") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionStrip(
                    actions = buildList {
                    add(ActionItem("/workspace", enabled = !busy, onClick = { context = "/workspace" }))
                    add(ActionItem("/compose", enabled = !busy, onClick = { context = "/compose" }))
                                    },
                )
                OutlinedTextField(
                    value = dockerfile,
                    onValueChange = { dockerfile = it },
                    label = { Text("Dockerfile") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tagsText,
                    onValueChange = { tagsText = it },
                    label = { Text("Tags") },
                    placeholder = { Text("app:latest") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = argsText,
                    onValueChange = { argsText = it },
                    label = { Text("Build args") },
                    placeholder = { Text("KEY=value (one per line)") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = labelsText,
                    onValueChange = { labelsText = it },
                    label = { Text("Labels") },
                    placeholder = { Text("org.opencontainers.image.title=My app (one per line)") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("Target stage") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = network,
                    onValueChange = { network = it },
                    label = { Text("Network (optional)") },
                    placeholder = { Text("default, host, none or network name") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = extraHosts,
                    onValueChange = { extraHosts = it },
                    label = { Text("Extra hosts (host:ip per line)") },
                    placeholder = { Text("api.local:10.0.0.5\nhost.docker.internal:host-gateway") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = shmMb,
                    onValueChange = { shmMb = it.filter(Char::isDigit).take(7) },
                    label = { Text("Shared memory MB (optional)") },
                    placeholder = { Text("64") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Checkbox(checked = noCache, onCheckedChange = { noCache = it }, enabled = !busy)
                    Text("No cache", fontSize = 12.sp)
                    Checkbox(checked = pull, onCheckedChange = { pull = it }, enabled = !busy)
                    Text("Pull", fontSize = 12.sp)
                }
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                builtTags?.let {
                    NoticeBanner("Built ${it.joinToString(", ")}", OkGreen)
                }
                error?.let { NoticeBanner(it, ErrRed) }
                if (output.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = output,
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (builtTags != null) {
                TextButton(onClick = onDismiss) { Text("Close") }
            } else {
                TextButton(onClick = { startBuild() }, enabled = !busy) {
                    Text(if (busy) "Building…" else "Build")
                }
            }
        },
        dismissButton = {
            if (builtTags == null) {
                TextButton(onClick = onDismiss, enabled = !busy) { Text("Close") }
            }
        },
    )
}
