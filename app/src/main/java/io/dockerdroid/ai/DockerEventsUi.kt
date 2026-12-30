package io.dockerdroid.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

fun dockerEventColor(event: DockerEvent): Color {
    val action = event.action.lowercase(Locale.ROOT)
    return when {
        listOf("die", "kill", "oom", "destroy", "delete", "remove", "fail", "error")
            .any { action.contains(it) } -> ErrRed
        listOf("pause", "stop", "unpause", "disconnect").any { action.contains(it) } -> WarnAmber
        listOf("start", "create", "connect", "pull", "build", "run")
            .any { action.contains(it) } -> OkGreen
        else -> AccentBlue
    }
}

fun eventWindowLabel(minutes: Int): String = when {
    minutes % 1440 == 0 -> "${minutes / 1440}d"
    minutes % 60 == 0 -> "${minutes / 60}h"
    else -> "${minutes}m"
}

private fun eventTypeBucket(type: String): String = when (type.lowercase(Locale.ROOT)) {
    "container", "image", "volume", "network" -> type.lowercase(Locale.ROOT)
    else -> "other"
}

@Composable
fun DockerEventRow(
    event: DockerEvent,
    modifier: Modifier = Modifier,
) {
    val color = dockerEventColor(event)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 4.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = event.actionLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = event.typeLabel,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = formatDockerEventTime(event.timestampMillis),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                text = event.actorLabel,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = event.detailText()
            if (detail.isNotBlank()) {
                Text(
                    text = detail,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun DockerActivityDialog(
    events: List<DockerEvent>,
    loading: Boolean,
    error: String?,
    windowMinutes: Int,
    onWindowChange: (Int) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var typeFilter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    val filtered = remember(events, typeFilter, query) {
        filterDockerEvents(events, typeFilter, query)
    }
    val counts = remember(events) {
        events.groupingBy { eventTypeBucket(it.type) }.eachCount()
    }
    val windows = listOf(
        15 to "15m",
        60 to "1h",
        360 to "6h",
        1440 to "24h",
    )
    val typeFilters = listOf(
        "all" to "All",
        "container" to "Containers",
        "image" to "Images",
        "volume" to "Volumes",
        "network" to "Networks",
        "other" to "Other",
    )

    CompactDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Activity",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                SmallTag(
                    text = "${filtered.size}/${events.size} events",
                    color = AccentBlue,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 470.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CompactAction(
                        text = if (loading) "Refreshing…" else "Refresh",
                        onClick = onRefresh,
                        enabled = !loading,
                    )
                    CompactAction(
                        text = "Copy",
                        color = AccentBlue,
                        enabled = filtered.isNotEmpty(),
                        onClick = {
                            copyTextToClipboard(
                                context,
                                "Docker events",
                                dockerEventsReport(filtered),
                            )
                        },
                    )
                    CompactAction(
                        text = "Share",
                        enabled = filtered.isNotEmpty(),
                        onClick = {
                            shareText(
                                context,
                                "Docker activity",
                                dockerEventsReport(filtered),
                            )
                        },
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Window",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    windows.forEach { (minutes, label) ->
                        FilterChip(
                            selected = windowMinutes == minutes,
                            onClick = { onWindowChange(minutes) },
                            label = { Text(label, fontSize = 11.sp) },
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    typeFilters.forEach { (value, label) ->
                        val count = if (value == "all") events.size else counts[value] ?: 0
                        FilterChip(
                            selected = typeFilter == value,
                            onClick = { typeFilter = value },
                            label = { Text("$label ($count)", fontSize = 11.sp) },
                        )
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("Filter action, actor, image…", fontSize = 12.sp) },
                    textStyle = TextStyle(fontSize = 13.sp),
                    shape = MaterialTheme.shapes.small,
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            TextButton(
                                onClick = { query = "" },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("Clear", fontSize = 11.sp) }
                        }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                error?.let {
                    NoticeBanner("Activity unavailable: $it", ErrRed)
                }
                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 100.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (events.isEmpty()) {
                                "No Docker events in the last ${eventWindowLabel(windowMinutes)}."
                            } else {
                                "No events match these filters."
                            },
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    filtered.forEach { event ->
                        DockerEventRow(event)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
