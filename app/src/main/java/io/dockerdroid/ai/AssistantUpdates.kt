package io.dockerdroid.ai

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class AssistantUpdateInfo(
    val currentImage: String,
    val targetImage: String,
    val targetTag: String,
    val newTag: Boolean,
    val remoteDigest: String,
) {
    val buttonLabel: String
        get() = if (newTag) "Update to $targetTag" else "Update image"
}

internal const val ASSISTANT_UPDATE_TTL_MS = 6 * 60 * 60 * 1000L
internal const val ASSISTANT_UPDATE_ERROR_TTL_MS = 15 * 60 * 1000L

data class AssistantUpdateCache(
    val imageRef: String,
    val localKey: String,
    val targetImage: String,
    val targetTag: String,
    val newTag: Boolean,
    val remoteDigest: String,
    val checkedAt: Long,
)

internal fun AssistantUpdateCache.toUpdateInfo(): AssistantUpdateInfo? =
    if (targetImage.isBlank()) {
        null
    } else {
        AssistantUpdateInfo(
            currentImage = imageRef,
            targetImage = targetImage,
            targetTag = targetTag,
            newTag = newTag,
            remoteDigest = remoteDigest,
        )
    }

internal data class AssistantImageRef(
    val original: String,
    val namePart: String,
    val registry: String,
    val repository: String,
    val tag: String,
) {
    val apiHost: String
        get() = if (registry == "docker.io") "registry-1.docker.io" else registry
    val apiBase: String
        get() = "https://$apiHost"
}

private val IMAGE_TAG_RE = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$")
private val VERSION_TAG_RE = Regex("^(v?)(\\d+)\\.(\\d+)(?:\\.(\\d+))?$")
private val AUTH_PARAM_RE = Regex("([A-Za-z0-9_-]+)\\s*=\\s*\"([^\"]*)\"")
private val NEXT_REL_RE = Regex("rel\\s*=\\s*\"?([^\";,]+)", RegexOption.IGNORE_CASE)
private val DIGEST_RE = Regex("^sha256:[0-9a-fA-F]{64}$")
private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
private const val MANIFEST_ACCEPT =
    "application/vnd.oci.image.index.v1+json, " +
        "application/vnd.docker.distribution.manifest.list.v2+json, " +
        "application/vnd.oci.image.manifest.v1+json, " +
        "application/vnd.docker.distribution.manifest.v2+json"

