package io.dockerdroid.ai

import android.content.Context
import android.system.Os
import java.io.File
import java.io.IOException

data class RuntimePaths(
    val dataDir: File,
    val runtimeDir: File,
    val tmpDir: File,
    val socket: File,
    val engineBinary: File,
    val filesDir: File,
)

/**
 * Extracts the bundled native ARM64 engine and Termux PRoot runtime into the
 * app-private files directory, where Android allows execution because the app
 * targets API 28 (untrusted_app_27 domain, W^X exemption).
 */
object RuntimeInstaller {
    private const val MODE_DIR = 493      // 0755
    private const val MODE_EXEC = 493     // 0755
    private const val MODE_FILE = 420     // 0644

    @Synchronized
    fun ensure(ctx: Context): RuntimePaths {
        val filesDir = ctx.filesDir
        val binDir = File(filesDir, "bin")
        val runtimeDir = File(filesDir, "runtime")
        val libDir = File(runtimeDir, "lib")
        val dataDir = File(filesDir, "engine-data")
        val tmpDir = File(filesDir, "proot-tmp")
        val socket = File(filesDir, "docker.sock")
        val engineBinary = File(binDir, "dockerdroid-engine")

        for (dir in listOf(binDir, runtimeDir, libDir, dataDir, tmpDir)) {
            if (!dir.exists()) dir.mkdirs()
            chmod(dir, MODE_DIR)
        }

        val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val stamp = "${pkgInfo.lastUpdateTime}:${pkgInfo.versionCode}"
        val stampFile = File(runtimeDir, ".asset-stamp")
        val required = listOf(
            engineBinary,
            File(runtimeDir, "proot"),
            File(runtimeDir, "loader"),
            File(runtimeDir, "loader32"),
            File(libDir, "libtalloc.so.2"),
            File(libDir, "libandroid-shmem.so"),
        )
        val upToDate = stampFile.exists() &&
            runCatching { stampFile.readText().trim() == stamp }.getOrDefault(false) &&
            required.all { it.exists() && it.length() > 0 }
        if (upToDate) return RuntimePaths(dataDir, runtimeDir, tmpDir, socket, engineBinary, filesDir)

        copyAsset(ctx, "engine/dockerdroid-engine", engineBinary, executable = true)
        copyAsset(ctx, "runtime/bin/proot", File(runtimeDir, "proot"), executable = true)
        copyAsset(ctx, "runtime/libexec/proot/loader", File(runtimeDir, "loader"), executable = true)
        copyAsset(ctx, "runtime/libexec/proot/loader32", File(runtimeDir, "loader32"), executable = true)

        val libAssets = ctx.assets.list("runtime/lib") ?: emptyArray()
        if (libAssets.isEmpty()) throw IOException("bundled runtime/lib assets are missing")
        for (name in libAssets) {
            copyAsset(ctx, "runtime/lib/$name", File(libDir, name), executable = true)
        }

        copyOptional(ctx, "runtime/checksums.sha256", File(runtimeDir, "checksums.sha256"))
        copyOptional(ctx, "runtime/THIRD_PARTY_NOTICES.md", File(runtimeDir, "THIRD_PARTY_NOTICES.md"))
        val licenseAssets = ctx.assets.list("runtime/licenses") ?: emptyArray()
        val licenseDir = File(runtimeDir, "licenses")
        if (!licenseDir.exists()) licenseDir.mkdirs()
        for (name in licenseAssets) {
            copyOptional(ctx, "runtime/licenses/$name", File(licenseDir, name))
        }

        for (f in required) {
            if (!f.exists() || f.length() == 0L) throw IOException("failed to extract ${f.absolutePath}")
        }
        stampFile.writeText(stamp)
        chmod(stampFile, MODE_FILE)
        return RuntimePaths(dataDir, runtimeDir, tmpDir, socket, engineBinary, filesDir)
    }

    private fun copyOptional(ctx: Context, asset: String, dest: File) {
        try {
            copyAsset(ctx, asset, dest, executable = false)
        } catch (_: IOException) {
            // Optional documentation/license files may be absent in custom builds.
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
