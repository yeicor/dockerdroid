package com.github.yeicor.dockerdroid

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface EngineStatus {
    data object Stopped : EngineStatus
    data object Starting : EngineStatus
    data object Stopping : EngineStatus
    data class Running(val handshake: Handshake) : EngineStatus
    data class Error(val message: String) : EngineStatus
}

/**
 * Owns the privileged rootd helper launched through su (Magisk, KernelSU or
 * APatch). rootd stages
 * the bundled real Docker binaries, starts the source-patched Moby dockerd,
 * configures Android networking and exposes a token-protected loopback HTTP
 * API (handshake in engine-data/engine.json). The Docker Unix socket is
 * bind-mounted at /var/run/docker.sock inside containers.
 */
object EngineController {
    val status = MutableStateFlow<EngineStatus>(EngineStatus.Stopped)
    val stopConfirmation = MutableStateFlow(false)

    fun requestStopConfirmation() {
        stopConfirmation.value = true
    }

    fun clearStopConfirmation() {
        stopConfirmation.value = false
    }

    @Volatile
    var lastLog: String = ""
        private set

    @Volatile
    var cachedInfo: EngineInfo? = null

    @Volatile
    private var process: Process? = null

    @Volatile
    private var useAospSu: Boolean = false

    @Volatile
    private var directFixture: Boolean = false
    private var appContext: Context? = null
    private val lifecycleLock = Any()

    private const val HANDSHAKE_NAME = "engine.json"
    private const val PID_NAME = "rootd.pid"
    private const val LOG_NAME = "engine.log"
    private const val START_TIMEOUT_MS = 120_000L
    private const val STOP_TIMEOUT_MS = 20_000L

    fun init(ctx: Context) {
        if (appContext == null) appContext = ctx.applicationContext
    }

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("EngineController.init() was not called")

    private fun setStatus(value: EngineStatus) {
        if (value !is EngineStatus.Running) cachedInfo = null
        status.value = value
        appContext?.let { EngineIntegrations.notifyStatusChanged(it) }
    }

    fun startAsync() {
        Thread({ runCatching { startBlocking() } }, "engine-start").start()
    }

    fun stopAsync() {
        Thread({ runCatching { stopBlocking() } }, "engine-stop").start()
    }

    fun restartAsync() {
        Thread({ runCatching { restartBlocking() } }, "engine-restart").start()
    }

    fun restartBlocking() {
        synchronized(lifecycleLock) {
            stopBlocking()
            startBlocking()
        }
    }

