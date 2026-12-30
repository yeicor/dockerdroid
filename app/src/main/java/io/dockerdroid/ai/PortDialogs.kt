package io.dockerdroid.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Opens the only published TCP port directly, or asks the caller to show the
 * chooser dialog when there are several mappings.
 */
fun openPublishedPorts(
    context: android.content.Context,
    ports: List<PublishedPort>,
    onMultiple: () -> Unit,
) {
    when {
        ports.size == 1 -> openUrlInBrowser(context, ports[0].url)
        ports.size > 1 -> onMultiple()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PublishedPortsDialog(
    containerName: String,
    ports: List<PublishedPort>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    CompactDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Published ports · $containerName",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ports.forEach { port ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "${port.hostIp.ifBlank { "0.0.0.0" }}:${port.hostPort} → " +
                                    "${port.containerPort}/${port.proto}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                            SelectionContainer {
                                Text(
                                    text = port.url,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                CompactAction(
                                    text = "Open in browser",
                                    color = AccentBlue,
                                    onClick = { openUrlInBrowser(context, port.url) },
                                )
                                CompactAction(
                                    text = "Copy URL",
                                    onClick = {
                                        copyTextToClipboard(context, "Container port URL", port.url)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
