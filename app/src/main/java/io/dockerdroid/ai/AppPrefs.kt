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

    fun openCodeEnv(ctx: Context): String = prefs(ctx).getString("opencode_env", "") ?: ""
    fun setOpenCodeEnv(ctx: Context, value: String) = prefs(ctx).edit().putString("opencode_env", value).apply()
}
