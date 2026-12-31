package com.github.yeicor.dockerdroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
// Container control extensions

class EngineApiException(message: String, val statusCode: Int = 0) : IOException(message)

data class Handshake(
    val version: String,
    val apiVersion: String,
    val listenAddr: String,
    val token: String,
    val unixSocket: String,
    val dataDir: String,
    val pid: Int,
    val startedAt: String = "",
)

data class ImageInfo(
    val id: String,
    val repoTags: List<String>,
    val platform: String,
    val size: Long,
    val created: String,
    val source: String,
) {
    val shortId: String get() = id.removePrefix("sha256:").take(12)
    val displayName: String get() = repoTags.firstOrNull() ?: shortId
}

data class ImageDetail(
    val id: String,
    val repoTags: List<String>,
    val repoDigests: List<String>,
    val created: String,
    val size: Long,
    val architecture: String,
    val os: String,
    val variant: String,
    val author: String,
    val comment: String,
    val entrypoint: List<String>,
    val cmd: List<String>,
    val workingDir: String,
    val user: String,
    val exposedPorts: List<String>,
    val labels: Map<String, String>,
) {
    val shortId: String get() = id.removePrefix("sha256:").take(12)
}

data class ContainerHealthLog(
    val start: String,
    val end: String,
    val exitCode: Int,
    val output: String,
)

data class ContainerMount(
    val type: String,
    val name: String,
    val source: String,
    val destination: String,
    val mode: String,
    val rw: Boolean,
) {
    val summary: String
        get() {
            val origin = when {
                name.isNotBlank() -> name
                source.isNotBlank() -> source
                else -> type
            }
            return "$origin → $destination" +
                (if (mode.isNotBlank()) " ($mode)" else if (!rw) " (ro)" else "")
        }
}

data class ContainerUlimit(
    val name: String,
    val soft: Long,
    val hard: Long,
)

data class ContainerInfo(
    val id: String,
    val name: String,
    val image: String,
    val command: String,
    val state: String,
    val status: String,
    val exitCode: Int,
    val createdAt: String,
    val agent: String = "",
    val composeProject: String = "",
    val composeService: String = "",
    val ports: List<String> = emptyList(),
    val mounts: List<ContainerMount> = emptyList(),
    val startedAt: String = "",
    val finishedAt: String = "",
    val restartCount: Int = 0,
    val restartPolicy: String = "",
    val env: List<String> = emptyList(),
    val labels: Map<String, String> = emptyMap(),
    val health: String = "",
    val networks: Map<String, String> = emptyMap(),
    val user: String = "",
    val workingDir: String = "",
    val hostname: String = "",
    val memoryBytes: Long = 0,
    val nanoCpus: Long = 0,
    val readOnlyRootfs: Boolean = false,
    val autoRemove: Boolean = false,
    val privileged: Boolean = false,
    val init: Boolean = false,
    val networkMode: String = "",
    val capAdd: List<String> = emptyList(),
    val capDrop: List<String> = emptyList(),
    val pidsLimit: Long = 0,
    val extraHosts: List<String> = emptyList(),
    val dns: List<String> = emptyList(),
    val sysctls: Map<String, String> = emptyMap(),
    val tmpfs: Map<String, String> = emptyMap(),
    val devices: List<String> = emptyList(),
    val securityOpt: List<String> = emptyList(),
    val ipcMode: String = "",
    val pidMode: String = "",
    val utsMode: String = "",
    val shmSizeBytes: Long = 0,
    val stopSignal: String = "",
    val stopTimeout: Int = 0,
    val entrypoint: List<String> = emptyList(),
    val cmd: List<String> = emptyList(),
    val memoryReservationBytes: Long = 0,
    val memorySwapBytes: Long = 0,
    val cpuShares: Long = 0,
    val groupAdd: List<String> = emptyList(),
    val logDriver: String = "",
    val logOptions: Map<String, String> = emptyMap(),
    val healthLog: List<ContainerHealthLog> = emptyList(),
    val healthcheckTest: List<String> = emptyList(),
    val healthcheckIntervalSeconds: Long = 0,
    val healthcheckTimeoutSeconds: Long = 0,
    val healthcheckStartPeriodSeconds: Long = 0,
    val healthcheckRetries: Int = 0,
    val oomKilled: Boolean = false,
    val error: String = "",
    val pid: Int = 0,
    val imageId: String = "",
    val networkAliases: Map<String, List<String>> = emptyMap(),
    val tty: Boolean = false,
    val openStdin: Boolean = false,
    val domainname: String = "",
    val macAddress: String = "",
    val exposedPorts: List<String> = emptyList(),
    val volumesFrom: List<String> = emptyList(),
    val cgroupnsMode: String = "",
    val cpuPeriod: Long = 0,
    val cpuQuota: Long = 0,
    val cpusetCpus: String = "",
    val cpusetMems: String = "",
    val blkioWeight: Long = 0,
    val memorySwappiness: Int = -1,
    val ulimits: List<ContainerUlimit> = emptyList(),
    val oomScoreAdj: Int = 0,
    val cgroupParent: String = "",
    val dnsSearch: List<String> = emptyList(),
    val dnsOptions: List<String> = emptyList(),
) {
    val shortId: String get() = id.take(12)
    val isRunning: Boolean get() = state == "running"
    val isPaused: Boolean get() = state == "paused"
    val cpuLimitCores: Double get() = nanoCpus / 1_000_000_000.0
}

/** Uses the container's configured stop timeout when set, preserving the 8s default. */
fun stopTimeoutFor(container: ContainerInfo): Int =
    if (container.stopTimeout > 0) container.stopTimeout else 8

data class ImagePruneResult(
    val deleted: List<String>,
    val reclaimedBytes: Long,
    val danglingOnly: Boolean,
)

data class ContainerPruneResult(
    val deleted: List<String>,
    val reclaimedBytes: Long,
)

data class ImageHistoryEntry(
    val id: String,
    val createdAt: String,
    val createdBy: String,
    val tags: List<String>,
    val size: Long,
    val comment: String,
)

data class ImagePushResult(
    val status: String,
    val ref: String,
    val output: String,
)

data class ImageLoadResult(
    val output: String,
    val loaded: List<String>,
)

data class ImageImportResult(
    val image: ImageInfo,
    val output: String,
)

data class ImageSearchResult(
    val name: String,
    val description: String,
    val starCount: Long,
    val isOfficial: Boolean,
    val isAutomated: Boolean,
)

data class ContainerChange(
    val path: String,
    val kind: String,
    val kindCode: Int,
)

data class ExecRunResult(
    val output: String,
    val exitCode: Int,
    val truncated: Boolean,
)

data class AuthCredential(
    val registry: String,
    val username: String,
)

data class SystemUsage(
    val layersSize: Long,
    val images: Int,
    val imageBytes: Long,
    val containers: Int,
    val containerBytes: Long,
    val volumes: Int,
    val volumeBytes: Long,
    val buildCache: Int,
    val buildCacheBytes: Long,
) {
    val totalBytes: Long get() = imageBytes + containerBytes + volumeBytes + buildCacheBytes
}

data class BuildPruneResult(
    val deleted: List<String>,
    val reclaimedBytes: Long,
    val all: Boolean,
)

data class ContainerStats(
    val cpuPercent: Double,
    val memoryUsage: Long,
    val memoryLimit: Long,
    val memoryPercent: Double,
    val networkRx: Long,
    val networkTx: Long,
    val blockRead: Long,
    val blockWrite: Long,
    val pids: Int,
)

data class ContainerProcesses(
    val titles: List<String>,
    val processes: List<List<String>>,
)

data class SessionInfo(
    val id: String,
    val containerId: String,
    val title: String,
    val command: String,
    val running: Boolean,
    val exitCode: Int,
)

data class DiagnosticCheck(
    val name: String,
    val ok: Boolean,
    val detail: String,
    val fix: String,
    val severity: String = if (ok) "ok" else "fail",
) {
    val isWarning: Boolean get() = severity.equals("warn", ignoreCase = true)
    val isFailure: Boolean get() = !ok && !isWarning
}

data class DockerFileRoot(
    val id: String,
    val title: String,
    val summary: String,
    val documentId: String,
)

