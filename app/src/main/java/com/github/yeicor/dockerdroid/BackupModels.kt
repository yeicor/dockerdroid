package com.github.yeicor.dockerdroid

import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

internal const val BACKUP_FORMAT = "dockerdroid-backup"
internal const val BACKUP_SCHEMA = 1
internal const val BACKUP_MANIFEST_ENTRY = "manifest.json"
internal const val BACKUP_SETTINGS_ENTRY = "settings.json"
internal const val BACKUP_WORKSPACE_ENTRY = "workspace.tar"
internal const val BACKUP_ENGINE_ENTRY = "engine.tar"

data class BackupManifest(
    val format: String = BACKUP_FORMAT,
    val schema: Int = BACKUP_SCHEMA,
    val createdAt: Long,
    val appVersion: String,
    val versionCode: Long,
    val engineIncluded: Boolean,
    val workspaceIncluded: Boolean,
    val workspaceRoot: String,
)

internal fun BackupManifest.toJson(): String {
    val root = JSONObject()
    root.put("format", format)
    root.put("schema", schema)
    root.put("createdAt", createdAt)
    root.put("appVersion", appVersion)
    root.put("versionCode", versionCode)
    root.put("engineIncluded", engineIncluded)
    root.put("workspaceIncluded", workspaceIncluded)
    root.put("workspaceRoot", workspaceRoot)
    return root.toString(2)
}

internal fun parseBackupManifest(json: String): BackupManifest {
    val root = try {
        JSONObject(json)
    } catch (e: Exception) {
        throw IOException("Backup manifest is not valid JSON", e)
    }
    val format = root.optString("format", "").trim()
    if (format != BACKUP_FORMAT) {
        throw IOException("Not a DockerDroid backup")
    }
    val schema = root.optInt("schema", 0)
    if (schema != BACKUP_SCHEMA) {
        throw IOException(
            if (schema > BACKUP_SCHEMA) {
                "This backup uses a newer format (schema $schema) and cannot be restored by this app version."
            } else {
                "Unsupported backup schema: $schema"
            }
        )
    }
    val createdAt = root.optLong("createdAt", 0L)
    if (createdAt <= 0L) throw IOException("Backup manifest is missing its creation time")
    val appVersion = root.optString("appVersion", "").trim()
    if (appVersion.length > 128) throw IOException("Backup manifest version is invalid")
    val versionCode = root.optLong("versionCode", 0L)
    if (versionCode < 0L) throw IOException("Backup manifest version code is invalid")
    val engineIncluded = root.optBoolean("engineIncluded", false)
    val workspaceIncluded = root.optBoolean("workspaceIncluded", false)
    val workspaceRoot = root.optString("workspaceRoot", "").trim()
    if (workspaceRoot.contains('\u0000') || workspaceRoot.length > 4096) {
        throw IOException("Backup manifest workspace path is invalid")
    }
    if (workspaceIncluded && workspaceRoot.isEmpty()) {
        throw IOException("Backup manifest is missing its workspace path")
    }
    return BackupManifest(
        format = format,
        schema = schema,
        createdAt = createdAt,
        appVersion = appVersion,
        versionCode = versionCode,
        engineIncluded = engineIncluded,
        workspaceIncluded = workspaceIncluded,
        workspaceRoot = workspaceRoot,
    )
}

internal fun backupFileName(nowMillis: Long = System.currentTimeMillis()): String {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMillis))
    return "dockerdroid-backup-$stamp.zip"
}
