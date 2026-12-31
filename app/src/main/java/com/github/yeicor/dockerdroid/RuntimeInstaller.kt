package com.github.yeicor.dockerdroid

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.io.IOException

data class RuntimePaths(
    val filesDir: File,
    val dataDir: File,
    val runtimeDir: File,
    val assetsDir: File,
    val engineDir: File,
    val rootdBinary: File,
    /** True only for debug builds carrying the emulator UI-smoke fixture. */
    val uiFixture: Boolean = false,
)

/**
 * Extracts the bundled rootd helper and gzip-compressed real Docker binaries
 * (source-patched Moby dockerd, containerd, shim, runc, Docker CLI, Compose,
 * Buildx, docker-proxy and docker-init) into the app-private files directory. rootd is
 * launched through root su (Magisk, KernelSU or APatch) and stages the Docker
 * binaries, images, containers and volumes inside
 * filesDir/docker-engine, so uninstall or clear-storage removes everything.
 *
 * The app targets API 28 (untrusted_app_27 SELinux domain / W^X exemption)
 * so the extracted helper can be executed from the app files directory.
 */
object RuntimeInstaller {
    private const val MODE_DIR = 448      // 0700
    private const val MODE_EXEC = 448     // 0700
    private const val MODE_FILE = 384     // 0600

    private val DOCKER_GZ_ASSETS = listOf(
        "dockerd",
        "containerd",
        "containerd-shim-runc-v2",
        "runc",
        "docker",
        "docker-compose",
        "docker-buildx",
        "docker-proxy",
        "docker-init",
    )

    @Synchronized
    fun ensure(ctx: Context): RuntimePaths {
        val filesDir = ctx.filesDir
        val binDir = File(filesDir, "bin")
        val dataDir = File(filesDir, "engine-data")
        val runtimeDir = File(filesDir, "docker-runtime")
        val assetsDir = File(runtimeDir, "assets")
        val engineDir = File(filesDir, "docker-engine")
        val rootdBinary = File(binDir, "rootd")

        for (dir in listOf(binDir, dataDir, runtimeDir, assetsDir)) {
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("Could not create ${dir.absolutePath}")
            }
            chmod(dir, MODE_DIR)
        }

        val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }
        val uiFixture = hasAsset(ctx, "docker/ui-fixture")
        val stamp = "${pkgInfo.lastUpdateTime}:$versionCode:${if (uiFixture) "fixture" else "real"}"
        val stampFile = File(runtimeDir, ".asset-stamp")
        val required = mutableListOf(rootdBinary)
        DOCKER_GZ_ASSETS.mapTo(required) { File(assetsDir, "$it.gz") }
        val upToDate = stampFile.exists() &&
            runCatching { stampFile.readText().trim() == stamp }.getOrDefault(false) &&
            required.all { it.exists() && it.length() > 0 }
        if (upToDate) {
            return RuntimePaths(filesDir, dataDir, runtimeDir, assetsDir, engineDir, rootdBinary, uiFixture)
        }

        // Remove leftovers from the superseded userspace engine build.
        File(filesDir, "runtime").deleteRecursively()
        File(binDir, "dockerdroid-engine").delete()
        File(filesDir, "docker.sock").delete()

        copyAsset(ctx, "docker/rootd", rootdBinary, executable = true)
        for (name in DOCKER_GZ_ASSETS) {
            // APK assets use a .bin suffix because the Android asset merger
            // decompresses and renames files ending in .gz.
            copyAsset(ctx, "docker/assets/$name.bin", File(assetsDir, "$name.gz"), executable = false)
        }
        copyOptional(ctx, "docker/checksums.sha256", File(runtimeDir, "checksums.sha256"))
        copyOptional(ctx, "docker/THIRD_PARTY_NOTICES.md", File(runtimeDir, "THIRD_PARTY_NOTICES.md"))

        for (f in required) {
            if (!f.exists() || f.length() == 0L) {
                throw IOException("failed to extract ${f.absolutePath}")
            }
        }
        stampFile.writeText(stamp)
        chmod(stampFile, MODE_FILE)
        return RuntimePaths(filesDir, dataDir, runtimeDir, assetsDir, engineDir, rootdBinary, uiFixture)
    }

    private fun hasAsset(ctx: Context, asset: String): Boolean = try {
        ctx.assets.open(asset).use { }
        true
    } catch (_: IOException) {
        false
    }

    private fun copyOptional(ctx: Context, asset: String, dest: File) {
        try {
            copyAsset(ctx, asset, dest, executable = false)
        } catch (_: IOException) {
            // Optional documentation/checksum files may be absent in custom builds.
        }
    }

    private fun copyAsset(ctx: Context, asset: String, dest: File, executable: Boolean) {
        dest.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        ctx.assets.open(asset).use { input ->
            tmp.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        chmod(dest, if (executable) MODE_EXEC else MODE_FILE)
    }

    private fun chmod(file: File, mode: Int) {
        try {
            Os.chmod(file.absolutePath, mode)
        } catch (_: Throwable) {
            file.setReadable(true, false)
            if (mode and 0b001_000_000 != 0) file.setExecutable(true, false)
        }
    }
}
