package com.github.yeicor.dockerdroid

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Age cutoffs offered when cleaning up old OpenCode sessions. */
enum class OpenCodeCleanupAge(val days: Int?, val label: String) {
    DAYS_7(7, "7 days"),
    DAYS_30(30, "30 days"),
    DAYS_90(90, "90 days"),
    ALL(null, "All"),
}

data class OpenCodeSessionSummary(
    val id: String,
    val createdAt: Long,
    val updatedAt: Long,
    val parentId: String?,
)

data class OpenCodeSessionPage(
    val sessions: List<OpenCodeSessionSummary>,
    val nextCursor: String?,
)

const val OPENCODE_SESSION_PAGE_LIMIT = 100
private const val OPENCODE_SESSION_MAX_PAGES = 500

fun isValidOpenCodeSessionId(id: String): Boolean =
    id.isNotEmpty() && id.length <= 128 && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

fun openCodeSessionListCommand(
    limit: Int = OPENCODE_SESSION_PAGE_LIMIT,
    cursor: String? = null,
): List<String> {
    val cmd = mutableListOf(
        "opencode", "api", "session.list",
        "--param", "limit=$limit",
    )
    if (!cursor.isNullOrBlank()) {
        cmd.add("--param")
        cmd.add("cursor=${cursor.trim()}")
    }
    return cmd
}

fun openCodeSessionDeleteCommand(sessionId: String): List<String> {
    val id = sessionId.trim()
    require(isValidOpenCodeSessionId(id)) { "Invalid OpenCode session id" }
    return listOf("opencode", "api", "session.remove", "--param", "sessionID=$id")
}

fun topLevelOpenCodeSessions(sessions: List<OpenCodeSessionSummary>): List<OpenCodeSessionSummary> =
    sessions.filter { it.parentId.isNullOrBlank() }

fun filterOpenCodeSessionsForCleanup(
    sessions: List<OpenCodeSessionSummary>,
    age: OpenCodeCleanupAge,
    nowMillis: Long,
): List<OpenCodeSessionSummary> {
    val cutoff = age.days?.let { days ->
        nowMillis - days.toLong() * 24L * 60L * 60L * 1000L
    }
    return sessions.filter { session ->
        if (!session.parentId.isNullOrBlank()) return@filter false
        if (cutoff == null) return@filter true
        val timestamp = if (session.updatedAt > 0) session.updatedAt else session.createdAt
        // Sessions without a usable timestamp are kept unless the user picks "All".
        timestamp in 1 until cutoff
    }
}

private fun normalizeOpenCodeEpochMillis(value: Long): Long =
    if (value in 1..9_999_999_999L) value * 1000L else value

private fun jsonLong(value: Any?): Long = when (value) {
    is Number -> value.toLong()
    is String -> value.trim().toLongOrNull() ?: 0L
    else -> 0L
}

private fun jsonString(obj: JSONObject, vararg keys: String): String? {
    for (key in keys) {
        if (!obj.has(key) || obj.isNull(key)) continue
        val value = obj.optString(key).trim()
        if (value.isNotEmpty()) return value
    }
    return null
}

private fun parseOpenCodeCursor(value: Any?): String? = when (value) {
    null, JSONObject.NULL -> null
    is String -> value.trim().takeIf { it.isNotEmpty() }
    is JSONObject -> parseOpenCodeCursor(value.opt("next"))
        ?: parseOpenCodeCursor(value.opt("cursor"))
    else -> null
}

private fun parseJsonDocument(raw: String): Any? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    try {
        return JSONTokener(trimmed).nextValue()
    } catch (_: Exception) {
    }
    // Tolerate log lines before the JSON payload emitted by the CLI.
    for (line in trimmed.lines().asReversed()) {
        val candidate = line.trim()
        if (!candidate.startsWith("{") && !candidate.startsWith("[")) continue
        try {
            return JSONTokener(candidate).nextValue()
        } catch (_: Exception) {
        }
    }
    return null
}

