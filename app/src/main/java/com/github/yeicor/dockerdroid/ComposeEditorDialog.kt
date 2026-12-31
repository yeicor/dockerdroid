package com.github.yeicor.dockerdroid

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

data class ComposeEditorState(
    val name: String,
    val content: String,
    val editing: Boolean,
)

val composeNameRegex = Regex("^[a-z0-9][a-z0-9_-]{0,62}$")

internal const val MAX_COMPOSE_BYTES = 256 * 1024

private val composeTemplates = listOf(
    "Alpine" to "services:\n  app:\n    image: alpine:latest\n    command: sleep 3600\n",
    "Nginx" to "services:\n  web:\n    image: nginx:alpine\n    ports:\n      - \"8080:80\"\n",
    "Postgres" to "services:\n  db:\n    image: postgres:17-alpine\n    environment:\n      POSTGRES_PASSWORD: example\n    volumes:\n      - db-data:/var/lib/postgresql/data\nvolumes:\n  db-data:\n",
    "Redis" to "services:\n  cache:\n    image: redis:7-alpine\n",
)

internal fun readComposeFile(context: Context, uri: Uri): String {
    val stream = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("Could not open the selected file")
    val text = stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_COMPOSE_BYTES) {
                throw IllegalArgumentException("Compose file exceeds 256 KiB")
            }
            out.write(buf, 0, n)
        }
        out.toString(Charsets.UTF_8.name())
    }
    if (text.contains('\u0000')) throw IllegalArgumentException("Not a text Compose file")
    return text
}

internal fun displayNameForUri(context: Context, uri: Uri): String? =
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    } catch (_: Exception) {
        null
    }

internal fun projectNameFromFileName(fileName: String?): String {
    if (fileName.isNullOrBlank()) return ""
    val base = fileName.substringBeforeLast('.').lowercase()
        .map { ch ->
            if (ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_') ch else '-'
        }
        .joinToString("")
        .trim('-', '_')
        .take(63)
    return if (composeNameRegex.matches(base)) base else ""
}

@Composable
fun ComposeEditorDialog(
    api: EngineApi,
    state: ComposeEditorState,
    onDismiss: () -> Unit,
    onDone: (String, String?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val yamlTransform = remember { YamlVisualTransformation() }
    var name by remember { mutableStateOf(state.name) }
    var content by remember { mutableStateOf(state.content) }
    var startAfterSave by remember { mutableStateOf(!state.editing) }
    var busy by remember { mutableStateOf(false) }
    var validateBusy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var validationNotice by remember { mutableStateOf<String?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val normalizedName = name.trim()
    val nameValid = composeNameRegex.matches(normalizedName)
    val lineCount = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
    val byteCount = content.toByteArray(Charsets.UTF_8).size
    val contentTooLarge = byteCount > MAX_COMPOSE_BYTES

    fun requestDismiss() {
        if (busy || validateBusy) return
        if (name != state.name || content != state.content) {
            confirmDiscard = true
        } else {
            onDismiss()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) { readComposeFile(context, uri) }
                    val importedName = withContext(Dispatchers.IO) {
                        projectNameFromFileName(displayNameForUri(context, uri))
                    }
                    content = text
                    validationNotice = null
                    if (!state.editing && name.isBlank() && importedName.isNotBlank()) {
                        name = importedName
                    }
                    error = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: e.toString()
                }
            }
        }
    }

    Dialog(
        onDismissRequest = { requestDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.editing) "Edit compose file" else "New Compose project",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                        )
                        Text(
                            text = "$lineCount lines · $byteCount B · stored app-privately" +
                                if (contentTooLarge) " · over 256 KiB limit" else "",
                            fontSize = 10.sp,
                            color = if (contentTooLarge) ErrRed else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    CompactAction(
                        text = if (validateBusy) "Validating…" else "Validate",
                        enabled = !busy && !validateBusy && content.isNotBlank() && !contentTooLarge,
                        color = AccentBlue,
                        onClick = {
                            scope.launch {
                                validateBusy = true
                                error = null
                                validationNotice = null
                                try {
                                    val output = withContext(Dispatchers.IO) {
                                        api.composeValidateContent(content)
                                    }
                                    validationNotice = output.ifBlank { "Compose file is valid." }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: e.toString()
                                } finally {
                                    validateBusy = false
                                }
                            }
                        },
                    )
                    CompactAction(
                        text = "Import",
                        enabled = !busy && !validateBusy,
                        color = AccentBlue,
                        onClick = { importLauncher.launch(arrayOf("*/*")) },
                    )
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Project name", fontSize = 12.sp) },
                    placeholder = { Text("myapp", fontSize = 13.sp) },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 13.sp),
                    enabled = !state.editing && !busy,
                    isError = name.isNotEmpty() && !nameValid,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (name.isNotEmpty() && !nameValid) {
                    Text(
                        text = "Use lowercase letters, digits, '-' or '_'.",
                        fontSize = 10.sp,
                        color = ErrRed,
                    )
                }

                if (!state.editing && content.isBlank()) {
                    OverflowRow(spacing = 6.dp) {
                        Text(
                            text = "Templates",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        composeTemplates.forEach { (label, yaml) ->
                            CompactAction(
                                text = label,
                                enabled = !busy && !validateBusy,
                                color = AccentBlue,
                                onClick = {
                                    content = yaml
                                    validationNotice = null
                                },
                            )
                        }
                    }
                }

                if (busy || validateBusy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                error?.let { NoticeBanner(it, ErrRed) }
                validationNotice?.let { NoticeBanner(it, OkGreen) }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f),
                    ),
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Text(
                            text = "compose.yaml",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp, top = 5.dp, end = 8.dp),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            BasicTextField(
                                value = content,
                                onValueChange = {
                                    content = it
                                    validationNotice = null
                                },
                                enabled = !busy && !validateBusy,
                                textStyle = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = SolidColor(AccentBlue),
                                visualTransformation = yamlTransform,
                                modifier = Modifier.fillMaxSize(),
                                decorationBox = { innerTextField ->
                                    if (content.isEmpty()) {
                                        Text(
                                            text = "services:\n  app:\n    image: alpine:latest\n    command: sleep 3600",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        )
                                    }
                                    innerTextField()
                                },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(
                        checked = startAfterSave,
                        onCheckedChange = { startAfterSave = it },
                        enabled = !busy,
                    )
                    Text(
                        text = "Start after save",
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { requestDismiss() },
                        enabled = !busy && !validateBusy,
                    ) { Text("Cancel", fontSize = 12.sp) }
                    Button(
                        enabled = !busy && !validateBusy && normalizedName.isNotEmpty() && nameValid &&
                            content.isNotBlank() && !contentTooLarge,
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    val output = withContext(Dispatchers.IO) {
                                        api.saveComposeProject(normalizedName, content)
                                        if (startAfterSave) api.composeUp(normalizedName) else null
                                    }
                                    onDone(normalizedName, output)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: e.toString()
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) {
                        Text(
                            fontSize = 12.sp,
                            text = when {
                                busy -> "Working…"
                                startAfterSave -> "Save & start"
                                else -> "Save"
                            },
                        )
                    }
                }
            }
        }
    }

    if (confirmDiscard) {
        CompactDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?", style = MaterialTheme.typography.titleMedium) },
            text = { Text("Unsaved compose file changes will be lost.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        onDismiss()
                    }
                ) {
                    Text("Discard", color = ErrRed, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") }
            },
        )
    }
}
