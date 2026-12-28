package io.dockerdroid.ai

import android.content.Context
import java.io.File

object AppPrefs {
    const val DEFAULT_OPENCODE_IMAGE = "ghcr.io/anomalyco/opencode:2.6.7"
    const val LEGACY_OPENCODE_IMAGE = "ghcr.io/anomalyco/opencode:latest"
    const val DEFAULT_OPENCODE_NAME = "opencode"

    private const val PREFS = "dockerdroid_settings"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoStart(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_start", true)
    fun setAutoStart(ctx: Context, value: Boolean) = prefs(ctx).edit().putBoolean("auto_start", value).apply()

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

    fun openCodeName(ctx: Context): String =
        prefs(ctx).getString("opencode_name", null) ?: DEFAULT_OPENCODE_NAME
    fun setOpenCodeName(ctx: Context, value: String) = prefs(ctx).edit().putString("opencode_name", value.trim()).apply()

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

    fun secureSessionContainer(ctx: Context): String =
        prefs(ctx).getString("secure_session_container", null)?.takeIf { it.isNotBlank() }
            ?: openCodeName(ctx)
    fun setSecureSessionContainer(ctx: Context, value: String) =
        prefs(ctx).edit().putString("secure_session_container", value.trim().ifBlank { DEFAULT_OPENCODE_NAME }).apply()

    fun secureSessionProxyPort(ctx: Context): Int =
        prefs(ctx).getInt("secure_session_proxy_port", 18080).takeIf { it in 1024..65535 } ?: 18080
    fun setSecureSessionProxyPort(ctx: Context, value: Int) =
        prefs(ctx).edit().putInt("secure_session_proxy_port", value).apply()
}
