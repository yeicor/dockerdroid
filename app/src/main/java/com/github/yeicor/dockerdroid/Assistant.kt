package com.github.yeicor.dockerdroid

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

object AssistantState {
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    fun notifyChanged() {
        _revision.value = _revision.value + 1
    }
}

enum class AssistantProvider(val id: String, val label: String) {
    NONE("none", "Off"),
    OPENCODE("opencode", "OpenCode"),
    CODEX("codex", "Codex"),
    CLAUDE("claude", "Claude");

    companion object {
        fun fromId(value: String?): AssistantProvider =
            entries.firstOrNull { it.id == value } ?: OPENCODE
    }
}

data class AssistantPreset(
    val provider: AssistantProvider,
    val defaultImage: String,
    val defaultName: String,
    val volumeName: String,
    val defaultWorkspaceName: String,
    val tuiCmd: List<String>,
    val authCmd: List<String>,
    val authLabel: String,
    val loginHint: String,
    val extraEnv: List<String> = emptyList(),
)

fun assistantConfigured(context: Context): Boolean {
    val provider = AppPrefs.assistantProvider(context)
    if (provider == AssistantProvider.NONE) return false
    if (AssistantPresets.forProvider(provider) == null) return false
    return AppPrefs.assistantImage(context, provider).isNotBlank() &&
        AppPrefs.assistantName(context, provider).isNotBlank() &&
        AppPrefs.assistantWorkspace(context, provider).isNotBlank()
}

object AssistantPresets {
    val selectable: List<AssistantProvider> =
        listOf(AssistantProvider.NONE, AssistantProvider.OPENCODE, AssistantProvider.CODEX, AssistantProvider.CLAUDE)

    fun forProvider(provider: AssistantProvider): AssistantPreset? = when (provider) {
        AssistantProvider.NONE -> null
        AssistantProvider.OPENCODE -> AssistantPreset(
            provider = provider,
            defaultImage = AppPrefs.DEFAULT_OPENCODE_IMAGE,
            defaultName = AppPrefs.DEFAULT_OPENCODE_NAME,
            volumeName = "opencode-root",
            defaultWorkspaceName = "opencode",
            tuiCmd = listOf("opencode"),
            authCmd = listOf("opencode", "auth", "login"),
            authLabel = "Connect",
            loginHint = "Connect (`opencode auth login`) or use the TUI. Credentials live under /root in the persistent volume.",
        )
        AssistantProvider.CODEX -> AssistantPreset(
            provider = provider,
            // renovate: datasource=docker depName=ghcr.io/openai/codex-universal
            defaultImage = "ghcr.io/openai/codex-universal:latest",
            defaultName = "codex",
            volumeName = "codex-root",
            defaultWorkspaceName = "codex",
            tuiCmd = listOf("codex"),
            authCmd = listOf("codex", "login", "--device-auth"),
            authLabel = "Login",
            loginHint = "Login (`codex login --device-auth`) or use the TUI. Credentials live under /root in the persistent volume.",
        )
        AssistantProvider.CLAUDE -> AssistantPreset(
            provider = provider,
            defaultImage = AppPrefs.DEFAULT_CLAUDE_IMAGE,
            defaultName = "claude",
            volumeName = "claude-root",
            defaultWorkspaceName = "claude",
            tuiCmd = listOf(
                "sh", "-c",
                "if ! command -v claude >/dev/null 2>&1; then mkdir -p \"\$HOME/.local\" && " +
                    "npm install --prefix \"\$HOME/.local\" -g @anthropic-ai/claude-code; fi; exec claude \"\$@\"",
                "claude",
            ),
            authCmd = listOf(
                "sh", "-c",
                "if ! command -v claude >/dev/null 2>&1; then mkdir -p \"\$HOME/.local\" && " +
                    "npm install --prefix \"\$HOME/.local\" -g @anthropic-ai/claude-code; fi; exec claude \"\$@\"",
                "claude",
            ),
            authLabel = "Login",
            loginHint = "The first session installs `@anthropic-ai/claude-code` into /root/.local (persistent), then opens the TUI; sign in with `/login`.",
            extraEnv = listOf("PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"),
        )
    }
}

