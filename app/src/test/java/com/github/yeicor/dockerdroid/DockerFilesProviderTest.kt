package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Test

class DockerFilesProviderTest {
    @Test
    fun resolvesParentDockerPaths() {
        assertEquals("/", DockerFilesProvider.parentDockerPath("/"))
        assertEquals("/", DockerFilesProvider.parentDockerPath("/foo"))
        assertEquals("/foo", DockerFilesProvider.parentDockerPath("/foo/bar"))
        assertEquals("/foo/bar", DockerFilesProvider.parentDockerPath("/foo/bar/baz"))
        assertEquals("/foo", DockerFilesProvider.parentDockerPath("/foo/bar/"))
    }
}
