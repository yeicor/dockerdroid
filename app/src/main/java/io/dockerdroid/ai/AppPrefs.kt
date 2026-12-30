package io.dockerdroid.ai

import android.content.Context
import org.json.JSONObject
import java.io.File

object AppPrefs {
    // renovate: datasource=docker depName=ghcr.io/anomalyco/opencode
    const val DEFAULT_OPENCODE_IMAGE = "ghcr.io/anomalyco/opencode:2.6.7"
    const val LEGACY_OPENCODE_IMAGE = "ghcr.io/anomalyco/opencode:latest"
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
    fun setDeveloperMode(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean("developer_mode", value).apply()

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
        if (stored.isNullOrEmpty() || stored == LEGACY_OPENCODE_IMAGE) {
            // The GHCR "latest" tag is still stuck on OpenCode 1.19.6, which
            // no longer works with current OpenCode clients/providers. Migrate
            // old defaults to the pinned v2 image while preserving custom tags.
            if (stored == LEGACY_OPENCODE_IMAGE) {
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

    fun assistantUpdateCache(ctx: Context, provider: AssistantProvider): AssistantUpdateCache? {
        val raw = prefs(ctx).getString(assistantKey(provider, "update_cache"), null) ?: return null
        return try {
            val o = JSONObject(raw)
            AssistantUpdateCache(
                imageRef = o.optString("imageRef"),
                localKey = o.optString("localKey"),
                targetImage = o.optString("targetImage"),
                targetTag = o.optString("targetTag"),
                newTag = o.optBoolean("newTag", false),
                remoteDigest = o.optString("remoteDigest"),
                checkedAt = o.optLong("checkedAt", 0L),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun setAssistantUpdateCache(
        ctx: Context,
        provider: AssistantProvider,
        value: AssistantUpdateCache,
    ) {
        val o = JSONObject()
            .put("imageRef", value.imageRef)
            .put("localKey", value.localKey)
            .put("targetImage", value.targetImage)
            .put("targetTag", value.targetTag)
            .put("newTag", value.newTag)
            .put("remoteDigest", value.remoteDigest)
            .put("checkedAt", value.checkedAt)
        prefs(ctx).edit().putString(assistantKey(provider, "update_cache"), o.toString()).apply()
    }

    /**
     * Older app versions stored raw provider API keys in SharedPreferences and
     * injected them into the container. OpenCode now owns provider auth via
     * its normal connect/login flow, so wipe any legacy environment secrets.
     */
    fun clearLegacyOpenCodeEnv(ctx: Context) {
        val p = prefs(ctx)
        if (p.contains("opencode_env")) {
            p.edit().remove("opencode_env").apply()
        }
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
