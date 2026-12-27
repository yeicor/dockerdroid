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

    fun open(wsUrl: String, label: String, sessionId: String) {
        lastExitCode.value = null
        connectionStatus.value = "Connecting…"
        request.value = TerminalRequest(wsUrl, label, sessionId)
    }

    fun close() {
        request.value = null
        lastExitCode.value = null
        connectionStatus.value = "No terminal session"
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
