package io.dockerdroid.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DockerInputsTest {
    @Test
    fun buildsSafeArchiveFileNames() {
        assertEquals("image-ghcr.io_org_app_1.0.tar", archiveFileName("image", "ghcr.io/org/app:1.0"))
        assertEquals("container-my_container.tar", archiveFileName("container", "  /my container  "))
        assertEquals("image-archive.tar", archiveFileName("image", "///"))
        val long = archiveFileName("image", "a".repeat(120))
        assertEquals("image-" + "a".repeat(80) + ".tar", long)
    }

    @Test
    fun splitsQuotedCommandTokens() {
        assertEquals(
            listOf("/bin/sh", "-c", "echo hello && ls"),
            splitCommandTokens("""/bin/sh -c "echo hello && ls""""),
        )
        assertEquals(
            listOf("printf", "%s", "a b"),
            splitCommandTokens("printf '%s' 'a b'"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            splitCommandTokens("""echo "unterminated""")
        }
    }

    @Test
    fun parsesKeyValueLines() {
        assertEquals(
            mapOf("A" to "1", "B" to "two words"),
            parseKeyValueLines("A=1\nB=two words\n", "Environment"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            parseKeyValueLines("missing-separator", "Environment")
        }
    }
}