data class DockerFileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,
)

data class ComposeProject(
    val name: String,
    val status: String,
    val managed: Boolean,
    val configFile: String,
    val running: Int,
    val total: Int,
    val services: List<String>,
    val updatedAt: Long,
    val paused: Int = 0,
) {
    val isRunning: Boolean get() = status == "running"
    val isPaused: Boolean get() = status == "paused"
    val hasContainers: Boolean get() = total > 0
    val activeCount: Int get() = running + paused
    val fileName: String get() = configFile.substringAfterLast('/')
}

data class ComposeProjectDetail(
    val project: ComposeProject,
    val content: String,
)

data class VolumeInfo(
    val name: String,
    val driver: String,
    val mountpoint: String,
    val createdAt: String,
    val project: String,
    val inUse: Boolean,
    val usedBy: List<String> = emptyList(),
    val options: Map<String, String> = emptyMap(),
    val labels: Map<String, String> = emptyMap(),
    val scope: String = "",
)

data class VolumePruneResult(
    val deleted: List<String>,
    val reclaimedBytes: Long,
)

data class NetworkEndpoint(
    val id: String,
    val name: String,
    val ipv4: String,
    val ipv6: String,
    val aliases: List<String> = emptyList(),
)

data class NetworkIpamConfig(
    val subnet: String,
    val gateway: String,
    val ipRange: String = "",
)

data class NetworkInfo(
    val id: String,
    val name: String,
    val driver: String,
    val scope: String,
    val createdAt: String,
    val internal: Boolean,
    val attachable: Boolean,
    val ipv6: Boolean,
    val builtin: Boolean,
    val ipam: List<NetworkIpamConfig>,
    val endpoints: List<NetworkEndpoint>,
    val usedBy: List<String>,
    val project: String,
    val labels: Map<String, String> = emptyMap(),
    val options: Map<String, String> = emptyMap(),
) {
    val shortId: String get() = id.take(12)
}

data class NetworkPruneResult(
    val deleted: List<String>,
)

data class SecureSessionStatus(
    val configured: Boolean,
    val enabled: Boolean,
    val repository: String,
    val workflow: String,
    val ref: String,
    val container: String,
    val ghUser: String,
    val proxyId: String,
    val proxyPort: Int,
    val hasGithubToken: Boolean,
    val hasVaultKey: Boolean,
    val state: String,
    val detail: String,
    val containerRunning: Boolean,
    val updatedAt: String,
)

data class EngineInfo(
    val version: String,
    val dataDir: String,
    val runtimeDir: String,
    val operatingSystem: String,
    val architecture: String,
    val nativeDockerSupported: Boolean,
    val nativeDockerReason: String,
    val hostNetworking: Boolean,
    val emulation: Boolean,
    val pidNamespace: String,
    val runningContainers: Int,
    val stoppedContainers: Int,
    val images: Int,
    val volumes: Int,
    val storageFreeBytes: Long,
    val storageTotalBytes: Long,
    val checks: List<DiagnosticCheck>,
    val features: List<String>,
    val apiVersion: String = "",
    val minApiVersion: String = "",
    val goVersion: String = "",
    val gitCommit: String = "",
    val buildTime: String = "",
    val kernelVersion: String = "",
    val ncpu: Int = 0,
    val memoryTotalBytes: Long = 0,
    val storageDriver: String = "",
    val loggingDriver: String = "",
    val cgroupDriver: String = "",
    val cgroupVersion: String = "",
    val defaultRuntime: String = "",
    val securityOptions: List<String> = emptyList(),
    val serverName: String = "",
    val engineId: String = "",
    val containerdVersion: String = "",
    val runcVersion: String = "",
    val initVersion: String = "",
    val liveRestoreEnabled: Boolean = false,
)

private fun JSONObject.str(name: String, def: String = ""): String =
    if (has(name) && !isNull(name)) optString(name, def) else def

private fun JSONObject.longVal(name: String, def: Long = 0L): Long =
    if (has(name) && !isNull(name)) optLong(name, def) else def

private fun JSONObject.boolVal(name: String, def: Boolean = false): Boolean =
    if (has(name) && !isNull(name)) optBoolean(name, def) else def

private fun JSONObject.arrayVal(name: String): JSONArray = optJSONArray(name) ?: JSONArray()

private fun JSONArray.strings(): List<String> {
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        if (!isNull(i)) out.add(optString(i))
    }
    return out
}

private fun parseHandshake(text: String): Handshake {
    val o = JSONObject(text)
    return Handshake(
        version = o.str("version"),
        apiVersion = o.str("apiVersion", "v1"),
        listenAddr = o.str("listenAddr"),
        token = o.str("token"),
        unixSocket = o.str("unixSocket"),
        dataDir = o.str("dataDir"),
        pid = o.optInt("pid", 0),
        startedAt = o.str("startedAt"),
    )
}

private fun parseImage(o: JSONObject): ImageInfo {
    val rawPlatform = o.opt("platform")
    val platformText = when (rawPlatform) {
        is String -> rawPlatform.trim()
        is JSONObject -> {
            val osName = rawPlatform.str("os", "linux")
            val arch = rawPlatform.str("architecture")
            if (arch.isBlank()) osName else "$osName/$arch"
        }
        else -> ""
    }
    return ImageInfo(
        id = o.str("id"),
        repoTags = o.arrayVal("repoTags").strings(),
        platform = platformText.ifBlank { "linux" },
        size = o.longVal("size"),
        created = o.str("created"),
        source = o.str("source"),
    )
}

private fun parseMounts(o: JSONObject): List<ContainerMount> {
    val arr = o.arrayVal("mounts")
    val out = ArrayList<ContainerMount>(arr.length())
    for (i in 0 until arr.length()) {
        val m = arr.optJSONObject(i) ?: continue
        out.add(
            ContainerMount(
                type = m.str("type"),
                name = m.str("name"),
                source = m.str("source"),
                destination = m.str("destination"),
                mode = m.str("mode"),
                rw = m.boolVal("rw", true),
            )
        )
    }
    return out
}

private fun parseStringMap(o: JSONObject?): Map<String, String> {
    if (o == null) return emptyMap()
    val out = LinkedHashMap<String, String>()
    val keys = o.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        if (!o.isNull(key)) out[key] = o.optString(key)
    }
    return out
}

private fun parseStringListMap(o: JSONObject?): Map<String, List<String>> {
    if (o == null) return emptyMap()
    val out = LinkedHashMap<String, List<String>>()
    val keys = o.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val arr = o.optJSONArray(key) ?: continue
        val values = arr.strings()
        if (values.isNotEmpty()) out[key] = values
    }
    return out
}

private fun parseHealthLog(o: JSONObject): List<ContainerHealthLog> {
    val arr = o.arrayVal("healthLog")
    val out = ArrayList<ContainerHealthLog>(arr.length())
    for (i in 0 until arr.length()) {
        val entry = arr.optJSONObject(i) ?: continue
        out.add(
            ContainerHealthLog(
                start = entry.str("start"),
                end = entry.str("end"),
                exitCode = entry.optInt("exitCode", 0),
                output = entry.str("output"),
            )
        )
    }
    return out
}

private fun parseImageDetail(o: JSONObject): ImageDetail {
    val config = o.optJSONObject("config") ?: JSONObject()
    return ImageDetail(
        id = o.str("id"),
        repoTags = o.arrayVal("repoTags").strings(),
        repoDigests = o.arrayVal("repoDigests").strings(),
        created = o.str("created"),
        size = o.longVal("size"),
        architecture = o.str("architecture"),
        os = o.str("os"),
        variant = o.str("variant"),
        author = o.str("author"),
        comment = o.str("comment"),
        entrypoint = config.arrayVal("entrypoint").strings(),
        cmd = config.arrayVal("cmd").strings(),
        workingDir = config.str("workingDir"),
        user = config.str("user"),
        exposedPorts = config.arrayVal("exposedPorts").strings(),
        labels = parseStringMap(config.optJSONObject("labels")),
    )
}

