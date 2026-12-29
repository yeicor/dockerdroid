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
