package com.github.yeicor.dockerdroid

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupModelsTest {
    private val sampleManifest = BackupManifest(
        createdAt = 1_767_225_600_000L,
        appVersion = "0.0.1",
        versionCode = 5L,
        engineIncluded = true,
        workspaceIncluded = true,
        workspaceRoot = "/storage/emulated/0/Android/data/com.github.yeicor.dockerdroid/files/workspaces",
        engineRuntimeDir = "/data/user/0/com.github.yeicor.dockerdroid/files/docker-engine",
    )

    @Test
    fun manifestRoundTrips() {
        val parsed = parseBackupManifest(sampleManifest.toJson())
        assertEquals(sampleManifest, parsed)
        assertEquals(BACKUP_FORMAT, parsed.format)
        assertEquals(BACKUP_SCHEMA, parsed.schema)
        assertTrue(parsed.engineIncluded)
        assertTrue(parsed.workspaceIncluded)
        assertEquals(sampleManifest.engineRuntimeDir, parsed.engineRuntimeDir)
    }

    @Test
    fun manifestWithoutWorkspaceNeedsNoWorkspaceRoot() {
        val manifest = BackupManifest(
            createdAt = 1234L,
            appVersion = "0.0.2",
            versionCode = 6L,
            engineIncluded = true,
            workspaceIncluded = false,
            workspaceRoot = "",
        )
        assertEquals(manifest, parseBackupManifest(manifest.toJson()))
    }

    @Test
    fun rejectsInvalidManifest() {
        assertThrows(IOException::class.java) { parseBackupManifest("not json") }
        assertThrows(IOException::class.java) {
            parseBackupManifest(sampleManifest.toJson().replace(BACKUP_FORMAT, "other-backup"))
        }
        assertThrows(IOException::class.java) {
            parseBackupManifest(sampleManifest.toJson().replace("\"schema\": 1", "\"schema\": 2"))
        }
        assertThrows(IOException::class.java) {
            parseBackupManifest(sampleManifest.toJson().replace("\"createdAt\": 1767225600000", "\"createdAt\": 0"))
        }
        assertThrows(IOException::class.java) {
            parseBackupManifest(
                sampleManifest.toJson().replace(
                    "\"workspaceRoot\": \"/storage/emulated/0/Android/data/com.github.yeicor.dockerdroid/files/workspaces\"",
                    "\"workspaceRoot\": \"\"",
                )
            )
        }
        assertThrows(IOException::class.java) {
            parseBackupManifest(sampleManifest.toJson().replace("\"versionCode\": 5", "\"versionCode\": -1"))
        }
        assertThrows(IOException::class.java) {
            parseBackupManifest(
                sampleManifest.toJson().replace(
                    "\"engineRuntimeDir\": \"/data/user/0/com.github.yeicor.dockerdroid/files/docker-engine\"",
                    "\"engineRuntimeDir\": \"bad\\u0000path\"",
                )
            )
        }
    }

    @Test
    fun backupFileNameUsesUtcLocalTimestampFormat() {
        val name = backupFileName(1_767_225_600_000L)
        assertTrue(name.startsWith("dockerdroid-backup-"))
        assertTrue(name.endsWith(".zip"))
        assertTrue(name.matches(Regex("""dockerdroid-backup-\d{8}-\d{6}\.zip""")))
    }

    @Test
    fun parsesTypedSettingsBackupAndDropsTransientEntries() {
        val json = """
            {
              "schema": 1,
              "entries": {
                "auto_start": {"type": "boolean", "value": false},
                "terminal_font_size": {"type": "int", "value": 14},
                "last_backup_at": {"type": "long", "value": 123},
                "workspace_root": {"type": "string", "value": "/old/workspaces"},
                "dns": {"type": "string", "value": "1.1.1.1"},
                "hidden_things": {"type": "string_set", "value": ["a", "b"]}
              }
            }
        """.trimIndent()
        val parsed = AppPrefs.parseSettingsJson(json)
        assertEquals(false, parsed["auto_start"])
        assertEquals(14, parsed["terminal_font_size"])
        assertEquals("/old/workspaces", parsed["workspace_root"])
        assertEquals("1.1.1.1", parsed["dns"])
        assertEquals(setOf("a", "b"), parsed["hidden_things"])
        assertFalse(parsed.containsKey("last_backup_at"))
    }

    @Test
    fun rejectsInvalidSettingsBackup() {
        assertThrows(IOException::class.java) { AppPrefs.parseSettingsJson("not json") }
        assertThrows(IOException::class.java) {
            AppPrefs.parseSettingsJson("""{"schema":2,"entries":{}}""")
        }
        assertThrows(IOException::class.java) {
            AppPrefs.parseSettingsJson("""{"schema":1}""")
        }
        assertThrows(IOException::class.java) {
            AppPrefs.parseSettingsJson(
                """{"schema":1,"entries":{"auto_start":{"type":"boolean","value":"yes"}}}"""
            )
        }
        assertThrows(IOException::class.java) {
            AppPrefs.parseSettingsJson(
                """{"schema":1,"entries":{"auto_start":{"type":"weird","value":1}}}"""
            )
        }
    }

    @Test
    fun remapsWorkspaceSettingsButLeavesOtherSettingsAlone() {
        val remap = "/old/workspaces" to "/new/workspaces"
        assertEquals(
            "/new/workspaces",
            AppPrefs.remapSettingValue("workspace_root", "/old/workspaces", remap),
        )
        assertEquals(
            "/new/workspaces/opencode",
            AppPrefs.remapSettingValue("opencode_workspace", "/old/workspaces/opencode", remap),
        )
        assertEquals(
            "/new/workspaces/assistant/project",
            AppPrefs.remapSettingValue(
                "assistant_claude_workspace",
                "/old/workspaces/assistant/project",
                remap,
            ),
        )
        assertEquals(
            "/somewhere/else",
            AppPrefs.remapSettingValue("assistant_claude_workspace", "/somewhere/else", remap),
        )
        assertEquals(
            "/old/workspaces-extra",
            AppPrefs.remapWorkspacePath("/old/workspaces-extra", remap.first, remap.second),
        )
        assertEquals(
            "/old/workspaces",
            AppPrefs.remapSettingValue("dns", "/old/workspaces", remap),
        )
        assertEquals(
            "/old/workspaces",
            AppPrefs.remapSettingValue("workspace_root", "/old/workspaces", null),
        )
    }
}