private fun parseContainer(o: JSONObject): ContainerInfo {
    val cmd = o.optJSONArray("cmd")
    val entry = o.optJSONArray("entrypoint")
    val command = (entry?.strings().orEmpty() + cmd?.strings().orEmpty()).joinToString(" ")
    return ContainerInfo(
        id = o.str("id"),
        name = o.str("name"),
        image = o.str("imageRef", o.str("image")),
        command = command,
        state = o.str("state"),
        status = o.str("status", o.str("state")),
        exitCode = o.optInt("exitCode", 0),
        createdAt = o.str("createdAt"),
        agent = o.str("agent"),
        composeProject = o.str("composeProject"),
        composeService = o.str("composeService"),
        ports = o.arrayVal("ports").strings(),
        mounts = parseMounts(o),
        startedAt = o.str("startedAt"),
        finishedAt = o.str("finishedAt"),
        restartCount = o.optInt("restartCount", 0),
        restartPolicy = o.str("restartPolicy"),
        env = o.arrayVal("env").strings(),
        labels = parseStringMap(o.optJSONObject("labels")),
        health = o.str("health"),
        networks = parseStringMap(o.optJSONObject("networks")),
        user = o.str("user"),
        workingDir = o.str("workingDir"),
        hostname = o.str("hostname"),
        memoryBytes = o.longVal("memoryBytes"),
        nanoCpus = o.longVal("nanoCpus"),
        readOnlyRootfs = o.boolVal("readOnlyRootfs"),
        autoRemove = o.boolVal("autoRemove"),
        privileged = o.boolVal("privileged"),
        init = o.boolVal("init"),
        networkMode = o.str("networkMode"),
        capAdd = o.arrayVal("capAdd").strings(),
        capDrop = o.arrayVal("capDrop").strings(),
        pidsLimit = o.longVal("pidsLimit"),
        extraHosts = o.arrayVal("extraHosts").strings(),
        dns = o.arrayVal("dns").strings(),
        sysctls = parseStringMap(o.optJSONObject("sysctls")),
        tmpfs = parseStringMap(o.optJSONObject("tmpfs")),
        devices = o.arrayVal("devices").strings(),
        securityOpt = o.arrayVal("securityOpt").strings(),
        ipcMode = o.str("ipcMode"),
        pidMode = o.str("pidMode"),
        utsMode = o.str("utsMode"),
        shmSizeBytes = o.longVal("shmSizeBytes"),
        stopSignal = o.str("stopSignal"),
        stopTimeout = o.optInt("stopTimeout", 0),
        entrypoint = entry?.strings().orEmpty(),
        cmd = cmd?.strings().orEmpty(),
        memoryReservationBytes = o.longVal("memoryReservationBytes"),
        memorySwapBytes = o.longVal("memorySwapBytes"),
        cpuShares = o.longVal("cpuShares"),
        groupAdd = o.arrayVal("groupAdd").strings(),
        logDriver = o.str("logDriver"),
        logOptions = parseStringMap(o.optJSONObject("logOptions")),
        healthLog = parseHealthLog(o),
        healthcheckTest = o.arrayVal("healthcheckTest").strings(),
        healthcheckIntervalSeconds = o.longVal("healthcheckIntervalSeconds"),
        healthcheckTimeoutSeconds = o.longVal("healthcheckTimeoutSeconds"),
        healthcheckStartPeriodSeconds = o.longVal("healthcheckStartPeriodSeconds"),
        healthcheckRetries = o.optInt("healthcheckRetries", 0),
        oomKilled = o.boolVal("oomKilled"),
        error = o.str("error"),
        pid = o.optInt("pid", 0),
        imageId = o.str("imageId"),
        networkAliases = parseStringListMap(o.optJSONObject("networkAliases")),
        tty = o.boolVal("tty"),
        openStdin = o.boolVal("openStdin"),
        domainname = o.str("domainname"),
        macAddress = o.str("macAddress"),
        exposedPorts = o.arrayVal("exposedPorts").strings(),
        volumesFrom = o.arrayVal("volumesFrom").strings(),
        cgroupnsMode = o.str("cgroupnsMode"),
        cpuPeriod = o.longVal("cpuPeriod"),
        cpuQuota = o.longVal("cpuQuota"),
        cpusetCpus = o.str("cpusetCpus"),
        cpusetMems = o.str("cpusetMems"),
        blkioWeight = o.longVal("blkioWeight"),
        memorySwappiness = o.optInt("memorySwappiness", -1),
        ulimits = parseContainerUlimits(o),
        oomScoreAdj = o.optInt("oomScoreAdj", 0),
        cgroupParent = o.str("cgroupParent"),
        dnsSearch = o.arrayVal("dnsSearch").strings(),
        dnsOptions = o.arrayVal("dnsOptions").strings(),
    )
}

private fun parseContainerUlimits(o: JSONObject): List<ContainerUlimit> {
    val arr = o.arrayVal("ulimits")
    val out = ArrayList<ContainerUlimit>(arr.length())
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val name = item.str("name")
        if (name.isBlank()) continue
        out.add(
            ContainerUlimit(
                name = name,
                soft = item.longVal("soft"),
                hard = item.longVal("hard"),
            )
        )
    }
    return out
}

private fun parseContainerStats(o: JSONObject): ContainerStats = ContainerStats(
    cpuPercent = o.optDouble("cpuPercent", 0.0),
    memoryUsage = o.longVal("memoryUsage"),
    memoryLimit = o.longVal("memoryLimit"),
    memoryPercent = o.optDouble("memoryPercent", 0.0),
    networkRx = o.longVal("networkRx"),
    networkTx = o.longVal("networkTx"),
    blockRead = o.longVal("blockRead"),
    blockWrite = o.longVal("blockWrite"),
    pids = o.optInt("pids", 0),
)

private fun parseContainerProcesses(o: JSONObject): ContainerProcesses {
    val titles = o.arrayVal("titles").strings()
    val rawRows = o.arrayVal("processes")
    val rows = ArrayList<List<String>>(rawRows.length())
    for (i in 0 until rawRows.length()) {
        val row = rawRows.optJSONArray(i) ?: continue
        rows.add(row.strings())
    }
    return ContainerProcesses(titles = titles, processes = rows)
}

private fun parseSummary(o: JSONObject): ContainerInfo = ContainerInfo(
    id = o.str("id"),
    name = o.str("name"),
    image = o.str("image"),
    command = o.str("command"),
    state = o.str("state"),
    status = o.str("status", o.str("state")),
    exitCode = o.optInt("exitCode", 0),
    createdAt = o.str("createdAt"),
    agent = o.str("agent"),
    composeProject = o.str("composeProject"),
    composeService = o.str("composeService"),
    ports = o.arrayVal("ports").strings(),
    mounts = parseMounts(o),
)

private fun parseSession(o: JSONObject): SessionInfo = SessionInfo(
    id = o.str("id"),
    containerId = o.str("containerId"),
    title = o.str("title"),
    command = o.str("command"),
    running = o.boolVal("running"),
    exitCode = o.optInt("exitCode", 0),
)

private fun parseFileRoot(o: JSONObject): DockerFileRoot = DockerFileRoot(
    id = o.str("id"),
    title = o.str("title"),
    summary = o.str("summary"),
    documentId = o.str("documentId"),
)

private fun parseFileEntry(o: JSONObject): DockerFileEntry = DockerFileEntry(
    name = o.str("name"),
    path = o.str("path"),
    isDir = o.boolVal("isDir"),
    size = o.longVal("size"),
    mtime = o.longVal("mtime"),
)

private fun parseComposeProject(o: JSONObject): ComposeProject = ComposeProject(
    name = o.str("name"),
    status = o.str("status", "stopped"),
    managed = o.boolVal("managed"),
    configFile = o.str("configFile"),
    running = o.optInt("running"),
    total = o.optInt("total"),
    services = o.arrayVal("services").strings(),
    updatedAt = o.longVal("updatedAt"),
    paused = o.optInt("paused"),
)

private fun parseVolume(o: JSONObject): VolumeInfo = VolumeInfo(
    name = o.str("name"),
    driver = o.str("driver", "local"),
    mountpoint = o.str("mountpoint"),
    createdAt = o.str("createdAt"),
    project = o.str("project"),
    inUse = o.boolVal("inUse"),
    usedBy = o.arrayVal("usedBy").strings(),
    options = parseStringMap(o.optJSONObject("options")),
    labels = parseStringMap(o.optJSONObject("labels")),
    scope = o.str("scope"),
)

