package com.github.yeicor.dockerdroid

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DockerEvent(
    val type: String,
    val action: String,
    val actorId: String,
    val actorName: String,
    val image: String,
    val scope: String,
    val time: Long,
    val timeNano: Long,
    val attributes: Map<String, String>,
) {
    val timestampMillis: Long
        get() = when {
            timeNano > 0 -> timeNano / 1_000_000
            time > 0 -> time * 1000
            else -> 0
        }

    val shortActorId: String
        get() = actorId.removePrefix("sha256:").take(12)

    val actorLabel: String
        get() = actorName.ifBlank {
            image.ifBlank {
                shortActorId.ifBlank { "unknown" }
            }
        }

    val typeLabel: String get() = type.ifBlank { "docker" }
    val actionLabel: String get() = action.ifBlank { "event" }

    val composeLabel: String
        get() {
            val project = attributes["com.docker.compose.project"].orEmpty()
            val service = attributes["com.docker.compose.service"].orEmpty()
            return when {
                project.isNotBlank() && service.isNotBlank() -> "$project/$service"
                project.isNotBlank() -> project
                else -> ""
            }
        }

    fun detailText(): String {
        val parts = ArrayList<String>()
        if (image.isNotBlank() && image != actorLabel) parts += image
        attributes["exitCode"]?.takeIf { it.isNotBlank() }?.let { parts += "exit $it" }
        attributes["signal"]?.takeIf { it.isNotBlank() }?.let { parts += "signal $it" }
        attributes["execID"]?.takeIf { it.isNotBlank() }?.let { parts += "exec ${it.take(12)}" }
        composeLabel.takeIf { it.isNotBlank() }?.let { parts += it }
        if (scope.isNotBlank() && scope != "local") parts += scope
        return parts.joinToString(" · ")
    }

    val searchText: String
        get() = buildString {
            append(typeLabel)
            append(' ')
            append(actionLabel)
            append(' ')
            append(actorLabel)
            if (actorId.isNotBlank()) {
                append(' ')
                append(actorId)
            }
            if (image.isNotBlank()) {
                append(' ')
                append(image)
            }
            if (composeLabel.isNotBlank()) {
                append(' ')
                append(composeLabel)
            }
            for ((key, value) in attributes) {
                append(' ')
                append(key)
                append('=')
                append(value)
            }
        }
}

private fun JSONObject.eventString(name: String): String =
    if (has(name) && !isNull(name)) optString(name, "") else ""

internal fun parseDockerEvent(o: JSONObject): DockerEvent {
    val attrsObj = o.optJSONObject("attributes")
    val attributes = LinkedHashMap<String, String>()
    if (attrsObj != null) {
        for (key in attrsObj.keys()) {
            if (!attrsObj.isNull(key)) attributes[key] = attrsObj.optString(key, "")
        }
    }
    return DockerEvent(
        type = o.eventString("type"),
        action = o.eventString("action"),
        actorId = o.eventString("actorId"),
        actorName = o.eventString("actorName"),
        image = o.eventString("image"),
        scope = o.eventString("scope"),
        time = o.optLong("time", 0L),
        timeNano = o.optLong("timeNano", 0L),
        attributes = attributes,
    )
}

internal fun parseDockerEvents(o: JSONObject): List<DockerEvent> {
    val arr = o.optJSONArray("events") ?: return emptyList()
    val out = ArrayList<DockerEvent>(arr.length())
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        out.add(parseDockerEvent(item))
    }
    return out
}

/**
 * Filters activity events by Docker event type ([typeFilter] is one of
 * `all`, `container`, `image`, `volume`, `network` or `other`) and by a
 * whitespace-separated query where every token must appear in the event.
 */
fun filterDockerEvents(
    events: List<DockerEvent>,
    typeFilter: String,
    query: String,
): List<DockerEvent> {
    val normalizedType = typeFilter.trim().lowercase(Locale.ROOT)
    val tokens = query.trim().lowercase(Locale.ROOT)
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }
    val coreTypes = setOf("container", "image", "volume", "network")
    return events.filter { event ->
        val eventType = event.type.lowercase(Locale.ROOT)
        val typeOk = when (normalizedType) {
            "", "all" -> true
            "other" -> eventType.isNotBlank() && eventType !in coreTypes
            else -> eventType == normalizedType
        }
        if (!typeOk) return@filter false
        if (tokens.isEmpty()) return@filter true
        val haystack = event.searchText.lowercase(Locale.ROOT)
        tokens.all { haystack.contains(it) }
    }
}

fun formatDockerEventTime(millis: Long, nowMillis: Long = System.currentTimeMillis()): String {
    if (millis <= 0L) return ""
    val diff = nowMillis - millis
    return when {
        diff in 0 until 60_000L -> "just now"
        diff in 60_000L until 3_600_000L -> "${diff / 60_000L}m ago"
        diff in 3_600_000L until 86_400_000L -> "${diff / 3_600_000L}h ago"
        else -> SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(millis))
    }
}

fun formatDockerEventTimestamp(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
}

fun dockerEventsReport(events: List<DockerEvent>): String =
    events.joinToString("\n") { event ->
        buildString {
            val timestamp = formatDockerEventTimestamp(event.timestampMillis)
            if (timestamp.isNotBlank()) {
                append(timestamp)
                append("  ")
            }
            append(event.typeLabel)
            append(' ')
            append(event.actionLabel)
            append("  ")
            append(event.actorLabel)
            val detail = event.detailText()
            if (detail.isNotBlank()) {
                append("  (")
                append(detail)
                append(')')
            }
        }
    }
