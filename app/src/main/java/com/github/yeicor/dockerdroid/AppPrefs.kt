package com.github.yeicor.dockerdroid

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

object AppPrefs {
    private val _developerModeRevision = MutableStateFlow(0)
    val developerModeRevision: StateFlow<Int> = _developerModeRevision

    // renovate: datasource=docker depName=ghcr.io/anomalyco/opencode
    const val DEFAULT_OPENCODE_IMAGE = "ghcr.io/anomalyco/opencode:2.7.0"
    const val LEGACY_OPENCODE_IMAGE = "ghcr.io/anomalyco/opencode:2.6.7"
    const val LEGACY_OPENCODE_LATEST_IMAGE = "ghcr.io/anomalyco/opencode:latest"
    const val DEFAULT_OPENCODE_NAME = "opencode"

    // renovate: datasource=docker depName=node
    const val DEFAULT_CLAUDE_IMAGE = "node:latest"
    const val LEGACY_CLAUDE_IMAGE = "node:22-bookworm-slim"

    private const val PREFS = "dockerdroid_settings"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoStart(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_start", true)
    fun setAutoStart(ctx: Context, value: Boolean) = prefs(ctx).edit().putBoolean("auto_start", value).apply()

    fun developerMode(ctx: Context): Boolean = prefs(ctx).getBoolean("developer_mode", false)
    fun setDeveloperMode(ctx: Context, value: Boolean) {
        prefs(ctx).edit().putBoolean("developer_mode", value).apply()
        _developerModeRevision.value += 1
    }

    /** Resolves the pref intent: an explicit extra wins, otherwise toggle. */
    fun resolveDeveloperModeIntent(hasValue: Boolean, value: Boolean, current: Boolean): Boolean =
        if (hasValue) value else !current

    fun autoUpdateCheck(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_update_check", true)
    fun setAutoUpdateCheck(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean("auto_update_check", value).apply()

    fun lastUpdateCheck(ctx: Context): Long = prefs(ctx).getLong("last_update_check", 0L)
    fun setLastUpdateCheck(ctx: Context, value: Long) =
        prefs(ctx).edit().putLong("last_update_check", value).apply()

    fun pendingUpdateApk(ctx: Context): String =
        prefs(ctx).getString("pending_update_apk", "") ?: ""
    fun setPendingUpdateApk(ctx: Context, path: String) =
        prefs(ctx).edit().putString("pending_update_apk", path).apply()

    fun backupIncludeWorkspace(ctx: Context): Boolean =
        prefs(ctx).getBoolean("backup_include_workspace", true)
    fun setBackupIncludeWorkspace(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean("backup_include_workspace", value).apply()

    fun lastBackupAt(ctx: Context): Long = prefs(ctx).getLong("last_backup_at", 0L)
    fun setLastBackupAt(ctx: Context, value: Long) =
        prefs(ctx).edit().putLong("last_backup_at", value).apply()

    fun lastBackupName(ctx: Context): String = prefs(ctx).getString("last_backup_name", "") ?: ""
    fun setLastBackupName(ctx: Context, value: String) =
        prefs(ctx).edit().putString("last_backup_name", value).apply()

    fun lastRestoreAt(ctx: Context): Long = prefs(ctx).getLong("last_restore_at", 0L)
    fun setLastRestoreAt(ctx: Context, value: Long) =
        prefs(ctx).edit().putLong("last_restore_at", value).apply()

    const val SETTINGS_BACKUP_SCHEMA = 1
    private val transientSettings = setOf(
        "pending_update_apk",
        "last_update_check",
        "last_backup_at",
        "last_backup_name",
        "last_restore_at",
    )

    /** Serializes all app preferences with explicit types for portable backups. */
    fun exportSettingsJson(ctx: Context): String {
        val entries = JSONObject()
        for ((key, raw) in prefs(ctx).all.toSortedMap()) {
            if (key in transientSettings) continue
            val item = JSONObject()
            when (raw) {
                is Boolean -> {
                    item.put("type", "boolean")
                    item.put("value", raw)
                }
                is Int -> {
                    item.put("type", "int")
                    item.put("value", raw)
                }
                is Long -> {
                    item.put("type", "long")
                    item.put("value", raw)
                }
                is Float -> {
                    item.put("type", "float")
                    item.put("value", raw.toDouble())
                }
                is String -> {
                    item.put("type", "string")
                    item.put("value", raw)
                }
                is Set<*> -> {
                    item.put("type", "string_set")
                    item.put("value", JSONArray(raw.filterIsInstance<String>().sorted()))
                }
                else -> continue
            }
            entries.put(key, item)
        }
        val root = JSONObject()
        root.put("schema", SETTINGS_BACKUP_SCHEMA)
        root.put("entries", entries)
        return root.toString(2)
    }

    internal fun parseSettingsJson(json: String): Map<String, Any> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw IOException("Settings backup is not valid JSON", e)
        }
        val schema = root.optInt("schema", 0)
        if (schema != SETTINGS_BACKUP_SCHEMA) {
            throw IOException("Unsupported settings backup schema: $schema")
        }
        val entries = root.optJSONObject("entries")
            ?: throw IOException("Settings backup is missing entries")
        val values = linkedMapOf<String, Any>()
        try {
            val keys = entries.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key in transientSettings) continue
                val item = entries.optJSONObject(key) ?: continue
                val type = item.optString("type")
                val value: Any = when (type) {
                    "boolean" -> item.getBoolean("value")
                    "int" -> item.getInt("value")
                    "long" -> item.getLong("value")
                    "float" -> item.getDouble("value").toFloat()
                    "string" -> item.getString("value")
                    "string_set" -> {
                        val array = item.getJSONArray("value")
                        buildSet {
                            for (i in 0 until array.length()) add(array.getString(i))
                        }
                    }
                    else -> throw IOException("Unsupported setting type '$type' for $key")
                }
                values[key] = value
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Invalid settings backup: ${e.message ?: "malformed entry"}", e)
        }
        return values
    }

    /** Parses settings without applying them, so restores can validate up front. */
    fun validateSettingsJson(json: String): Int = parseSettingsJson(json).size

    /**
     * Replaces all app preferences from a backup. String preferences that hold
     * workspace paths are optionally remapped when a backup is restored under
     * a different workspace root on a new device.
     */
    fun restoreSettingsJson(
        ctx: Context,
        json: String,
        workspaceRemap: Pair<String, String>? = null,
    ): Int {
        val values = parseSettingsJson(json)
        val editor = prefs(ctx).edit().clear()
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(
                    key,
                    remapSettingValue(key, value, workspaceRemap),
                )
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        if (!editor.commit()) throw IOException("Could not write restored settings")
        _developerModeRevision.value += 1
        return values.size
    }

    internal fun remapSettingValue(
        key: String,
        value: String,
        workspaceRemap: Pair<String, String>?,
    ): String {
        if (workspaceRemap == null) return value
        if (key != "workspace_root" && !key.endsWith("_workspace")) return value
        return remapWorkspacePath(value, workspaceRemap.first, workspaceRemap.second)
    }

    internal fun remapWorkspacePath(value: String, oldRoot: String, newRoot: String): String {
        val oldPrefix = oldRoot.trimEnd('/')
        val newPrefix = newRoot.trimEnd('/')
        if (oldPrefix.isEmpty() || newPrefix.isEmpty()) return value
        if (value == oldPrefix) return newPrefix
        if (value.startsWith("$oldPrefix/")) {
            return newPrefix + value.removePrefix(oldPrefix)
        }
        return value
    }

    fun workspaceRoot(ctx: Context): String {
        val p = prefs(ctx)
        val stored = p.getString("workspace_root", null)
        if (!stored.isNullOrBlank()) return stored
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val dir = File(base, "workspaces")
        dir.mkdirs()
        val path = dir.absolutePath
        p.edit().putString("workspace_root", path).apply()
        return path
    }

    fun setWorkspaceRoot(ctx: Context, path: String) = prefs(ctx).edit().putString("workspace_root", path.trim()).apply()

    fun dns(ctx: Context): String = prefs(ctx).getString("dns", "") ?: ""
    fun setDns(ctx: Context, value: String) = prefs(ctx).edit().putString("dns", value.trim()).apply()

    fun assistantProvider(ctx: Context): AssistantProvider =
        AssistantProvider.fromId(prefs(ctx).getString("assistant_provider", null))
    fun setAssistantProvider(ctx: Context, provider: AssistantProvider) =
        prefs(ctx).edit().putString("assistant_provider", provider.id).apply()

    private fun assistantKey(provider: AssistantProvider, field: String) =
        "assistant_${provider.id}_$field"

    fun assistantImage(ctx: Context, provider: AssistantProvider = assistantProvider(ctx)): String {
        if (provider == AssistantProvider.NONE) return assistantImage(ctx, AssistantProvider.OPENCODE)
        if (provider == AssistantProvider.OPENCODE) return openCodeImage(ctx)
        if (provider == AssistantProvider.CLAUDE) return claudeImage(ctx)
        val preset = AssistantPresets.forProvider(provider) ?: return ""
        return prefs(ctx).getString(assistantKey(provider, "image"), null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: preset.defaultImage
    }

    fun setAssistantImage(ctx: Context, provider: AssistantProvider, value: String) {
        if (provider == AssistantProvider.NONE) return
        if (provider == AssistantProvider.OPENCODE) {
            setOpenCodeImage(ctx, value)
        } else {
            prefs(ctx).edit().putString(assistantKey(provider, "image"), value.trim()).apply()
        }
    }

    fun openCodeImage(ctx: Context): String {
        val p = prefs(ctx)
        val stored = p.getString("opencode_image", null)?.trim()
        val legacy = stored == LEGACY_OPENCODE_IMAGE || stored == LEGACY_OPENCODE_LATEST_IMAGE
        if (stored.isNullOrEmpty() || legacy) {
            // Upstream publishes 2.x under versioned tags while its stale
            // "latest" tag still points at 1.x, so migrate old defaults to the
            // current official versioned image. Custom tags are preserved.
            if (legacy) {
                p.edit().putString("opencode_image", DEFAULT_OPENCODE_IMAGE).apply()
            }
            return DEFAULT_OPENCODE_IMAGE
        }
        return stored
    }
    fun setOpenCodeImage(ctx: Context, value: String) = prefs(ctx).edit().putString("opencode_image", value.trim()).apply()

    fun claudeImage(ctx: Context): String {
        val p = prefs(ctx)
        val stored = p.getString(assistantKey(AssistantProvider.CLAUDE, "image"), null)?.trim()
        if (stored.isNullOrEmpty() || stored == LEGACY_CLAUDE_IMAGE) {
            if (stored == LEGACY_CLAUDE_IMAGE) {
                p.edit().putString(assistantKey(AssistantProvider.CLAUDE, "image"), DEFAULT_CLAUDE_IMAGE).apply()
            }
            return DEFAULT_CLAUDE_IMAGE
        }
        return stored
    }

    fun openCodeName(ctx: Context): String =
        prefs(ctx).getString("opencode_name", null) ?: DEFAULT_OPENCODE_NAME
    fun setOpenCodeName(ctx: Context, value: String) = prefs(ctx).edit().putString("opencode_name", value.trim()).apply()

    fun assistantName(ctx: Context, provider: AssistantProvider = assistantProvider(ctx)): String {
        if (provider == AssistantProvider.NONE) return assistantName(ctx, AssistantProvider.OPENCODE)
        if (provider == AssistantProvider.OPENCODE) return openCodeName(ctx)
        val preset = AssistantPresets.forProvider(provider) ?: return ""
        return prefs(ctx).getString(assistantKey(provider, "name"), null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: preset.defaultName
    }

    fun setAssistantName(ctx: Context, provider: AssistantProvider, value: String) {
        if (provider == AssistantProvider.NONE) return
        if (provider == AssistantProvider.OPENCODE) {
            setOpenCodeName(ctx, value)
        } else {
            prefs(ctx).edit().putString(assistantKey(provider, "name"), value.trim()).apply()
        }
    }

    fun openCodeWorkspace(ctx: Context): String {
        val stored = prefs(ctx).getString("opencode_workspace", null)
        if (!stored.isNullOrBlank()) return stored
        val dir = File(workspaceRoot(ctx), "opencode")
        dir.mkdirs()
        val path = dir.absolutePath
        prefs(ctx).edit().putString("opencode_workspace", path).apply()
        return path
    }

    fun setOpenCodeWorkspace(ctx: Context, value: String) =
        prefs(ctx).edit().putString("opencode_workspace", value.trim()).apply()

    fun assistantWorkspace(ctx: Context, provider: AssistantProvider = assistantProvider(ctx)): String {
        if (provider == AssistantProvider.NONE) return assistantWorkspace(ctx, AssistantProvider.OPENCODE)
        if (provider == AssistantProvider.OPENCODE) return openCodeWorkspace(ctx)
        val preset = AssistantPresets.forProvider(provider) ?: return workspaceRoot(ctx)
        val p = prefs(ctx)
        val stored = p.getString(assistantKey(provider, "workspace"), null)
        if (!stored.isNullOrBlank()) return stored
        val dir = File(workspaceRoot(ctx), preset.defaultWorkspaceName)
        dir.mkdirs()
        val path = dir.absolutePath
        p.edit().putString(assistantKey(provider, "workspace"), path).apply()
        return path
    }

    fun setAssistantWorkspace(ctx: Context, provider: AssistantProvider, value: String) {
        if (provider == AssistantProvider.NONE) return
        if (provider == AssistantProvider.OPENCODE) {
            setOpenCodeWorkspace(ctx, value)
        } else {
            prefs(ctx).edit().putString(assistantKey(provider, "workspace"), value.trim()).apply()
        }
    }

    /**
     * Older app versions stored raw provider API keys in SharedPreferences and
     * injected them into the container, plus cached registry update checks.
     * OpenCode now owns provider auth via its normal connect/login flow and
     * updates come from pulling the configured image, so wipe legacy state.
     */
    fun clearLegacyOpenCodeEnv(ctx: Context) {
        val p = prefs(ctx)
        val editor = p.edit()
        if (p.contains("opencode_env")) editor.remove("opencode_env")
        for (provider in AssistantProvider.entries) {
            val key = assistantKey(provider, "update_cache")
            if (p.contains(key)) editor.remove(key)
        }
        editor.apply()
    }

    const val MIN_TERMINAL_FONT_SIZE = 8
    const val MAX_TERMINAL_FONT_SIZE = 24
    const val DEFAULT_TERMINAL_FONT_SIZE = 12

    fun terminalFontSize(ctx: Context): Int =
        prefs(ctx).getInt("terminal_font_size", DEFAULT_TERMINAL_FONT_SIZE)
            .coerceIn(MIN_TERMINAL_FONT_SIZE, MAX_TERMINAL_FONT_SIZE)
    fun setTerminalFontSize(ctx: Context, value: Int) =
        prefs(ctx).edit().putInt("terminal_font_size", value.coerceIn(MIN_TERMINAL_FONT_SIZE, MAX_TERMINAL_FONT_SIZE)).apply()

    fun notificationPrompted(ctx: Context): Boolean =
        prefs(ctx).getBoolean("notification_prompted", false)
    fun setNotificationPrompted(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean("notification_prompted", value).apply()

    fun secureSessionEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean("secure_session_enabled", false)
    fun setSecureSessionEnabled(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean("secure_session_enabled", value).apply()

    fun secureSessionRepository(ctx: Context): String =
        prefs(ctx).getString("secure_session_repository", "") ?: ""
    fun setSecureSessionRepository(ctx: Context, value: String) =
        prefs(ctx).edit().putString("secure_session_repository", value.trim()).apply()

    fun secureSessionWorkflow(ctx: Context): String =
        prefs(ctx).getString("secure_session_workflow", "session.yml") ?: "session.yml"
    fun setSecureSessionWorkflow(ctx: Context, value: String) =
        prefs(ctx).edit().putString("secure_session_workflow", value.trim().ifBlank { "session.yml" }).apply()

    fun secureSessionRef(ctx: Context): String =
        prefs(ctx).getString("secure_session_ref", "main") ?: "main"
    fun setSecureSessionRef(ctx: Context, value: String) =
        prefs(ctx).edit().putString("secure_session_ref", value.trim().ifBlank { "main" }).apply()

    fun secureSessionProxyPort(ctx: Context): Int =
        prefs(ctx).getInt("secure_session_proxy_port", 18080).takeIf { it in 1024..65535 } ?: 18080
    fun setSecureSessionProxyPort(ctx: Context, value: Int) =
        prefs(ctx).edit().putInt("secure_session_proxy_port", value).apply()
}
