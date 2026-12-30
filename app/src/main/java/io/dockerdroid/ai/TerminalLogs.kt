package io.dockerdroid.ai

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
private val engineErrorToken = Regex(
    """(?i)(^|[^\w])(error|fatal|panic|critical|fail(?:ed|ure)?|exception|denied)([^\w]|$)""",
)
private val engineWarnToken = Regex(
    """(?i)(^|[^\w])(warn(?:ing)?|deprecated)([^\w]|$)""",
)
private val engineReadyToken = Regex(
    """(?i)(^|[^\w])(ready|listening|started|completed initialization|live)([^\w]|$)""",
)

/**
 * Adds ANSI color cues to plain engine/rootd log lines so the terminal viewer
 * highlights failures, warnings and readiness messages. Lines that already
 * carry ANSI styling are left untouched.
 */
fun colorizeEngineLogLine(line: String): String {
    if (line.isEmpty() || ansiEscape.containsMatchIn(line)) return line
    val code = when {
        engineErrorToken.containsMatchIn(line) -> "1;31"
        engineWarnToken.containsMatchIn(line) -> "1;33"
        engineReadyToken.containsMatchIn(line) -> "1;32"
        line.contains("[rootd]") -> "36"
        else -> return line
    }
    return "\u001B[${code}m$line\u001B[0m"
}

/** Formats only newly polled lines for terminal output, adding color to engine logs. */
fun formatLogLinesForTerminal(kind: TerminalLogKind, lines: List<String>): List<String> =
    if (kind == TerminalLogKind.ENGINE) lines.map(::colorizeEngineLogLine) else lines