private fun parseNetwork(o: JSONObject): NetworkInfo {
    val ipam = ArrayList<NetworkIpamConfig>()
    val ipamArray = o.arrayVal("ipam")
    for (i in 0 until ipamArray.length()) {
        val item = ipamArray.optJSONObject(i) ?: continue
        ipam.add(
            NetworkIpamConfig(
                subnet = item.str("subnet"),
                gateway = item.str("gateway"),
                ipRange = item.str("ipRange"),
            )
        )
    }
    val endpoints = ArrayList<NetworkEndpoint>()
    val endpointArray = o.arrayVal("endpoints")
    for (i in 0 until endpointArray.length()) {
        val item = endpointArray.optJSONObject(i) ?: continue
        endpoints.add(
            NetworkEndpoint(
                id = item.str("id"),
                name = item.str("name"),
                ipv4 = item.str("ipv4"),
                ipv6 = item.str("ipv6"),
                aliases = item.arrayVal("aliases").strings(),
            )
        )
    }
    return NetworkInfo(
        id = o.str("id"),
        name = o.str("name"),
        driver = o.str("driver"),
        scope = o.str("scope"),
        createdAt = o.str("createdAt"),
        internal = o.boolVal("internal"),
        attachable = o.boolVal("attachable"),
        ipv6 = o.boolVal("ipv6"),
        builtin = o.boolVal("builtin"),
        ipam = ipam,
        endpoints = endpoints,
        usedBy = o.arrayVal("usedBy").strings(),
        project = o.str("project"),
        labels = parseStringMap(o.optJSONObject("labels")),
        options = parseStringMap(o.optJSONObject("options")),
    )
}

private fun parseSecureSessionStatus(text: String): SecureSessionStatus {
    val o = JSONObject(text)
    return SecureSessionStatus(
        configured = o.boolVal("configured"),
        enabled = o.boolVal("enabled"),
        repository = o.str("repository"),
        workflow = o.str("workflow"),
        ref = o.str("ref"),
        container = o.str("container"),
        ghUser = o.str("ghUser"),
        proxyId = o.str("proxyId"),
        proxyPort = o.optInt("proxyPort", 18080),
        hasGithubToken = o.boolVal("hasGithubToken"),
        hasVaultKey = o.boolVal("hasVaultKey"),
        state = o.str("state"),
        detail = o.str("detail"),
        containerRunning = o.boolVal("containerRunning"),
        updatedAt = o.str("updatedAt"),
    )
}

private fun parseInfo(o: JSONObject): EngineInfo {
    val checks = ArrayList<DiagnosticCheck>()
    val ca = o.arrayVal("checks")
    for (i in 0 until ca.length()) {
        val c = ca.optJSONObject(i) ?: continue
        val ok = c.boolVal("ok")
        checks.add(
            DiagnosticCheck(
                name = c.str("name"),
                ok = ok,
                detail = c.str("detail"),
                fix = c.str("fix"),
                severity = c.str("severity").ifBlank { if (ok) "ok" else "fail" },
            )
        )
    }
    return EngineInfo(
        version = o.str("version"),
        dataDir = o.str("dataDir"),
        runtimeDir = o.str("runtimeDir"),
        operatingSystem = o.str("operatingSystem"),
        architecture = o.str("architecture"),
        nativeDockerSupported = o.boolVal("nativeDockerSupported"),
        nativeDockerReason = o.str("nativeDockerReason"),
        hostNetworking = o.boolVal("hostNetworking"),
        emulation = o.boolVal("emulation"),
        pidNamespace = o.str("pidNamespace"),
        runningContainers = o.optInt("runningContainers"),
        stoppedContainers = o.optInt("stoppedContainers"),
        images = o.optInt("images"),
        volumes = o.optInt("volumes"),
        storageFreeBytes = o.longVal("storageFreeBytes"),
        storageTotalBytes = o.longVal("storageTotalBytes"),
        checks = checks,
        features = o.arrayVal("features").strings(),
        apiVersion = o.str("apiVersion"),
        minApiVersion = o.str("minApiVersion"),
        goVersion = o.str("goVersion"),
        gitCommit = o.str("gitCommit"),
        buildTime = o.str("buildTime"),
        kernelVersion = o.str("kernelVersion"),
        ncpu = o.optInt("ncpu"),
        memoryTotalBytes = o.longVal("memoryTotalBytes"),
        storageDriver = o.str("storageDriver"),
        loggingDriver = o.str("loggingDriver"),
        cgroupDriver = o.str("cgroupDriver"),
        cgroupVersion = o.str("cgroupVersion"),
        defaultRuntime = o.str("defaultRuntime"),
        securityOptions = o.arrayVal("securityOptions").strings(),
        serverName = o.str("serverName"),
        engineId = o.str("engineId"),
        containerdVersion = o.str("containerdVersion"),
        runcVersion = o.str("runcVersion"),
        initVersion = o.str("initVersion"),
        liveRestoreEnabled = o.boolVal("liveRestoreEnabled"),
    )
}

