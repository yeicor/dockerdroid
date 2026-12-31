package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AssistantTest {
    @Test
    fun buildsEditableResourcePromptInline() {
        assertNull(buildResourceAssistantPrompt("   "))

        val prompt = buildResourceAssistantPrompt("### Container\n- Name: web")!!
        assertTrue(prompt.startsWith("DockerDroid resource context:"))
        assertTrue(prompt.contains("### Container\n- Name: web"))
        assertTrue(prompt.contains("Task:"))
        assertFalse(prompt.contains("context file", ignoreCase = true))
    }

    @Test
    fun providerPresetsOpenPlainTuisWithoutPromptFlags() {
        val opencode = AssistantPresets.forProvider(AssistantProvider.OPENCODE)!!
        assertEquals(AppPrefs.DEFAULT_OPENCODE_IMAGE, opencode.defaultImage)
        assertEquals("ghcr.io/anomalyco/opencode:2.7.0", opencode.defaultImage)
        assertTrue(!opencode.defaultImage.endsWith(":latest"))
        assertEquals(listOf("opencode"), opencode.tuiCmd)

        val codex = AssistantPresets.forProvider(AssistantProvider.CODEX)!!
        assertTrue(codex.defaultImage.endsWith(":latest"))
        assertEquals(listOf("codex"), codex.tuiCmd)

        val claude = AssistantPresets.forProvider(AssistantProvider.CLAUDE)!!
        assertEquals("node:latest", claude.defaultImage)
        assertEquals("claude", claude.tuiCmd.last())
        AssistantPresets.selectable.filter { it != AssistantProvider.NONE }.forEach { provider ->
            val preset = AssistantPresets.forProvider(provider)!!
            assertFalse(preset.tuiCmd.any { it.startsWith("--prompt") })
        }
    }

    @Test
    fun mergesManagedGuidanceWithoutLosingUserContent() {
        val existing = "# My rules\n\n- keep me\n"
        val first = mergeAssistantAgentsGuidance(existing, buildAssistantAgentsGuidance("/workspace"))
        assertTrue(first.contains("- keep me"))
        assertTrue(first.contains("linux/arm64"))
        assertTrue(first.contains("projects under `/workspace` are bind-mounted there"))

        val second = mergeAssistantAgentsGuidance(first, buildAssistantAgentsGuidance("/workspace-v2"))
        assertTrue(second.contains("- keep me"))
        assertTrue(second.contains("projects under `/workspace-v2` are bind-mounted there"))
        assertFalse(second.contains("projects under `/workspace` are bind-mounted there"))
        assertEquals(
            1,
            Regex("<!-- dockerdroid:assistant-guidance:start -->").findAll(second).count(),
        )
        assertEquals(
            1,
            Regex("<!-- dockerdroid:assistant-guidance:end -->").findAll(second).count(),
        )
    }

    @Test
    fun addsClaudeAgentsImportWithoutDuplicating() {
        assertEquals("@AGENTS.md\n", ensureClaudeAgentsImport(null))
        assertEquals("@AGENTS.md\n", ensureClaudeAgentsImport("   "))

        val existing = "# My Claude notes\n\n- keep me\n"
        val imported = ensureClaudeAgentsImport(existing)
        assertTrue(imported.startsWith("@AGENTS.md\n\n"))
        assertTrue(imported.contains("# My Claude notes"))
        assertEquals(imported, ensureClaudeAgentsImport(imported))
        assertEquals(
            1,
            Regex("(?m)^\\s*@AGENTS\\.md\\s*$").findAll(imported).count(),
        )
    }

    @Test
    fun writesAgentGuidanceAndClaudeImportInWorkspace() {
        val dir = Files.createTempDirectory("dockerdroid-assistant-test").toFile()
        try {
            val legacyDir = File(dir, ".dockerdroid")
            legacyDir.mkdirs()
            val legacy = File(legacyDir, "assistant-context.md")
            legacy.writeText("stale")
            File(dir, "AGENTS.md").writeText("# Mine\n\n- keep\n")
            File(dir, "CLAUDE.md").writeText("# Claude notes\n")

            val agents = writeAssistantGuidance(dir.absolutePath, "/workspace")
            assertEquals(File(dir, "AGENTS.md").absolutePath, agents.absolutePath)
            val agentsText = agents.readText()
            assertTrue(agentsText.contains("# Mine"))
            assertTrue(agentsText.contains("- keep"))
            assertTrue(agentsText.contains("DockerDroid assistant environment"))
            assertTrue(agentsText.contains("linux/arm64"))
            assertFalse(legacy.exists())
            assertFalse(legacyDir.exists())

            val claude = File(dir, "CLAUDE.md")
            val claudeText = claude.readText()
            assertTrue(claudeText.startsWith("@AGENTS.md\n\n"))
            assertTrue(claudeText.contains("# Claude notes"))

            writeAssistantGuidance(dir.absolutePath, "/workspace")
            assertEquals(
                1,
                Regex("<!-- dockerdroid:assistant-guidance:start -->").findAll(agents.readText()).count(),
            )
            assertEquals(
                1,
                Regex("(?m)^\\s*@AGENTS\\.md\\s*$").findAll(claude.readText()).count(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