    fun startBlocking() {
        synchronized(lifecycleLock) {
            val ctx = requireContext()
            val existing = process
            if (existing != null && existing.isAlive && status.value is EngineStatus.Running) {
                return
            }
            setStatus(EngineStatus.Starting)
            lastLog = ""
            var started: Process? = null
            try {
                val paths = RuntimeInstaller.ensure(ctx)
                directFixture = paths.uiFixture
                killProcessLocked()
                val handshakeFile = File(paths.dataDir, HANDSHAKE_NAME)
                val pidFile = File(paths.dataDir, PID_NAME)
                if (handshakeFile.exists()) handshakeFile.delete()
                if (pidFile.exists()) pidFile.delete()
                val logFile = File(paths.dataDir, LOG_NAME)

                val rootdArgs = mutableListOf(
                    paths.rootdBinary.absolutePath,
                    "--app-dir", paths.filesDir.absolutePath,
                    "--runtime-dir", paths.engineDir.absolutePath,
                    "--workspace", AppPrefs.workspaceRoot(ctx),
                    "--package", ctx.packageName,
                    "--handshake", handshakeFile.absolutePath,
                    "--pid-file", pidFile.absolutePath,
                    "--uid", android.os.Process.myUid().toString(),
                )
                val dns = AppPrefs.dns(ctx)
                if (dns.isNotBlank()) {
                    rootdArgs.add("--dns")
                    rootdArgs.add(dns)
                }
                // Quote every argument for the shell that su uses to run the
                // command string.
                val shellCommand = "exec " + rootdArgs.joinToString(" ") { shQuote(it) }
                var handshake: Handshake? = null
                var attempt = 0
                while (handshake == null) {
                    val aospSu = useAospSu || attempt > 0
                    if (attempt > 0) {
                        if (process === started) process = null
                        started = null
                        lastLog = ""
                        if (handshakeFile.exists()) handshakeFile.delete()
                        if (pidFile.exists()) pidFile.delete()
                    }
                    // The debug-only emulator fixture is a normal app-uid
                    // process and is launched directly; real builds go
                    // through su to start the privileged rootd helper.
                    val launch = if (directFixture) rootdArgs else suCommand(shellCommand, aospSu)
                    val pb = ProcessBuilder(launch)
                    pb.redirectErrorStream(true)
                    val p = pb.start()
                    started = p
                    process = p

                    Thread({
                        try {
                            p.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                                lines.forEach { line ->
                                    lastLog = (lastLog + line + "\n").takeLast(6000)
                                    runCatching { logFile.appendText(line + "\n") }
                                }
                            }
                        } catch (_: Throwable) {
                        }
                        val code = runCatching { p.waitFor() }.getOrDefault(-1)
                        if (process === p) {
                            process = null
                            val current = status.value
                            when {
                                current is EngineStatus.Stopping || current is EngineStatus.Stopped -> {}
                                // A graceful /v1/shutdown or external SIGTERM makes rootd
                                // exit 0. Report Stopped instead of a misleading root error.
                                code == 0 && current is EngineStatus.Running -> {
                                    setStatus(EngineStatus.Stopped)
                                }
                                else -> {
                                    val tail = lastLog.takeLast(1500)
                                    setStatus(EngineStatus.Error(startFailureMessage(code, tail)))
                                }
                            }
                        }
                    }, "engine-monitor").start()

                    val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
                    var retryWithAospSu = false
                    while (System.currentTimeMillis() < deadline) {
                        if (!p.isAlive) {
                            // Let the log reader drain the final lines before reporting.
                            runCatching { p.waitFor(150, TimeUnit.MILLISECONDS) }
                            Thread.sleep(120)
                            val tail = lastLog.takeLast(1500)
                            // AOSP's built-in su takes [uid] first and rejects
                            // the Magisk/KernelSU style `su -c CMD`; retry with
                            // `su 0 sh -c CMD` on emulator images.
                            if (!directFixture && !aospSu && isAospSuSyntaxError(tail)) {
                                retryWithAospSu = true
                                break
                            }
                            val base = "rootd exited during startup with code ${runCatching { p.exitValue() }.getOrDefault(-1)}"
                            throw IOException(if (tail.isBlank()) base else "$base\n$tail")
                        }
                        if (handshakeFile.exists()) {
                            val parsed = runCatching { EngineApi.readHandshake(handshakeFile) }.getOrNull()
                            if (parsed != null && parsed.pid > 0 && parsed.listenAddr.isNotBlank() && parsed.token.isNotBlank()) {
                                handshake = parsed
                                break
                            }
                        }
                        Thread.sleep(100)
                    }
                    if (handshake != null) {
                        useAospSu = aospSu
                        break
                    }
                    if (retryWithAospSu) {
                        attempt++
                        continue
                    }
                    throw IOException(
                        "Timed out after ${START_TIMEOUT_MS / 1000}s waiting for rootd to start dockerd. " +
                            "Grant superuser access to DockerDroid in your root manager and retry. " +
                            "Magisk/KernelSU show a prompt; on APatch enable the app in the APatch Superuser package list first (APatch has no interactive su prompt)."
                    )
                }
                // Verify the authenticated loopback API is actually reachable.
                val activeHandshake = handshake
                    ?: throw IOException("rootd did not write a handshake")
                val api = EngineApi(activeHandshake)
                val info = api.info()
                if (info.architecture.isBlank() || !info.nativeDockerSupported) {
                    throw IOException("rootd returned unexpected diagnostics payload")
                }
                cachedInfo = info
                setStatus(EngineStatus.Running(activeHandshake))
            } catch (t: Throwable) {
                val activeHandshake = runCatching {
                    val paths = RuntimeInstaller.ensure(ctx)
                    val hs = File(paths.dataDir, HANDSHAKE_NAME)
                    if (hs.exists()) EngineApi.readHandshake(hs) else null
                }.getOrNull()
                val activePid = runCatching {
                    val paths = RuntimeInstaller.ensure(ctx)
                    readPidFile(File(paths.dataDir, PID_NAME)) ?: activeHandshake?.pid
                }.getOrNull()
                killRootd(started, activePid, activeHandshake, directFixture)
                if (started != null) started = null
                val base = t.message ?: t.toString()
                val message = if (base.contains("require", ignoreCase = true) ||
                    base.contains("Magisk", ignoreCase = true) ||
                    base.contains("KernelSU", ignoreCase = true) ||
                    base.contains("APatch", ignoreCase = true) ||
                    base.contains("root", ignoreCase = true) ||
                    base.contains("permission", ignoreCase = true)
                ) {
                    base
                } else {
                    "$base\nDockerDroid requires root access through su (Magisk, KernelSU or APatch) to run the real Docker daemon. " +
                        "Grant superuser permission to DockerDroid and retry. On APatch, enable the app in the APatch Superuser package list (APatch does not show a prompt)."
                }
                val tail = lastLog.takeLast(900)
                setStatus(
                    EngineStatus.Error(
                        if (tail.isNotBlank() && !message.contains(tail)) "$message\n\nLast engine output:\n$tail" else message
                    )
                )
            }
        }
    }

    fun stopBlocking() {
        synchronized(lifecycleLock) {
            setStatus(EngineStatus.Stopping)
            val ctx = requireContext()
            val hsFile = File(ctx.filesDir, "engine-data/$HANDSHAKE_NAME")
            val pidFile = File(ctx.filesDir, "engine-data/$PID_NAME")
            val p = process
            var handshake = if (hsFile.exists()) runCatching { EngineApi.readHandshake(hsFile) }.getOrNull() else null
            var pid = readPidFile(pidFile) ?: handshake?.pid
            if (handshake != null) {
                runCatching { EngineApi(handshake).shutdown() }
            } else if (!directFixture && pid != null && pid > 1) {
                suKill(pid, force = false)
            }
            val deadline = System.currentTimeMillis() +
                if ((p != null && p.isAlive) || handshake != null || pid != null) STOP_TIMEOUT_MS else 0L
            while (System.currentTimeMillis() < deadline) {
                val processAlive = process?.let { it.isAlive } ?: false
                if (!hsFile.exists() && !pidFile.exists() && !processAlive) break
                Thread.sleep(100)
            }
            // If graceful shutdown did not complete, terminate rootd. The
            // debug fixture is our own child process, so never invoke su for it.
            if (hsFile.exists() || pidFile.exists() || (process?.isAlive == true)) {
                if (directFixture) {
                    killProcessLocked()
                } else {
                    if (handshake == null && hsFile.exists()) {
                        handshake = runCatching { EngineApi.readHandshake(hsFile) }.getOrNull()
                    }
                    if (pid == null) pid = readPidFile(pidFile) ?: handshake?.pid
                    if (pid != null && pid > 1 && pid != android.os.Process.myPid()) {
                        suKill(pid, force = false)
                        val waitUntil = System.currentTimeMillis() + 3_000
                        while (System.currentTimeMillis() < waitUntil) {
                            if (!hsFile.exists() && !pidFile.exists()) break
                            Thread.sleep(100)
                        }
                        if (hsFile.exists() || pidFile.exists()) {
                            suKill(pid, force = true)
                        }
                    }
                }
            }
            killProcessLocked()
            hsFile.delete()
            pidFile.delete()
            setStatus(EngineStatus.Stopped)
        }
    }

    /** Best-effort non-blocking stop used from Service.onDestroy. */
    fun stopFast() {
        val current = status.value
        if (process == null && current !is EngineStatus.Running && current !is EngineStatus.Starting) {
            setStatus(EngineStatus.Stopped)
            return
        }
        Thread({ runCatching { stopBlocking() } }, "engine-stop-fast").start()
    }

    private fun startFailureMessage(code: Int, tail: String): String {
        val base = "rootd exited with code $code while the engine was running."
        val hint = "DockerDroid requires root access through su (Magisk, KernelSU or APatch) to run the real Docker daemon. " +
            "Grant superuser permission to DockerDroid in your root manager; on APatch, enable the app in the Superuser package list (no interactive prompt)."
        val combined = base + "\n" + tail
        val hasHint = combined.contains("Magisk", ignoreCase = true) ||
            combined.contains("KernelSU", ignoreCase = true) ||
            combined.contains("APatch", ignoreCase = true) ||
            combined.contains("root access", ignoreCase = true)
        return if (tail.isBlank()) {
            "$base\n$hint"
        } else if (hasHint) {
            combined
        } else {
            "$base\n$hint\n\nLast engine output:\n$tail"
        }
    }

    /** Reads the last [maxBytes] of engine-data/engine.log for the logs viewer. */
    fun readLogTail(context: Context, maxBytes: Int = 64 * 1024): String = runCatching {
        val file = File(context.filesDir, "engine-data/$LOG_NAME")
        if (!file.exists() || !file.isFile) return@runCatching ""
        java.io.RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val start = (length - maxBytes.coerceAtLeast(1024)).coerceAtLeast(0L)
            raf.seek(start)
            val bytes = ByteArray((length - start).toInt().coerceAtLeast(0))
            raf.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
    }.getOrDefault("")

    private fun readPidFile(file: File): Int? = runCatching {
        if (!file.exists()) return@runCatching null
        file.readText().trim().toIntOrNull()?.takeIf { it > 1 }
    }.getOrNull()

    private fun killRootd(p: Process?, pid: Int?, handshake: Handshake?, fixtureMode: Boolean = false) {
        val targetPid = pid ?: handshake?.pid
        if (fixtureMode) {
            if (handshake != null) runCatching { EngineApi(handshake).shutdown() }
        } else if (targetPid != null && targetPid > 1 && targetPid != android.os.Process.myPid()) {
            suKill(targetPid, force = false)
            val waitUntil = System.currentTimeMillis() + 4_000
            while (System.currentTimeMillis() < waitUntil) {
                if (!isProcessAlive(targetPid)) break
                Thread.sleep(100)
            }
            if (isProcessAlive(targetPid)) suKill(targetPid, force = true)
        }
        if (p != null) {
            runCatching { p.destroy() }
            runCatching {
                if (!p.waitFor(3, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(2, TimeUnit.SECONDS)
                }
            }
            if (process === p) process = null
        }
        runCatching {
            val ctx = requireContext()
            File(ctx.filesDir, "engine-data/$HANDSHAKE_NAME").delete()
            File(ctx.filesDir, "engine-data/$PID_NAME").delete()
        }
    }

    private fun suCommand(shellCommand: String, aospSu: Boolean = useAospSu): List<String> =
        if (aospSu) listOf("su", "0", "sh", "-c", shellCommand)
        else listOf("su", "-c", shellCommand)

    @Volatile
    private var suSyntaxProbed = false

    /**
     * Launches rootd in standalone archive mode (--backup-engine/--restore-engine).
     * Debug fixture builds are started directly as the app uid; real builds go
     * through su using the syntax already discovered by the engine.
     */
    internal fun launchRootdArchive(args: List<String>): Process {
        val ctx = requireContext()
        val paths = RuntimeInstaller.ensure(ctx)
        val rootdArgs = listOf(paths.rootdBinary.absolutePath) + args
        val command = if (paths.uiFixture) {
            rootdArgs
        } else {
            val shellCommand = "exec " + rootdArgs.joinToString(" ") { shQuote(it) }
            suCommand(shellCommand)
        }
        return ProcessBuilder(command).start()
    }

    /** Detects AOSP's `su [uid]` syntax before the engine has ever started. */
    @Synchronized
    internal fun probeSuSyntax() {
        val ctx = requireContext()
        val paths = RuntimeInstaller.ensure(ctx)
        if (paths.uiFixture || useAospSu || suSyntaxProbed) return
        val probe = runCatching {
            ProcessBuilder(suCommand("true", false)).redirectErrorStream(true).start()
        }.getOrNull() ?: return
        val output = StringBuilder()
        val reader = Thread({
            runCatching {
                probe.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> if (output.length < 2048) output.append(line).append('\n') }
                }
            }
        }, "su-probe")
        reader.isDaemon = true
        reader.start()
        val finished = runCatching { probe.waitFor(6, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!finished) {
            probe.destroyForcibly()
            return
        }
        runCatching { reader.join(1000) }
        val code = runCatching { probe.exitValue() }.getOrDefault(-1)
        if (code != 0 && isAospSuSyntaxError(output.toString())) {
            useAospSu = true
        }
        suSyntaxProbed = true
    }

    private fun isAospSuSyntaxError(output: String): Boolean {
        val text = output.lowercase()
        return text.contains("invalid uid/gid '-c'") || text.contains("usage: su [uid")
    }

    private fun isProcessAlive(pid: Int): Boolean = runCatching {
        val proc = ProcessBuilder(suCommand("test -d /proc/$pid"))
            .redirectErrorStream(true)
            .start()
        val done = proc.waitFor(3, TimeUnit.SECONDS)
        if (!done) {
            proc.destroyForcibly()
            return@runCatching true
        }
        proc.exitValue() == 0
    }.getOrDefault(true)

    private fun suKill(pid: Int, force: Boolean) {
        if (pid <= 1 || pid == android.os.Process.myPid()) return
        val signal = if (force) "KILL" else "TERM"
        val cmd = "kill -$signal $pid 2>/dev/null || true"
        runCatching {
            val proc = ProcessBuilder(suCommand(cmd))
                .redirectErrorStream(true)
                .start()
            if (!proc.waitFor(5, TimeUnit.SECONDS)) proc.destroyForcibly()
        }
    }

    private fun killProcessLocked() {
        val p = process ?: return
        process = null
        runCatching { p.destroy() }
        try {
            if (!p.waitFor(4, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                p.waitFor(2, TimeUnit.SECONDS)
            }
        } catch (_: InterruptedException) {
            p.destroyForcibly()
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
            runCatching { p.destroyForcibly() }
        }
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"
}
