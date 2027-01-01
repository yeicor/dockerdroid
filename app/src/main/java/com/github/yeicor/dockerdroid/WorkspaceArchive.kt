package com.github.yeicor.dockerdroid

import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

data class WorkspaceExtractResult(
    val files: Int,
    val directories: Int,
    val symlinks: Int,
    val skippedSymlinks: Int,
    val bytes: Long,
)

/**
 * Streams workspace files into a tar archive and extracts them into an empty
 * staging directory with traversal and symlink hardening. The caller swaps the
 * completed staging directory into place only after the archive is validated.
 */
internal object WorkspaceArchive {
    fun write(root: File, out: OutputStream, exclude: File? = null) {
        val writer = TarWriter(out)
        if (!root.exists()) {
            writer.finish()
            return
        }
        if (!root.isDirectory) {
            throw IOException("Workspace root is not a directory")
        }
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val excludeRel = exclude?.let { file ->
            val target = file.toPath().toAbsolutePath().normalize()
            if (target != rootPath && target.startsWith(rootPath)) {
                rootPath.relativize(target).toString().replace('\\', '/')
            } else {
                null
            }
        }
        walk(root, "", 0, writer, excludeRel)
        writer.finish()
    }

    private fun walk(
        dir: File,
        relDir: String,
        depth: Int,
        writer: TarWriter,
        excludeRel: String?,
    ) {
        if (depth > MAX_DEPTH) throw IOException("Workspace directory nesting is too deep")
        val children = dir.listFiles()
            ?: throw IOException("Cannot read workspace directory: ${dir.absolutePath}")
        children.sortBy { it.name }
        for (child in children) {
            if (child.name == "." || child.name == "..") continue
            val rel = if (relDir.isEmpty()) child.name else "$relDir/${child.name}"
            if (rel == excludeRel) continue
            val path = child.toPath()
            val attrs = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                continue
            }
            val mtime = attrs.lastModifiedTime().toMillis()
            when {
                attrs.isSymbolicLink -> {
                    val target = runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() ?: continue
                    if (validSymlinkTarget(rel, target)) {
                        writer.symlink(rel, target, mtime)
                    }
                }
                attrs.isDirectory -> {
                    writer.directory(rel, posixMode(path, isDir = true), mtime)
                    walk(child, rel, depth + 1, writer, excludeRel)
                }
                attrs.isRegularFile -> {
                    val size = attrs.size()
                    val mode = posixMode(path, isDir = false)
                    FileInputStream(child).use { input ->
                        writer.file(rel, mode, size, mtime, input)
                    }
                }
            }
        }
    }

    fun extract(
        input: InputStream,
        root: File,
        onBytes: (Long) -> Unit = {},
    ): WorkspaceExtractResult {
        if (!root.isDirectory) throw IOException("Workspace staging directory is missing")
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val reader = TarReader(input)
        var files = 0
        var directories = 0
        var symlinks = 0
        var skippedSymlinks = 0
        var bytes = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val entry = reader.next() ?: break
            val rel = normalizeEntry(entry.name) ?: continue
            val target = rootPath.resolve(rel).normalize()
            if (target == rootPath || !target.startsWith(rootPath)) {
                throw IOException("Archive entry escapes the workspace: ${entry.name}")
            }
            val targetFile = target.toFile()
            when (entry.type) {
                '5' -> {
                    ensureParents(rootPath, target)
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        val attrs = Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        if (attrs.isSymbolicLink || !attrs.isDirectory) {
                            throw IOException("Cannot replace non-directory with a directory: $rel")
                        }
                    } else {
                        Files.createDirectory(target)
                    }
                    applyMode(targetFile, entry.mode, isDir = true)
                    directories++
                }
                '0' -> {
                    if (entry.size < 0) throw IOException("Invalid file size for $rel")
                    ensureParents(rootPath, target)
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        val attrs = Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        if (attrs.isDirectory && !attrs.isSymbolicLink) {
                            throw IOException("Cannot replace directory with a file: $rel")
                        }
                        Files.delete(target)
                    }
                    FileOutputStream(targetFile).use { output ->
                        var left = entry.size
                        while (left > 0) {
                            val read = reader.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (read < 0) throw EOFException("Unexpected end of archive entry: $rel")
                            output.write(buffer, 0, read)
                            left -= read
                            bytes += read
                            onBytes(read.toLong())
                        }
                    }
                    applyMode(targetFile, entry.mode, isDir = false)
                    applyMtime(targetFile, entry.mtimeSeconds)
                    files++
                }
                '2' -> {
                    if (!validSymlinkTarget(rel, entry.linkName)) {
                        throw IOException("Archive symlink escapes the workspace: $rel")
                    }
                    ensureParents(rootPath, target)
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        val attrs = Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        if (attrs.isDirectory && !attrs.isSymbolicLink) {
                            throw IOException("Cannot replace directory with a symlink: $rel")
                        }
                        Files.delete(target)
                    }
                    try {
                        Files.createSymbolicLink(target, java.nio.file.Paths.get(entry.linkName))
                        symlinks++
                    } catch (_: IOException) {
                        skippedSymlinks++
                    } catch (_: UnsupportedOperationException) {
                        skippedSymlinks++
                    }
                }
                else -> throw IOException("Unsupported tar entry type '${entry.type}' for $rel")
            }
        }
        return WorkspaceExtractResult(files, directories, symlinks, skippedSymlinks, bytes)
    }

    fun normalizeEntry(raw: String): String? {
        if (raw.isEmpty() || raw.contains('\u0000')) {
            throw IOException("Invalid archive entry path")
        }
        if (raw.startsWith("/") || raw.startsWith("\\")) {
            throw IOException("Archive entry uses an absolute path: $raw")
        }
        val segments = raw.split('/')
        for (segment in segments) {
            if (segment == "..") throw IOException("Archive entry escapes the workspace: $raw")
        }
        val cleaned = segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
        if (cleaned.isEmpty()) return null
        return cleaned
    }

    private fun ensureParents(rootPath: Path, target: Path) {
        val parent = target.parent ?: throw IOException("Invalid extraction path")
        if (!parent.startsWith(rootPath)) throw IOException("Extraction path escapes staging directory")
        var current = rootPath
        for (segment in rootPath.relativize(parent)) {
            current = current.resolve(segment).normalize()
            if (!current.startsWith(rootPath)) throw IOException("Invalid extraction path")
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attrs.isSymbolicLink) {
                    throw IOException("Refusing to extract through symlink: ${rootPath.relativize(current)}")
                }
                if (!attrs.isDirectory) {
                    throw IOException("Extraction path component is not a directory: ${rootPath.relativize(current)}")
                }
            } else {
                Files.createDirectory(current)
            }
        }
    }

    private fun validSymlinkTarget(rel: String, target: String): Boolean {
        if (target.isEmpty() || target.contains('\u0000')) return false
        if (target.startsWith("/") || target.startsWith("\\") || File(target).isAbsolute) return false
        val parent = rel.substringBeforeLast('/', "")
        val joined = if (parent.isEmpty()) {
            java.nio.file.Paths.get(target)
        } else {
            java.nio.file.Paths.get(parent, target)
        }.normalize().toString().replace('\\', '/')
        return joined.isNotEmpty() && joined != ".." && !joined.startsWith("../")
    }

    private fun posixMode(path: Path, isDir: Boolean): Int {
        val fallback = if (isDir) 493 else if (Files.isExecutable(path)) 493 else 420
        val perms = runCatching {
            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return fallback
        var mode = 0
        for (perm in perms) {
            mode = mode or when (perm) {
                PosixFilePermission.OWNER_READ -> 256
                PosixFilePermission.OWNER_WRITE -> 128
                PosixFilePermission.OWNER_EXECUTE -> 64
                PosixFilePermission.GROUP_READ -> 32
                PosixFilePermission.GROUP_WRITE -> 16
                PosixFilePermission.GROUP_EXECUTE -> 8
                PosixFilePermission.OTHERS_READ -> 4
                PosixFilePermission.OTHERS_WRITE -> 2
                PosixFilePermission.OTHERS_EXECUTE -> 1
            }
        }
        if (mode == 0) return fallback
        return mode
    }

    private fun applyMode(file: File, rawMode: Int, isDir: Boolean) {
        val mode = (rawMode and 511).let {
            if (isDir) it or 448 else it or 384
        }
        val perms = buildSet {
            if (mode and 256 != 0) add(PosixFilePermission.OWNER_READ)
            if (mode and 128 != 0) add(PosixFilePermission.OWNER_WRITE)
            if (mode and 64 != 0) add(PosixFilePermission.OWNER_EXECUTE)
            if (mode and 32 != 0) add(PosixFilePermission.GROUP_READ)
            if (mode and 16 != 0) add(PosixFilePermission.GROUP_WRITE)
            if (mode and 8 != 0) add(PosixFilePermission.GROUP_EXECUTE)
            if (mode and 4 != 0) add(PosixFilePermission.OTHERS_READ)
            if (mode and 2 != 0) add(PosixFilePermission.OTHERS_WRITE)
            if (mode and 1 != 0) add(PosixFilePermission.OTHERS_EXECUTE)
        }
        runCatching { Files.setPosixFilePermissions(file.toPath(), perms) }.onFailure {
            runCatching {
                file.setReadable(mode and 256 != 0, false)
                file.setWritable(mode and 128 != 0, false)
                file.setExecutable(mode and 64 != 0, false)
            }
        }
    }

    private fun applyMtime(file: File, mtimeSeconds: Long) {
        if (mtimeSeconds > 0) {
            runCatching { file.setLastModified(mtimeSeconds * 1000L) }
        }
    }

    fun deleteTree(file: File) {
        val attrs = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return
        if (attrs.isDirectory && !attrs.isSymbolicLink) {
            file.listFiles()?.forEach { deleteTree(it) }
        }
        runCatching { Files.deleteIfExists(file.toPath()) }
    }

    private const val MAX_DEPTH = 256
}
