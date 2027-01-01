package com.github.yeicor.dockerdroid

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceArchiveTest {
    private fun tempDir(prefix: String): File =
        File(Files.createTempDirectory("$prefix-${UUID.randomUUID()}").toFile(), "root").also {
            if (!it.mkdirs()) error("Could not create $it")
        }

    private fun cleanup(vararg roots: File) {
        roots.forEach { WorkspaceArchive.deleteTree(it) }
        roots.forEach { it.parentFile?.delete() }
    }

    @Test
    fun normalizesEntryPathsSafely() {
        assertEquals("a/b", WorkspaceArchive.normalizeEntry("./a//b"))
        assertEquals("file.txt", WorkspaceArchive.normalizeEntry("file.txt"))
        assertNull(WorkspaceArchive.normalizeEntry("./"))
        assertNull(WorkspaceArchive.normalizeEntry("."))
        for (bad in listOf("../escape", "a/../../escape", "/absolute", "\\windows", "bad\u0000name", "")) {
            assertThrows(IOException::class.java) { WorkspaceArchive.normalizeEntry(bad) }
        }
    }

    @Test
    fun archivesAndExtractsFilesDirectoriesAndLongNames() {
        val source = tempDir("workspace-src")
        val target = tempDir("workspace-dst")
        try {
            val nested = File(source, "projects/app").apply { mkdirs() }
            File(nested, "notes.txt").writeText("hello workspace\n")
            val executable = File(source, "run.sh").apply { writeText("#!/bin/sh\necho hi\n") }
            executable.setExecutable(true, false)
            File(source, "empty").mkdirs()
            val longName = "long-" + "x".repeat(140) + ".txt"
            File(source, longName).writeText("long name content")
            val big = File(source, "big.bin")
            val bigBytes = ByteArray(256 * 1024 + 13) { (it % 251).toByte() }
            big.writeBytes(bigBytes)
            val linkSupported = runCatching {
                Files.createSymbolicLink(File(source, "link.txt").toPath(), java.nio.file.Paths.get("projects/app/notes.txt"))
            }.isSuccess
            val escapedLinkSupported = runCatching {
                Files.createSymbolicLink(File(source, "outer-link").toPath(), java.nio.file.Paths.get("../../outside"))
            }.isSuccess

            val out = ByteArrayOutputStream()
            WorkspaceArchive.write(source, out)
            val result = WorkspaceArchive.extract(ByteArrayInputStream(out.toByteArray()), target)

            assertEquals("hello workspace\n", File(target, "projects/app/notes.txt").readText())
            assertEquals("#!/bin/sh\necho hi\n", File(target, "run.sh").readText())
            assertTrue(File(target, "run.sh").canExecute())
            assertTrue(File(target, "empty").isDirectory)
            assertEquals("long name content", File(target, longName).readText())
            assertTrue(bigBytes.contentEquals(File(target, "big.bin").readBytes()))
            assertTrue(result.files >= 4)
            assertTrue(result.directories >= 2)
            assertTrue(result.bytes >= bigBytes.size.toLong())
            if (linkSupported) {
                assertEquals("projects/app/notes.txt", Files.readSymbolicLink(File(target, "link.txt").toPath()).toString())
            }
            // Symlinks escaping the workspace are skipped on write, never archived.
            if (escapedLinkSupported) {
                assertFalse(Files.exists(File(target, "outer-link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            }
        } finally {
            cleanup(source, target)
        }
    }

    @Test
    fun excludesDestinationFileFromArchive() {
        val source = tempDir("workspace-exclude")
        val target = tempDir("workspace-exclude-dst")
        try {
            File(source, "keep.txt").writeText("keep")
            val backup = File(source, "backup.zip").apply { writeBytes(ByteArray(2048) { 7 }) }
            val out = ByteArrayOutputStream()
            WorkspaceArchive.write(source, out, exclude = backup)
            WorkspaceArchive.extract(ByteArrayInputStream(out.toByteArray()), target)
            assertEquals("keep", File(target, "keep.txt").readText())
            assertFalse(File(target, "backup.zip").exists())
        } finally {
            cleanup(source, target)
        }
    }

    @Test
    fun missingWorkspaceProducesEmptyArchive() {
        val source = File(Files.createTempDirectory("workspace-missing").toFile(), "absent")
        val target = tempDir("workspace-missing-dst")
        try {
            val out = ByteArrayOutputStream()
            WorkspaceArchive.write(source, out)
            val result = WorkspaceArchive.extract(ByteArrayInputStream(out.toByteArray()), target)
            assertEquals(0, result.files)
            assertEquals(0, result.directories)
        } finally {
            cleanup(source, target)
        }
    }

    @Test
    fun rejectsTraversalEntriesWhenExtracting() {
        val target = tempDir("workspace-traversal")
        try {
            val out = ByteArrayOutputStream()
            with(TarWriter(out)) {
                directory("../escape/", 493, 0L)
                finish()
            }
            assertThrows(IOException::class.java) {
                WorkspaceArchive.extract(ByteArrayInputStream(out.toByteArray()), target)
            }
            assertFalse(target.parentFile!!.resolve("escape").exists())
        } finally {
            cleanup(target)
        }
    }

    @Test
    fun rejectsSymlinksEscapingWorkspace() {
        val target = tempDir("workspace-symlink")
        try {
            val out = ByteArrayOutputStream()
            with(TarWriter(out)) {
                symlink("link", "../../outside", 0L)
                finish()
            }
            assertThrows(IOException::class.java) {
                WorkspaceArchive.extract(ByteArrayInputStream(out.toByteArray()), target)
            }
            assertFalse(Files.exists(File(target, "link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        } finally {
            cleanup(target)
        }
    }

    @Test
    fun rejectsExtractionThroughSymlinkParents() {
        val target = tempDir("workspace-symlink-parent")
        try {
            val out = ByteArrayOutputStream()
            with(TarWriter(out)) {
                symlink("dir", "real", 0L)
                file("dir/file.txt", 420, 2L, 0L, ByteArrayInputStream("hi".toByteArray()))
                finish()
            }
            assertThrows(IOException::class.java) {
                WorkspaceArchive.extract(ByteArrayInputStream(out.toByteArray()), target)
            }
            assertFalse(File(target, "real/file.txt").exists())
        } finally {
            cleanup(target)
        }
    }

    @Test
    fun tarReaderValidatesChecksumsAndSupportsLongMetadata() {
        val out = ByteArrayOutputStream()
        val longName = "a".repeat(150) + ".txt"
        with(TarWriter(out)) {
            file(longName, 420, 3L, 0L, ByteArrayInputStream("abc".toByteArray()))
            finish()
        }
        val bytes = out.toByteArray()
        TarReader(ByteArrayInputStream(bytes)).useReader { entry ->
            assertEquals(longName, entry.name)
            assertEquals('0', entry.type)
            assertEquals(3L, entry.size)
        }

        // Corrupting a header byte must fail checksum validation.
        val corrupt = bytes.copyOf()
        corrupt[0] = 'z'.code.toByte()
        assertThrows(IOException::class.java) {
            val reader = TarReader(ByteArrayInputStream(corrupt))
            reader.next()
        }
    }

    private fun TarReader.useReader(block: (TarEntry) -> Unit) {
        val first = next() ?: error("missing entry")
        block(first)
    }
}
