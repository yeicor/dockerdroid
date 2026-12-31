package io.dockerdroid.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceInfoTextTest {
    private fun container(
        stopTimeout: Int = 0,
        healthcheckTest: List<String> = emptyList(),
    ) = ContainerInfo(
        id = "abcdef1234567890",
        name = "demo",
        image = "alpine:latest",
        command = "/bin/sh",
        state = "running",
        status = "Up",
        exitCode = 0,
        createdAt = "2026-01-02T03:04:05Z",
        stopTimeout = stopTimeout,
        healthcheckTest = healthcheckTest,
        healthcheckIntervalSeconds = 30,
        healthcheckRetries = 4,
        healthLog = listOf(
            ContainerHealthLog(
                start = "2026-01-02T03:05:00Z",
                end = "2026-01-02T03:05:01Z",
                exitCode = 0,
                output = "ok",
            )
        ),
    )

    @Test
    fun stopTimeoutUsesConfiguredValueOrDefault() {
        assertEquals(8, stopTimeoutFor(container()))
        assertEquals(25, stopTimeoutFor(container(stopTimeout = 25)))
    }

    @Test
    fun formatsHealthcheckConfigAndLog() {
        val info = container(healthcheckTest = listOf("CMD-SHELL", "wget -qO- localhost"))
        assertEquals(
            "test CMD-SHELL wget -qO- localhost\ninterval 30s\nretries 4",
            healthcheckConfigText(info),
        )
        val log = healthLogText(info.healthLog)
        assertTrue(log.contains("exit 0"))
        assertTrue(log.contains("ok"))
    }

    @Test
    fun containerInfoTextIncludesKeyDetails() {
        val text = containerInfoText(container(stopTimeout = 15))
        assertTrue(text.contains("Container: demo"))
        assertTrue(text.contains("Image: alpine:latest"))
        assertTrue(text.contains("Stop timeout: 15s"))
        assertTrue(text.contains("Health log:"))
    }

    @Test
    fun containerInfoTextIncludesAdvancedRuntimeDetails() {
        val text = containerInfoText(
            container().copy(
                tty = true,
                openStdin = true,
                domainname = "example.local",
                macAddress = "02:42:ac:11:00:02",
                exposedPorts = listOf("80/tcp"),
                volumesFrom = listOf("data:ro"),
                cgroupnsMode = "host",
                cpuPeriod = 100000,
                cpuQuota = -1,
                cpusetCpus = "0-1",
                cpusetMems = "0",
                blkioWeight = 500,
                memorySwappiness = 60,
            )
        )
        assertTrue(text.contains("Domain name: example.local"))
        assertTrue(text.contains("MAC address: 02:42:ac:11:00:02"))
        assertTrue(text.contains("CPU period: 100000µs"))
        assertTrue(text.contains("CPU quota: unlimited"))
        assertTrue(text.contains("CPU set: 0-1"))
        assertTrue(text.contains("Memory nodes: 0"))
        assertTrue(text.contains("Block I/O weight: 500"))
        assertTrue(text.contains("Memory swappiness: 60"))
        assertTrue(text.contains("Runtime flags: tty, open stdin"))
        assertTrue(text.contains("Namespaces: Cgroup host"))
        assertTrue(text.contains("Exposed ports: 80/tcp"))
        assertTrue(text.contains("Volumes from:\n  data:ro"))
    }

    @Test
    fun composeProjectInfoTextListsContainers() {
        val project = ComposeProject(
            name = "demo-app",
            status = "running",
            managed = true,
            configFile = "/compose/demo-app/compose.yaml",
            running = 1,
            total = 1,
            services = listOf("web"),
            updatedAt = 0,
        )
        val text = composeProjectInfoText(project, listOf(container()))
        assertTrue(text.contains("Compose project: demo-app"))
        assertTrue(text.contains("Compose file: /compose/demo-app/compose.yaml"))
        assertTrue(text.contains("demo · running · alpine:latest"))
    }
}
