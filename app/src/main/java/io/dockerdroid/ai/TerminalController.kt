package io.dockerdroid.ai

import kotlinx.coroutines.flow.MutableStateFlow

data class TerminalRequest(
    val wsUrl: String,
    val label: String,
    val sessionId: String,
)

object TerminalController {
    val request = MutableStateFlow<TerminalRequest?>(null)
    val connectionStatus = MutableStateFlow("No terminal session")
    val lastExitCode = MutableStateFlow<Int?>(null)
    val fullscreen = MutableStateFlow(false)

    fun open(wsUrl: String, label: String, sessionId: String) {
        lastExitCode.value = null
        connectionStatus.value = "Connecting…"
        request.value = TerminalRequest(wsUrl, label, sessionId)
    }

    fun close() {
        request.value = null
        lastExitCode.value = null
        connectionStatus.value = "No terminal session"
        fullscreen.value = false
    }

    fun setFullscreen(value: Boolean) {
        fullscreen.value = value
    }

    fun toggleFullscreen() {
        fullscreen.value = !fullscreen.value
    }

    fun reportStatus(status: String) {
        connectionStatus.value = status
    }

    fun reportExit(code: Int) {
        lastExitCode.value = code
        connectionStatus.value = "Exited with code $code"
    }

    fun reportError(message: String) {
        connectionStatus.value = "Error: $message"
    }
}
