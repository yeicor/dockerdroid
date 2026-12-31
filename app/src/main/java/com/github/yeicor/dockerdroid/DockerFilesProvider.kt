package com.github.yeicor.dockerdroid

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.StrictMode
import android.os.storage.StorageManager
import android.util.Log
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Exposes Docker named volumes, running container filesystems, and the shared
 * workspace to Android's Storage Access Framework. Listing and metadata come
 * from rootd's authenticated file API; file contents are served on demand with
 * range reads and copy-on-write uploads, so Docker storage stays private inside
 * app storage and nothing is exported to shared storage. Managed Compose files
 * remain reachable through the /compose virtual path in the in-app browser and
 * file API, but are not registered as a separate SAF root.
 */
class DockerFilesProvider : DocumentsProvider() {
    private val authority: String
        get() = (context?.packageName ?: "com.github.yeicor.dockerdroid") + ".documents"

    private val apiExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread({
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
                runnable.run()
            }, "dockerdroid-saf-api")
        }
    }

    private val proxyHandler: Handler by lazy {
        val thread = object : HandlerThread("dockerdroid-saf") {
            override fun onLooperPrepared() {
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
            }
        }
        thread.start()
        Handler(thread.looper)
    }

    /**
     * DocumentsProvider callbacks can arrive on the main thread, where Android
     * rejects the provider's loopback network calls. Run all file API work on a
     * dedicated worker with StrictMode relaxed and rethrow the original cause.
     */
    private fun <T> onApiThread(block: () -> T): T {
        val future = apiExecutor.submit(Callable { block() })
        return try {
            future.get()
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            if (cause is Error) throw cause
            throw cause
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw FileNotFoundException("Docker file access was interrupted").apply { initCause(e) }
        }
    }

    override fun onCreate(): Boolean {
        context?.let { EngineController.init(it.applicationContext) }
        return true
    }

    private fun providerContext(): Context =
        context ?: throw FileNotFoundException("DockerDroid file provider is unavailable")

    private fun api(): EngineApi {
        val ctx = providerContext()
        val handshakeFile = File(ctx.filesDir, "engine-data/engine.json")
        if (!handshakeFile.isFile) {
            throw FileNotFoundException("Docker engine is not running")
        }
        val handshake = try {
            EngineApi.readHandshake(handshakeFile)
        } catch (e: Exception) {
            throw FileNotFoundException("Docker engine handshake is unavailable")
        }
        if (handshake.listenAddr.isBlank() || handshake.token.isBlank() || handshake.pid <= 0) {
            throw FileNotFoundException("Docker engine is not running")
        }
        return EngineApi(handshake)
    }

    private fun encodeDocumentId(virtualPath: String): String =
        encodeDockerDocumentId(virtualPath)

    private fun decodeDocumentId(documentId: String): String {
        val virtualPath = try {
            String(
                Base64.decode(documentId, Base64.URL_SAFE or Base64.NO_WRAP),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            throw FileNotFoundException("Invalid document id")
        }
        if (!virtualPath.startsWith("/") || virtualPath.contains('\u0000')) {
            throw FileNotFoundException("Invalid document id")
        }
        return virtualPath
    }

    private fun fileError(e: Exception): FileNotFoundException {
        if (e is FileNotFoundException && !e.message.isNullOrBlank()) return e
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return FileNotFoundException("Docker file access failed: $detail").apply { initCause(e) }
    }

    private fun safeDisplayName(displayName: String): String {
        if (displayName.isEmpty() || displayName.contains('/') || displayName.contains('\u0000') ||
            displayName == "." || displayName == ".."
        ) {
            throw FileNotFoundException("Invalid file name")
        }
        return displayName
    }

    private fun joinPath(parent: String, name: String): String =
        if (parent == "/") "/$name" else "${parent.trimEnd('/')}/$name"

    private fun parentPath(path: String): String = parentDockerPath(path)

    private fun mimeType(entry: DockerFileEntry): String {
        if (entry.isDir) return Document.MIME_TYPE_DIR
        val ext = entry.name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun isSharedRootPath(path: String): Boolean {
        if (path == "/" || path == "/volumes" || path == "/containers" || path == "/compose" || path == "/workspace") return true
        for (prefix in listOf("/volumes/", "/containers/")) {
            if (path.startsWith(prefix)) {
                val rest = path.removePrefix(prefix)
                if (rest.isNotEmpty() && !rest.contains('/')) return true
            }
        }
        return false
    }

    private fun documentFlags(entry: DockerFileEntry): Int {
        if (isSharedRootPath(entry.path)) {
            return if (entry.isDir) Document.FLAG_DIR_SUPPORTS_CREATE else 0
        }
        return if (entry.isDir) {
            Document.FLAG_DIR_SUPPORTS_CREATE or
                Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or
                Document.FLAG_SUPPORTS_MOVE
        } else {
            Document.FLAG_SUPPORTS_WRITE or
                Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or
                Document.FLAG_SUPPORTS_MOVE
        }
    }

    private fun buildRootCursor(projection: Array<out String>?, roots: List<DockerFileRoot>, availableBytes: Long): Cursor {
        val columns = projection ?: DEFAULT_ROOT_COLUMNS
        val cursor = MatrixCursor(columns)
        for (root in roots) {
            val row = arrayOfNulls<Any>(columns.size)
            for ((i, column) in columns.withIndex()) {
                row[i] = when (column) {
                    Root.COLUMN_ROOT_ID -> root.id
                    Root.COLUMN_DOCUMENT_ID -> encodeDocumentId(root.documentId)
                    Root.COLUMN_TITLE -> root.title
                    Root.COLUMN_SUMMARY -> root.summary
                    Root.COLUMN_FLAGS -> Root.FLAG_LOCAL_ONLY or
                        Root.FLAG_SUPPORTS_CREATE or
                        Root.FLAG_SUPPORTS_IS_CHILD
                    Root.COLUMN_ICON -> R.drawable.ic_launcher
                    Root.COLUMN_AVAILABLE_BYTES -> availableBytes
                    else -> null
                }
            }
            cursor.addRow(row)
        }
        return cursor
    }

    private fun buildDocumentCursor(projection: Array<out String>?, entries: List<DockerFileEntry>): Cursor {
        val columns = projection ?: DEFAULT_DOCUMENT_COLUMNS
        val cursor = MatrixCursor(columns)
        for (entry in entries) {
            val row = arrayOfNulls<Any>(columns.size)
            for ((i, column) in columns.withIndex()) {
                row[i] = when (column) {
                    Document.COLUMN_DOCUMENT_ID -> encodeDocumentId(entry.path)
                    Document.COLUMN_DISPLAY_NAME -> entry.name
                    Document.COLUMN_MIME_TYPE -> mimeType(entry)
                    Document.COLUMN_SIZE -> if (entry.isDir) null else entry.size
                    Document.COLUMN_LAST_MODIFIED -> if (entry.mtime > 0) entry.mtime else null
                    Document.COLUMN_FLAGS -> documentFlags(entry)
                    Document.COLUMN_ICON -> null
                    else -> null
                }
            }
            cursor.addRow(row)
        }
        return cursor
    }

    private fun fallbackRoots(engineHint: String): List<DockerFileRoot> = listOf(
        DockerFileRoot("volumes", "Docker volumes", engineHint, "/volumes"),
        DockerFileRoot("containers", "Running containers", engineHint, "/containers"),
        DockerFileRoot("workspace", "Workspace", engineHint, "/workspace"),
    )

    override fun queryRoots(projection: Array<out String>?): Cursor = onApiThread {
        val ctx = providerContext()
        val available = runCatching {
            android.os.StatFs(ctx.filesDir.path).availableBytes
        }.getOrDefault(0L)
        val roots = try {
            api().fileRoots().ifEmpty { fallbackRoots("Docker engine returned no file roots") }
        } catch (_: Exception) {
            fallbackRoots("Start the Docker engine in DockerDroid")
        }
        buildRootCursor(projection, roots, available).apply {
            runCatching {
                setNotificationUri(
                    providerContext().contentResolver,
                    DocumentsContract.buildRootsUri(authority),
                )
            }
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = onApiThread {
        val path = decodeDocumentId(documentId)
        try {
            val entry = api().statFile(path)
            buildDocumentCursor(projection, listOf(entry)).apply {
                runCatching {
                    setNotificationUri(
                        providerContext().contentResolver,
                        DocumentsContract.buildDocumentUri(authority, documentId),
                    )
                }
            }
        } catch (e: Exception) {
            throw fileError(e)
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor = onApiThread {
        val parentPath = decodeDocumentId(parentDocumentId)
        try {
            val entries = api().listFiles(parentPath)
            buildDocumentCursor(projection, entries).apply {
                runCatching {
                    setNotificationUri(
                        providerContext().contentResolver,
                        DocumentsContract.buildChildDocumentsUri(authority, parentDocumentId),
                    )
                }
            }
        } catch (e: Exception) {
            throw fileError(e)
        }
    }

    /**
     * Lets DocumentsUI resolve EXTRA_INITIAL_URI deep links such as a volume or
     * running container root into a navigable document stack.
     */
    override fun findDocumentPath(
        parentDocumentId: String?,
        childDocumentId: String,
    ): DocumentsContract.Path = onApiThread {
        val childPath = decodeDocumentId(childDocumentId)
        val roots = try {
            api().fileRoots().ifEmpty { fallbackRoots("Docker engine returned no file roots") }
        } catch (e: FileNotFoundException) {
            throw e
        } catch (_: Exception) {
            fallbackRoots("Start the Docker engine in DockerDroid")
        }
        val root = roots
            .filter { rootEntry ->
                childPath == rootEntry.documentId ||
                    childPath.startsWith(rootEntry.documentId.trimEnd('/') + "/")
            }
            .maxByOrNull { it.documentId.length }
            ?: throw FileNotFoundException("Document is outside DockerDroid roots")
        if (parentDocumentId != null) {
            val parentPath = decodeDocumentId(parentDocumentId)
            val parentMatches = parentPath == root.documentId ||
                childPath == parentPath ||
                childPath.startsWith(parentPath.trimEnd('/') + "/")
            if (!parentMatches) {
                throw FileNotFoundException("Document is not under the requested parent")
            }
        }
        val path = ArrayList<String>()
        path.add(encodeDocumentId(root.documentId))
        val remainder = childPath.removePrefix(root.documentId).trimStart('/')
        if (remainder.isNotEmpty()) {
            var current = root.documentId.trimEnd('/')
            for (segment in remainder.split('/')) {
                if (segment.isEmpty()) continue
                current = joinPath(current, segment)
                path.add(encodeDocumentId(current))
            }
        }
        DocumentsContract.Path(root.id, path)
    }

    override fun getDocumentType(documentId: String): String = onApiThread {
        try {
            val entry = api().statFile(decodeDocumentId(documentId))
            mimeType(entry)
        } catch (_: Exception) {
            "application/octet-stream"
        }
    }

    private data class OpenFlags(
        val read: Boolean,
        val write: Boolean,
        val truncate: Boolean,
        val append: Boolean,
    )

    private fun parseOpenMode(mode: String): OpenFlags {
        val value = mode.trim().lowercase()
        val write = value.contains('w') || value.contains('a') || value.contains('+')
        val read = value.contains('r') || value.contains('+')
        val truncate = value.startsWith("w")
        val append = value.contains('a')
        return OpenFlags(
            read = read || !write,
            write = write,
            truncate = truncate,
            append = append,
        )
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor = onApiThread {
        val ctx = providerContext()
        val path = decodeDocumentId(documentId)
        val flags = parseOpenMode(mode)
        val api = try {
            api()
        } catch (e: FileNotFoundException) {
            throw e
        }
        val entry = try {
            api.statFile(path)
        } catch (e: Exception) {
            throw fileError(e)
        }
        if (entry.isDir) throw FileNotFoundException("Cannot open a directory as a file")

        val storage = ctx.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            ?: throw FileNotFoundException("StorageManager is unavailable")
        val handler = proxyHandler

        if (!flags.write) {
            val size = entry.size
            val callback = object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long = size

                override fun onRead(offset: Long, length: Int, data: ByteArray): Int {
                    val sizeToRead = minOf(length, data.size)
                    if (sizeToRead <= 0) return 0
                    if (offset >= size) return 0
                    return try {
                        api.readFileRange(path, offset, sizeToRead, data)
                    } catch (e: Exception) {
                        Log.w("DockerFilesProvider", "read failed: ${e.javaClass.simpleName}: ${e.message}")
                        throw ErrnoException("onRead", OsConstants.EIO)
                    }
                }

                override fun onRelease() {
                    // Read-only callback holds no resources.
                }
            }
            return@onApiThread storage.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                callback,
                handler,
            )
        }

        val cacheDir = File(ctx.cacheDir, "docker-saf").apply { mkdirs() }
        val local = try {
            File.createTempFile("doc-", ".tmp", cacheDir)
        } catch (e: Exception) {
            throw fileError(e)
        }
        if (!flags.truncate) {
            try {
                api.downloadFile(path, local)
            } catch (e: Exception) {
                local.delete()
                throw fileError(e)
            }
        }
        val raf = try {
            RandomAccessFile(local, "rw")
        } catch (e: Exception) {
            local.delete()
            throw fileError(e)
        }
        if (flags.truncate) {
            try {
                raf.setLength(0)
            } catch (_: Exception) {
            }
        }

        val callback = object : ProxyFileDescriptorCallback() {
            private val lock = Any()
            private var dirty = flags.truncate || flags.append

            private fun uploadLocked() {
                if (!dirty) return
                try {
                    raf.fd.sync()
                } catch (_: Exception) {
                }
                api.uploadFile(path, local)
                dirty = false
                notifyDocumentChanged(path)
                notifyChildrenChanged(parentPath(path))
            }

            override fun onGetSize(): Long = synchronized(lock) {
                try {
                    raf.length()
                } catch (e: Exception) {
                    throw ErrnoException("onGetSize", OsConstants.EIO)
                }
            }

            override fun onRead(offset: Long, length: Int, data: ByteArray): Int = synchronized(lock) {
                val sizeToRead = minOf(length, data.size)
                if (sizeToRead <= 0) return 0
                try {
                    raf.seek(offset)
                    val n = raf.read(data, 0, sizeToRead)
                    if (n < 0) 0 else n
                } catch (e: Exception) {
                    throw ErrnoException("onRead", OsConstants.EIO)
                }
            }

            override fun onWrite(offset: Long, length: Int, data: ByteArray): Int = synchronized(lock) {
                val sizeToWrite = minOf(length, data.size)
                if (sizeToWrite <= 0) return 0
                try {
                    raf.seek(if (flags.append) raf.length() else offset)
                    raf.write(data, 0, sizeToWrite)
                    dirty = true
                    sizeToWrite
                } catch (e: Exception) {
                    throw ErrnoException("onWrite", OsConstants.EIO)
                }
            }

            override fun onFsync() = synchronized(lock) {
                try {
                    uploadLocked()
                } catch (e: Exception) {
                    throw ErrnoException("onFsync", OsConstants.EIO)
                }
            }

            override fun onRelease() {
                synchronized(lock) {
                    try {
                        if (dirty) uploadLocked()
                    } catch (e: Exception) {
                        Log.w("DockerFilesProvider", "upload failed: ${e.javaClass.simpleName}: ${e.message}")
                    } finally {
                        runCatching { raf.close() }
                        local.delete()
                    }
                }
            }
        }
        try {
            storage.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_WRITE,
                callback,
                handler,
            )
        } catch (e: Exception) {
            runCatching { raf.close() }
            local.delete()
            throw fileError(e)
        }
    }

    /**
     * DocumentsUI observes the child-documents URI of the directory it is
     * displaying, not the directory's document URI. Notify both so the current
     * folder reloads and metadata observers on the folder also update.
     */
    private fun notifyChildrenChanged(parentPath: String) {
        val ctx = context ?: return
        val parentId = encodeDocumentId(parentPath)
        runCatching {
            val resolver = ctx.contentResolver
            val childUri = DocumentsContract.buildChildDocumentsUri(authority, parentId)
            val docUri = DocumentsContract.buildDocumentUri(authority, parentId)
            resolver.notifyChange(childUri, null)
            resolver.notifyChange(docUri, null)
        }.onFailure {
            Log.w("DockerFilesProvider", "notifyChildrenChanged failed", it)
        }
    }

    private fun notifyDocumentChanged(path: String) {
        val ctx = context ?: return
        runCatching {
            ctx.contentResolver.notifyChange(
                DocumentsContract.buildDocumentUri(authority, encodeDocumentId(path)),
                null,
            )
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
        onApiThread {
            val parentPath = decodeDocumentId(parentDocumentId)
            val name = safeDisplayName(displayName)
            val newPath = joinPath(parentPath, name)
            try {
                val api = api()
                val entry = if (mimeType == Document.MIME_TYPE_DIR) {
                    api.makeDirectory(newPath)
                } else {
                    api.createEmptyFile(newPath)
                }
                notifyChildrenChanged(parentPath)
                notifyDocumentChanged(entry.path)
                encodeDocumentId(entry.path)
            } catch (e: FileNotFoundException) {
                throw e
            } catch (e: Exception) {
                throw fileError(e)
            }
        }

    override fun deleteDocument(documentId: String) {
        onApiThread {
            val path = decodeDocumentId(documentId)
            val parent = parentPath(path)
            try {
                api().deleteFile(path)
                notifyChildrenChanged(parent)
                notifyDocumentChanged(path)
            } catch (e: Exception) {
                throw fileError(e)
            }
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String = onApiThread {
        val path = decodeDocumentId(documentId)
        val name = safeDisplayName(displayName)
        val parent = parentPath(path)
        val target = joinPath(parent, name)
        try {
            val entry = api().renameFile(path, target)
            notifyChildrenChanged(parent)
            notifyDocumentChanged(path)
            notifyDocumentChanged(entry.path)
            encodeDocumentId(entry.path)
        } catch (e: Exception) {
            throw fileError(e)
        }
    }

    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String?,
        targetParentDocumentId: String,
    ): String? = onApiThread {
        val sourcePath = decodeDocumentId(sourceDocumentId)
        val sourceParent = parentPath(sourcePath)
        val targetParent = decodeDocumentId(targetParentDocumentId)
        val name = safeDisplayName(sourcePath.substringAfterLast('/'))
        val targetPath = joinPath(targetParent, name)
        try {
            val entry = api().renameFile(sourcePath, targetPath)
            notifyChildrenChanged(sourceParent)
            if (targetParent != sourceParent) notifyChildrenChanged(targetParent)
            notifyDocumentChanged(sourcePath)
            notifyDocumentChanged(entry.path)
            encodeDocumentId(entry.path)
        } catch (e: Exception) {
            throw fileError(e)
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = try {
            decodeDocumentId(parentDocumentId)
        } catch (_: Exception) {
            return false
        }
        val child = try {
            decodeDocumentId(documentId)
        } catch (_: Exception) {
            return false
        }
        if (parent == "/") return child.startsWith("/")
        val prefix = parent.trimEnd('/') + "/"
        return child.startsWith(prefix)
    }

    companion object {
        fun parentDockerPath(path: String): String {
            val trimmed = path.trimEnd('/')
            if (trimmed.isEmpty() || trimmed == "/") return "/"
            val slash = trimmed.lastIndexOf('/')
            return if (slash <= 0) "/" else trimmed.substring(0, slash)
        }

        fun encodeDockerDocumentId(virtualPath: String): String =
            Base64.encodeToString(
                virtualPath.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP,
            )

        private val DEFAULT_ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_AVAILABLE_BYTES,
        )

        private val DEFAULT_DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
    }
}
