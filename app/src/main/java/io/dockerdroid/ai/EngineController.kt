package io.dockerdroid.ai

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
 * Owns the dockerdroid-engine daemon child process. The daemon exposes a
 * token-protected loopback HTTP API (handshake in engine-data/engine.json) and
 * an unauthenticated Unix socket bind-mounted at /var/run/docker.sock inside
 * every container.
 */
object EngineController {
    val status = MutableStateFlow<EngineStatus>(EngineStatus.Stopped)

    @Volatile
    var lastLog: String = ""
        private set

    @Volatile
    private var process: Process? = null
    private var appContext: Context? = null
    private val lifecycleLock = Any()

    fun init(ctx: Context) {
        if (appContext == null) appContext = ctx.applicationContext
    }

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("EngineController.init() was not called")

    fun startAsync() {
        Thread({ runCatching { startBlocking() } }, "engine-start").start()
    }

    fun stopAsync() {
        Thread({ runCatching { stopBlocking() } }, "engine-stop").start()
    }

    fun startBlocking() {
        synchronized(lifecycleLock) {
        val ctx = requireContext()
        val existing = process
        if (existing != null && existing.isAlive && status.value is EngineStatus.Running) {
            return
        }
        status.value = EngineStatus.Starting
        lastLog = ""
        var started: Process? = null
        try {
            val paths = RuntimeInstaller.ensure(ctx)
            killProcessLocked()
            val handshakeFile = File(paths.dataDir, "engine.json")
            if (handshakeFile.exists()) handshakeFile.delete()
            val logFile = File(paths.dataDir, "engine.log")
            val command = mutableListOf(
                paths.engineBinary.absolutePath,
                "serve",
                "--data-dir", paths.dataDir.absolutePath,
                "--runtime-dir", paths.runtimeDir.absolutePath,
                "--tmp-dir", paths.tmpDir.absolutePath,
                "--socket", paths.socket.absolutePath,
                "--listen", "127.0.0.1:0",
                "--engine-binary", paths.engineBinary.absolutePath,
            )
            val dns = AppPrefs.dns(ctx)
            if (dns.isNotBlank()) {
                command.add("--dns")
                command.add(dns)
            }
            val pb = ProcessBuilder(command)
            pb.redirectErrorStream(true)
            pb.environment()["HOME"] = ctx.filesDir.absolutePath
            pb.environment()["TMPDIR"] = paths.tmpDir.absolutePath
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
                    if (current !is EngineStatus.Stopping && current !is EngineStatus.Stopped) {
                        val tail = lastLog.takeLast(900)
                        status.value = EngineStatus.Error(
                            "Engine process exited with code $code." + if (tail.isBlank()) "" else "\n$tail"
                        )
                    }
                }
            }, "engine-monitor").start()

            val deadline = System.currentTimeMillis() + 25_000
            var handshake: Handshake? = null
            while (System.currentTimeMillis() < deadline) {
                if (!p.isAlive) {
                    throw IOException("Engine exited during startup with code ${p.exitValue()}")
                }
                if (handshakeFile.exists()) {
                    val parsed = runCatching { EngineApi.readHandshake(handshakeFile) }.getOrNull()
                    if (parsed != null && parsed.pid > 0 && parsed.listenAddr.isNotBlank()) {
                        handshake = parsed
                        break
                    }
                }
                Thread.sleep(100)
            }
            if (handshake == null) {
                throw IOException("Timed out waiting for engine handshake (${handshakeFile.absolutePath})")
            }
            // Verify the authenticated loopback API is actually reachable.
            val api = EngineApi(handshake)
            val info = api.info()
            if (info.architecture.isBlank()) {
                throw IOException("Engine returned unexpected diagnostics payload")
            }
            status.value = EngineStatus.Running(handshake)
        } catch (t: Throwable) {
            killProcessLocked()
            if (started != null) started = null
            val tail = lastLog.takeLast(900)
            val base = t.message ?: t.toString()
            status.value = EngineStatus.Error(
                if (tail.isNotBlank() && !base.contains(tail)) "$base\n$tail" else base
            )
        }
        }
    }

    fun stopBlocking() {
        synchronized(lifecycleLock) {
        status.value = EngineStatus.Stopping
        killProcessLocked()
        try {
            val ctx = requireContext()
            val hs = File(ctx.filesDir, "engine-data/engine.json")
            if (hs.exists()) hs.delete()
        } catch (_: Throwable) {
        }
        status.value = EngineStatus.Stopped
        }
    }

    /** Best-effort non-blocking stop used from Service.onDestroy. */
    fun stopFast() {
        val p = process
        process = null
        runCatching { p?.destroy() }
        status.value = EngineStatus.Stopped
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
}
