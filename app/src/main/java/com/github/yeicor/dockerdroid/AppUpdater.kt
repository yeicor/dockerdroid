package com.github.yeicor.dockerdroid

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

enum class UpdatePhase { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, ERROR }

data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val currentVersion: String = "",
    val release: UpdateRelease? = null,
    val downloadedFile: File? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val lastCheckedAt: Long = 0L,
    val message: String? = null,
    val error: String? = null,
)

/**
 * Self-contained GitHub Release updater: checks the latest release, downloads
 * the arm64 APK into app-private cache, verifies its SHA-256 digest and APK
 * signature, then hands it to Android's package installer via FileProvider.
 */
object AppUpdater {
    const val RELEASES_API = "https://api.github.com/repos/yeicor/dockerdroid/releases/latest"
    private const val UPDATE_DIR = "updates"
    private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_RELEASE_JSON_CHARS = 256 * 1024
    private const val MAX_CHECKSUM_CHARS = 64 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    fun currentVersion(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()

    fun checkIfDue(context: Context) {
        val app = context.applicationContext
        if (!AppPrefs.autoUpdateCheck(app)) return
        if (checkJob?.isActive == true || downloadJob?.isActive == true) return
        val now = System.currentTimeMillis()
        val last = AppPrefs.lastUpdateCheck(app)
        if (last > 0 && now - last < CHECK_INTERVAL_MS) return
        checkNow(app)
    }

    fun checkNow(context: Context) {
        val app = context.applicationContext
        if (checkJob?.isActive == true || downloadJob?.isActive == true) return
        val current = currentVersion(app)
        val previous = _state.value
        checkJob = scope.launch {
            _state.value = UpdateState(
                phase = UpdatePhase.CHECKING,
                currentVersion = current,
                release = previous.release,
                downloadedFile = previous.downloadedFile,
                downloadedBytes = previous.downloadedBytes,
                totalBytes = previous.totalBytes,
                lastCheckedAt = previous.lastCheckedAt,
            )
            try {
                val release = fetchLatestRelease(app)
                val now = System.currentTimeMillis()
                AppPrefs.setLastUpdateCheck(app, now)
                if (isNewerVersion(release.tag, current)) {
                    val existing = File(updateDir(app), release.apk.name).takeIf { file ->
                        file.isFile && file.length() > 0 &&
                            (release.apk.size <= 0 || file.length() == release.apk.size)
                    }
                    cleanupOtherDownloads(app, keepName = release.apk.name)
                    _state.value = UpdateState(
                        phase = if (existing != null) UpdatePhase.READY else UpdatePhase.AVAILABLE,
                        currentVersion = current,
                        release = release,
                        downloadedFile = existing,
                        downloadedBytes = existing?.length() ?: 0L,
                        totalBytes = if (release.apk.size > 0) release.apk.size else existing?.length() ?: 0L,
                        lastCheckedAt = now,
                    )
                } else {
                    cleanupUpdateFiles(app)
                    _state.value = UpdateState(
                        phase = UpdatePhase.UP_TO_DATE,
                        currentVersion = current,
                        release = release,
                        lastCheckedAt = now,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val now = System.currentTimeMillis()
                AppPrefs.setLastUpdateCheck(app, now)
                _state.value = UpdateState(
                    phase = UpdatePhase.ERROR,
                    currentVersion = current,
                    release = previous.release,
                    downloadedFile = previous.downloadedFile,
                    downloadedBytes = previous.downloadedBytes,
                    totalBytes = previous.totalBytes,
                    lastCheckedAt = now,
                    error = friendlyError(e),
                )
            }
        }
    }

    /** Downloads the latest release APK and opens the installer once verified. */
    fun downloadAndInstall(context: Context) {
        val app = context.applicationContext
        val snapshot = _state.value
        val release = snapshot.release ?: return
        if (snapshot.phase == UpdatePhase.READY && snapshot.downloadedFile?.isFile == true) {
            install(app)
            return
        }
        if (snapshot.phase != UpdatePhase.AVAILABLE || downloadJob?.isActive == true) return
        val target = File(updateDir(app), release.apk.name)
        val part = File(updateDir(app), "${release.apk.name}.part")
        downloadJob = scope.launch {
            part.delete()
            cleanupOtherDownloads(app, keepName = release.apk.name)
            _state.value = _state.value.copy(
                phase = UpdatePhase.DOWNLOADING,
                downloadedFile = null,
                downloadedBytes = 0L,
                totalBytes = release.apk.size,
                message = null,
                error = null,
            )
            try {
                val expectedSha = release.apk.sha256
                    ?: release.checksum?.let { fetchChecksum(app, it, release.apk.name) }
                    ?: throw IOException("Release does not publish a SHA-256 checksum")
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastProgress = 0L
                val conn = openGet(app, release.apk.url)
                try {
                    conn.inputStream.use { input ->
                        FileOutputStream(part).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastProgress >= 150) {
                                    lastProgress = now
                                    _state.value = _state.value.copy(downloadedBytes = downloaded)
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IOException("Downloaded APK checksum does not match the release checksum")
                }
                if (release.apk.size > 0 && downloaded != release.apk.size) {
                    throw IOException("Downloaded APK size does not match the release asset")
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                _state.value = _state.value.copy(
                    phase = UpdatePhase.READY,
                    downloadedFile = target,
                    downloadedBytes = downloaded,
                    totalBytes = if (release.apk.size > 0) release.apk.size else downloaded,
                    error = null,
                )
                install(app)
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: Exception) {
                part.delete()
                _state.value = _state.value.copy(
                    phase = UpdatePhase.AVAILABLE,
                    downloadedFile = null,
                    downloadedBytes = 0L,
                    error = friendlyError(e),
                )
            }
        }
    }

    fun install(context: Context) {
        val app = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { install(app) }
            return
        }
        val snapshot = _state.value
        val file = snapshot.downloadedFile
        if (snapshot.phase != UpdatePhase.READY || file == null || !file.isFile) {
            _state.value = snapshot.copy(
                phase = if (snapshot.release != null) UpdatePhase.AVAILABLE else snapshot.phase,
                error = "Update download is not ready",
            )
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !app.packageManager.canRequestPackageInstalls()
        ) {
            AppPrefs.setPendingUpdateApk(app, file.absolutePath)
            val packageUri = Uri.parse("package:${app.packageName}")
            try {
                app.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {
                try {
                    app.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Throwable) {
                    AppPrefs.setPendingUpdateApk(app, "")
                    _state.value = snapshot.copy(
                        error = "Allow installs from this app in system settings, then try again",
                    )
                    return
                }
            }
            _state.value = snapshot.copy(
                message = "Allow DockerDroid to install unknown apps, then return to continue.",
                error = null,
            )
            return
        }
        val problem = verifyUpdateApk(app, file, snapshot.release)
        if (problem != null) {
            _state.value = snapshot.copy(error = problem, message = null)
            return
        }
        val uri = try {
            FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
        } catch (e: Exception) {
            _state.value = snapshot.copy(error = "Could not share update APK: ${e.message ?: e}")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("update", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            app.startActivity(intent)
            _state.value = snapshot.copy(
                message = "Confirm installation in the system package installer.",
                error = null,
            )
        } catch (e: Exception) {
            _state.value = snapshot.copy(error = "Could not open package installer: ${e.message ?: e}")
        }
    }

    /** Resumes installation after the user grants the unknown-sources permission. */
    fun resumePendingInstall(context: Context) {
        val app = context.applicationContext
        val pending = AppPrefs.pendingUpdateApk(app)
        if (pending.isBlank()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !app.packageManager.canRequestPackageInstalls()
        ) return
        AppPrefs.setPendingUpdateApk(app, "")
        val file = File(pending)
        if (!file.isFile) return
        val snapshot = _state.value
        if (snapshot.downloadedFile?.absolutePath != file.absolutePath) {
            _state.value = UpdateState(
                phase = UpdatePhase.READY,
                currentVersion = currentVersion(app),
                release = snapshot.release,
                downloadedFile = file,
                downloadedBytes = file.length(),
                totalBytes = file.length(),
                lastCheckedAt = AppPrefs.lastUpdateCheck(app),
            )
        }
        install(app)
    }

    /** Removes stale downloaded APKs after the installed app has caught up. */
    fun cleanupInstalledDownloads(context: Context) {
        val app = context.applicationContext
        val current = currentVersion(app)
        val dir = File(app.cacheDir, UPDATE_DIR)
        if (!dir.isDirectory) return
        val pending = AppPrefs.pendingUpdateApk(app)
        dir.listFiles()?.forEach { file ->
            val name = file.name
            if (name.endsWith(".part")) {
                file.delete()
                return@forEach
            }
            if (pending.isNotBlank() && file.absolutePath == pending) return@forEach
            if (name.startsWith("dockerdroid-") && name.endsWith(".apk")) {
                val tag = name.removePrefix("dockerdroid-").removeSuffix(".apk")
                if (!isNewerVersion(tag, current)) file.delete()
            }
        }
    }

    private fun updateDir(app: Context): File = File(app.cacheDir, UPDATE_DIR).apply { mkdirs() }

    private fun cleanupOtherDownloads(app: Context, keepName: String) {
        val dir = File(app.cacheDir, UPDATE_DIR)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.name != keepName && !file.name.startsWith("$keepName.")) file.delete()
        }
    }

    private fun cleanupUpdateFiles(app: Context) {
        val dir = File(app.cacheDir, UPDATE_DIR)
        if (!dir.isDirectory) return
        val pending = AppPrefs.pendingUpdateApk(app)
        dir.listFiles()?.forEach { file ->
            if (pending.isBlank() || file.absolutePath != pending) file.delete()
        }
    }

    private fun fetchLatestRelease(app: Context): UpdateRelease {
        val conn = openGet(app, RELEASES_API, "application/vnd.github+json")
        val body = try {
            conn.inputStream.bufferedReader().use { readLimited(it, MAX_RELEASE_JSON_CHARS) }
        } finally {
            conn.disconnect()
        }
        return parseUpdateRelease(body)
            ?: throw IOException("No compatible APK asset in the latest GitHub release")
    }

    private fun fetchChecksum(app: Context, asset: UpdateAsset, apkName: String): String {
        val conn = openGet(app, asset.url)
        val text = try {
            conn.inputStream.bufferedReader().use { readLimited(it, MAX_CHECKSUM_CHARS) }
        } finally {
            conn.disconnect()
        }
        return parseChecksum(text, apkName)
            ?: throw IOException("Release checksum file does not list $apkName")
    }

    private fun openGet(app: Context, url: String, accept: String? = null): HttpURLConnection {
        var current = URL(url)
        repeat(6) {
            val conn = current.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "DockerDroid/${currentVersion(app).ifBlank { "unknown" }}")
            if (!accept.isNullOrBlank()) conn.setRequestProperty("Accept", accept)
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("HTTP $code without redirect location")
                current = URL(current, location)
                return@repeat
            }
            if (code !in 200..299) {
                val detail = runCatching {
                    conn.errorStream?.bufferedReader()?.use { readLimited(it, 2048) }
                }.getOrNull()
                conn.disconnect()
                val message = detail?.let {
                    runCatching { JSONObject(it).optString("message").trim() }.getOrNull()
                }?.takeIf { it.isNotEmpty() }
                throw IOException(describeHttpError(code, current.host, message))
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    private fun readLimited(reader: Reader, maxChars: Int): String {
        val out = StringBuilder()
        val buffer = CharArray(4096)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            if (out.length + read > maxChars) throw IOException("Response is too large")
            out.append(buffer, 0, read)
        }
        return out.toString()
    }

    internal fun describeHttpError(code: Int, host: String, detailMessage: String?): String {
        if (code == 404 && host == "api.github.com") {
            return "GitHub returned HTTP 404 Not Found. The DockerDroid repository must be public and have a published release for in-app updates."
        }
        return detailMessage?.takeIf { it.isNotBlank() } ?: "HTTP $code from $host"
    }

    private fun friendlyError(e: Exception): String {
        val message = e.message?.trim().orEmpty()
        return when {
            message.isNotEmpty() -> message
            else -> e.javaClass.simpleName.ifBlank { "Request failed" }
        }
    }

    private fun verifyUpdateApk(
        context: Context,
        apk: File,
        release: UpdateRelease?,
    ): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: return "Downloaded file is not a valid APK"
        if (archive.packageName != context.packageName) {
            return "Downloaded APK has an unexpected package name"
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archive.versionCode.toLong()
        }
        val current = try {
            pm.getPackageInfo(context.packageName, flags)
        } catch (_: Exception) {
            return "Could not read the installed app signature"
        }
        val currentCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            current.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            current.versionCode.toLong()
        }
        if (archiveCode <= currentCode) {
            return "Release APK versionCode ($archiveCode) is not newer than installed ($currentCode)"
        }
        if (release != null && !archive.versionName.isNullOrBlank() &&
            archive.versionName != release.version
        ) {
            return "Downloaded APK version (${archive.versionName}) does not match ${release.version}"
        }
        val currentSigners = signerDigests(current)
        val archiveSigners = signerDigests(archive)
        if (currentSigners.isEmpty() || archiveSigners != currentSigners) {
            return "Update APK is signed with a different key. Uninstall this old install once to switch to release-key updates."
        }
        return null
    }

    private fun signerDigests(info: PackageInfo): Set<String> {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners ?: @Suppress("DEPRECATION") info.signatures
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
