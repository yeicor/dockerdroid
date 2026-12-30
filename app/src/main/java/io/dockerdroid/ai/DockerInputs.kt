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

/** Returns true for dotted-quad IPv4 addresses accepted by Docker endpoint config. */
fun isValidIpv4Address(text: String): Boolean {
    val parts = text.trim().split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        if (part.isEmpty() || part.length > 3) return@all false
        if (part.length > 1 && part.startsWith('0')) return@all false
        if (!part.all(Char::isDigit)) return@all false
        val value = part.toIntOrNull() ?: return@all false
        value in 0..255
    }
}

/** Joins a Docker file browser directory and a single child entry name. */
fun joinDockerFilePath(directory: String, name: String): String {
    val cleanDir = directory.trim().trimEnd('/')
    val cleanName = name.trim().trim('/')
    return when {
        cleanDir.isEmpty() && cleanName.isEmpty() -> "/"
        cleanDir.isEmpty() -> "/$cleanName"
        cleanName.isEmpty() -> cleanDir
        else -> "$cleanDir/$cleanName"
    }
}

/** Returns the parent directory for a Docker virtual path. */
fun dockerFileParentPath(path: String): String {
    val clean = path.trim().trimEnd('/')
    if (clean.isEmpty() || clean == "/") return "/"
    val slash = clean.lastIndexOf('/')
    return if (slash <= 0) "/" else clean.substring(0, slash)
}

/** Shared virtual roots cannot be renamed or deleted from the file browser. */
fun isDockerFileVirtualRoot(path: String): Boolean {
    val clean = path.trim().trimEnd('/').ifEmpty { "/" }
    if (clean == "/" || clean == "/volumes" || clean == "/containers" ||
        clean == "/compose" || clean == "/workspace"
    ) {
        return true
    }
    for (prefix in listOf("/volumes/", "/containers/")) {
        if (clean.startsWith(prefix) && !clean.removePrefix(prefix).contains('/')) return true
    }
    return false
}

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
