package io.dockerdroid.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTest {
    @Test
    fun buildsTuiPromptsWithTaskAndResourceContext() {
        assertNull(buildAssistantTuiPrompt("   ", null, null))

        val contextFile = "/workspace/opencode/.dockerdroid/assistant-context.md"
        val taskPrompt = buildAssistantTuiPrompt(
            "Restart the nginx container\nand check its logs",
            contextFile,
            "### Container\n- Name: web",
        )!!
        assertTrue(taskPrompt.startsWith("Restart the nginx container\nand check its logs"))
        assertTrue(taskPrompt.contains(contextFile))

        val resourcePrompt = buildAssistantTuiPrompt("", contextFile, "### Container\n- Name: web")!!
        assertTrue(resourcePrompt.startsWith("Read the DockerDroid context file `$contextFile`"))

        val inlineFallback = buildAssistantTuiPrompt("", null, "### Container\n- Name: web")!!
        assertTrue(inlineFallback.contains("### Container"))
        assertTrue(inlineFallback.contains("- Name: web"))
    }

    @Test
    fun injectsPromptIntoProviderCommands() {
        val opencode = AssistantPresets.forProvider(AssistantProvider.OPENCODE)!!
        assertEquals(AppPrefs.DEFAULT_OPENCODE_IMAGE, opencode.defaultImage)
        assertEquals("ghcr.io/anomalyco/opencode:latest", opencode.defaultImage)
        assertEquals(listOf("opencode"), assistantTuiCommand(opencode, null))
        assertEquals(listOf("opencode"), assistantTuiCommand(opencode, "  "))
        assertEquals(
            listOf("opencode", "--prompt=Fix nginx\nline two"),
            assistantTuiCommand(opencode, " Fix nginx\nline two "),
        )

        val codex = AssistantPresets.forProvider(AssistantProvider.CODEX)!!
        assertTrue(codex.defaultImage.endsWith(":latest"))
        assertEquals(listOf("codex", "--", "Review"), assistantTuiCommand(codex, "Review"))

        val claude = AssistantPresets.forProvider(AssistantProvider.CLAUDE)!!
        assertEquals("node:latest", claude.defaultImage)
        assertTrue(claude.tuiCmd.last() == "claude")
        assertEquals(
            claude.tuiCmd + listOf("--", "Review"),
            assistantTuiCommand(claude, "Review"),
        )
    }
}