internal fun parseAssistantImageRef(image: String): AssistantImageRef? {
    val original = image.trim()
    if (original.isEmpty() || original.any { it.isWhitespace() } || original.contains('@')) return null
    val lastSlash = original.lastIndexOf('/')
    val lastColon = original.lastIndexOf(':')
    val hasTag = lastColon > lastSlash
    val namePart = if (hasTag) original.substring(0, lastColon) else original
    val tag = if (hasTag) original.substring(lastColon + 1) else "latest"
    if (namePart.isEmpty() || !IMAGE_TAG_RE.matches(tag)) return null

    val firstSlash = namePart.indexOf('/')
    val first = if (firstSlash > 0) namePart.substring(0, firstSlash) else namePart
    val explicitRegistry = firstSlash > 0 &&
        (first.contains('.') || first.contains(':') || first.equals("localhost", ignoreCase = true))
    val rawRegistry = if (explicitRegistry) first else "docker.io"
    var repository = if (explicitRegistry) namePart.substring(firstSlash + 1) else namePart
    if (rawRegistry.equals("docker.io", ignoreCase = true) && !repository.contains('/')) {
        repository = "library/$repository"
    }
    if (repository.isEmpty() || repository.startsWith('/') || repository.endsWith('/') ||
        repository.contains("//")
    ) {
        return null
    }
    val segments = repository.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
    if (repository.any { !(it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' || it == '/') }) return null

    val registry = when (rawRegistry.lowercase()) {
        "index.docker.io", "registry-1.docker.io", "docker.io" -> "docker.io"
        else -> rawRegistry.lowercase()
    }
    if (registry.isEmpty() || registry.contains('/') || registry.contains("://")) return null
    return AssistantImageRef(original, namePart, registry, repository, tag)
}

internal data class AssistantVersion(
    val prefix: String,
    val major: Long,
    val minor: Long,
    val patch: Long,
) : Comparable<AssistantVersion> {
    override fun compareTo(other: AssistantVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
}

internal fun parseAssistantVersion(tag: String): AssistantVersion? {
    val match = VERSION_TAG_RE.matchEntire(tag) ?: return null
    val major = match.groupValues[2].toLongOrNull() ?: return null
    val minor = match.groupValues[3].toLongOrNull() ?: return null
    val patchText = match.groupValues[4]
    val patch = if (patchText.isEmpty()) 0L else patchText.toLongOrNull() ?: return null
    return AssistantVersion(match.groupValues[1], major, minor, patch)
}

internal fun newerAssistantTags(currentTag: String, tags: Collection<String>): List<String> {
    val current = parseAssistantVersion(currentTag) ?: return emptyList()
    return tags.asSequence()
        .mapNotNull { tag ->
            val version = parseAssistantVersion(tag) ?: return@mapNotNull null
            if (version.prefix != current.prefix || version <= current) return@mapNotNull null
            version to tag
        }
        .sortedWith(
            compareByDescending<Pair<AssistantVersion, String>> { it.first }
                .thenByDescending { it.second },
        )
        .map { it.second }
        .distinct()
        .toList()
}

internal fun assistantLocalDigests(repoDigests: List<String>): Set<String> =
    repoDigests.mapNotNull { value ->
        val digest = value.substringAfter('@', "").trim().lowercase()
        digest.takeIf { DIGEST_RE.matches(it) }
    }.toSet()

internal fun assistantLocalDigestKey(repoDigests: List<String>): String =
    assistantLocalDigests(repoDigests).sorted().joinToString(",")

internal fun manifestIndexSupportsArm64(body: ByteArray): Boolean? {
    val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return null
    val manifests = json.optJSONArray("manifests") ?: return null
    for (i in 0 until manifests.length()) {
        val platform = manifests.optJSONObject(i)?.optJSONObject("platform") ?: continue
        if (platform.optString("os") == "linux" && platform.optString("architecture") == "arm64") {
            return true
        }
    }
    return false
}

fun checkAssistantUpdate(image: String, localDigests: Set<String>): AssistantUpdateInfo? {
    val ref = parseAssistantImageRef(image) ?: return null
    val client = RegistryHttp(ref)
    val repoPath = repoSegments(ref.repository)

    if (parseAssistantVersion(ref.tag) != null) {
        val tags = fetchTags(client, ref, repoPath)
        val candidates = newerAssistantTags(ref.tag, tags)
        var fetchError: IOException? = null
        for (candidate in candidates.take(5)) {
            val manifest = try {
                fetchManifest(client, ref, repoPath, candidate)
            } catch (e: IOException) {
                fetchError = e
                continue
            }
            if (!manifest.arm64) continue
            return AssistantUpdateInfo(
                currentImage = ref.original,
                targetImage = "${ref.namePart}:$candidate",
                targetTag = candidate,
                newTag = true,
                remoteDigest = manifest.digest,
            )
        }
        if (fetchError != null) throw fetchError
    }

    if (localDigests.isNotEmpty()) {
        val manifest = fetchManifest(client, ref, repoPath, ref.tag)
        if (manifest.arm64 && localDigests.none { it.equals(manifest.digest, ignoreCase = true) }) {
            return AssistantUpdateInfo(
                currentImage = ref.original,
                targetImage = ref.original,
                targetTag = ref.tag,
                newTag = false,
                remoteDigest = manifest.digest,
            )
        }
    }
    return null
}

private data class RegistryManifest(val digest: String, val arm64: Boolean)

private fun fetchManifest(
    client: RegistryHttp,
    ref: AssistantImageRef,
    repoPath: String,
    reference: String,
): RegistryManifest {
    val resp = client.get(
        "${ref.apiBase}/v2/$repoPath/manifests/${encodePart(reference)}",
        MANIFEST_ACCEPT,
    )
    val digest = resp.digest?.takeIf { DIGEST_RE.matches(it) }
        ?: "sha256:${sha256Hex(resp.body)}"
    return RegistryManifest(digest, manifestSupportsArm64(resp.body, client, ref, repoPath))
}

private fun manifestSupportsArm64(
    body: ByteArray,
    client: RegistryHttp,
    ref: AssistantImageRef,
    repoPath: String,
): Boolean {
    manifestIndexSupportsArm64(body)?.let { return it }
    val json = try {
        JSONObject(String(body, Charsets.UTF_8))
    } catch (_: Exception) {
        throw IOException("invalid registry manifest")
    }
    val configDigest = json.optJSONObject("config")?.optString("digest").orEmpty()
    if (!DIGEST_RE.matches(configDigest)) throw IOException("registry manifest missing config")
    val cfgResp = client.get("${ref.apiBase}/v2/$repoPath/blobs/$configDigest", "*/*")
    val cfg = try {
        JSONObject(String(cfgResp.body, Charsets.UTF_8))
    } catch (_: Exception) {
        throw IOException("invalid registry image config")
    }
    return cfg.optString("os") == "linux" && cfg.optString("architecture") == "arm64"
}

private fun fetchTags(client: RegistryHttp, ref: AssistantImageRef, repoPath: String): List<String> {
    val tags = LinkedHashSet<String>()
    var url: String? = "${ref.apiBase}/v2/$repoPath/tags/list?n=1000"
    var pages = 0
    while (url != null && pages < 10) {
        val resp = client.get(url, "application/json")
        val json = JSONObject(String(resp.body, Charsets.UTF_8))
        val arr = json.optJSONArray("tags")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val tag = arr.optString(i)
                if (tag.isNotBlank()) tags.add(tag)
            }
        }
        url = nextPageLink(resp.link, resp.url)
        pages++
    }
    return tags.toList()
}

private fun nextPageLink(link: String?, currentUrl: String): String? {
    if (link.isNullOrBlank()) return null
    for (part in link.split(',')) {
        val value = part.trim()
        val rel = NEXT_REL_RE.find(value)?.groupValues?.get(1)?.split(' ')?.map { it.trim().lowercase() }
            ?: continue
        if ("next" !in rel) continue
        val start = value.indexOf('<')
        val end = value.indexOf('>')
        if (start >= 0 && end > start) {
            return URL(URL(currentUrl), value.substring(start + 1, end).trim()).toString()
        }
    }
    return null
}

private data class RegistryResponse(
    val code: Int,
    val body: ByteArray,
    val digest: String?,
    val link: String?,
    val wwwAuthenticate: String?,
    val url: String,
)

private class RegistryHttp(private val ref: AssistantImageRef) {
    private var bearerToken: String? = null
    private var attemptedAuth = false

    fun get(urlOrPath: String, accept: String): RegistryResponse {
        val url = if (urlOrPath.startsWith("https://")) urlOrPath else ref.apiBase + urlOrPath
        val first = execute(url, accept, bearerToken)
        if (first.code == 401 && !attemptedAuth) {
            val challenge = first.wwwAuthenticate.orEmpty()
            if (challenge.startsWith("Bearer ", ignoreCase = true)) {
                attemptedAuth = true
                bearerToken = fetchToken(challenge)
                val retry = execute(url, accept, bearerToken)
                if (retry.code in 200..299) return retry
                throw IOException("registry HTTP ${retry.code}")
            }
        }
        if (first.code !in 200..299) throw IOException("registry HTTP ${first.code}")
        return first
    }

    private fun fetchToken(challenge: String): String {
        val params = AUTH_PARAM_RE.findAll(challenge).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
        val realm = params["realm"] ?: throw IOException("registry auth challenge missing realm")
        validateHttps(realm)
        val service = params["service"].orEmpty()
        val scope = params["scope"]?.takeIf { it.isNotBlank() } ?: "repository:${ref.repository}:pull"
        val url = buildString {
            append(realm)
            append(if (realm.contains('?')) '&' else '?')
            if (service.isNotEmpty()) {
                append("service=").append(URLEncoder.encode(service, Charsets.UTF_8.name())).append('&')
            }
            append("scope=").append(URLEncoder.encode(scope, Charsets.UTF_8.name()))
        }
        val resp = execute(url, "application/json", null)
        if (resp.code !in 200..299) throw IOException("registry token HTTP ${resp.code}")
        val json = JSONObject(String(resp.body, Charsets.UTF_8))
        val token = json.optString("token").ifBlank { json.optString("access_token") }.trim()
        if (token.isEmpty()) throw IOException("registry token missing")
        return token
    }

    private fun execute(initialUrl: String, accept: String, bearer: String?): RegistryResponse {
        var current = validateHttps(initialUrl)
        var auth = bearer
        for (attempt in 0..4) {
            val conn = URL(current).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 8_000
                conn.readTimeout = 15_000
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("Accept", accept)
                conn.setRequestProperty("User-Agent", "DockerDroid")
                if (!auth.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $auth")
                val code = conn.responseCode
                if (code in 300..399 && code != 304) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isEmpty()) throw IOException("registry redirect missing location")
                    val next = validateHttps(URL(URL(current), location).toString())
                    if (URL(next).host != URL(current).host) auth = null
                    current = next
                    continue
                }
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.use { readLimited(it) } ?: ByteArray(0)
                return RegistryResponse(
                    code = code,
                    body = body,
                    digest = conn.getHeaderField("Docker-Content-Digest")?.trim()?.trim('"'),
                    link = conn.getHeaderField("Link"),
                    wwwAuthenticate = conn.getHeaderField("WWW-Authenticate"),
                    url = current,
                )
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("too many registry redirects")
    }
}

private fun validateHttps(raw: String): String {
    val parsed = URL(raw)
    if (!parsed.protocol.equals("https", ignoreCase = true)) throw IOException("registry must use https")
    if (parsed.host.isNullOrBlank()) throw IOException("registry host missing")
    if (parsed.userInfo != null) throw IOException("registry URL must not contain credentials")
    return parsed.toString()
}

private fun encodePart(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

private fun repoSegments(repository: String): String = repository.split('/').joinToString("/") { encodePart(it) }

private fun readLimited(stream: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        total += read
        if (total > MAX_RESPONSE_BYTES) throw IOException("registry response too large")
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}
