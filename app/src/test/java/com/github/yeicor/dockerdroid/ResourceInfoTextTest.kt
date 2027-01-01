package com.github.yeicor.dockerdroid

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
                ulimits = listOf(
                    ContainerUlimit("nofile", 1024, 2048),
                    ContainerUlimit("nproc", 512, 512),
                ),
                oomScoreAdj = -250,
                cgroupParent = "docker.slice",
                dnsSearch = listOf("example.local"),
                dnsOptions = listOf("ndots:2", "edns0"),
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
        assertTrue(text.contains("DNS search: example.local"))
        assertTrue(text.contains("DNS options: ndots:2, edns0"))
        assertTrue(text.contains("Ulimits:\n  nofile=1024:2048\n  nproc=512"))
        assertTrue(text.contains("OOM score adjustment: -250"))
        assertTrue(text.contains("Cgroup parent: docker.slice"))
    }

    @Test
    fun engineDetailsTextIncludesExtendedInfo() {
        val info = EngineInfo(
            version = "28.0.0",
            dataDir = "/data",
            runtimeDir = "/run",
            operatingSystem = "Linux (Android)",
            architecture = "arm64",
            nativeDockerSupported = true,
            nativeDockerReason = "native",
            hostNetworking = false,
            emulation = false,
            pidNamespace = "shared",
            runningContainers = 1,
            stoppedContainers = 2,
            images = 3,
            volumes = 4,
            storageFreeBytes = 1024,
            storageTotalBytes = 2048,
            checks = emptyList(),
            features = listOf("bridge networking"),
            apiVersion = "1.49",
            minApiVersion = "1.24",
            kernelVersion = "4.14.180",
            ncpu = 8,
            memoryTotalBytes = 4L * 1024 * 1024 * 1024,
            storageDriver = "overlay2",
            loggingDriver = "json-file",
            cgroupDriver = "cgroupfs",
            cgroupVersion = "2",
            defaultRuntime = "runc",
            securityOptions = listOf("name=seccomp,profile=unconfined"),
            serverName = "android",
            engineId = "engine-id",
            containerdVersion = "0123456789abcdef",
            runcVersion = "abcdef0123456789",
            initVersion = "1111222233334444",
            liveRestoreEnabled = true,
            goVersion = "go1.24",
            gitCommit = "deadbeefcafebabe",
            buildTime = "2026-01-01T00:00:00Z",
        )
        val text = engineDetailsText(
            Handshake(
                token = "secret",
                listenAddr = "127.0.0.1:1234",
                pid = 42,
                version = "28.0.0",
                apiVersion = "1.49",
                unixSocket = "/data/docker.sock",
                dataDir = "/data",
                startedAt = "",
            ),
            info,
        )
        assertTrue(text.contains("Kernel: 4.14.180"))
        assertTrue(text.contains("Engine API: 1.49"))
        assertTrue(text.contains("Storage driver: overlay2"))
        assertTrue(text.contains("Cgroup: cgroupfs v2"))
        assertTrue(text.contains("Security options: name=seccomp,profile=unconfined"))
        assertTrue(text.contains("containerd: 0123456789abcdef"))
        assertTrue(text.contains("Live restore: enabled"))
        assertTrue(text.contains("Git commit: deadbeefcafebabe"))
    }

    @Test
    fun bundledProvenanceTextListsComponentsAndLiveVersions() {
        val info = EngineInfo(
            version = "29.10.2",
            dataDir = "/data",
            runtimeDir = "/run",
            operatingSystem = "Linux (Android)",
            architecture = "arm64",
            nativeDockerSupported = true,
            nativeDockerReason = "native",
            hostNetworking = false,
            emulation = false,
            pidNamespace = "shared",
            runningContainers = 1,
            stoppedContainers = 0,
            images = 1,
            volumes = 1,
            storageFreeBytes = 1024,
            storageTotalBytes = 2048,
            checks = emptyList(),
            features = emptyList(),
            containerdVersion = "0123456789abcdef",
            runcVersion = "abcdef0123456789",
            initVersion = "1111222233334444",
        )
        val text = bundledProvenanceText(
            Handshake(
                token = "secret",
                listenAddr = "127.0.0.1:1234",
                pid = 42,
                version = "29.10.2",
                apiVersion = "1.58",
                unixSocket = "/data/docker.sock",
                dataDir = "/data",
                startedAt = "",
            ),
            info,
        )
        assertTrue(text.contains("Bundled userspace"))
        assertTrue(text.contains("Engine API 1.58"))
        assertTrue(text.contains("containerd 0123456789ab"))
        assertTrue(text.contains("runc abcdef012345"))
        assertTrue(text.contains("docker-init 111122223333"))
        assertTrue(text.contains("filesDir/docker-engine"))
        assertTrue(text.contains("Legacy /data/local/tmp/dockerdroid"))
    }

    @Test
    fun knownVersionOmitsUnknownPlaceholders() {
        assertEquals("1.58", knownVersion(" 1.58 "))
        assertEquals("Docker 29.10.2", knownVersion("Docker 29.10.2"))
        assertEquals(null, knownVersion(""))
        assertEquals(null, knownVersion("unknown"))
        assertEquals(null, knownVersion("Docker unknown (source-patched)"))

        val text = bundledProvenanceText(
            Handshake(
                token = "secret",
                listenAddr = "127.0.0.1:1234",
                pid = 42,
                version = "Docker unknown",
                apiVersion = "unknown",
                unixSocket = "/data/docker.sock",
                dataDir = "/data",
                startedAt = "",
            ),
            null,
        )
        assertTrue(!text.contains("unknown"))
        assertTrue(!text.contains("Engine API"))
    }

    @Test
    fun networkInfoTextIncludesEndpointAliasesAndMetadata() {
        val network = NetworkInfo(
            id = "net-id",
            name = "app-net",
            driver = "bridge",
            scope = "local",
            createdAt = "2026-01-02T03:04:05Z",
            internal = true,
            attachable = true,
            ipv6 = false,
            builtin = false,
            ipam = listOf(NetworkIpamConfig("172.20.0.0/16", "172.20.0.1", "172.20.5.0/24")),
            endpoints = listOf(
                NetworkEndpoint(
                    id = "abc1234567890",
                    name = "web",
                    ipv4 = "172.20.0.2",
                    ipv6 = "",
                    aliases = listOf("web", "api.local"),
                )
            ),
            usedBy = listOf("web"),
            project = "demo",
            labels = mapOf("custom" to "yes"),
            options = mapOf("com.docker.network.bridge.name" to "br-app"),
        )
        val text = networkInfoText(network)
        assertTrue(text.contains("Network: app-net"))
        assertTrue(text.contains("range 172.20.5.0/24"))
        assertTrue(text.contains("gateway 172.20.0.1"))
        assertTrue(text.contains("web · 172.20.0.2 · aliases: web, api.local"))
        assertTrue(text.contains("custom=yes"))
        assertTrue(text.contains("com.docker.network.bridge.name=br-app"))
    }

    @Test
    fun imageHistoryTextIncludesLayerSizeAndTags() {
        val text = imageHistoryText(
            listOf(
                ImageHistoryEntry(
                    id = "sha256:abcdef1234567890",
                    createdAt = "2026-01-02T03:04:05Z",
                    createdBy = "RUN /bin/sh -c make",
                    tags = listOf("ghcr.io/example/web:2.4"),
                    size = 5L * 1024 * 1024,
                    comment = "",
                ),
                ImageHistoryEntry(
                    id = "sha256:1111111111111111",
                    createdAt = "",
                    createdBy = "",
                    tags = emptyList(),
                    size = 0,
                    comment = "scratch",
                ),
            )
        )
        assertTrue(text.contains("abcdef123456"))
        assertTrue(text.contains("ghcr.io/example/web:2.4"))
        assertTrue(text.contains("5.0 MiB"))
        assertTrue(text.contains("RUN /bin/sh -c make"))
        assertTrue(text.contains("scratch"))
    }

    @Test
    fun imageHistoryCommandParsesInstructionsForReadableCards() {
        assertEquals(
            ImageHistoryCommand("RUN", "apk add --no-cache ca-certificates"),
            parseImageHistoryCommand("RUN /bin/sh -c apk add --no-cache ca-certificates", ""),
        )
        assertEquals(
            ImageHistoryCommand("CMD", "[\"/usr/local/bin/demo\", \"--serve\"]"),
            parseImageHistoryCommand("CMD [\"/usr/local/bin/demo\", \"--serve\"]", ""),
        )
        assertEquals(
            ImageHistoryCommand("WORKDIR", "/app"),
            parseImageHistoryCommand("/bin/sh -c #(nop)  WORKDIR /app", ""),
        )
        assertEquals(
            ImageHistoryCommand("", "scratch"),
            parseImageHistoryCommand("", "scratch"),
        )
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
