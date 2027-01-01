package com.github.yeicor.dockerdroid

import java.util.Locale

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
 * Parses newline-separated tmpfs mounts in `path[=options]` form. Paths must be
 * absolute; empty lines are ignored.
 */
fun parseTmpfsLines(text: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    text.lines().forEachIndexed { index, rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty()) return@forEachIndexed
        val sep = line.indexOf('=')
        val path = (if (sep >= 0) line.substring(0, sep) else line).trim()
        val options = if (sep >= 0) line.substring(sep + 1).trim() else ""
        if (!path.startsWith("/") || path.any { it.isWhitespace() }) {
            throw IllegalArgumentException("Tmpfs line ${index + 1} must be an absolute path")
        }
        out[path] = options
    }
    return out
}

/**
 * Parses newline-separated KEY=VALUE environment entries into the string list
 * expected by Docker exec APIs.
 */
fun parseEnvLines(text: String, fieldName: String = "Environment"): List<String> =
    parseKeyValueLines(text, fieldName).map { (key, value) -> "$key=$value" }

data class ShellExecOptions(
    val command: List<String>,
    val workdir: String,
    val user: String,
    val env: List<String>,
)

/**
 * Validates the interactive shell/exec form. Commands support quoting; working
 * directory must be absolute when provided; environment lines use KEY=VALUE.
 */
