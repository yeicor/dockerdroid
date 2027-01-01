package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateModelsTest {
    @Test
    fun comparesSemanticVersionsWithOptionalVPrefix() {
        assertEquals(0, compareVersions("v0.0.1", "0.0.1"))
        assertEquals(1, compareVersions("v0.0.2", "0.0.1"))
        assertEquals(-1, compareVersions("0.0.1", "v0.0.2"))
        assertEquals(1, compareVersions("0.1.0", "0.0.9"))
        assertEquals(1, compareVersions("1.0", "0.9.9"))
        assertNull(compareVersions("unknown", "0.0.1"))
        assertEquals(-1, compareVersions("0.0.1", "2.2.0"))
        assertTrue(isNewerVersion("v0.0.2", "0.0.1"))
        assertFalse(isNewerVersion("v0.0.1", "0.0.1"))
        assertFalse(isNewerVersion("v0.0.1", "2.2.0"))
    }

    @Test
    fun prereleaseIsOlderThanFinalRelease() {
        assertTrue(isNewerVersion("v0.0.2", "0.0.2-rc.1"))
        assertFalse(isNewerVersion("v0.0.2-rc.1", "0.0.2"))
        assertTrue(isNewerVersion("v0.0.2-rc.2", "0.0.2-rc.1"))
        assertTrue(isNewerVersion("v0.0.2-rc.1", "0.0.1"))
    }

    @Test
    fun parsesLatestReleaseAndSelectsDockerdroidApk() {
        val json = """
            {
              "tag_name": "v0.0.2",
              "draft": false,
              "prerelease": false,
              "body": "Fixes and improvements",
              "published_at": "2027-01-02T10:00:00Z",
              "html_url": "https://github.com/yeicor/dockerdroid/releases/tag/v0.0.2",
              "assets": [
                {
                  "name": "dockerdroid-v0.0.2.apk",
                  "browser_download_url": "https://example.com/dockerdroid.apk",
                  "size": 12345,
                  "digest": "sha256:${"a".repeat(64)}"
                },
                {
                  "name": "SHA256SUMS-v0.0.2.txt",
                  "browser_download_url": "https://example.com/SHA256SUMS.txt",
                  "size": 100
                }
              ]
            }
        """.trimIndent()
        val release = parseUpdateRelease(json)
        assertNotNull(release)
        release!!
        assertEquals("v0.0.2", release.tag)
        assertEquals("0.0.2", release.version)
        assertEquals("dockerdroid-v0.0.2.apk", release.apk.name)
        assertEquals("https://example.com/dockerdroid.apk", release.apk.url)
        assertEquals(12345L, release.apk.size)
        assertEquals("a".repeat(64), release.apk.sha256)
        assertEquals("SHA256SUMS-v0.0.2.txt", release.checksum?.name)
        assertEquals("Fixes and improvements", release.notes)
    }

    @Test
    fun rejectsDraftPrereleaseAndReleasesWithoutApk() {
        assertNull(
            parseUpdateRelease(
                """{"tag_name":"v0.0.2","draft":true,"assets":[{"name":"dockerdroid-v0.0.2.apk","browser_download_url":"https://example.com/a.apk"}]}"""
            )
        )
        assertNull(
            parseUpdateRelease(
                """{"tag_name":"v0.0.2","prerelease":true,"assets":[{"name":"dockerdroid-v0.0.2.apk","browser_download_url":"https://example.com/a.apk"}]}"""
            )
        )
        assertNull(
            parseUpdateRelease(
                """{"tag_name":"v0.0.2","assets":[{"name":"notes.txt","browser_download_url":"https://example.com/n.txt"}]}"""
            )
        )
        assertNull(parseUpdateRelease("not json"))
    }

    @Test
    fun parsesBinaryAndTextSha256Sums() {
        val expected = "b".repeat(64)
        val text = """
            $expected  dockerdroid-v0.0.2.apk
            ${"c".repeat(64)}  other.bin
        """.trimIndent()
        assertEquals(expected, parseChecksum(text, "dockerdroid-v0.0.2.apk"))
        assertEquals(expected, parseChecksum("$expected *dockerdroid-v0.0.2.apk", "dockerdroid-v0.0.2.apk"))
        assertNull(parseChecksum(text, "other.apk"))
        assertNull(parseChecksum("not-a-hash  dockerdroid-v0.0.2.apk", "dockerdroid-v0.0.2.apk"))
    }

    @Test
    fun explainsGitHub404AsPrivateOrMissingRelease() {
        val message = AppUpdater.describeHttpError(404, "api.github.com", "Not Found")
        assertTrue(message.contains("HTTP 404"))
        assertTrue(message.contains("public"))
        assertTrue(message.contains("published release"))
        assertEquals("rate limited", AppUpdater.describeHttpError(403, "api.github.com", "rate limited"))
        assertEquals("HTTP 500 from codeload.github.com", AppUpdater.describeHttpError(500, "codeload.github.com", null))
    }
}
