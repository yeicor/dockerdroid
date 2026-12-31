package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Test

class ContainerArchiveTest {
    @Test
    fun buildsSafeSuggestedArchiveNames() {
        assertEquals("web-root.tar", containerArchiveFileName("web", "/"))
        assertEquals("web-hosts.tar", containerArchiveFileName("web", "/etc/hosts"))
        assertEquals("web-data.tar", containerArchiveFileName("web", "/app/data/"))
        assertEquals("bad_name-file_1.tar", containerArchiveFileName("bad name!", "/tmp/file 1"))
        assertEquals("container-root.tar", containerArchiveFileName("", "/"))
    }
}