fun parseShellExecOptions(
    commandText: String,
    workdir: String = "",
    user: String = "",
    envText: String = "",
): ShellExecOptions {
    val command = splitCommandTokens(commandText.trim())
    if (command.isEmpty()) {
        throw IllegalArgumentException("Command is required")
    }
    val normalizedWorkdir = workdir.trim()
    if (normalizedWorkdir.isNotEmpty() && !normalizedWorkdir.startsWith("/")) {
        throw IllegalArgumentException("Working directory must be an absolute path")
    }
    val normalizedUser = user.trim()
    if (normalizedUser.any { it == '\n' || it == '\r' || it == '\u0000' }) {
        throw IllegalArgumentException("Invalid user")
    }
    val env = parseEnvLines(envText, "Environment")
    val envKeys = env.mapTo(HashSet()) { it.substringBefore('=') }
    val terminalEnv = buildList {
        if ("TERM" !in envKeys) add("TERM=xterm-256color")
        if ("COLORTERM" !in envKeys) add("COLORTERM=truecolor")
        addAll(env)
    }
    return ShellExecOptions(
        command = command,
        workdir = normalizedWorkdir,
        user = normalizedUser,
        env = terminalEnv,
    )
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

private val networkAliasRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")

fun isValidNetworkAlias(alias: String): Boolean = networkAliasRegex.matches(alias.trim())

/** Parses comma/newline separated network aliases and de-duplicates them. */
fun parseNetworkAliases(text: String): List<String> {
    val out = LinkedHashSet<String>()
    for (alias in parseStringList(text)) {
        require(isValidNetworkAlias(alias)) {
            "Network alias must start with a letter or digit and use letters, digits, '.', '-' or '_': $alias"
        }
        out.add(alias)
    }
    return out.toList()
}

/** Builds Docker Healthcheck.Test tokens from the UI command field. */
fun buildHealthcheckTest(commandText: String, shell: Boolean): List<String> {
    val command = commandText.trim()
    if (command.isEmpty()) return emptyList()
    return if (shell) {
        listOf("CMD-SHELL", command)
    } else {
        listOf("CMD") + splitCommandTokens(command)
    }
}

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

/** Serializes argv tokens so splitCommandTokens can round-trip them losslessly. */
fun joinCommandTokens(tokens: List<String>): String = tokens.joinToString(" ") { token ->
    val needsQuoting = token.isEmpty() || token.any {
        it.isWhitespace() || it == '\'' || it == '"' || it == '\\'
    }
    if (!needsQuoting) {
        token
    } else {
        "\"" + token.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}

/** A published container port formatted by rootd as `[hostIp:]hostPort->containerPort/proto`. */
data class PublishedPort(
    val hostIp: String,
    val hostPort: Int,
    val containerPort: Int,
    val proto: String,
) {
    val hostAddress: String
        get() = when {
            hostIp.isBlank() || hostIp == "0.0.0.0" || hostIp == "::" || hostIp == "[::]" -> "127.0.0.1"
            hostIp.contains(':') && !hostIp.startsWith("[") -> "[$hostIp]"
            else -> hostIp
        }

    val url: String get() = "http://$hostAddress:$hostPort"

    /** Docker create port spec (host:container[/proto]) that recreates this mapping. */
    val spec: String
        get() {
            val host = when {
                hostIp.isBlank() || hostIp == "0.0.0.0" || hostIp == "::" -> ""
                hostIp.contains(':') && !hostIp.startsWith("[") -> "[$hostIp]:"
                else -> "$hostIp:"
            }
            return "$host$hostPort:$containerPort/$proto"
        }
}

fun parsePublishedPort(raw: String): PublishedPort? {
    val text = raw.trim()
    val arrow = text.indexOf("->")
    if (arrow <= 0) return null
    val left = text.substring(0, arrow).trim()
    val right = text.substring(arrow + 2).trim()
    val rightParts = right.split("/", limit = 2)
    val containerPort = rightParts.firstOrNull()?.toIntOrNull() ?: return null
    if (containerPort !in 1..65535) return null
    val proto = rightParts.getOrNull(1)?.trim()?.lowercase().orEmpty().ifBlank { "tcp" }
    val colon = left.lastIndexOf(':')
    val hostIp: String
    val hostPort: Int
    if (colon >= 0) {
        hostPort = left.substring(colon + 1).toIntOrNull() ?: return null
        hostIp = left.substring(0, colon).trim().removeSurrounding("[", "]")
    } else {
        hostPort = left.toIntOrNull() ?: return null
        hostIp = ""
    }
    if (hostPort !in 1..65535) return null
    return PublishedPort(hostIp = hostIp, hostPort = hostPort, containerPort = containerPort, proto = proto)
}

fun publishedPorts(raw: List<String>): List<PublishedPort> = raw.mapNotNull(::parsePublishedPort)

fun openablePublishedPorts(raw: List<String>): List<PublishedPort> =
    publishedPorts(raw).filter { it.proto == "tcp" }

private val injectedDockerDroidBinds = setOf(
    "/usr/local/bin/docker",
    "/usr/local/libexec/docker/cli-plugins/docker-compose",
    "/usr/local/libexec/docker/cli-plugins/docker-buildx",
    "/var/run/docker.sock",
    "/etc/hosts",
    "/etc/hostname",
    "/etc/resolv.conf",
)

private const val injectedDockerHostEnv = "DOCKER_HOST=unix:///var/run/docker.sock"

/** Validated limits sent to the container update endpoint. */
data class ContainerUpdateInputs(
    val restartPolicy: String,
    val memoryBytes: Long,
    val memoryReservationBytes: Long,
    val memorySwapBytes: Long?,
    val cpuShares: Long,
    val nanoCpus: Long,
    val pidsLimit: Long,
    val cpuPeriod: Long = 0L,
    val cpuQuota: Long = 0L,
    val cpusetCpus: String = "",
    val cpusetMems: String = "",
    val blkioWeight: Long = 0L,
    val memorySwappiness: Int? = null,
)

private const val bytesPerMb = 1024L * 1024L
private const val maxCpuShares = 262144L
private const val maxCpuPeriod = 1_000_000L
private const val maxBlkioWeight = 1000L
private val domainnameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$")
private val macAddressRegex = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
private val cpusetRegex = Regex("^[0-9]+(-[0-9]+)?(,[0-9]+(-[0-9]+)?)*$")
private val volumesFromNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")
private val ulimitNameRegex = Regex("^[a-z][a-z0-9_]{0,31}$")
private val dnsOptionRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$")
private val cgroupParentRegex = Regex("^[A-Za-z0-9_./:-]{1,255}$")
private const val maxUlimitValue = 1L shl 40

fun isValidDomainname(text: String): Boolean {
    val value = text.trim()
    return value.isEmpty() || domainnameRegex.matches(value)
}

fun isValidMacAddress(text: String): Boolean {
    val value = text.trim()
    return value.isEmpty() || macAddressRegex.matches(value)
}

fun validateCpuset(text: String, field: String): String {
    val value = text.trim()
    if (value.isEmpty()) return ""
    if (value.length > 512 || !cpusetRegex.matches(value)) {
        throw IllegalArgumentException(
            "$field must be a comma-separated list of numbers or ranges (for example 0-1,4)"
        )
    }
    for (part in value.split(',')) {
        val bounds = part.split('-', limit = 2)
        val start = bounds[0].toIntOrNull()
            ?: throw IllegalArgumentException("Invalid $field value \"$part\"")
        if (start < 0) throw IllegalArgumentException("Invalid $field value \"$part\"")
        if (bounds.size == 2) {
            val end = bounds[1].toIntOrNull()
                ?: throw IllegalArgumentException("Invalid $field range \"$part\"")
            if (end < start) throw IllegalArgumentException("Invalid $field range \"$part\"")
        }
    }
    return value
}

fun validateCpuPeriodText(text: String): Long {
    val value = text.trim().ifEmpty { return 0L }.toLongOrNull()
        ?: throw IllegalArgumentException("CPU period must be a whole number of microseconds")
    if (value != 0L && value !in 1000L..maxCpuPeriod) {
        throw IllegalArgumentException(
            "CPU period must be 0 or between 1000 and $maxCpuPeriod microseconds"
        )
    }
    return value
}

fun validateCpuQuotaText(text: String): Long {
    val value = text.trim().ifEmpty { return 0L }.toLongOrNull()
        ?: throw IllegalArgumentException("CPU quota must be -1 or a whole number of microseconds")
    if (value != 0L && value != -1L && value < 1000L) {
        throw IllegalArgumentException("CPU quota must be 0, -1 for unlimited, or at least 1000 microseconds")
    }
    return value
}

fun validateBlkioWeightText(text: String): Long {
    val value = text.trim().ifEmpty { return 0L }.toLongOrNull()
        ?: throw IllegalArgumentException("Block I/O weight must be a whole number")
    if (value != 0L && value !in 10L..maxBlkioWeight) {
        throw IllegalArgumentException("Block I/O weight must be 0 or between 10 and $maxBlkioWeight")
    }
    return value
}

fun parseMemorySwappinessText(text: String): Int? {
    val raw = text.trim()
    if (raw.isEmpty()) return null
    val value = raw.toIntOrNull()
        ?: throw IllegalArgumentException("Memory swappiness must be -1 or between 0 and 100")
    if (value !in -1..100) {
        throw IllegalArgumentException("Memory swappiness must be -1 (default) or between 0 and 100")
    }
    return value
}

/** Validates container[:ro|rw] volume-from specs and de-duplicates them. */
fun parseVolumesFrom(text: String): List<String> {
    val out = LinkedHashSet<String>()
    for (raw in text.split(',', '\n')) {
        val spec = raw.trim()
        if (spec.isEmpty()) continue
        if (spec.any { it.isWhitespace() }) {
            throw IllegalArgumentException("volumes-from entry \"$raw\" must not contain whitespace")
        }
        val parts = spec.split(':')
        if (parts.size > 2) {
            throw IllegalArgumentException("volumes-from entry \"$raw\" must be container[:ro|rw]")
        }
        val name = parts[0].removePrefix("/")
        if (!volumesFromNameRegex.matches(name)) {
            throw IllegalArgumentException("Invalid volumes-from container name \"${parts[0]}\"")
        }
        val mode = parts.getOrNull(1)?.trim()?.lowercase().orEmpty()
        if (parts.size == 2 && mode != "ro" && mode != "rw") {
            throw IllegalArgumentException("volumes-from mode must be 'ro' or 'rw'")
        }
        out.add(if (mode.isEmpty()) name else "$name:$mode")
    }
    return out.toList()
}

/** Parses `name=soft[:hard]` ulimit lines into Docker Ulimit objects. */
fun parseUlimits(text: String): List<ContainerUlimit> {
    val out = LinkedHashMap<String, ContainerUlimit>()
    for (raw in text.split(',', '\n')) {
        val spec = raw.trim()
        if (spec.isEmpty()) continue
        val sep = spec.indexOf('=')
        if (sep <= 0) {
            throw IllegalArgumentException("Ulimit \"$raw\" must use name=soft[:hard]")
        }
        val name = spec.substring(0, sep).trim().lowercase()
        if (!ulimitNameRegex.matches(name)) {
            throw IllegalArgumentException("Invalid ulimit name \"${spec.substring(0, sep)}\"")
        }
        if (out.containsKey(name)) {
            throw IllegalArgumentException("Duplicate ulimit \"$name\"")
        }
        val limits = spec.substring(sep + 1).trim().split(':')
        if (limits.size > 2) {
            throw IllegalArgumentException("Ulimit \"$raw\" must use name=soft[:hard]")
        }
        val soft = limits[0].trim().toLongOrNull()
            ?: throw IllegalArgumentException("Ulimit $name soft limit must be a whole number")
        val hard = if (limits.size == 2) {
            limits[1].trim().toLongOrNull()
                ?: throw IllegalArgumentException("Ulimit $name hard limit must be a whole number")
        } else {
            soft
        }
        if (soft < -1L || hard < -1L) {
            throw IllegalArgumentException("Ulimit $name limits must be -1 (unlimited) or non-negative")
        }
        if (soft > maxUlimitValue || hard > maxUlimitValue) {
            throw IllegalArgumentException("Ulimit $name limit is too large")
        }
        if (soft == -1L && hard != -1L) {
            throw IllegalArgumentException("Ulimit $name soft limit cannot be unlimited with a finite hard limit")
        }
        if (hard != -1L && soft > hard) {
            throw IllegalArgumentException("Ulimit $name soft limit cannot exceed its hard limit")
        }
        if (out.size >= 64) {
            throw IllegalArgumentException("Too many ulimit entries (max 64)")
        }
        out[name] = ContainerUlimit(name = name, soft = soft, hard = hard)
    }
    return out.values.toList()
}

fun validateOomScoreAdjText(text: String): Int? {
    val raw = text.trim()
    if (raw.isEmpty()) return null
    val value = raw.toIntOrNull()
        ?: throw IllegalArgumentException("OOM score adjustment must be a whole number")
    if (value !in -1000..1000) {
        throw IllegalArgumentException("OOM score adjustment must be between -1000 and 1000")
    }
    return value
}

fun validateCgroupParent(text: String): String {
    val value = text.trim()
    if (value.isEmpty()) return ""
    if (!cgroupParentRegex.matches(value)) {
        throw IllegalArgumentException(
            "Cgroup parent may use letters, digits, '_', '.', '/', ':' or '-' (max 255 characters)"
        )
    }
    if (value.split('/').any { it == "." || it == ".." }) {
        throw IllegalArgumentException("Cgroup parent must not contain '.' or '..' path segments")
    }
    return value
}

fun parseDnsSearch(text: String): List<String> {
    val out = LinkedHashSet<String>()
    for (domain in parseStringList(text)) {
        if (!domainnameRegex.matches(domain)) {
            throw IllegalArgumentException("Invalid DNS search domain \"$domain\"")
        }
        out.add(domain)
        if (out.size > 32) throw IllegalArgumentException("Too many DNS search domains (max 32)")
    }
    return out.toList()
}

fun parseDnsOptions(text: String): List<String> {
    val out = LinkedHashSet<String>()
    for (option in parseStringList(text)) {
        if (!dnsOptionRegex.matches(option)) {
            throw IllegalArgumentException("Invalid DNS option \"$option\"")
        }
        out.add(option)
        if (out.size > 32) throw IllegalArgumentException("Too many DNS options (max 32)")
    }
    return out.toList()
}

/** Validates and expands guest-only expose specs such as 80, 53/udp or 8000-8002/udp. */
fun parseExposePorts(text: String): List<String> {
    val out = LinkedHashSet<String>()
    var total = 0
    for (raw in text.split(',', '\n')) {
        val spec = raw.trim()
        if (spec.isEmpty()) continue
        val slash = spec.lastIndexOf('/')
        val portPart = if (slash >= 0) spec.substring(0, slash) else spec
        val proto = if (slash >= 0) spec.substring(slash + 1).lowercase() else "tcp"
        if (proto !in setOf("tcp", "udp", "sctp")) {
            throw IllegalArgumentException("Invalid expose protocol in \"$raw\"")
        }
        val dash = portPart.indexOf('-')
        val startText = if (dash >= 0) portPart.substring(0, dash) else portPart
        val endText = if (dash >= 0) portPart.substring(dash + 1) else portPart
        val start = startText.toIntOrNull()
        val end = endText.toIntOrNull()
        if (start == null || start !in 1..65535 || end == null || end !in 1..65535) {
            throw IllegalArgumentException("Invalid expose port \"$raw\"")
        }
        if (end < start) throw IllegalArgumentException("Invalid expose port range \"$raw\"")
        for (port in start..end) {
            total++
            if (total > 1024) throw IllegalArgumentException("Too many exposed ports (max 1024)")
            out.add("$port/$proto")
        }
    }
    return out.toList()
}

/**
 * Parses the container update dialog fields. Blank numeric fields reset
 * limits; a blank swap field omits the swap override so Docker derives it
 * from the memory limit, while "-1" means unlimited swap.
 */
fun parseContainerUpdateInputs(
    restartPolicy: String = "no",
    restartRetries: String = "",
    memoryMb: String = "",
    memoryReservationMb: String = "",
    memorySwapMb: String = "",
    cpuShares: String = "",
    cpuCores: String = "",
    pidsLimit: String = "",
    cpuPeriod: String = "",
    cpuQuota: String = "",
    cpusetCpus: String = "",
    cpusetMems: String = "",
    blkioWeight: String = "",
    memorySwappiness: String = "",
): ContainerUpdateInputs {
    fun parseMb(raw: String, label: String): Long {
        val text = raw.trim()
        if (text.isEmpty()) return 0L
        val value = text.toLongOrNull()
            ?: throw IllegalArgumentException("$label must be a whole number of MB")
        if (value < 0L) throw IllegalArgumentException("$label cannot be negative")
        if (value > Long.MAX_VALUE / bytesPerMb) {
            throw IllegalArgumentException("$label is too large")
        }
        return value * bytesPerMb
    }

    val policyName = restartPolicy.trim().ifBlank { "no" }
    if (policyName !in setOf("no", "on-failure", "always", "unless-stopped")) {
        throw IllegalArgumentException("Invalid restart policy")
    }
    val policy = if (policyName == "on-failure" && restartRetries.isNotBlank()) {
        val retries = restartRetries.trim().toIntOrNull()
            ?: throw IllegalArgumentException("Max retries must be a whole number")
        if (retries !in 0..1000) {
            throw IllegalArgumentException("Max retries must be between 0 and 1000")
        }
        "on-failure:$retries"
    } else {
        policyName
    }

    val memoryBytes = parseMb(memoryMb, "Memory")
    val reservationBytes = parseMb(memoryReservationMb, "Memory reservation")
    if (reservationBytes > memoryBytes) {
        throw IllegalArgumentException("Memory reservation cannot exceed the memory limit")
    }

    val swapText = memorySwapMb.trim()
    val swapBytes = when {
        swapText.isEmpty() -> null
        swapText == "-1" -> -1L
        else -> {
            val value = swapText.toLongOrNull()
                ?: throw IllegalArgumentException("Swap must be -1 or a whole number of MB")
            if (value < 0L) throw IllegalArgumentException("Swap must be -1 or a whole number of MB")
            if (value > Long.MAX_VALUE / bytesPerMb) {
                throw IllegalArgumentException("Swap is too large")
            }
            value * bytesPerMb
        }
    }
    if (swapBytes != null && swapBytes > 0L) {
        if (memoryBytes == 0L) {
            throw IllegalArgumentException("Memory limit is required when setting memory swap")
        }
        if (swapBytes < memoryBytes) {
            throw IllegalArgumentException("Memory swap must be at least the memory limit (or -1 for unlimited)")
        }
    }

    val sharesText = cpuShares.trim()
    val shares = if (sharesText.isEmpty()) {
        0L
    } else {
        val value = sharesText.toLongOrNull()
            ?: throw IllegalArgumentException("CPU shares must be a whole number")
        if (value != 0L && value !in 2L..maxCpuShares) {
            throw IllegalArgumentException("CPU shares must be 0 or between 2 and $maxCpuShares")
        }
        value
    }

    val cpuText = cpuCores.trim()
    val nanoCpus = if (cpuText.isEmpty()) {
        0L
    } else {
        val cores = cpuText.toDoubleOrNull()
            ?: throw IllegalArgumentException("CPUs must be a number")
        if (!cores.isFinite() || cores < 0.0) {
            throw IllegalArgumentException("CPUs cannot be negative")
        }
        (cores * 1_000_000_000.0).toLong()
    }

    val pidsText = pidsLimit.trim()
    val pids = if (pidsText.isEmpty()) {
        0L
    } else {
        val value = pidsText.toLongOrNull()
            ?: throw IllegalArgumentException("PIDs limit must be a whole number")
        if (value <= 0L) throw IllegalArgumentException("PIDs limit must be positive or blank for unlimited")
        value
    }

    return ContainerUpdateInputs(
        restartPolicy = policy,
        memoryBytes = memoryBytes,
        memoryReservationBytes = reservationBytes,
        memorySwapBytes = swapBytes,
        cpuShares = shares,
        nanoCpus = nanoCpus,
        pidsLimit = pids,
        cpuPeriod = validateCpuPeriodText(cpuPeriod),
        cpuQuota = validateCpuQuotaText(cpuQuota),
        cpusetCpus = validateCpuset(cpusetCpus, "CPU set"),
        cpusetMems = validateCpuset(cpusetMems, "memory node set"),
        blkioWeight = validateBlkioWeightText(blkioWeight),
        memorySwappiness = parseMemorySwappinessText(memorySwappiness),
    )
}

private fun duplicateContainerName(name: String): String {
    val suffix = "-copy"
    val base = name.trim().removePrefix("/").ifBlank { "container" }.take(128 - suffix.length)
    return base + suffix
}

private fun cpuCoresText(nanoCpus: Long): String =
    String.format(Locale.US, "%.2f", nanoCpus / 1_000_000_000.0)
        .trimEnd('0')
        .trimEnd('.')

/** Editable values used to prefill the create-container form when duplicating a container. */
data class ContainerCreatePrefill(
    val image: String,
    val name: String,
    val entrypoint: String,
    val command: String,
    val binds: String,
    val ports: String,
    val env: String,
    val labels: String,
    val workdir: String,
    val hostname: String,
    val user: String,
    val memoryMb: String,
    val cpuCores: String,
    val capAdd: String,
    val capDrop: String,
    val pidsLimit: String,
    val extraHosts: String,
    val dns: String,
    val sysctls: String,
    val tmpfs: String = "",
    val devices: String = "",
    val securityOpt: String = "",
    val ipcMode: String = "",
    val pidMode: String = "",
    val utsMode: String = "",
    val shmMb: String = "",
    val stopSignal: String = "",
    val stopTimeout: String = "",
    val readOnly: Boolean,
    val autoRemove: Boolean,
    val privileged: Boolean,
    val initProcess: Boolean,
    val networkMode: String,
    val restartPolicy: String,
    val restartRetries: String,
    val memoryReservationMb: String = "",
    val memorySwapMb: String = "",
    val cpuShares: String = "",
    val groupAdd: String = "",
    val logDriver: String = "",
    val logOptions: String = "",
    val healthcheckCommand: String = "",
    val healthcheckShell: Boolean = true,
    val healthcheckInterval: String = "",
    val healthcheckTimeout: String = "",
    val healthcheckStartPeriod: String = "",
    val healthcheckRetries: String = "",
    val networkAliases: String = "",
    val ipv4Address: String = "",
    val tty: Boolean = false,
    val openStdin: Boolean = false,
    val domainname: String = "",
    val macAddress: String = "",
    val exposePorts: String = "",
    val volumesFrom: String = "",
    val cgroupnsMode: String = "",
    val cpuPeriod: String = "",
    val cpuQuota: String = "",
    val cpusetCpus: String = "",
    val cpusetMems: String = "",
    val blkioWeight: String = "",
    val memorySwappiness: String = "",
    val ulimits: String = "",
    val oomScoreAdj: String = "",
    val cgroupParent: String = "",
    val dnsSearch: String = "",
    val dnsOptions: String = "",
) {
    val hasAdvancedOptions: Boolean
        get() = hostname.isNotBlank() || user.isNotBlank() || labels.isNotBlank() ||
            memoryMb.isNotBlank() || cpuCores.isNotBlank() || capAdd.isNotBlank() ||
            capDrop.isNotBlank() || pidsLimit.isNotBlank() || extraHosts.isNotBlank() ||
            dns.isNotBlank() || sysctls.isNotBlank() || tmpfs.isNotBlank() ||
            devices.isNotBlank() || securityOpt.isNotBlank() || ipcMode.isNotBlank() ||
            pidMode.isNotBlank() || utsMode.isNotBlank() || shmMb.isNotBlank() ||
            stopSignal.isNotBlank() || stopTimeout.isNotBlank() || readOnly ||
            autoRemove || privileged || initProcess || memoryReservationMb.isNotBlank() ||
            memorySwapMb.isNotBlank() || cpuShares.isNotBlank() || groupAdd.isNotBlank() ||
            logDriver.isNotBlank() || logOptions.isNotBlank() ||
            healthcheckCommand.isNotBlank() || healthcheckInterval.isNotBlank() ||
            healthcheckTimeout.isNotBlank() || healthcheckStartPeriod.isNotBlank() ||
            healthcheckRetries.isNotBlank() || networkAliases.isNotBlank() ||
            ipv4Address.isNotBlank() || domainname.isNotBlank() || macAddress.isNotBlank() ||
            exposePorts.isNotBlank() || volumesFrom.isNotBlank() || cgroupnsMode.isNotBlank() ||
            cpuPeriod.isNotBlank() || cpuQuota.isNotBlank() || cpusetCpus.isNotBlank() ||
            cpusetMems.isNotBlank() || blkioWeight.isNotBlank() || memorySwappiness.isNotBlank() ||
            ulimits.isNotBlank() || oomScoreAdj.isNotBlank() || cgroupParent.isNotBlank() ||
            dnsSearch.isNotBlank() || dnsOptions.isNotBlank()
}

/**
 * Builds a create-container prefill from an inspected container. DockerDroid's
 * injected CLI/socket mounts and DOCKER_HOST env are omitted because rootd
 * injects them again on create, and Compose labels are dropped so a duplicate is
 * a standalone container instead of joining the source project.
 */
fun containerCreatePrefill(c: ContainerInfo): ContainerCreatePrefill {
    val binds = c.mounts.mapNotNull { mount ->
        val dest = mount.destination.trim()
        if (dest.isEmpty() || dest in injectedDockerDroidBinds) return@mapNotNull null
        val origin = when {
            mount.type == "volume" && mount.name.isNotBlank() -> mount.name
            mount.source.isNotBlank() -> mount.source
            else -> return@mapNotNull null
        }
        origin + ":" + dest + if (mount.rw) "" else ":ro"
    }.distinct().joinToString("\n")

    val ports = publishedPorts(c.ports).joinToString("\n") { it.spec }
    val env = c.env.filter { it != injectedDockerHostEnv }.joinToString("\n")
    val labels = c.labels.toSortedMap().entries
        .filterNot { it.key.startsWith("com.docker.compose.") }
        .joinToString("\n") { "${it.key}=${it.value}" }
    val sysctls = c.sysctls.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
    val tmpfs = c.tmpfs.toSortedMap().entries.joinToString("\n") { (path, opts) ->
        if (opts.isBlank()) path else "$path=$opts"
    }

    val policyRaw = c.restartPolicy.substringBefore(":").trim()
    val restartPolicy = when (policyRaw) {
        "on-failure", "always", "unless-stopped" -> policyRaw
        else -> ""
    }
    val restartRetries = if (restartPolicy == "on-failure") {
        c.restartPolicy.substringAfter(":", "").trim().takeIf { it.isNotEmpty() }.orEmpty()
    } else {
        ""
    }
    val networkMode = when (val mode = c.networkMode.trim()) {
        "", "default", "bridge" -> ""
        else -> mode
    }
    val healthcheckTest = c.healthcheckTest
    val healthcheckShell = healthcheckTest.firstOrNull()?.equals("CMD", ignoreCase = true) != true
    val healthcheckCommand = when {
        healthcheckTest.size >= 2 && healthcheckTest[0].equals("CMD-SHELL", ignoreCase = true) ->
            healthcheckTest[1]
        healthcheckTest.size >= 2 && healthcheckTest[0].equals("CMD", ignoreCase = true) ->
            joinCommandTokens(healthcheckTest.drop(1))
        else -> ""
    }
    val logOptions = c.logOptions.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
    val aliasList = c.networkAliases[networkMode].orEmpty()
    val staticIp = c.networks[networkMode]
        ?.substringBefore(" · ")
        ?.trim()
        ?.takeIf { it.isNotBlank() && isValidIpv4Address(it) }
        .orEmpty()
    fun mbText(bytes: Long): String =
        if (bytes > 0) ((bytes + 1024 * 1024 - 1) / (1024 * 1024)).toString() else ""

    return ContainerCreatePrefill(
        image = c.image,
        name = duplicateContainerName(c.name),
        entrypoint = joinCommandTokens(c.entrypoint),
        command = joinCommandTokens(c.cmd),
        binds = binds,
        ports = ports,
        env = env,
        labels = labels,
        workdir = c.workingDir,
        hostname = c.hostname,
        user = c.user,
        memoryMb = if (c.memoryBytes > 0) {
            ((c.memoryBytes + 1024 * 1024 - 1) / (1024 * 1024)).toString()
        } else {
            ""
        },
        cpuCores = if (c.nanoCpus > 0) cpuCoresText(c.nanoCpus) else "",
        capAdd = c.capAdd.joinToString(", "),
        capDrop = c.capDrop.joinToString(", "),
        pidsLimit = if (c.pidsLimit > 0) c.pidsLimit.toString() else "",
        extraHosts = c.extraHosts.joinToString("\n"),
        dns = c.dns.joinToString(", "),
        sysctls = sysctls,
        tmpfs = tmpfs,
        devices = c.devices.joinToString("\n"),
        securityOpt = c.securityOpt.joinToString("\n"),
        ipcMode = c.ipcMode,
        pidMode = c.pidMode,
        utsMode = c.utsMode,
        shmMb = if (c.shmSizeBytes > 0) {
            ((c.shmSizeBytes + 1024 * 1024 - 1) / (1024 * 1024)).toString()
        } else {
            ""
        },
        stopSignal = c.stopSignal,
        stopTimeout = if (c.stopTimeout > 0) c.stopTimeout.toString() else "",
        readOnly = c.readOnlyRootfs,
        autoRemove = c.autoRemove,
        privileged = c.privileged,
        initProcess = c.init,
        networkMode = networkMode,
        restartPolicy = restartPolicy,
        restartRetries = restartRetries,
        memoryReservationMb = mbText(c.memoryReservationBytes),
        memorySwapMb = when {
            c.memorySwapBytes == -1L -> "-1"
            else -> mbText(c.memorySwapBytes)
        },
        cpuShares = if (c.cpuShares > 0) c.cpuShares.toString() else "",
        groupAdd = c.groupAdd.joinToString(", "),
        logDriver = c.logDriver,
        logOptions = logOptions,
        healthcheckCommand = healthcheckCommand,
        healthcheckShell = healthcheckShell,
        healthcheckInterval = if (c.healthcheckIntervalSeconds > 0) c.healthcheckIntervalSeconds.toString() else "",
        healthcheckTimeout = if (c.healthcheckTimeoutSeconds > 0) c.healthcheckTimeoutSeconds.toString() else "",
        healthcheckStartPeriod = if (c.healthcheckStartPeriodSeconds > 0) c.healthcheckStartPeriodSeconds.toString() else "",
        healthcheckRetries = if (c.healthcheckRetries > 0) c.healthcheckRetries.toString() else "",
        networkAliases = aliasList.joinToString(", "),
        ipv4Address = staticIp,
        tty = c.tty,
        openStdin = c.openStdin,
        domainname = c.domainname,
        macAddress = c.macAddress,
        exposePorts = c.exposedPorts.joinToString(", "),
        volumesFrom = c.volumesFrom.joinToString("\n"),
        cgroupnsMode = c.cgroupnsMode,
        cpuPeriod = if (c.cpuPeriod > 0) c.cpuPeriod.toString() else "",
        cpuQuota = if (c.cpuQuota != 0L) c.cpuQuota.toString() else "",
        cpusetCpus = c.cpusetCpus,
        cpusetMems = c.cpusetMems,
        blkioWeight = if (c.blkioWeight > 0) c.blkioWeight.toString() else "",
        memorySwappiness = if (c.memorySwappiness >= 0) c.memorySwappiness.toString() else "",
        ulimits = c.ulimits.sortedBy { it.name }.joinToString("\n") { item ->
            if (item.soft == item.hard) "${item.name}=${item.soft}"
            else "${item.name}=${item.soft}:${item.hard}"
        },
        oomScoreAdj = if (c.oomScoreAdj != 0) c.oomScoreAdj.toString() else "",
        cgroupParent = c.cgroupParent,
        dnsSearch = c.dnsSearch.joinToString(", "),
        dnsOptions = c.dnsOptions.joinToString(", "),
    )
}