fun validateAssistantPath(label: String, value: String): String {
    val path = value.trim()
    if (path.isEmpty() || !path.startsWith("/")) {
        throw IllegalArgumentException("$label must be an absolute host path")
    }
    if (path.contains('\n') || path.contains('\r')) {
        throw IllegalArgumentException("$label must be a single path")
    }
    return path
}

fun buildResourceAssistantPrompt(resourceContext: String): String? {
    val context = resourceContext.trim()
    if (context.isEmpty()) return null
    return buildString {
        appendLine("DockerDroid resource context:")
        appendLine()
        appendLine(context)
        appendLine()
        append("Task: Inspect this resource, summarize its current state, point out issues, and suggest next steps.")
    }
}

private fun pathWithin(path: String, root: String): Boolean {
    val r = root.trimEnd('/')
    return path == r || path.startsWith("$r/")
}

private const val ASSISTANT_GUIDANCE_START = "<!-- dockerdroid:assistant-guidance:start -->"
private const val ASSISTANT_GUIDANCE_END = "<!-- dockerdroid:assistant-guidance:end -->"
private const val ASSISTANT_CONTEXT_DIR = ".dockerdroid"
private const val ASSISTANT_CONTEXT_FILE = "assistant-context.md"
private val CLAUDE_AGENTS_IMPORT_LINE = Regex("""^\s*@(?:\./)?AGENTS\.md\s*$""", RegexOption.MULTILINE)

fun buildAssistantAgentsGuidance(workspaceRoot: String): String {
    val root = workspaceRoot.trimEnd('/').ifEmpty { "/" }
    return buildString {
        appendLine("# DockerDroid assistant environment")
        appendLine()
        appendLine("## Environment")
        appendLine("- A real Docker Engine is reachable at `/var/run/docker.sock` with `DOCKER_HOST=unix:///var/run/docker.sock`.")
        appendLine("- `docker`, `docker compose` (or `docker-compose`) and `docker buildx` are installed and share this local engine.")
        appendLine("- Buildx BuildKit is available through the host engine; use `docker buildx build --platform linux/arm64 --load ...`.")
        appendLine("- The device is arm64 only. Build and run linux/arm64 images; amd64 manifests are rejected (no emulation).")
        appendLine("- Use the same absolute workspace paths inside the container; projects under `$root` are bind-mounted there.")
        appendLine("- Use named volumes for persistent data; avoid host system directories, privileged mode and host PID/IPC namespaces.")
        appendLine()
        appendLine("## Resource guidance")
        appendLine("- CPU, RAM and storage are limited on the Android device: build one image at a time, prefer small arm64 base images, avoid parallel heavy builds.")
        appendLine("- Remove test containers/images and unused build cache you create when finished.")
        appendLine("- Ask before destructive actions (pruning shared images/volumes, removing user containers or uncommitted files).")
        appendLine()
        appendLine("## Working style")
        appendLine("- Work inside the current workspace unless the user asks for another path.")
        appendLine("- Inspect existing Compose files, Dockerfiles and containers before changing them; verify changes with `docker`/`docker compose`/`docker buildx` commands.")
    }.trimEnd()
}

fun mergeAssistantAgentsGuidance(existing: String?, guidance: String): String {
    val block = "$ASSISTANT_GUIDANCE_START\n${guidance.trim()}\n$ASSISTANT_GUIDANCE_END"
    if (existing.isNullOrBlank()) return "$block\n"
    val start = existing.indexOf(ASSISTANT_GUIDANCE_START)
    val end = if (start >= 0) existing.indexOf(ASSISTANT_GUIDANCE_END, start) else -1
    if (start >= 0 && end > start) {
        return existing.substring(0, start) +
            block +
            existing.substring(end + ASSISTANT_GUIDANCE_END.length)
    }
    return existing.trimEnd() + "\n\n" + block + "\n"
}

