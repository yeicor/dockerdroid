package com.github.yeicor.dockerdroid

import org.json.JSONArray
import org.json.JSONObject

data class UpdateAsset(
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String?,
)

data class UpdateRelease(
    val tag: String,
    val version: String,
    val notes: String,
    val publishedAt: String,
    val pageUrl: String,
    val apk: UpdateAsset,
    val checksum: UpdateAsset?,
)

internal fun normalizeVersionTag(raw: String): String =
    raw.trim().removePrefix("v").removePrefix("V")

private data class ParsedVersion(
    val numbers: List<Int>,
    val prerelease: List<String>?,
)

private fun parseVersion(raw: String): ParsedVersion? {
    val trimmed = normalizeVersionTag(raw)
    if (trimmed.isEmpty()) return null
    val withoutBuild = trimmed.substringBefore('+')
    val dash = withoutBuild.indexOf('-')
    val core = if (dash >= 0) withoutBuild.substring(0, dash) else withoutBuild
    val pre = if (dash >= 0) withoutBuild.substring(dash + 1) else null
    val numbers = core.split('.').map { it.toIntOrNull() ?: return null }
    if (numbers.isEmpty()) return null
    return ParsedVersion(
        numbers = numbers,
        prerelease = pre?.takeIf { it.isNotEmpty() }?.split('.'),
    )
}

private fun comparePrerelease(a: List<String>, b: List<String>): Int {
    val count = maxOf(a.size, b.size)
    for (i in 0 until count) {
        val x = a.getOrNull(i)
        val y = b.getOrNull(i)
        if (x == null) return -1
        if (y == null) return 1
        val xn = x.toIntOrNull()
        val yn = y.toIntOrNull()
        val cmp = when {
            xn != null && yn != null -> xn.compareTo(yn)
            xn != null -> -1
            yn != null -> 1
            else -> x.compareTo(y)
        }
        if (cmp != 0) return cmp
    }
    return 0
}

/** Compares dotted semantic versions, tolerating an optional leading `v`. */
internal fun compareVersions(a: String, b: String): Int? {
    val pa = parseVersion(a) ?: return null
    val pb = parseVersion(b) ?: return null
    val count = maxOf(pa.numbers.size, pb.numbers.size)
    for (i in 0 until count) {
        val cmp = (pa.numbers.getOrNull(i) ?: 0).compareTo(pb.numbers.getOrNull(i) ?: 0)
        if (cmp != 0) return cmp
    }
    val preA = pa.prerelease
    val preB = pb.prerelease
    return when {
        preA == null && preB == null -> 0
        preA == null -> 1
        preB == null -> -1
        else -> comparePrerelease(preA, preB)
    }
}

internal fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
    val cmp = compareVersions(latestTag, currentVersion) ?: return false
    return cmp > 0
}

private fun cleanSha256(raw: String): String? {
    val value = raw.trim().removePrefix("sha256:").lowercase()
    if (value.length != 64) return null
    if (!value.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return value
}

internal fun parseUpdateRelease(json: String): UpdateRelease? {
    val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
    if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) return null
    val tag = obj.optString("tag_name").trim()
    if (tag.isEmpty()) return null
    val array = obj.optJSONArray("assets") ?: JSONArray()
    val assets = buildList {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val name = item.optString("name").trim()
            val url = item.optString("browser_download_url").trim()
            if (name.isEmpty() || url.isEmpty()) continue
            add(
                UpdateAsset(
                    name = name,
                    url = url,
                    size = item.optLong("size", 0L),
                    sha256 = cleanSha256(item.optString("digest")),
                )
            )
        }
    }
    val apk = assets.firstOrNull { it.name == "dockerdroid-$tag.apk" }
        ?: assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
        ?: return null
    val checksum = assets.firstOrNull { it.name == "SHA256SUMS-$tag.txt" }
        ?: assets.firstOrNull {
            it.name.startsWith("SHA256SUMS", ignoreCase = true) &&
                it.name.endsWith(".txt", ignoreCase = true)
        }
    return UpdateRelease(
        tag = tag,
        version = normalizeVersionTag(tag),
        notes = obj.optString("body", "").trim().take(4000),
        publishedAt = obj.optString("published_at", "").trim(),
        pageUrl = obj.optString("html_url", "").trim(),
        apk = apk,
        checksum = checksum,
    )
}

internal fun parseChecksum(text: String, fileName: String): String? {
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val parts = line.split(Regex("\\s+"))
        if (parts.size < 2) continue
        val name = parts[1].removePrefix("*").trim()
        if (name != fileName) continue
        return cleanSha256(parts[0])
    }
    return null
}
