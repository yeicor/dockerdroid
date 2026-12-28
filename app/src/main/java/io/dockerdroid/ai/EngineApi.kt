package io.dockerdroid.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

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
) {
    val shortId: String get() = id.take(12)
    val isRunning: Boolean get() = state == "running"
}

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
)

data class SecureSessionStatus(
    val configured: Boolean,
    val enabled: Boolean,
    val repository: String,
    val workflow: String,
    val ref: String,
    val container: String,
    val ghUser: String,
    val proxyPort: Int,
    val hasGithubToken: Boolean,
    val hasVaultKey: Boolean,
    val state: String,
    val detail: String,
    val containerRunning: Boolean,
    val updatedAt: String,
    val log: String,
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
    val p = o.optJSONObject("platform")
    val os = p?.str("os", "linux") ?: "linux"
    val arch = p?.str("architecture", "") ?: ""
    return ImageInfo(
        id = o.str("id"),
        repoTags = o.arrayVal("repoTags").strings(),
        platform = if (arch.isNullOrBlank()) os else "$os/$arch",
        size = o.longVal("size"),
        created = o.str("created"),
        source = o.str("source"),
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
    )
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
)

private fun parseSession(o: JSONObject): SessionInfo = SessionInfo(
    id = o.str("id"),
    containerId = o.str("containerId"),
    title = o.str("title"),
    command = o.str("command"),
    running = o.boolVal("running"),
    exitCode = o.optInt("exitCode", 0),
)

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
        proxyPort = o.optInt("proxyPort", 18080),
        hasGithubToken = o.boolVal("hasGithubToken"),
        hasVaultKey = o.boolVal("hasVaultKey"),
        state = o.str("state"),
        detail = o.str("detail"),
        containerRunning = o.boolVal("containerRunning"),
        updatedAt = o.str("updatedAt"),
        log = o.str("log"),
    )
}

private fun parseInfo(o: JSONObject): EngineInfo {
    val checks = ArrayList<DiagnosticCheck>()
    val ca = o.arrayVal("checks")
    for (i in 0 until ca.length()) {
        val c = ca.optJSONObject(i) ?: continue
        checks.add(
            DiagnosticCheck(
                name = c.str("name"),
                ok = c.boolVal("ok"),
                detail = c.str("detail"),
                fix = c.str("fix"),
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

    fun killContainer(ref: String, signal: String = "") {
        val suffix = if (signal.isBlank()) "" else "?signal=${seg(signal)}"
        request("POST", "/v1/containers/${seg(ref)}/kill$suffix")
    }

    fun removeContainer(ref: String, force: Boolean = true, volumes: Boolean = false) {
        val q = "?force=${if (force) 1 else 0}&volumes=${if (volumes) 1 else 0}"
        request("DELETE", "/v1/containers/${seg(ref)}$q")
    }

    fun logs(ref: String, tail: Int = 200): String =
        request("GET", "/v1/containers/${seg(ref)}/logs?tail=$tail", timeoutMs = 30_000)

    fun exec(
        containerId: String,
        cmd: List<String>,
        tty: Boolean = true,
        openStdin: Boolean = true,
        workdir: String = "",
        env: List<String> = emptyList(),
    ): SessionInfo {
        val body = JSONObject()
            .put("cmd", JSONArray(cmd))
            .put("tty", tty)
            .put("openStdin", openStdin)
        if (workdir.isNotBlank()) body.put("workdir", workdir)
        if (env.isNotEmpty()) body.put("env", JSONArray(env))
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

    fun shutdown() {
        request("POST", "/v1/shutdown", null, timeoutMs = 5_000)
    }

    fun buildSessionWebSocketUrl(sessionId: String): String =
        "ws://${handshake.listenAddr}/v1/sessions/${seg(sessionId)}/attach?token=${seg(handshake.token)}"

    companion object {
        fun readHandshake(file: java.io.File): Handshake = parseHandshake(file.readText())
    }
}
