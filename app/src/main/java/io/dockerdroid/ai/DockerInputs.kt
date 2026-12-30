package io.dockerdroid.ai

/** Parses newline-separated KEY=VALUE entries; blank lines are ignored. */
fun parseKeyValueLines(text: String, fieldName: String = "field"): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    text.lines().forEachIndexed { index, rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty()) return@forEachIndexed
        val sep = line.indexOf('=')
        if (sep <= 0) {
            throw IllegalArgumentException("$fieldName line ${index + 1} must use KEY=VALUE")
        }
        val key = line.substring(0, sep).trim()
        if (key.isEmpty() || key.any { it.isWhitespace() }) {
            throw IllegalArgumentException("$fieldName line ${index + 1} has an invalid key")
        }
        out[key] = line.substring(sep + 1).trim()
    }
    return out
}

/**
 * Splits a command string into argv tokens, honoring single quotes, double
 * quotes and backslash escapes. Used for container commands/entrypoints so
 * exec-form commands work on distroless images without forcing a shell.
 */
fun splitCommandTokens(input: String): List<String> {
    val tokens = ArrayList<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var escaped = false
    var hasToken = false
    for (ch in input) {
        if (escaped) {
            current.append(ch)
            escaped = false
            hasToken = true
            continue
        }
        if (quote == '\'') {
            if (ch == '\'') quote = null else current.append(ch)
            hasToken = true
            continue
        }
        if (ch == '\\' && quote != '\'') {
            escaped = true
            hasToken = true
            continue
        }
        if (quote == '"') {
            if (ch == '"') quote = null else current.append(ch)
            hasToken = true
            continue
        }
        when {
            ch == '\'' || ch == '"' -> {
                quote = ch
                hasToken = true
            }
            ch.isWhitespace() -> {
                if (hasToken) {
                    tokens.add(current.toString())
                    current.clear()
                    hasToken = false
                }
            }
            else -> {
                current.append(ch)
                hasToken = true
            }
        }
    }
    if (escaped) current.append('\\')
    if (quote != null) throw IllegalArgumentException("Unterminated quote in command")
    if (hasToken) tokens.add(current.toString())
    return tokens
}

/** Splits comma or newline separated values, trimming blanks. */
fun parseStringList(text: String): List<String> =
    text.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

/** Builds a safe suggested filename for image/container tar exports. */
fun archiveFileName(prefix: String, ref: String): String {
    val base = buildString {
        for (ch in ref.trim()) {
            val safe = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                ch == '.' || ch == '-' || ch == '_'
            append(if (safe) ch else '_')
            if (length >= 80) break
        }
    }.trim('.', '_', '-').ifBlank { "archive" }
    return "$prefix-$base.tar"
}
