package io.dockerdroid.ai

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class TerminalTabKind { SHELL, LOG }

enum class TerminalLogKind { CONTAINER, COMPOSE, ENGINE, DEV_SESSION }

data class TerminalLogSource(
    val kind: TerminalLogKind,
    val ref: String,
    val title: String,
    val running: Boolean,
)

data class TerminalTab(
    val id: String,
    val kind: TerminalTabKind,
    val label: String,
    val wsUrl: String = "",
    val sessionId: String = "",
    val prefill: String? = null,
    val log: TerminalLogSource? = null,
    val status: String = if (kind == TerminalTabKind.SHELL) "Connecting…" else "Loading…",
    val tailing: Boolean = true,
    val timestamps: Boolean = false,
)

/**
 * Keeps shell and log tabs alive independently of the terminal WebView being
 * visible. Tabs owned here survive App tab switches; xterm.js scrollback lives
 * in the retained terminal page.
 */
object TerminalController {
    val tabs = MutableStateFlow<List<TerminalTab>>(emptyList())
    val activeTabId = MutableStateFlow<String?>(null)
    val fullscreen = MutableStateFlow(false)
    val logRevision = MutableStateFlow(0L)

    private val counter = AtomicLong(0)
    private val logSnapshots = HashMap<String, String>()

    private fun nextId(prefix: String): String = "$prefix-${counter.incrementAndGet()}"

    @Synchronized
    fun open(wsUrl: String, label: String, sessionId: String, prefill: String? = null): String {
        val existing = tabs.value.firstOrNull {
            it.kind == TerminalTabKind.SHELL && sessionId.isNotBlank() && it.sessionId == sessionId
        }
        if (existing != null) {
            activeTabId.value = existing.id
            return existing.id
        }
        val tab = TerminalTab(
            id = nextId("shell"),
            kind = TerminalTabKind.SHELL,
            label = label,
            wsUrl = wsUrl,
            sessionId = sessionId,
            prefill = prefill?.takeIf { it.isNotBlank() },
            status = "Connecting…",
        )
        tabs.value = tabs.value + tab
        activeTabId.value = tab.id
        return tab.id
    }

    @Synchronized
    fun clearPrefill(id: String) {
        update(id) { if (it.prefill != null) it.copy(prefill = null) else it }
    }

    @Synchronized
    fun openLogs(source: TerminalLogSource): String {
        val existing = tabs.value.firstOrNull {
            it.kind == TerminalTabKind.LOG &&
                it.log?.kind == source.kind &&
                it.log.ref == source.ref
        }
        if (existing != null) {
            val refreshed = existing.copy(log = source)
            tabs.value = tabs.value.map { if (it.id == existing.id) refreshed else it }
            activeTabId.value = existing.id
            return existing.id
        }
        val tab = TerminalTab(
            id = nextId("logs"),
            kind = TerminalTabKind.LOG,
            label = "logs · ${source.title}",
            log = source,
            status = "Loading…",
        )
        tabs.value = tabs.value + tab
        activeTabId.value = tab.id
        return tab.id
    }

    @Synchronized
    fun selectTab(id: String) {
        if (tabs.value.any { it.id == id }) activeTabId.value = id
    }

    @Synchronized
    fun closeTab(id: String) {
        val list = tabs.value
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        val remaining = list.filterNot { it.id == id }
        tabs.value = remaining
        if (logSnapshots.remove(id) != null) logRevision.value = logRevision.value + 1
        if (activeTabId.value == id) {
            activeTabId.value = remaining.getOrNull(index)?.id
                ?: remaining.getOrNull(index - 1)?.id
                ?: remaining.lastOrNull()?.id
        }
        if (remaining.isEmpty()) fullscreen.value = false
    }

    @Synchronized
    fun closeAll() {
        tabs.value = emptyList()
        activeTabId.value = null
        logSnapshots.clear()
        logRevision.value = logRevision.value + 1
        fullscreen.value = false
    }

    private fun update(id: String, transform: (TerminalTab) -> TerminalTab) {
        tabs.value = tabs.value.map { if (it.id == id) transform(it) else it }
    }

    @Synchronized
    fun reportStatus(id: String, status: String) {
        update(id) { if (it.kind == TerminalTabKind.SHELL) it.copy(status = status) else it }
    }

    @Synchronized
    fun reportExit(id: String, code: Int) {
        update(id) {
            if (it.kind == TerminalTabKind.SHELL) {
                it.copy(status = "Exited with code $code")
            } else {
                it
            }
        }
    }

    @Synchronized
    fun reportError(id: String, message: String) {
        update(id) { it.copy(status = "Error: $message") }
    }

    @Synchronized
    fun setLogStatus(id: String, status: String) {
        update(id) { if (it.kind == TerminalTabKind.LOG) it.copy(status = status) else it }
    }

    @Synchronized
    fun setLogTailing(id: String, tailing: Boolean) {
        update(id) {
            if (it.kind != TerminalTabKind.LOG) {
                it
            } else {
                it.copy(tailing = tailing, status = if (tailing) "Resuming…" else "Paused")
            }
        }
    }

    @Synchronized
    fun setLogTimestamps(id: String, timestamps: Boolean) {
        update(id) {
            if (it.kind == TerminalTabKind.LOG) it.copy(timestamps = timestamps) else it
        }
    }

    /** Updates the rolling snapshot for a log tab and returns only new lines. */
    @Synchronized
    fun consumeLogUpdate(id: String, current: String): List<String> {
        val previous = logSnapshots[id].orEmpty()
        if (previous == current) return emptyList()
        logSnapshots[id] = current
        logRevision.value = logRevision.value + 1
        return computeLogNewLines(previous, current)
    }

    @Synchronized
    fun resetLogSnapshot(id: String) {
        logSnapshots.remove(id)
        logRevision.value = logRevision.value + 1
    }

    @Synchronized
    fun logSnapshot(id: String): String = logSnapshots[id].orEmpty()

    fun setFullscreen(value: Boolean) {
        fullscreen.value = value
    }

    fun toggleFullscreen() {
        fullscreen.value = !fullscreen.value
    }
}
