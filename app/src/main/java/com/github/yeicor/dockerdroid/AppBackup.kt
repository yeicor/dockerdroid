package com.github.yeicor.dockerdroid

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class BackupOperation { BACKUP, RESTORE }

data class AppBackupState(
    val operation: BackupOperation? = null,
    val stage: String = "",
    val bytesDone: Long = 0L,
    val notice: String? = null,
    val warning: String? = null,
    val error: String? = null,
    val restoreGeneration: Int = 0,
) {
    val running: Boolean get() = operation != null
}

data class BackupPreview(
    val manifest: BackupManifest,
    val settingsCount: Int,
)

/**
 * Full offline backup/restore of app settings, workspace files and rootd's
 * privileged Docker engine directory. Engine data is streamed as a tar produced
 * and staged-restored by rootd; the backup itself is a zip stored via SAF.
 */
object AppBackup {
    private const val MAX_MANIFEST_BYTES = 64 * 1024
    private const val MAX_SETTINGS_BYTES = 4 * 1024 * 1024
    private const val ENGINE_STOP_TIMEOUT_MS = 180_000L
    private const val ENGINE_START_TIMEOUT_MS = 180_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(AppBackupState())
    val state: StateFlow<AppBackupState> = _state
    private var job: Job? = null
    private var restoreGeneration = 0

