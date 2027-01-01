package com.github.yeicor.dockerdroid

/** Normalizes CRLF/CR log output so line matching and terminal display agree. */
fun normalizeLogText(text: String): String =
    text.replace("\r\n", "\n").replace('\r', '\n')

private fun normalizedLogLines(normalized: String): List<String> {
    if (normalized.isEmpty()) return emptyList()
    val lines = normalized.split('\n')
    return if (lines.last().isEmpty()) lines.dropLast(1) else lines
}

/**
 * Returns only the lines from [current] that have not already been emitted for
 * [previous]. Docker's bounded tail endpoint can roll old lines off the top, so
 * the longest suffix/prefix overlap is used instead of assuming equal lengths.
 */
fun computeLogNewLines(previous: String, current: String): List<String> {
    if (previous == current) return emptyList()
    val currentLines = normalizedLogLines(normalizeLogText(current))
    if (currentLines.isEmpty()) return emptyList()
    val previousLines = normalizedLogLines(normalizeLogText(previous))
    if (previousLines.isEmpty()) return currentLines
    val maxOverlap = minOf(previousLines.size, currentLines.size)
    for (overlap in maxOverlap downTo 1) {
        if (previousLines.takeLast(overlap) == currentLines.take(overlap)) {
            return currentLines.drop(overlap)
        }
    }
    return currentLines
}

private val ansiEscape = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
private val ansiSgr = ansiEscape

/**
 * Android has no /etc/os-release; the patched dockerd reports the Android OS
 * name/version from rootd. Suppress the old benign os-release warning from
 * pre-existing engine logs so it does not repeat in the log viewer.
 */
fun isSuppressedEngineLogLine(line: String): Boolean =
    (line.contains("Could not get operating system") ||
        line.contains("Could not read os-release")) &&
        (line.contains("os-release") || line.contains("operating system"))

/** Returns the last [maxLines] useful engine log lines stripped of ANSI codes. */
fun engineLogPreview(text: String, maxLines: Int = 5): String {
    if (text.isEmpty()) return ""
    return normalizeLogText(text)
        .split('\n')
        .map { it.replace(ansiSgr, "").trimEnd() }
        .filter { it.isNotBlank() && !isSuppressedEngineLogLine(it) }
        .takeLast(maxLines)
        .joinToString("\n")
}
private val engineLevelToken = Regex(
    """(?i)(?<![A-Za-z0-9_])["']?level["']?\s*[:=]\s*["']?(trace|debug|info|notice|warning|warn|error|fatal|panic|critical)["']?""",
)
private val rootdPrefix = Regex("""\[rootd\]""")
private val engineErrorToken = Regex(
    """(?i)(^|[^\w])(error|fatal|panic|critical|fail(?:ed|ure)?|exception|denied)([^\w]|$)""",
)
private val engineWarnToken = Regex(
    """(?i)(^|[^\w])(warn(?:ing)?|deprecated)([^\w]|$)""",
)
private val engineReadyToken = Regex(
    """(?i)(^|[^\w])(ready|listening|started|completed initialization|live)([^\w]|$)""",
)

private fun highlightRange(line: String, range: IntRange, code: String): String {
    val start = range.first
    val end = range.last + 1
    return line.substring(0, start) + "\u001B[${code}m" + line.substring(start, end) +
        "\u001B[0m" + line.substring(end)
}

/**
 * Adds restrained ANSI color cues to plain engine/rootd log lines. Structured
 * Docker levels highlight only the level token so long warning/error floods do
 * not turn the whole terminal red or yellow. Lines that already carry ANSI
 * styling are left untouched.
 */
fun colorizeEngineLogLine(line: String): String {
    if (line.isEmpty() || ansiEscape.containsMatchIn(line)) return line
    val levelMatch = engineLevelToken.find(line)
    if (levelMatch != null) {
        return when (levelMatch.groupValues[1].lowercase()) {
            "error", "fatal", "panic", "critical" ->
                highlightRange(line, levelMatch.range, "1;31")
            "warn", "warning" ->
                highlightRange(line, levelMatch.range, "1;33")
            else -> if (engineReadyToken.containsMatchIn(line)) {
                "\u001B[1;32m$line\u001B[0m"
            } else {
                line
            }
        }
    }
    return when {
        engineErrorToken.containsMatchIn(line) -> "\u001B[1;31m$line\u001B[0m"
        engineWarnToken.containsMatchIn(line) -> "\u001B[1;33m$line\u001B[0m"
        engineReadyToken.containsMatchIn(line) -> "\u001B[1;32m$line\u001B[0m"
        else -> rootdPrefix.find(line)?.let { match ->
            highlightRange(line, match.range, if (engineReadyToken.containsMatchIn(line)) "1;32" else "36")
        } ?: line
    }
}

/** Formats only newly polled lines for terminal output, adding color to engine logs. */
fun formatLogLinesForTerminal(kind: TerminalLogKind, lines: List<String>): List<String> =
    if (kind == TerminalLogKind.ENGINE) {
        lines.filterNot(::isSuppressedEngineLogLine).map(::colorizeEngineLogLine)
    } else {
        lines
    }

/**
 * Incrementally splits streamed log chunks into complete lines. Handles UTF-8
 * chunks that end mid-line and CRLF pairs split across chunk boundaries, so a
 * follow stream can be appended to the terminal without re-reading snapshots.
 */
class LogStreamLineBuffer {
    private val pending = StringBuilder()

    fun append(chunk: String): List<String> {
        if (chunk.isEmpty()) return emptyList()
        pending.append(chunk)
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        val len = pending.length
        while (i < len) {
            when (pending[i]) {
                '\n' -> {
                    out.add(pending.substring(start, i))
                    i += 1
                    start = i
                }
                '\r' -> {
                    if (i + 1 >= len) break
                    out.add(pending.substring(start, i))
                    i += if (pending[i + 1] == '\n') 2 else 1
                    start = i
                }
                else -> i += 1
            }
        }
        if (start > 0) pending.delete(0, start)
        return out
    }

    /** Emits any final unterminated line when the stream closes. */
    fun flush(): List<String> {
        if (pending.isEmpty()) return emptyList()
        var end = pending.length
        if (pending[end - 1] == '\r') end -= 1
        val line = pending.substring(0, end)
        pending.setLength(0)
        return if (line.isEmpty()) emptyList() else listOf(line)
    }

    fun reset() {
        pending.setLength(0)
    }
}