fun ensureClaudeAgentsImport(existing: String?): String {
    if (existing != null && CLAUDE_AGENTS_IMPORT_LINE.containsMatchIn(existing)) return existing
    if (existing.isNullOrBlank()) return "@AGENTS.md\n"
    return "@AGENTS.md\n\n$existing"
}

private fun removeLegacyAssistantContext(dir: File) {
    try {
        val legacyDir = File(dir, ASSISTANT_CONTEXT_DIR)
        val legacyFile = File(legacyDir, ASSISTANT_CONTEXT_FILE)
        if (legacyFile.isFile) legacyFile.delete()
        if (legacyDir.isDirectory && legacyDir.list()?.isEmpty() == true) legacyDir.delete()
    } catch (_: Exception) {
    }
}

/**
 * Ensures the workspace has reusable DockerDroid environment guidance that
 * providers load automatically, without touching user-written instructions
 * outside the managed AGENTS.md block.
 */
fun writeAssistantGuidance(workdir: String, workspaceRoot: String): File {
    val dir = File(workdir)
    if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create workspace directory $workdir")
    if (!dir.isDirectory) throw IOException("Workspace path is not a directory: $workdir")
    val agents = File(dir, "AGENTS.md")
    val currentAgents = if (agents.isFile) agents.readText() else null
    val mergedAgents = mergeAssistantAgentsGuidance(currentAgents, buildAssistantAgentsGuidance(workspaceRoot))
    if (mergedAgents != currentAgents) agents.writeText(mergedAgents)

    val claude = File(dir, "CLAUDE.md")
    val sameFile = try {
        claude.exists() && claude.canonicalFile == agents.canonicalFile
    } catch (_: Exception) {
        false
    }
    if (!sameFile) {
        if (claude.isFile) {
            val existing = claude.readText()
            val updated = ensureClaudeAgentsImport(existing)
            if (updated != existing) claude.writeText(updated)
        } else if (!claude.exists()) {
            claude.writeText("@AGENTS.md\n")
        }
    }
    removeLegacyAssistantContext(dir)
    return agents
}

private fun assistantRequest(
    preset: AssistantPreset,
    image: String,
    name: String,
    workspaceRoot: String,
    defaultWorkspace: String,
    workdir: String,
): JSONObject {
    val env = mutableListOf(
        "HOME=/root",
        "TERM=xterm-256color",
        "COLORTERM=truecolor",
    )
    env.addAll(preset.extraEnv)

    val binds = LinkedHashSet<String>()
    binds.add("$workspaceRoot:$workspaceRoot")
    if (!pathWithin(defaultWorkspace, workspaceRoot)) binds.add("$defaultWorkspace:$defaultWorkspace")
    if (!pathWithin(workdir, workspaceRoot) && !pathWithin(workdir, defaultWorkspace)) {
        binds.add("$workdir:$workdir")
    }
    binds.add("${preset.volumeName}:/root")

    return JSONObject()
        .put("image", image)
        .put("name", name)
        .put("entrypoint", JSONArray())
        .put("overrideEntrypoint", true)
        .put("cmd", JSONArray(listOf("sh", "-c", "while true; do sleep 3600; done")))
        .put("overrideCmd", true)
        .put("workdir", workdir)
        .put("env", JSONArray(env))
        .put("binds", JSONArray(binds.toList()))
        .put("labels", JSONObject().put("dockerdroid.agent", preset.provider.id))
        .put("agent", preset.provider.id)
        .put("pullIfMissing", true)
}

private fun ensureDirectory(path: String, label: String) {
    val dir = File(path)
    if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create $label directory $path")
    if (!dir.isDirectory) throw IOException("$label path is not a directory: $path")
}