    fun startBackup(context: Context, uri: Uri, includeWorkspace: Boolean) {
        val app = context.applicationContext
        if (job?.isActive == true || _state.value.running) return
        _state.value = AppBackupState(
            operation = BackupOperation.BACKUP,
            stage = "Preparing backup…",
            restoreGeneration = restoreGeneration,
        )
        job = scope.launch {
            try {
                val progress = ProgressReporter { stage, bytes ->
                    _state.value = _state.value.copy(stage = stage, bytesDone = bytes)
                }
                val warning = createBackupBlocking(app, uri, includeWorkspace, progress)
                val name = runCatching { displayNameForUri(app, uri) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "selected backup file"
                AppPrefs.setLastBackupAt(app, System.currentTimeMillis())
                AppPrefs.setLastBackupName(app, name)
                _state.value = AppBackupState(
                    notice = "Backup saved to $name",
                    warning = warning,
                    restoreGeneration = restoreGeneration,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.value = AppBackupState(
                    error = e.message ?: e.toString(),
                    restoreGeneration = restoreGeneration,
                )
            }
        }
    }

    fun startRestore(context: Context, uri: Uri) {
        val app = context.applicationContext
        if (job?.isActive == true || _state.value.running) return
        _state.value = AppBackupState(
            operation = BackupOperation.RESTORE,
            stage = "Preparing restore…",
            restoreGeneration = restoreGeneration,
        )
        job = scope.launch {
            try {
                val progress = ProgressReporter { stage, bytes ->
                    _state.value = _state.value.copy(stage = stage, bytesDone = bytes)
                }
                val warning = restoreBackupBlocking(app, uri, progress)
                val name = runCatching { displayNameForUri(app, uri) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "selected backup file"
                restoreGeneration += 1
                _state.value = AppBackupState(
                    notice = "Restored $name",
                    warning = warning,
                    restoreGeneration = restoreGeneration,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.value = AppBackupState(
                    error = e.message ?: e.toString(),
                    restoreGeneration = restoreGeneration,
                )
            }
        }
    }

    /** Reads and validates the manifest and settings without changing anything. */
    fun inspectBackup(context: Context, uri: Uri): BackupPreview {
        val app = context.applicationContext
        val resolver = app.contentResolver
        val raw = resolver.openInputStream(uri) ?: throw IOException("Could not open the backup file")
        raw.use { input ->
            ZipInputStream(BufferedInputStream(input, 64 * 1024)).use { zip ->
                val first = zip.nextEntry ?: throw IOException("The backup file is empty")
                if (first.name != BACKUP_MANIFEST_ENTRY) {
                    throw IOException("Not a DockerDroid backup (missing manifest)")
                }
                val manifestJson = String(readZipEntryLimited(zip, MAX_MANIFEST_BYTES), Charsets.UTF_8)
                zip.closeEntry()
                val manifest = parseBackupManifest(manifestJson)
                val second = zip.nextEntry ?: throw IOException("The backup is missing app settings")
                if (second.name != BACKUP_SETTINGS_ENTRY) {
                    throw IOException("The backup is missing app settings")
                }
                val settingsJson = String(readZipEntryLimited(zip, MAX_SETTINGS_BYTES), Charsets.UTF_8)
                zip.closeEntry()
                val count = AppPrefs.validateSettingsJson(settingsJson)
                return BackupPreview(manifest = manifest, settingsCount = count)
            }
        }
    }

    private fun createBackupBlocking(
        app: Context,
        uri: Uri,
        includeWorkspace: Boolean,
        progress: ProgressReporter,
    ): String? {
        val paths = RuntimeInstaller.ensure(app)
        val workspaceRoot = File(AppPrefs.workspaceRoot(app)).absoluteFile
        if (includeWorkspace && workspaceRoot.exists()) {
            if (!workspaceRoot.isDirectory || !workspaceRoot.canRead() || workspaceRoot.listFiles() == null) {
                throw IOException(
                    "Workspace root is not readable: ${workspaceRoot.absolutePath}. " +
                        "Grant storage access or disable Include workspace."
                )
            }
        }
        val manifest = BackupManifest(
            createdAt = System.currentTimeMillis(),
            appVersion = appVersionName(app),
            versionCode = appVersionCode(app),
            engineIncluded = true,
            workspaceIncluded = includeWorkspace,
            workspaceRoot = workspaceRoot.absolutePath,
            engineRuntimeDir = paths.engineDir.absolutePath,
        )
        val settingsJson = AppPrefs.exportSettingsJson(app)
        var shouldRestart = false
        var failure: Throwable? = null
        var warning: String? = null
        try {
            shouldRestart = stopEngineForOperation(app, progress)
            progress.setStage("Writing backup file…")
            val pfd = app.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IOException("Could not open the backup destination")
            val destinationFile = runCatching {
                val path = Os.readlink("/proc/self/fd/${pfd.fd}")
                if (path.startsWith("/")) File(path).canonicalFile else null
            }.getOrNull()
            ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { rawOut ->
                ZipOutputStream(BufferedOutputStream(rawOut, 64 * 1024)).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry(BACKUP_MANIFEST_ENTRY))
                    zip.write(manifest.toJson().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    zip.putNextEntry(ZipEntry(BACKUP_SETTINGS_ENTRY))
                    zip.write(settingsJson.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    if (includeWorkspace) {
                        progress.setStage("Archiving workspace…")
                        zip.putNextEntry(ZipEntry(BACKUP_WORKSPACE_ENTRY))
                        val counter = CountingOutputStream(zip) { delta -> progress.addBytes(delta) }
                        WorkspaceArchive.write(workspaceRoot, counter, destinationFile)
                        zip.closeEntry()
                    }

                    progress.setStage("Archiving Docker engine data…")
                    zip.putNextEntry(ZipEntry(BACKUP_ENGINE_ENTRY))
                    streamEngineBackup(app, paths, zip, progress)
                    zip.closeEntry()
                }
            }
            progress.flush()
        } catch (t: Throwable) {
            failure = t
        } finally {
            if (shouldRestart) {
                val restartWarning = startEngineAndWait(app, progress)
                if (restartWarning != null) warning = appendWarning(warning, restartWarning)
            }
        }
        if (failure != null) {
            val base = failure.message ?: failure.toString()
            throw IOException(if (warning != null) "$base\n$warning" else base, failure)
        }
        return warning
    }

    private fun streamEngineBackup(
        app: Context,
        paths: RuntimePaths,
        sink: OutputStream,
        progress: ProgressReporter,
    ) {
        EngineController.probeSuSyntax()
        val proc = EngineController.launchRootdArchive(
            listOf(
                "--app-dir", paths.filesDir.absolutePath,
                "--runtime-dir", paths.engineDir.absolutePath,
                "--backup-engine",
            )
        )
        val stderr = StreamCollector(proc.errorStream)
        try {
            proc.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    sink.write(buffer, 0, read)
                    progress.addBytes(read.toLong())
                }
            }
            runCatching { proc.outputStream.close() }
            val code = proc.waitFor()
            stderr.join()
            if (code != 0) {
                throw IOException("Docker engine backup failed (rootd exit $code): ${stderr.tail()}")
            }
        } catch (t: Throwable) {
            runCatching { proc.destroyForcibly() }
            stderr.join()
            throw t
        }
    }

    private fun restoreBackupBlocking(
        app: Context,
        uri: Uri,
        progress: ProgressReporter,
    ): String? {
        val preview = inspectBackup(app, uri)
        val manifest = preview.manifest
        if (!manifest.engineIncluded) {
            throw IOException("This backup does not include Docker engine data")
        }
        val targetWorkspace = File(AppPrefs.workspaceRoot(app)).absoluteFile
        val previousBackupAt = AppPrefs.lastBackupAt(app)
        val previousBackupName = AppPrefs.lastBackupName(app)

        var shouldRestart = false
        var failure: Throwable? = null
        var warning: String? = null
        var workspaceStage: File? = null
        var workspaceTarget: File? = null
        var extractResult: WorkspaceExtractResult? = null
        var restoredSettings = false
        try {
            if (manifest.workspaceIncluded) {
                validateWorkspaceTarget(app, targetWorkspace)
            }
            shouldRestart = stopEngineForOperation(app, progress)
            val raw = app.contentResolver.openInputStream(uri) ?: throw IOException("Could not open the backup file")
            var settingsJson: String
            raw.use { input ->
                ZipInputStream(BufferedInputStream(input, 64 * 1024)).use { zip ->
                    var entry = zip.nextEntry ?: throw IOException("The backup file is empty")
                    if (entry.name != BACKUP_MANIFEST_ENTRY) throw IOException("Backup manifest is missing")
                    val manifestJson = String(readZipEntryLimited(zip, MAX_MANIFEST_BYTES), Charsets.UTF_8)
                    zip.closeEntry()
                    val parsedManifest = parseBackupManifest(manifestJson)
                    if (!parsedManifest.engineIncluded) {
                        throw IOException("This backup does not include Docker engine data")
                    }
                    entry = zip.nextEntry ?: throw IOException("Backup settings are missing")
                    if (entry.name != BACKUP_SETTINGS_ENTRY) throw IOException("Backup settings are missing")
                    settingsJson = String(readZipEntryLimited(zip, MAX_SETTINGS_BYTES), Charsets.UTF_8)
                    zip.closeEntry()
                    AppPrefs.validateSettingsJson(settingsJson)

                    if (parsedManifest.workspaceIncluded) {
                        entry = zip.nextEntry ?: throw IOException("Backup is missing workspace data")
                        if (entry.name != BACKUP_WORKSPACE_ENTRY) {
                            throw IOException("Unexpected archive entry: ${entry.name}")
                        }
                        progress.setStage("Validating workspace backup…")
                        val stage = createWorkspaceStage(targetWorkspace)
                        workspaceStage = stage
                        try {
                            extractResult = WorkspaceArchive.extract(zip, stage) { delta ->
                                progress.addBytes(delta)
                            }
                            zip.closeEntry()
                        } catch (t: Throwable) {
                            WorkspaceArchive.deleteTree(stage)
                            workspaceStage = null
                            throw t
                        }
                    }

                    entry = zip.nextEntry ?: throw IOException("Backup is missing Docker engine data")
                    if (entry.name != BACKUP_ENGINE_ENTRY) {
                        throw IOException("Expected engine data but found ${entry.name}")
                    }
                    progress.setStage("Restoring Docker engine data…")
                    streamEngineRestore(
                        app = app,
                        zip = zip,
                        progress = progress,
                        oldRuntimeDir = parsedManifest.engineRuntimeDir,
                        oldWorkspaceRoot = parsedManifest.workspaceRoot,
                        newWorkspaceRoot = targetWorkspace.absolutePath,
                    )
                }
            }

            if (manifest.workspaceIncluded && workspaceStage != null) {
                progress.setStage("Installing workspace…")
                swapWorkspaceStage(workspaceStage, targetWorkspace)
                workspaceStage = null
                workspaceTarget = targetWorkspace
                val skipped = extractResult?.skippedSymlinks ?: 0
                if (skipped > 0) {
                    warning = appendWarning(
                        warning,
                        "Skipped $skipped symbolic link(s) not supported by workspace storage."
                    )
                }
            }

            progress.setStage("Restoring app settings…")
            val oldRoot = manifest.workspaceRoot.trim()
            val remap = if (oldRoot.isNotEmpty()) oldRoot to targetWorkspace.absolutePath else null
            AppPrefs.restoreSettingsJson(app, settingsJson, remap)
            restoredSettings = true
            AppPrefs.setLastBackupAt(app, previousBackupAt)
            AppPrefs.setLastBackupName(app, previousBackupName)
            AppPrefs.setLastRestoreAt(app, System.currentTimeMillis())
        } catch (t: Throwable) {
            failure = t
        } finally {
            workspaceStage?.let { WorkspaceArchive.deleteTree(it) }
            if (shouldRestart) {
                val restartWarning = startEngineAndWait(app, progress)
                if (restartWarning != null) warning = appendWarning(warning, restartWarning)
            }
        }
        if (failure != null) {
            val base = failure.message ?: failure.toString()
            throw IOException(if (warning != null) "$base\n$warning" else base, failure)
        }
        return warning
    }

    private fun streamEngineRestore(
        app: Context,
        zip: ZipInputStream,
        progress: ProgressReporter,
        oldRuntimeDir: String,
        oldWorkspaceRoot: String,
        newWorkspaceRoot: String,
    ) {
        val paths = RuntimeInstaller.ensure(app)
        EngineController.probeSuSyntax()
        val args = mutableListOf(
            "--app-dir", paths.filesDir.absolutePath,
            "--runtime-dir", paths.engineDir.absolutePath,
            "--restore-engine",
        )
        if (oldRuntimeDir.isNotBlank()) {
            args += listOf("--rewrite-runtime-from", oldRuntimeDir)
        }
        if (oldWorkspaceRoot.isNotBlank() && newWorkspaceRoot.isNotBlank()) {
            args += listOf(
                "--workspace", newWorkspaceRoot,
                "--rewrite-workspace-from", oldWorkspaceRoot,
            )
        }
        val proc = EngineController.launchRootdArchive(args)
        val stdout = StreamCollector(proc.inputStream)
        val stderr = StreamCollector(proc.errorStream)
        val stdin = proc.outputStream
        var dataOk = false
        try {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = zip.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                stdin.write(buffer, 0, read)
                progress.addBytes(read.toLong())
            }
            // Validate the zip entry CRC before signaling EOF to rootd, otherwise
            // a corrupt archive could be committed by the atomic restore.
            zip.closeEntry()
            dataOk = true
        } catch (t: Throwable) {
            runCatching { proc.destroyForcibly() }
            runCatching { stdin.close() }
            runCatching { proc.waitFor() }
            stdout.join()
            stderr.join()
            throw IOException("Could not read engine data from backup: ${t.message ?: t.toString()}", t)
        } finally {
            if (!dataOk) runCatching { proc.destroyForcibly() }
        }
        runCatching { stdin.close() }
        val code = proc.waitFor()
        stdout.join()
        stderr.join()
        if (code != 0) {
            val detail = stderr.tail().ifBlank { stdout.tail() }
            throw IOException("Docker engine restore failed (rootd exit $code): $detail")
        }
    }

    private fun stopEngineForOperation(app: Context, progress: ProgressReporter): Boolean {
        val initial = EngineController.status.value
        if (initial is EngineStatus.Stopped || initial is EngineStatus.Error) return false
        val shouldRestart = initial is EngineStatus.Running || initial is EngineStatus.Starting
        progress.setStage("Stopping Docker engine…")
        if (initial !is EngineStatus.Stopping) {
            EngineService.stop(app)
        }
        val deadline = System.currentTimeMillis() + ENGINE_STOP_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val current = EngineController.status.value
            if (current is EngineStatus.Stopped || current is EngineStatus.Error) return shouldRestart
            Thread.sleep(150)
        }
        throw IOException("Timed out waiting for the Docker engine to stop")
    }

