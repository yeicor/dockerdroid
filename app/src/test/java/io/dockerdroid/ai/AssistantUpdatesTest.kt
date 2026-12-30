package io.dockerdroid.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantUpdatesTest {
    @Test
    fun parsesImageReferences() {
        val ghcr = parseAssistantImageRef("ghcr.io/anomalyco/opencode:2.6.7")!!
        assertEquals("ghcr.io", ghcr.registry)
        assertEquals("ghcr.io", ghcr.apiHost)
        assertEquals("anomalyco/opencode", ghcr.repository)
        assertEquals("2.6.7", ghcr.tag)
        assertEquals("ghcr.io/anomalyco/opencode", ghcr.namePart)

        val node = parseAssistantImageRef("node:22-bookworm-slim")!!
        assertEquals("docker.io", node.registry)
        assertEquals("registry-1.docker.io", node.apiHost)
        assertEquals("library/node", node.repository)
        assertEquals("22-bookworm-slim", node.tag)

        val implicitLatest = parseAssistantImageRef("myorg/app")!!
        assertEquals("docker.io", implicitLatest.registry)
        assertEquals("myorg/app", implicitLatest.repository)
        assertEquals("latest", implicitLatest.tag)

        val local = parseAssistantImageRef("localhost:5000/foo/bar:v1")!!
        assertEquals("localhost:5000", local.registry)
        assertEquals("foo/bar", local.repository)
        assertEquals("v1", local.tag)

        assertNull(parseAssistantImageRef(""))
        assertNull(parseAssistantImageRef("ghcr.io/foo/bar@sha256:abc"))
        assertNull(parseAssistantImageRef("bad image:tag"))
        assertNull(parseAssistantImageRef("ghcr.io/foo/:/bar"))
    }

    @Test
    fun selectsNewerStableTags() {
        val tags = listOf(
            "1.0.0", "2.6.6", "2.6.7", "2.6.10", "2.7.0", "2.8.0-rc1",
            "v2.9.0", "latest", "sha256-deadbeef", "3.0",
        )
        assertEquals(
            listOf("3.0", "2.7.0", "2.6.10"),
            newerAssistantTags("2.6.7", tags),
        )
        assertEquals(emptyList<String>(), newerAssistantTags("3.0", tags))
        assertEquals(emptyList<String>(), newerAssistantTags("latest", tags))
        assertEquals(listOf("v2.9.0"), newerAssistantTags("v2.8.0", tags))
        assertEquals(listOf("v2.9.0"), newerAssistantTags("v2.7.0", tags))
        assertEquals(emptyList<String>(), newerAssistantTags("v2.9.0", tags))
        assertEquals(emptyList<String>(), newerAssistantTags("v2.9.0", listOf("2.9.1")))
    }

    @Test
    fun verifiesArm64ManifestIndexes() {
        val arm64 = """
            {"manifests":[
              {"platform":{"os":"unknown","architecture":"unknown"}},
              {"platform":{"os":"linux","architecture":"amd64"}},
              {"platform":{"os":"linux","architecture":"arm64","variant":"v8"}}
            ]}
        """.trimIndent().toByteArray()
        assertEquals(true, manifestIndexSupportsArm64(arm64))

        val amd64Only = """
            {"manifests":[{"platform":{"os":"linux","architecture":"amd64"}}]}
        """.trimIndent().toByteArray()
        assertEquals(false, manifestIndexSupportsArm64(amd64Only))
        assertNull(manifestIndexSupportsArm64("""{"schemaVersion":2}""".toByteArray()))
        assertNull(manifestIndexSupportsArm64("not json".toByteArray()))
    }

    @Test
    fun extractsLocalRepoDigests() {
        val digests = assistantLocalDigests(
            listOf(
                "ghcr.io/anomalyco/opencode@sha256:4904D08514CF5013BFF093DBEAFDD683BFB0AB32AC491AA68346B27516DB2DA0",
                "ghcr.io/anomalyco/opencode@sha256:short",
                "not-a-digest",
            ),
        )
        assertEquals(
            setOf("sha256:4904d08514cf5013bff093dbeafdd683bfb0ab32ac491aa68346b27516db2da0"),
            digests,
        )
        val key = assistantLocalDigestKey(
            listOf(
                "repo@sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "repo@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            ),
        )
        assertEquals(
            "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa," +
                "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            key,
        )
        assertTrue(assistantLocalDigests(emptyList()).isEmpty())
        assertFalse(key.isEmpty())
    }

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
        assertTrue(opencode.defaultImage.startsWith("ghcr.io/anomalyco/opencode:"))
        assertFalse(opencode.defaultImage.endsWith(":latest"))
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