fun parseOpenCodeSessionList(raw: String): OpenCodeSessionPage {
    val root = parseJsonDocument(raw)
        ?: throw IllegalArgumentException("OpenCode returned an invalid session list")
    val data: JSONArray
    var cursor: Any? = null
    when (root) {
        is JSONArray -> data = root
        is JSONObject -> {
            data = root.optJSONArray("data")
                ?: throw IllegalArgumentException("OpenCode session list is missing data")
            cursor = root.opt("cursor")
        }
        else -> throw IllegalArgumentException("OpenCode session list is invalid")
    }
    val out = ArrayList<OpenCodeSessionSummary>(data.length())
    for (i in 0 until data.length()) {
        val item = data.optJSONObject(i) ?: continue
        val id = jsonString(item, "id", "sessionID")
            ?.takeIf { isValidOpenCodeSessionId(it) }
            ?: continue
        val time = item.optJSONObject("time")
        val created = normalizeOpenCodeEpochMillis(
            jsonLong(time?.opt("created")).takeIf { it > 0 }
                ?: jsonLong(item.opt("createdAt"))
        )
        val updated = normalizeOpenCodeEpochMillis(
            jsonLong(time?.opt("updated")).takeIf { it > 0 }
                ?: jsonLong(item.opt("updatedAt"))
        )
        val parentId = jsonString(item, "parentID", "parentId", "parent")
        out.add(
            OpenCodeSessionSummary(
                id = id,
                createdAt = created,
                updatedAt = if (updated > 0) updated else created,
                parentId = parentId,
            )
        )
    }
    return OpenCodeSessionPage(out, parseOpenCodeCursor(cursor))
}

fun openCodeCommandError(output: String, fallback: String): String {
    val lines = output.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.isEmpty()) return fallback
    for (line in lines.asReversed()) {
        val start = line.indexOf('{')
        if (start < 0) continue
        val obj = runCatching { JSONObject(line.substring(start)) }.getOrNull() ?: continue
        val message = obj.optString("message").trim()
        if (message.isNotEmpty()) return message.take(240)
    }
    return lines.last().let { if (it.length > 240) it.take(240) + "…" else it }
}

/**
 * Reads every top-level OpenCode session through the running container's
 * `opencode api` CLI, following cursor pagination.
 */
fun loadOpenCodeSessions(exec: (List<String>) -> ExecRunResult): List<OpenCodeSessionSummary> {
    val sessions = LinkedHashMap<String, OpenCodeSessionSummary>()
    val usedCursors = HashSet<String>()
    var cursor: String? = null
    var pages = 0
    while (pages < OPENCODE_SESSION_MAX_PAGES) {
        pages++
        val result = exec(openCodeSessionListCommand(OPENCODE_SESSION_PAGE_LIMIT, cursor))
        if (result.exitCode != 0) {
            throw IllegalStateException(
                openCodeCommandError(result.output, "Could not list OpenCode sessions")
            )
        }
        if (result.truncated) {
            throw IllegalStateException("OpenCode session list output was truncated")
        }
        val page = try {
            parseOpenCodeSessionList(result.output)
        } catch (e: Exception) {
            throw IllegalStateException(
                "Could not parse OpenCode sessions: ${e.message ?: e.javaClass.simpleName}"
            )
        }
        page.sessions.forEach { sessions.putIfAbsent(it.id, it) }
        val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
        if (next == cursor || !usedCursors.add(next)) break
        cursor = next
    }
    return sessions.values.sortedWith(
        compareByDescending<OpenCodeSessionSummary> { maxOf(it.updatedAt, it.createdAt) }
            .thenBy { it.id }
    )
}

fun loadOpenCodeSessions(api: EngineApi, containerId: String): List<OpenCodeSessionSummary> =
    loadOpenCodeSessions { cmd ->
        api.execRun(
            containerId = containerId,
            cmd = cmd,
            workdir = "/root",
            env = listOf("HOME=/root"),
        )
    }

fun deleteOpenCodeSession(api: EngineApi, containerId: String, sessionId: String) {
    val result = api.execRun(
        containerId = containerId,
        cmd = openCodeSessionDeleteCommand(sessionId),
        workdir = "/root",
        env = listOf("HOME=/root"),
    )
    if (result.exitCode != 0) {
        throw IllegalStateException(
            openCodeCommandError(result.output, "Could not delete OpenCode session")
        )
    }
}