    private fun startEngineAndWait(app: Context, progress: ProgressReporter): String? {
        progress.setStage("Restarting Docker engine…")
        EngineService.start(app)
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + ENGINE_START_TIMEOUT_MS
        var retries = 0
        var lastStartAt = startedAt
        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            when (val current = EngineController.status.value) {
                is EngineStatus.Running -> return null
                is EngineStatus.Error -> {
                    val message = current.message.lineSequence()
                        .take(3)
                        .joinToString(" ")
                        .take(500)
                    return "The Docker engine did not restart: $message"
                }
                EngineStatus.Stopped -> {
                    // onStartCommand normally switches to Starting almost
                    // immediately. If the service start was dropped (for
                    // example racing with a stop callback), request it again.
                    if (now - lastStartAt >= 5_000L && retries < 2) {
                        retries++
                        lastStartAt = now
                        EngineService.start(app)
                    }
                }
                else -> {}
            }
            Thread.sleep(150)
        }
        return "The Docker engine did not finish restarting; start it from the Engine tab."
    }

    private fun createWorkspaceStage(target: File): File {
        val parent = target.parentFile
            ?: throw IOException("Workspace root has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create workspace parent directory: ${parent.absolutePath}")
        }
        if (!parent.isDirectory) throw IOException("Workspace parent is not a directory: ${parent.absolutePath}")
        val stage = File(parent, ".${target.name}.restore-tmp-${UUID.randomUUID()}")
        if (!stage.mkdirs()) {
            throw IOException("Could not create workspace staging directory")
        }
        return stage
    }

    private fun swapWorkspaceStage(stage: File, target: File) {
        val parent = target.parentFile ?: throw IOException("Workspace root has no parent directory")
        val targetPath = target.toPath()
        val existed = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
        val old = File(parent, ".${target.name}.restore-old-${UUID.randomUUID()}")
        if (existed) {
            if (!target.renameTo(old)) {
                throw IOException("Could not move the current workspace aside")
            }
        }
        if (!stage.renameTo(target)) {
            if (existed) runCatching { old.renameTo(target) }
            throw IOException("Could not install the restored workspace")
        }
        if (existed) WorkspaceArchive.deleteTree(old)
    }

    private fun validateWorkspaceTarget(app: Context, target: File) {
        val normalized = target.toPath().toAbsolutePath().normalize()
        if (normalized.nameCount < 2) throw IOException("Workspace root is invalid")
        val protected = listOfNotNull(
            app.filesDir,
            app.cacheDir,
            app.noBackupFilesDir,
            app.codeCacheDir,
            app.getExternalFilesDir(null),
            runCatching { File(app.applicationInfo.dataDir) }.getOrNull(),
        ).map { it.toPath().toAbsolutePath().normalize() }
        for (path in protected) {
            if (normalized == path || path.startsWith(normalized)) {
                throw IOException("Workspace root cannot replace app storage: ${target.absolutePath}")
            }
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            val attrs = Files.readAttributes(normalized, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isDirectory && !attrs.isSymbolicLink) {
                throw IOException("Workspace root is not a directory: ${target.absolutePath}")
            }
        }
    }

    private fun readZipEntryLimited(zip: ZipInputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) throw IOException("Backup entry is too large")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun appVersionName(app: Context): String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    private fun appVersionCode(app: Context): Long = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }.getOrDefault(0L)

    private fun appendWarning(current: String?, extra: String): String =
        if (current.isNullOrBlank()) extra else "$current\n$extra"

    private class ProgressReporter(private val onUpdate: (String, Long) -> Unit) {
        private var stage = ""
        private var bytes = 0L
        private var lastEmit = 0L

        fun setStage(text: String) {
            stage = text
            bytes = 0L
            lastEmit = System.currentTimeMillis()
            onUpdate(stage, bytes)
        }

        fun addBytes(delta: Long) {
            if (delta <= 0) return
            bytes += delta
            val now = System.currentTimeMillis()
            if (now - lastEmit >= 200L) {
                lastEmit = now
                onUpdate(stage, bytes)
            }
        }

        fun flush() {
            onUpdate(stage, bytes)
        }
    }

    private class CountingOutputStream(
        private val out: OutputStream,
        private val onBytes: (Long) -> Unit,
    ) : OutputStream() {
        override fun write(b: Int) {
            out.write(b)
            onBytes(1L)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            if (len > 0) onBytes(len.toLong())
        }

        override fun flush() = out.flush()
        override fun close() = flush()
    }

    private class StreamCollector(private val stream: InputStream) {
        private val text = StringBuilder()
        private val thread = Thread({
            val buffer = ByteArray(1024)
            runCatching {
                stream.use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        synchronized(text) {
                            text.append(String(buffer, 0, read, Charsets.UTF_8))
                            if (text.length > 8192) text.delete(0, text.length - 8192)
                        }
                    }
                }
            }
        }, "rootd-archive-output")
        init {
            thread.isDaemon = true
            thread.start()
        }

        fun join() {
            runCatching { thread.join(3000) }
        }

        fun tail(): String = synchronized(text) {
            text.toString().trim().takeLast(1500).ifBlank { "no error output" }
        }
    }
}