suspend fun provisionAssistant(
    api: EngineApi,
    preset: AssistantPreset,
    image: String,
    name: String,
    workspaceRoot: String,
    defaultWorkspace: String,
    workdir: String,
): ContainerInfo = withContext(Dispatchers.IO) {
    ensureDirectory(workspaceRoot, "workspace root")
    ensureDirectory(defaultWorkspace, "assistant workspace")
    ensureDirectory(workdir, "workdir")
    val req = assistantRequest(preset, image, name, workspaceRoot, defaultWorkspace, workdir)
    try {
        api.removeContainer(name, force = true, volumes = false)
    } catch (e: EngineApiException) {
        if (e.statusCode != 404) throw e
    }
    val created = api.createContainer(req)
    api.startContainer(created.id)
    api.inspectContainer(created.id)
}

private fun containerCoversPath(container: ContainerInfo, path: String): Boolean =
    container.mounts.any { mount ->
        mount.type == "bind" && pathWithin(path, mount.destination)
    }

suspend fun ensureAssistantRunning(
    api: EngineApi,
    preset: AssistantPreset,
    image: String,
    name: String,
    workspaceRoot: String,
    defaultWorkspace: String,
    workdir: String,
): ContainerInfo = withContext(Dispatchers.IO) {
    val existing = api.listContainers(true).firstOrNull { it.name == name }
        ?: return@withContext provisionAssistant(
            api, preset, image, name, workspaceRoot, defaultWorkspace, workdir,
        )
    if (existing.isPaused) {
        api.unpauseContainer(existing.id)
    } else if (!existing.isRunning) {
        api.startContainer(existing.id)
    }
    val info = api.inspectContainer(existing.id)
    if (!containerCoversPath(info, workdir)) {
        throw IllegalStateException("Container '$name' does not mount $workdir; re-provision in Assistant")
    }
    info
}

suspend fun openAssistantSession(
    api: EngineApi,
    container: ContainerInfo,
    workdir: String,
    cmd: List<String>,
    label: String,
    prefill: String? = null,
) {
    val session = withContext(Dispatchers.IO) {
        val stale = api.listSessions().filter { it.containerId == container.id && !it.running }
        stale.forEach { session ->
            try {
                api.killSession(session.id)
            } catch (_: Exception) {
            }
        }
        api.exec(
            containerId = container.id,
            cmd = cmd,
            tty = true,
            openStdin = true,
            workdir = workdir,
        )
    }
    TerminalController.open(
        wsUrl = api.buildSessionWebSocketUrl(session.id),
        label = label,
        sessionId = session.id,
        prefill = prefill,
    )
}

/**
 * Opens the configured assistant TUI directly for a Resources item. General
 * guidance lives in the workspace AGENTS.md (auto-loaded by providers); the
 * selected resource context is prefilled into the editable TUI prompt without
 * sending it so the user can adjust or add a task first.
 */
suspend fun openResourceAssistant(
    api: EngineApi,
    context: Context,
    resource: AssistantResource,
) {
    val provider = AppPrefs.assistantProvider(context)
    val preset = AssistantPresets.forProvider(provider)
        ?: throw IllegalStateException("Assistant is not configured")
    val workspaceRoot = AppPrefs.workspaceRoot(context)
    val ws = validateAssistantPath(
        "Default workspace",
        AppPrefs.assistantWorkspace(context, provider),
    )
    val image = AppPrefs.assistantImage(context, provider).trim()
    val name = AppPrefs.assistantName(context, provider).trim()
    if (image.isEmpty()) throw IllegalArgumentException("Image is required")
    if (name.isEmpty()) throw IllegalArgumentException("Container name is required")
    val resourceContext = resource.buildContext(api)
    val prompt = buildResourceAssistantPrompt(resourceContext)
    withContext(Dispatchers.IO) {
        writeAssistantGuidance(ws, workspaceRoot)
    }
    val info = withContext(Dispatchers.IO) {
        ensureAssistantRunning(api, preset, image, name, workspaceRoot, ws, ws)
    }
    openAssistantSession(api, info, ws, preset.tuiCmd, "${provider.label} · $name", prefill = prompt)
}