private fun seg(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

class EngineApi(val handshake: Handshake) {
    private fun open(path: String, method: String, timeoutMs: Int): HttpURLConnection {
        val conn = URL("http://${handshake.listenAddr}$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Authorization", "Bearer ${handshake.token}")
        conn.setRequestProperty("Accept", "application/json")
        conn.instanceFollowRedirects = false
        return conn
    }

    private fun finish(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = try {
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } finally {
            conn.disconnect()
        }
        if (code !in 200..299) {
            val msg = try {
                JSONObject(text).optString("error", "")
            } catch (_: Exception) {
                ""
            }
            throw EngineApiException(msg.ifBlank { text.ifBlank { "HTTP $code" } }, code)
        }
        return text
    }

    /**
     * Opens a long-lived text/plain log stream. [readTimeout] is disabled so the
     * caller can block on the stream until it cancels and disconnects the socket.
     */
    private fun openLogStream(path: String): HttpURLConnection {
        val conn = open(path, "GET", 0)
        conn.setRequestProperty("Accept", "text/plain")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val text = try {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (_: Exception) {
                    ""
                }
                conn.disconnect()
                val msg = try {
                    JSONObject(text).optString("error", "")
                } catch (_: Exception) {
                    ""
                }
                throw EngineApiException(msg.ifBlank { text.ifBlank { "HTTP $code" } }, code)
            }
            return conn
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private fun request(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 30_000): String {
        val conn = open(path, method, timeoutMs)
        try {
            if (body != null || method == "POST") {
                val bytes = (body?.toString() ?: "{}").toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            return finish(conn)
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    fun info(): EngineInfo = parseInfo(JSONObject(request("GET", "/v1/info")))

    fun systemDf(): SystemUsage {
        val o = JSONObject(request("GET", "/v1/system/df", timeoutMs = 60_000))
        val usage = o.getJSONObject("usage")
        return SystemUsage(
            layersSize = usage.longVal("layersSize"),
            images = usage.optInt("images"),
            imageBytes = usage.longVal("imageBytes"),
            containers = usage.optInt("containers"),
            containerBytes = usage.longVal("containerBytes"),
            volumes = usage.optInt("volumes"),
            volumeBytes = usage.longVal("volumeBytes"),
            buildCache = usage.optInt("buildCache"),
            buildCacheBytes = usage.longVal("buildCacheBytes"),
        )
    }

    fun events(sinceSeconds: Long = 0L, limit: Int = 150): List<DockerEvent> {
        val q = StringBuilder("?limit=${limit.coerceIn(1, 500)}")
        if (sinceSeconds > 0L) q.append("&since=$sinceSeconds")
        val resp = JSONObject(request("GET", "/v1/events$q", timeoutMs = 15_000))
        return parseDockerEvents(resp)
    }

    fun pruneBuildCache(all: Boolean = false, keepStorageBytes: Long = 0L): BuildPruneResult {
        val body = JSONObject().put("all", all)
        if (keepStorageBytes > 0) body.put("keepStorageBytes", keepStorageBytes)
        val o = JSONObject(request("POST", "/v1/build/prune", body, timeoutMs = 360_000))
        return BuildPruneResult(
            deleted = o.arrayVal("deleted").strings(),
            reclaimedBytes = o.longVal("reclaimedBytes"),
            all = o.boolVal("all"),
        )
    }

    fun pullImage(ref: String, platform: String = ""): ImageInfo {
        val body = JSONObject().put("ref", ref)
        if (platform.isNotBlank()) body.put("platform", platform)
        val resp = JSONObject(request("POST", "/v1/images/pull", body, timeoutMs = 600_000))
        return parseImage(resp.getJSONObject("image"))
    }

    fun listImages(): List<ImageInfo> {
        val arr = JSONObject(request("GET", "/v1/images")).arrayVal("images")
        val out = ArrayList<ImageInfo>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseImage(it)) }
        return out
    }

    fun removeImages(refs: List<String>, force: Boolean = false): List<String> {
        val body = JSONObject().put("refs", JSONArray(refs)).put("force", force)
        val resp = JSONObject(request("POST", "/v1/images/remove", body))
        return resp.arrayVal("removed").strings()
    }

    fun inspectImage(ref: String): ImageDetail {
        val resp = JSONObject(request("GET", "/v1/images/inspect?ref=${seg(ref)}"))
        return parseImageDetail(resp.getJSONObject("image"))
    }

    fun pruneImages(danglingOnly: Boolean = true): ImagePruneResult {
        val body = JSONObject().put("danglingOnly", danglingOnly)
        val o = JSONObject(request("POST", "/v1/images/prune", body, timeoutMs = 360_000))
        return ImagePruneResult(
            deleted = o.arrayVal("deleted").strings(),
            reclaimedBytes = o.longVal("reclaimedBytes"),
            danglingOnly = o.boolVal("danglingOnly"),
        )
    }

    fun imageHistory(ref: String): List<ImageHistoryEntry> {
        val resp = JSONObject(request("GET", "/v1/images/history?ref=${seg(ref)}"))
        val arr = resp.arrayVal("history")
        val out = ArrayList<ImageHistoryEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            out.add(
                ImageHistoryEntry(
                    id = item.str("id"),
                    createdAt = item.str("createdAt"),
                    createdBy = item.str("createdBy"),
                    tags = item.arrayVal("tags").strings(),
                    size = item.longVal("size"),
                    comment = item.str("comment"),
                )
            )
        }
        return out
    }

    fun pushImage(ref: String): ImagePushResult {
        val body = JSONObject().put("ref", ref)
        val o = JSONObject(request("POST", "/v1/images/push", body, timeoutMs = 600_000))
        return ImagePushResult(
            status = o.str("status"),
            ref = o.str("ref"),
            output = o.str("output"),
        )
    }

    private fun streamError(conn: HttpURLConnection, code: Int): EngineApiException {
        val text = try {
            conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } catch (_: Exception) {
            ""
        }
        val msg = try {
            JSONObject(text).optString("error", "")
        } catch (_: Exception) {
            ""
        }
        return EngineApiException(msg.ifBlank { text.ifBlank { "HTTP $code" } }, code)
    }

    private fun downloadStream(
        path: String,
        dest: java.io.OutputStream,
        timeoutMs: Int,
        accept: String,
    ) {
        val conn = open(path, "GET", timeoutMs)
        conn.setRequestProperty("Accept", accept)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw streamError(conn, code)
            conn.inputStream.use { input -> input.copyTo(dest, 64 * 1024) }
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            throw e
        } finally {
            conn.disconnect()
        }
    }

    /** Streams a Docker image archive tar to [dest]. Does not close [dest]. */
    fun saveImage(ref: String, dest: java.io.OutputStream) {
        downloadStream(
            path = "/v1/images/save?ref=${seg(ref)}",
            dest = dest,
            timeoutMs = 900_000,
            accept = "application/x-tar, application/json",
        )
    }

    /** Streams an image tar from [input] into Docker and returns the load summary. */
    fun loadImage(input: java.io.InputStream, quiet: Boolean = false): ImageLoadResult {
        val conn = open("/v1/images/load?quiet=${if (quiet) 1 else 0}", "POST", 900_000)
        conn.setRequestProperty("Content-Type", "application/x-tar")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.doOutput = true
            conn.setChunkedStreamingMode(64 * 1024)
            conn.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
            val o = JSONObject(finish(conn))
            return ImageLoadResult(
                output = o.str("output"),
                loaded = o.arrayVal("loaded").strings(),
            )
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    fun tagImage(source: String, target: String): ImageInfo {
        val body = JSONObject().put("source", source).put("target", target)
        val resp = JSONObject(request("POST", "/v1/images/tag", body, timeoutMs = 60_000))
        return parseImage(resp.getJSONObject("image"))
    }

    fun searchImages(term: String, limit: Int = 25): List<ImageSearchResult> {
        val resp = JSONObject(
            request(
                "GET",
                "/v1/images/search?term=${seg(term)}&limit=${limit.coerceIn(1, 100)}",
                timeoutMs = 45_000,
            )
        )
        val arr = resp.arrayVal("results")
        val out = ArrayList<ImageSearchResult>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.str("name")
            if (name.isBlank()) continue
            out.add(
                ImageSearchResult(
                    name = name,
                    description = item.str("description"),
                    starCount = item.longVal("starCount"),
                    isOfficial = item.boolVal("isOfficial"),
                    isAutomated = item.boolVal("isAutomated"),
                )
            )
        }
        return out
    }

    fun importImage(
        repo: String,
        tag: String = "latest",
        message: String = "",
        input: java.io.InputStream,
    ): ImageImportResult {
        val query = buildString {
            append("/v1/images/import?repo=${seg(repo)}&tag=${seg(tag)}")
            if (message.isNotBlank()) append("&message=${seg(message)}")
        }
        val conn = open(query, "POST", 900_000)
        conn.setRequestProperty("Content-Type", "application/x-tar")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.doOutput = true
            conn.setChunkedStreamingMode(64 * 1024)
            conn.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
            val o = JSONObject(finish(conn))
            return ImageImportResult(
                image = parseImage(o.getJSONObject("image")),
                output = o.str("output"),
            )
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    fun buildImage(
        tags: List<String>,
        context: String = "/workspace",
        dockerfile: String = "Dockerfile",
        buildArgs: Map<String, String> = emptyMap(),
        target: String = "",
        network: String = "",
        extraHosts: List<String> = emptyList(),
        shmSizeBytes: Long = 0L,
        noCache: Boolean = false,
        pull: Boolean = false,
        load: Boolean = true,
        labels: Map<String, String> = emptyMap(),
    ): String {
        val body = JSONObject()
            .put("context", context)
            .put("dockerfile", dockerfile)
            .put("tags", JSONArray(tags))
            .put("noCache", noCache)
            .put("pull", pull)
            .put("load", load)
        if (target.isNotBlank()) body.put("target", target)
        if (network.isNotBlank()) body.put("network", network.trim())
        if (extraHosts.isNotEmpty()) body.put("extraHosts", JSONArray(extraHosts))
        if (shmSizeBytes > 0L) body.put("shmSizeBytes", shmSizeBytes)
        if (buildArgs.isNotEmpty()) {
            val args = JSONObject()
            for ((key, value) in buildArgs) args.put(key, value)
            body.put("buildArgs", args)
        }
        if (labels.isNotEmpty()) {
            val labelObj = JSONObject()
            for ((key, value) in labels) labelObj.put(key, value)
            body.put("labels", labelObj)
        }
        val resp = JSONObject(request("POST", "/v1/images/build", body, timeoutMs = 1_200_000))
        return resp.str("output")
    }

    fun listContainers(all: Boolean = true): List<ContainerInfo> {
        val resp = JSONObject(request("GET", "/v1/containers?all=${if (all) 1 else 0}"))
        val arr = resp.arrayVal("containers")
        val out = ArrayList<ContainerInfo>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseSummary(it)) }
        return out
    }

    fun inspectContainer(ref: String): ContainerInfo {
        val resp = JSONObject(request("GET", "/v1/containers/${seg(ref)}"))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun containerStats(ref: String): ContainerStats {
        val resp = JSONObject(request("GET", "/v1/containers/${seg(ref)}/stats", timeoutMs = 25_000))
        return parseContainerStats(resp.getJSONObject("stats"))
    }

    fun containerProcesses(ref: String): ContainerProcesses {
        val resp = JSONObject(request("GET", "/v1/containers/${seg(ref)}/top"))
        return parseContainerProcesses(resp.getJSONObject("processes"))
    }

    fun createContainer(body: JSONObject): ContainerInfo {
        val resp = JSONObject(request("POST", "/v1/containers", body, timeoutMs = 600_000))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun startContainer(ref: String): ContainerInfo {
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/start"))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun stopContainer(ref: String, timeoutSeconds: Int = 10): ContainerInfo {
        val body = JSONObject().put("timeoutSeconds", timeoutSeconds)
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/stop", body, timeoutMs = 60_000))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun restartContainer(ref: String, timeoutSeconds: Int = 10): ContainerInfo {
        val body = JSONObject().put("timeoutSeconds", timeoutSeconds)
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/restart", body, timeoutMs = 90_000))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun pauseContainer(ref: String): ContainerInfo {
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/pause"))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun unpauseContainer(ref: String): ContainerInfo {
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/unpause"))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun pruneContainers(): ContainerPruneResult {
        val o = JSONObject(request("POST", "/v1/containers/prune", JSONObject(), timeoutMs = 120_000))
        return ContainerPruneResult(
            deleted = o.arrayVal("deleted").strings(),
            reclaimedBytes = o.longVal("reclaimedBytes"),
        )
    }

    fun killContainer(ref: String, signal: String = "") {
        val suffix = if (signal.isBlank()) "" else "?signal=${seg(signal)}"
        request("POST", "/v1/containers/${seg(ref)}/kill$suffix")
    }

    fun removeContainer(ref: String, force: Boolean = true, volumes: Boolean = false) {
        val q = "?force=${if (force) 1 else 0}&volumes=${if (volumes) 1 else 0}"
        request("DELETE", "/v1/containers/${seg(ref)}$q")
    }

    fun renameContainer(ref: String, name: String): ContainerInfo {
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/rename", JSONObject().put("name", name)))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun updateContainer(
        ref: String,
        restartPolicy: String? = null,
        memoryBytes: Long? = null,
        memoryReservationBytes: Long? = null,
        memorySwapBytes: Long? = null,
        cpuShares: Long? = null,
        nanoCpus: Long? = null,
        pidsLimit: Long? = null,
        cpuPeriod: Long? = null,
        cpuQuota: Long? = null,
        cpusetCpus: String? = null,
        cpusetMems: String? = null,
        blkioWeight: Long? = null,
        memorySwappiness: Int? = null,
    ): ContainerInfo {
        val body = JSONObject()
        if (restartPolicy != null) body.put("restartPolicy", restartPolicy)
        if (memoryBytes != null) body.put("memoryBytes", memoryBytes)
        if (memoryReservationBytes != null) body.put("memoryReservationBytes", memoryReservationBytes)
        if (memorySwapBytes != null) body.put("memorySwapBytes", memorySwapBytes)
        if (cpuShares != null) body.put("cpuShares", cpuShares)
        if (nanoCpus != null) body.put("nanoCpus", nanoCpus)
        if (pidsLimit != null) body.put("pidsLimit", pidsLimit)
        if (cpuPeriod != null) body.put("cpuPeriod", cpuPeriod)
        if (cpuQuota != null) body.put("cpuQuota", cpuQuota)
        if (cpusetCpus != null) body.put("cpusetCpus", cpusetCpus)
        if (cpusetMems != null) body.put("cpusetMems", cpusetMems)
        if (blkioWeight != null) body.put("blkioWeight", blkioWeight)
        if (memorySwappiness != null) body.put("memorySwappiness", memorySwappiness)
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/update", body, timeoutMs = 60_000))
        return parseContainer(resp.getJSONObject("container"))
    }

    fun commitContainer(
        ref: String,
        repo: String,
        tag: String,
        message: String = "",
        author: String = "",
        pause: Boolean = true,
    ): ImageInfo {
        val body = JSONObject()
            .put("repo", repo)
            .put("tag", tag)
            .put("pause", pause)
        if (message.isNotBlank()) body.put("message", message)
        if (author.isNotBlank()) body.put("author", author)
        val resp = JSONObject(request("POST", "/v1/containers/${seg(ref)}/commit", body, timeoutMs = 120_000))
        return parseImage(resp.getJSONObject("image"))
    }

    fun containerChanges(ref: String): List<ContainerChange> {
        val arr = JSONObject(
            request("GET", "/v1/containers/${seg(ref)}/changes", timeoutMs = 60_000)
        ).arrayVal("changes")
        val out = ArrayList<ContainerChange>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            out.add(
                ContainerChange(
                    path = item.str("path"),
                    kind = item.str("kind"),
                    kindCode = item.optInt("kindCode"),
                )
            )
        }
        return out
    }

    /** Streams the container filesystem diff tar to [dest]. Does not close [dest]. */
    fun exportContainer(ref: String, dest: java.io.OutputStream) {
        downloadStream(
            path = "/v1/containers/${seg(ref)}/export",
            dest = dest,
            timeoutMs = 900_000,
            accept = "application/x-tar, application/json",
        )
    }

    /** Streams a file or directory from a container as a tar archive to [dest]. Does not close [dest]. */
    fun downloadContainerArchive(ref: String, containerPath: String, dest: java.io.OutputStream) {
        downloadStream(
            path = "/v1/containers/${seg(ref)}/archive?path=${seg(containerPath)}",
            dest = dest,
            timeoutMs = 900_000,
            accept = "application/x-tar, application/json",
        )
    }

    /** Uploads a tar archive stream and extracts it into [containerPath] inside the container. */
    fun uploadContainerArchive(ref: String, containerPath: String, input: java.io.InputStream) {
        val conn = open(
            "/v1/containers/${seg(ref)}/archive?path=${seg(containerPath)}",
            "PUT",
            900_000,
        )
        conn.setRequestProperty("Content-Type", "application/x-tar")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.doOutput = true
            conn.setChunkedStreamingMode(64 * 1024)
            conn.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
            finish(conn)
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    /** Streams a local-driver volume's data as a tar archive to [dest]. Does not close [dest]. */
    fun downloadVolumeArchive(name: String, dest: java.io.OutputStream) {
        downloadStream(
            path = "/v1/volumes/${seg(name)}/archive",
            dest = dest,
            timeoutMs = 900_000,
            accept = "application/x-tar, application/json",
        )
    }

    /** Uploads a tar or tar.gz archive stream and extracts it into a local-driver volume. */
    fun uploadVolumeArchive(name: String, input: java.io.InputStream) {
        val conn = open(
            "/v1/volumes/${seg(name)}/archive",
            "PUT",
            900_000,
        )
        conn.setRequestProperty("Content-Type", "application/x-tar")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.doOutput = true
            conn.setChunkedStreamingMode(64 * 1024)
            conn.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
            finish(conn)
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    fun execRun(
        containerId: String,
        cmd: List<String>,
        workdir: String = "",
        env: List<String> = emptyList(),
        user: String = "",
    ): ExecRunResult {
        val body = JSONObject().put("cmd", JSONArray(cmd))
        if (workdir.isNotBlank()) body.put("workdir", workdir)
        if (env.isNotEmpty()) body.put("env", JSONArray(env))
        if (user.isNotBlank()) body.put("user", user)
        val o = JSONObject(
            request("POST", "/v1/containers/${seg(containerId)}/exec/run", body, timeoutMs = 150_000)
        )
        return ExecRunResult(
            output = o.str("output"),
            exitCode = o.optInt("exitCode", -1),
            truncated = o.boolVal("truncated"),
        )
    }

    fun listComposeProjects(): List<ComposeProject> {
        val arr = JSONObject(request("GET", "/v1/compose/projects")).arrayVal("projects")
        val out = ArrayList<ComposeProject>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseComposeProject(it)) }
        return out
    }

    fun getComposeProject(name: String): ComposeProjectDetail {
        val o = JSONObject(request("GET", "/v1/compose/projects/${seg(name)}"))
        return ComposeProjectDetail(
            project = parseComposeProject(o.getJSONObject("project")),
            content = o.str("content"),
        )
    }

    fun saveComposeProject(name: String, content: String): ComposeProject {
        val body = JSONObject().put("content", content)
        val o = JSONObject(request("PUT", "/v1/compose/projects/${seg(name)}", body))
        return parseComposeProject(o.getJSONObject("project"))
    }

    fun deleteComposeProject(name: String) {
        request("DELETE", "/v1/compose/projects/${seg(name)}")
    }

    fun composeUp(
        name: String,
        pull: Boolean = false,
        build: Boolean = false,
        forceRecreate: Boolean = false,
    ): String {
        val body = JSONObject()
        if (pull) body.put("pull", true)
        if (build) body.put("build", true)
        if (forceRecreate) body.put("forceRecreate", true)
        return JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/up", body, timeoutMs = 600_000)
        ).str("output")
    }

    fun composeDown(
        name: String,
        removeVolumes: Boolean = false,
        removeImages: String = "",
    ): String {
        val body = JSONObject().put("removeVolumes", removeVolumes)
        if (removeImages.isNotBlank()) body.put("removeImages", removeImages)
        return JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/down", body, timeoutMs = 600_000)
        ).str("output")
    }

    fun composeBuild(
        name: String,
        noCache: Boolean = false,
        pull: Boolean = false,
    ): String {
        val body = JSONObject()
        if (noCache) body.put("noCache", true)
        if (pull) body.put("pull", true)
        return JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/build", body, timeoutMs = 900_000)
        ).str("output")
    }

    fun composeCreate(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/create", JSONObject(), timeoutMs = 600_000)
        ).str("output")

    fun composeConfig(name: String): String =
        JSONObject(
            request("GET", "/v1/compose/projects/${seg(name)}/config", timeoutMs = 120_000)
        ).str("output")

    fun composeTop(name: String): String =
        JSONObject(
            request("GET", "/v1/compose/projects/${seg(name)}/top", timeoutMs = 60_000)
        ).str("output")

    fun composeValidate(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/validate", JSONObject(), timeoutMs = 120_000)
        ).str("output")

    fun composeValidateContent(content: String): String =
        JSONObject(
            request(
                "POST",
                "/v1/compose/validate",
                JSONObject().put("content", content),
                timeoutMs = 120_000,
            )
        ).str("output")

    fun composeStart(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/start", JSONObject(), timeoutMs = 600_000)
        ).str("output")

    fun composeRestart(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/restart", JSONObject(), timeoutMs = 600_000)
        ).str("output")

    fun composeStop(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/stop", JSONObject(), timeoutMs = 600_000)
        ).str("output")

    fun composeKill(name: String, signal: String = ""): String {
        val body = JSONObject()
        if (signal.isNotBlank()) body.put("signal", signal.trim())
        return JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/kill", body, timeoutMs = 120_000)
        ).str("output")
    }

    fun composePause(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/pause", JSONObject(), timeoutMs = 120_000)
        ).str("output")

    fun composeUnpause(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/unpause", JSONObject(), timeoutMs = 120_000)
        ).str("output")

    fun composePull(name: String): String =
        JSONObject(
            request("POST", "/v1/compose/projects/${seg(name)}/pull", JSONObject(), timeoutMs = 600_000)
        ).str("output")

    fun composeLogs(name: String, tail: Int = 200, timestamps: Boolean = false): String =
        request(
            "GET",
            "/v1/compose/projects/${seg(name)}/logs?tail=$tail&timestamps=${if (timestamps) 1 else 0}",
            timeoutMs = 60_000,
        )

    fun openComposeLogStream(name: String, tail: Int = 0, timestamps: Boolean = false): HttpURLConnection =
        openLogStream(
            "/v1/compose/projects/${seg(name)}/logs?tail=$tail&timestamps=${if (timestamps) 1 else 0}&follow=1",
        )

    fun composeScale(name: String, service: String, replicas: Int): String =
        JSONObject(
            request(
                "POST",
                "/v1/compose/projects/${seg(name)}/scale",
                JSONObject().put("service", service).put("replicas", replicas),
                timeoutMs = 600_000,
            )
        ).str("output")

    fun listVolumes(): List<VolumeInfo> {
        val arr = JSONObject(request("GET", "/v1/volumes")).arrayVal("volumes")
        val out = ArrayList<VolumeInfo>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseVolume(it)) }
        return out
    }

    fun createVolume(
        name: String,
        driver: String = "local",
        options: Map<String, String> = emptyMap(),
        labels: Map<String, String> = emptyMap(),
    ): VolumeInfo {
        val body = JSONObject().put("name", name)
        if (driver.isNotBlank()) body.put("driver", driver)
        if (options.isNotEmpty()) body.put("options", JSONObject(options))
        if (labels.isNotEmpty()) body.put("labels", JSONObject(labels))
        val o = JSONObject(request("POST", "/v1/volumes", body, timeoutMs = 60_000))
        return parseVolume(o.getJSONObject("volume"))
    }

    fun removeVolume(name: String, force: Boolean = false) {
        val q = if (force) "?force=1" else ""
        request("DELETE", "/v1/volumes/${seg(name)}$q", timeoutMs = 60_000)
    }

    fun pruneVolumes(): VolumePruneResult {
        val o = JSONObject(request("POST", "/v1/volumes/prune", JSONObject(), timeoutMs = 120_000))
        return VolumePruneResult(
            deleted = o.arrayVal("deleted").strings(),
            reclaimedBytes = o.longVal("reclaimedBytes"),
        )
    }

    fun listNetworks(): List<NetworkInfo> {
        val arr = JSONObject(request("GET", "/v1/networks")).arrayVal("networks")
        val out = ArrayList<NetworkInfo>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseNetwork(it)) }
        return out
    }

    fun createNetwork(
        name: String,
        driver: String = "bridge",
        internal: Boolean = false,
        attachable: Boolean = true,
        subnet: String = "",
        gateway: String = "",
        ipRange: String = "",
        options: Map<String, String> = emptyMap(),
        labels: Map<String, String> = emptyMap(),
    ): NetworkInfo {
        val body = JSONObject()
            .put("name", name)
            .put("driver", driver)
            .put("internal", internal)
            .put("attachable", attachable)
        if (subnet.isNotBlank()) body.put("subnet", subnet)
        if (gateway.isNotBlank()) body.put("gateway", gateway)
        if (ipRange.isNotBlank()) body.put("ipRange", ipRange)
        if (options.isNotEmpty()) body.put("options", JSONObject(options))
        if (labels.isNotEmpty()) body.put("labels", JSONObject(labels))
        val o = JSONObject(request("POST", "/v1/networks", body, timeoutMs = 60_000))
        return parseNetwork(o.getJSONObject("network"))
    }

    fun removeNetwork(name: String) {
        request("DELETE", "/v1/networks/${seg(name)}", timeoutMs = 60_000)
    }

    fun connectNetwork(
        name: String,
        container: String,
        ipv4: String = "",
        aliases: List<String> = emptyList(),
    ) {
        val body = JSONObject().put("container", container)
        if (ipv4.isNotBlank()) body.put("ipv4Address", ipv4)
        if (aliases.isNotEmpty()) body.put("aliases", JSONArray(aliases))
        request("POST", "/v1/networks/${seg(name)}/connect", body, timeoutMs = 60_000)
    }

    fun disconnectNetwork(name: String, container: String, force: Boolean = false) {
        val body = JSONObject().put("container", container).put("force", force)
        request("POST", "/v1/networks/${seg(name)}/disconnect", body, timeoutMs = 60_000)
    }

    fun pruneNetworks(): NetworkPruneResult {
        val o = JSONObject(request("POST", "/v1/networks/prune", JSONObject(), timeoutMs = 120_000))
        return NetworkPruneResult(deleted = o.arrayVal("deleted").strings())
    }

    fun logs(ref: String, tail: Int = 200, timestamps: Boolean = false): String =
        request(
            "GET",
            "/v1/containers/${seg(ref)}/logs?tail=$tail&timestamps=${if (timestamps) 1 else 0}",
            timeoutMs = 30_000,
        )

    fun openContainerLogStream(ref: String, tail: Int = 0, timestamps: Boolean = false): HttpURLConnection =
        openLogStream(
            "/v1/containers/${seg(ref)}/logs?tail=$tail&timestamps=${if (timestamps) 1 else 0}&follow=1",
        )

    fun exec(
        containerId: String,
        cmd: List<String>,
        tty: Boolean = true,
        openStdin: Boolean = true,
        workdir: String = "",
        env: List<String> = emptyList(),
        user: String = "",
    ): SessionInfo {
        val body = JSONObject()
            .put("cmd", JSONArray(cmd))
            .put("tty", tty)
            .put("openStdin", openStdin)
        if (workdir.isNotBlank()) body.put("workdir", workdir)
        if (env.isNotEmpty()) body.put("env", JSONArray(env))
        if (user.isNotBlank()) body.put("user", user)
        val resp = JSONObject(request("POST", "/v1/containers/${seg(containerId)}/exec", body))
        return parseSession(resp.getJSONObject("session"))
    }

    fun listSessions(): List<SessionInfo> {
        val arr = JSONObject(request("GET", "/v1/sessions")).arrayVal("sessions")
        val out = ArrayList<SessionInfo>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseSession(it)) }
        return out
    }

    fun killSession(id: String) {
        request("DELETE", "/v1/sessions/${seg(id)}")
    }

    fun setDns(servers: List<String>) {
        request("POST", "/v1/dns", JSONObject().put("servers", JSONArray(servers)))
    }

    fun setAuth(registry: String, username: String, password: String) {
        request(
            "POST",
            "/v1/auth",
            JSONObject()
                .put("registry", registry)
                .put("username", username)
                .put("password", password)
        )
    }

    fun listAuthCredentials(): List<AuthCredential> {
        val arr = JSONObject(request("GET", "/v1/auth")).arrayVal("credentials")
        val out = ArrayList<AuthCredential>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            out.add(
                AuthCredential(
                    registry = item.str("registry"),
                    username = item.str("username"),
                )
            )
        }
        return out
    }

    fun removeAuthCredential(registry: String) {
        setAuth(registry, "", "")
    }

    fun secureSessionStatus(): SecureSessionStatus =
        parseSecureSessionStatus(request("GET", "/v1/secure-session/status", timeoutMs = 15_000))

    fun configureSecureSession(
        enabled: Boolean,
        repository: String,
        workflow: String = "session.yml",
        ref: String = "main",
        container: String = "opencode",
        ghUser: String = "",
        githubToken: String = "",
        vaultKey: String = "",
        proxyPort: Int = 18080,
        clearCredentials: Boolean = false,
    ): SecureSessionStatus {
        val body = JSONObject()
            .put("enabled", enabled)
            .put("repository", repository)
            .put("workflow", workflow)
            .put("ref", ref)
            .put("container", container)
            .put("ghUser", ghUser)
            .put("githubToken", githubToken)
            .put("vaultKey", vaultKey)
            .put("proxyPort", proxyPort)
            .put("clearCredentials", clearCredentials)
        return parseSecureSessionStatus(
            request("POST", "/v1/secure-session/configure", body, timeoutMs = 30_000)
        )
    }

    fun restartSecureSession(): SecureSessionStatus =
        parseSecureSessionStatus(request("POST", "/v1/secure-session/restart", JSONObject(), timeoutMs = 15_000))

    fun secureSessionLogs(tail: Int = 200, timestamps: Boolean = false): String =
        request(
            "GET",
            "/v1/secure-session/logs?tail=$tail&timestamps=${if (timestamps) 1 else 0}",
            timeoutMs = 30_000,
        )

    fun fileRoots(): List<DockerFileRoot> {
        val arr = JSONObject(request("GET", "/v1/files/roots")).arrayVal("roots")
        val out = ArrayList<DockerFileRoot>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseFileRoot(it)) }
        return out
    }

    fun listFiles(filePath: String): List<DockerFileEntry> {
        val arr = JSONObject(
            request("GET", "/v1/files/list?path=${seg(filePath)}", timeoutMs = 30_000)
        ).arrayVal("entries")
        val out = ArrayList<DockerFileEntry>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(parseFileEntry(it)) }
        return out
    }

    fun statFile(filePath: String): DockerFileEntry {
        val o = JSONObject(request("GET", "/v1/files/stat?path=${seg(filePath)}"))
        return parseFileEntry(o.getJSONObject("document"))
    }

    fun makeDirectory(filePath: String): DockerFileEntry {
        val o = JSONObject(request("POST", "/v1/files/mkdir?path=${seg(filePath)}", JSONObject()))
        return parseFileEntry(o.getJSONObject("document"))
    }

    fun deleteFile(filePath: String) {
        request("DELETE", "/v1/files/content?path=${seg(filePath)}")
    }

    fun renameFile(fromPath: String, toPath: String): DockerFileEntry {
        val body = JSONObject().put("from", fromPath).put("to", toPath)
        val o = JSONObject(request("POST", "/v1/files/rename", body, timeoutMs = 60_000))
        return parseFileEntry(o.getJSONObject("document"))
    }

    private fun openFileContent(method: String, filePath: String, timeoutMs: Int): HttpURLConnection {
        val conn = URL(
            "http://${handshake.listenAddr}/v1/files/content?path=${seg(filePath)}"
        ).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Authorization", "Bearer ${handshake.token}")
        conn.setRequestProperty("Accept", "application/json, application/octet-stream")
        conn.instanceFollowRedirects = false
        return conn
    }

    private fun fileContentError(conn: HttpURLConnection, code: Int): EngineApiException {
        val text = try {
            conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } catch (_: Exception) {
            ""
        }
        val msg = try {
            JSONObject(text).optString("error", "")
        } catch (_: Exception) {
            ""
        }
        return EngineApiException(msg.ifBlank { text.ifBlank { "HTTP $code" } }, code)
    }

    fun downloadFile(filePath: String, dest: java.io.File) {
        val conn = openFileContent("GET", filePath, 600_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw fileContentError(conn, code)
            conn.inputStream.use { input ->
                dest.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
            }
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            throw e
        } finally {
            conn.disconnect()
        }
    }

    /** Reads up to [size] bytes starting at [offset] using an HTTP Range request. */
    fun readFileRange(filePath: String, offset: Long, size: Int, buffer: ByteArray): Int {
        if (size <= 0 || offset < 0) return 0
        val end = offset + size - 1
        val conn = openFileContent("GET", filePath, 120_000)
        conn.setRequestProperty("Range", "bytes=$offset-$end")
        try {
            val code = conn.responseCode
            if (code == 416) return 0
            if (code !in 200..299) throw fileContentError(conn, code)
            conn.inputStream.use { input ->
                if (code == 200 && offset > 0) {
                    var remaining = offset
                    val skipBuf = ByteArray(8 * 1024)
                    while (remaining > 0) {
                        val n = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                        if (n < 0) return 0
                        remaining -= n
                    }
                }
                var total = 0
                while (total < size) {
                    val n = input.read(buffer, total, size - total)
                    if (n < 0) break
                    total += n
                }
                return total
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun putFileContent(filePath: String, source: java.io.File?): DockerFileEntry {
        val conn = openFileContent("PUT", filePath, 600_000)
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            val length = source?.length() ?: 0L
            conn.setFixedLengthStreamingMode(length)
            if (source != null) {
                source.inputStream().use { input ->
                    conn.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
                }
            } else {
                conn.outputStream.use { }
            }
            val text = finish(conn)
            return parseFileEntry(JSONObject(text).getJSONObject("document"))
        } catch (e: EngineApiException) {
            throw e
        } catch (e: IOException) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    fun uploadFile(filePath: String, source: java.io.File): DockerFileEntry =
        putFileContent(filePath, source)

    fun createEmptyFile(filePath: String): DockerFileEntry =
        putFileContent(filePath, null)

    fun shutdown() {
        request("POST", "/v1/shutdown", null, timeoutMs = 5_000)
    }

    fun buildSessionWebSocketUrl(sessionId: String): String =
        "ws://${handshake.listenAddr}/v1/sessions/${seg(sessionId)}/attach?token=${seg(handshake.token)}"

    companion object {
        fun readHandshake(file: java.io.File): Handshake = parseHandshake(file.readText())
    }
}
