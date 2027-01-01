package com.github.yeicor.dockerdroid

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

    @Test
    fun parsesTmpfsLines() {
        assertEquals(
            mapOf("/tmp" to "size=64m,rw", "/run" to ""),
            parseTmpfsLines("/tmp=size=64m,rw\n\n/run\n"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            parseTmpfsLines("relative/path")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseTmpfsLines("/bad path")
        }
    }

    @Test
    fun parsesShellExecOptions() {
        val options = parseShellExecOptions(
            commandText = """/bin/sh -c "echo hi"""",
            workdir = " /app ",
            user = " 1000:1000 ",
            envText = "A=1\nB=two words\n",
        )
        assertEquals(listOf("/bin/sh", "-c", "echo hi"), options.command)
        assertEquals("/app", options.workdir)
        assertEquals("1000:1000", options.user)
        assertEquals(
            listOf("TERM=xterm-256color", "COLORTERM=truecolor", "A=1", "B=two words"),
            options.env,
        )
        val customEnv = parseShellExecOptions(
            commandText = "/bin/sh",
            envText = "TERM=screen-256color\nCOLORTERM=\n",
        )
        assertEquals(listOf("TERM=screen-256color", "COLORTERM="), customEnv.env)
        val partialEnv = parseShellExecOptions(
            commandText = "/bin/sh",
            envText = "TERM=dumb\n",
        )
        assertEquals(listOf("COLORTERM=truecolor", "TERM=dumb"), partialEnv.env)
        assertThrows(IllegalArgumentException::class.java) {
            parseShellExecOptions("  ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseShellExecOptions("/bin/sh", workdir = "relative")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseShellExecOptions("/bin/sh", envText = "NOEQUALS")
        }
    }

    @Test
    fun parsesNetworkAliasesAndHealthcheckCommands() {
        assertEquals(listOf("web", "api.local"), parseNetworkAliases("web, api.local\nweb\n"))
        assertEquals(true, isValidNetworkAlias(" api_1.local "))
        assertEquals(false, isValidNetworkAlias("-bad"))
        assertEquals(false, isValidNetworkAlias("bad alias"))
        assertThrows(IllegalArgumentException::class.java) {
            parseNetworkAliases("web, bad alias")
        }
        assertEquals(
            listOf("CMD-SHELL", "curl -f http://localhost/ || exit 1"),
            buildHealthcheckTest(" curl -f http://localhost/ || exit 1 ", shell = true),
        )
        assertEquals(
            listOf("CMD", "pgrep", "-f", "nginx"),
            buildHealthcheckTest("pgrep -f nginx", shell = false),
        )
        assertEquals(listOf("CMD", "printf", "%s", "a b"), buildHealthcheckTest("printf '%s' \"a b\"", shell = false))
        assertEquals(emptyList<String>(), buildHealthcheckTest("   ", shell = true))
    }

    @Test
    fun validatesIpv4Addresses() {
        assertEquals(true, isValidIpv4Address("172.20.0.9"))
        assertEquals(true, isValidIpv4Address(" 10.0.0.1 "))
        assertEquals(false, isValidIpv4Address(""))
        assertEquals(false, isValidIpv4Address("172.20.0.256"))
        assertEquals(false, isValidIpv4Address("172.20.0"))
        assertEquals(false, isValidIpv4Address("172.20.0.01"))
        assertEquals(false, isValidIpv4Address("fd00::1"))
        assertEquals(false, isValidIpv4Address("172.20.0.9/16"))
    }

    @Test
    fun parsesPublishedPortsAndUrls() {
        val web = parsePublishedPort("8080->80/tcp")!!
        assertEquals("", web.hostIp)
        assertEquals(8080, web.hostPort)
        assertEquals(80, web.containerPort)
        assertEquals("tcp", web.proto)
        assertEquals("127.0.0.1", web.hostAddress)
        assertEquals("http://127.0.0.1:8080", web.url)
        assertEquals("8080:80/tcp", web.spec)

        val local = parsePublishedPort("127.0.0.1:5353->53/udp")!!
        assertEquals("127.0.0.1", local.hostIp)
        assertEquals("udp", local.proto)
        assertEquals("http://127.0.0.1:5353", local.url)
        assertEquals("127.0.0.1:5353:53/udp", local.spec)

        val ipv6 = parsePublishedPort("::1:8443->443/tcp")!!
        assertEquals("::1", ipv6.hostIp)
        assertEquals("http://[::1]:8443", ipv6.url)
        assertEquals("[::1]:8443:443/tcp", ipv6.spec)

        assertEquals(null, parsePublishedPort("5432/tcp"))
        assertEquals(null, parsePublishedPort("bad->80/tcp"))
        assertEquals(listOf(web, local), publishedPorts(listOf("8080->80/tcp", "5432/tcp", "127.0.0.1:5353->53/udp")))
        assertEquals(listOf(web), openablePublishedPorts(listOf("8080->80/tcp", "127.0.0.1:5353->53/udp")))
    }

    @Test
    fun serializesCommandTokensForRoundTrip() {
        val tokens = listOf("/bin/sh", "-c", "echo \"hi\" 'there'", "back\\slash", "", "plain")
        val joined = joinCommandTokens(tokens)
        assertEquals(tokens, splitCommandTokens(joined))
        assertEquals("nginx -g \"daemon off;\"", joinCommandTokens(listOf("nginx", "-g", "daemon off;")))
    }

    @Test
    fun prefillsDuplicateContainerConfig() {
        val source = ContainerInfo(
            id = "abc",
            name = "web",
            image = "ghcr.io/example/web:2.4",
            command = "/docker-entrypoint.sh nginx -g daemon off;",
            state = "running",
            status = "Up",
            exitCode = 0,
            createdAt = "",
            restartPolicy = "on-failure:3",
            ports = listOf("127.0.0.1:8080->80/tcp", "5432/tcp", "5353->53/udp"),
            mounts = listOf(
                ContainerMount("volume", "uploads", "/var/lib/docker/volumes/uploads/_data", "/var/www/uploads", "z", true),
                ContainerMount("bind", "", "/srv/config", "/etc/app", "ro", false),
                ContainerMount("bind", "", "/usr/local/bin/docker", "/usr/local/bin/docker", "ro", false),
                ContainerMount("bind", "", "/var/run/docker.sock", "/var/run/docker.sock", "rw", true),
            ),
            env = listOf("APP_ENV=prod", "DOCKER_HOST=unix:///var/run/docker.sock"),
            labels = mapOf(
                "com.docker.compose.project" to "demo",
                "com.example.role" to "web",
            ),
            workingDir = "/app",
            hostname = "web-host",
            user = "1000:1000",
            memoryBytes = 256L * 1024 * 1024,
            nanoCpus = 500_000_000,
            readOnlyRootfs = true,
            autoRemove = false,
            privileged = false,
            init = true,
            networkMode = "demo_default",
            capAdd = listOf("NET_ADMIN"),
            capDrop = listOf("ALL"),
            pidsLimit = 128,
            extraHosts = listOf("api.local:10.0.0.5"),
            dns = listOf("1.1.1.1", "8.8.8.8"),
            sysctls = mapOf("net.ipv4.ip_forward" to "1"),
            tmpfs = mapOf("/tmp" to "size=64m", "/run" to ""),
            devices = listOf("/dev/ttyUSB0:/dev/ttyUSB0:rw"),
            securityOpt = listOf("no-new-privileges:true"),
            ipcMode = "host",
            pidMode = "container:web_1",
            utsMode = "host",
            shmSizeBytes = 64L * 1024 * 1024,
            stopSignal = "SIGTERM",
            stopTimeout = 15,
            entrypoint = listOf("/docker-entrypoint.sh"),
            cmd = listOf("nginx", "-g", "daemon off;"),
            memoryReservationBytes = 128L * 1024 * 1024,
            memorySwapBytes = 512L * 1024 * 1024,
            cpuShares = 512,
            groupAdd = listOf("audio", "1000"),
            logDriver = "json-file",
            logOptions = mapOf("max-size" to "10m", "max-file" to "3"),
            healthcheckTest = listOf("CMD-SHELL", "curl -f http://localhost/ || exit 1"),
            healthcheckIntervalSeconds = 30,
            healthcheckTimeoutSeconds = 5,
            healthcheckStartPeriodSeconds = 10,
            healthcheckRetries = 3,
            networks = mapOf("demo_default" to "172.20.0.2"),
            networkAliases = mapOf("demo_default" to listOf("web", "api.local")),
            tty = true,
            openStdin = true,
            domainname = "example.local",
            macAddress = "02:42:ac:11:00:02",
            exposedPorts = listOf("80/tcp", "443/tcp"),
            volumesFrom = listOf("data:ro", "backup"),
            cgroupnsMode = "host",
            cpuPeriod = 100000,
            cpuQuota = -1,
            cpusetCpus = "0-1",
            cpusetMems = "0",
            blkioWeight = 500,
            memorySwappiness = 60,
            ulimits = listOf(
                ContainerUlimit("nproc", 512, 512),
                ContainerUlimit("nofile", 1024, 2048),
            ),
            oomScoreAdj = -250,
            cgroupParent = "docker.slice",
            dnsSearch = listOf("example.local"),
            dnsOptions = listOf("ndots:2", "edns0"),
        )
        val p = containerCreatePrefill(source)
        assertEquals("ghcr.io/example/web:2.4", p.image)
        assertEquals("web-copy", p.name)
        assertEquals("/docker-entrypoint.sh", p.entrypoint)
        assertEquals("nginx -g \"daemon off;\"", p.command)
        assertEquals("uploads:/var/www/uploads\n/srv/config:/etc/app:ro", p.binds)
        assertEquals("127.0.0.1:8080:80/tcp\n5353:53/udp", p.ports)
        assertEquals("APP_ENV=prod", p.env)
        assertEquals("com.example.role=web", p.labels)
        assertEquals("/app", p.workdir)
        assertEquals("web-host", p.hostname)
        assertEquals("1000:1000", p.user)
        assertEquals("256", p.memoryMb)
        assertEquals("0.5", p.cpuCores)
        assertEquals("NET_ADMIN", p.capAdd)
        assertEquals("ALL", p.capDrop)
        assertEquals("128", p.pidsLimit)
        assertEquals("api.local:10.0.0.5", p.extraHosts)
        assertEquals("1.1.1.1, 8.8.8.8", p.dns)
        assertEquals("net.ipv4.ip_forward=1", p.sysctls)
        assertEquals("/run\n/tmp=size=64m", p.tmpfs)
        assertEquals("/dev/ttyUSB0:/dev/ttyUSB0:rw", p.devices)
        assertEquals("no-new-privileges:true", p.securityOpt)
        assertEquals("host", p.ipcMode)
        assertEquals("container:web_1", p.pidMode)
        assertEquals("host", p.utsMode)
        assertEquals("64", p.shmMb)
        assertEquals("SIGTERM", p.stopSignal)
        assertEquals("15", p.stopTimeout)
        assertEquals(true, p.readOnly)
        assertEquals(true, p.initProcess)
        assertEquals("demo_default", p.networkMode)
        assertEquals("on-failure", p.restartPolicy)
        assertEquals("3", p.restartRetries)
        assertEquals("128", p.memoryReservationMb)
        assertEquals("512", p.memorySwapMb)
        assertEquals("512", p.cpuShares)
        assertEquals("audio, 1000", p.groupAdd)
        assertEquals("json-file", p.logDriver)
        assertEquals("max-file=3\nmax-size=10m", p.logOptions)
        assertEquals("curl -f http://localhost/ || exit 1", p.healthcheckCommand)
        assertEquals(true, p.healthcheckShell)
        assertEquals("30", p.healthcheckInterval)
        assertEquals("5", p.healthcheckTimeout)
        assertEquals("10", p.healthcheckStartPeriod)
        assertEquals("3", p.healthcheckRetries)
        assertEquals("web, api.local", p.networkAliases)
        assertEquals("172.20.0.2", p.ipv4Address)
        assertEquals(true, p.tty)
        assertEquals(true, p.openStdin)
        assertEquals("example.local", p.domainname)
        assertEquals("02:42:ac:11:00:02", p.macAddress)
        assertEquals("80/tcp, 443/tcp", p.exposePorts)
        assertEquals("data:ro\nbackup", p.volumesFrom)
        assertEquals("host", p.cgroupnsMode)
        assertEquals("100000", p.cpuPeriod)
        assertEquals("-1", p.cpuQuota)
        assertEquals("0-1", p.cpusetCpus)
        assertEquals("0", p.cpusetMems)
        assertEquals("500", p.blkioWeight)
        assertEquals("60", p.memorySwappiness)
        assertEquals("nofile=1024:2048\nnproc=512", p.ulimits)
        assertEquals("-250", p.oomScoreAdj)
        assertEquals("docker.slice", p.cgroupParent)
        assertEquals("example.local", p.dnsSearch)
        assertEquals("ndots:2, edns0", p.dnsOptions)
        assertEquals(true, p.hasAdvancedOptions)
    }

    @Test
    fun prefillsExecHealthcheckAndUnlimitedSwap() {
        val source = ContainerInfo(
            id = "id",
            name = "worker",
            image = "alpine",
            command = "",
            state = "exited",
            status = "Exited",
            exitCode = 0,
            createdAt = "",
            memorySwapBytes = -1,
            healthcheckTest = listOf("CMD", "pgrep", "-f", "nginx"),
        )
        val p = containerCreatePrefill(source)
        assertEquals("-1", p.memorySwapMb)
        assertEquals("pgrep -f nginx", p.healthcheckCommand)
        assertEquals(false, p.healthcheckShell)
    }

    @Test
    fun trimsDuplicateNamesSafely() {
        val long = ContainerInfo(
            id = "id",
            name = "a".repeat(130),
            image = "alpine",
            command = "",
            state = "exited",
            status = "Exited",
            exitCode = 0,
            createdAt = "",
        )
        val p = containerCreatePrefill(long)
        assertEquals(128, p.name.length)
        assertEquals(true, p.name.endsWith("-copy"))
    }

    @Test
    fun parsesContainerUpdateLimits() {
        val parsed = parseContainerUpdateInputs(
            restartPolicy = "on-failure",
            restartRetries = "3",
            memoryMb = "256",
            memoryReservationMb = "128",
            memorySwapMb = "512",
            cpuShares = "512",
            cpuCores = "1.5",
            pidsLimit = "100",
        )
        assertEquals("on-failure:3", parsed.restartPolicy)
        assertEquals(256L * 1024 * 1024, parsed.memoryBytes)
        assertEquals(128L * 1024 * 1024, parsed.memoryReservationBytes)
        assertEquals(512L * 1024 * 1024, parsed.memorySwapBytes)
        assertEquals(512L, parsed.cpuShares)
        assertEquals(1_500_000_000L, parsed.nanoCpus)
        assertEquals(100L, parsed.pidsLimit)

        val unlimited = parseContainerUpdateInputs(
            restartPolicy = "always",
            memoryMb = "64",
            memorySwapMb = "-1",
            cpuShares = "0",
        )
        assertEquals("always", unlimited.restartPolicy)
        assertEquals(-1L, unlimited.memorySwapBytes)
        assertEquals(0L, unlimited.cpuShares)
        assertEquals(0L, unlimited.memoryReservationBytes)
        assertEquals(0L, unlimited.nanoCpus)
        assertEquals(0L, unlimited.pidsLimit)

        val blankSwap = parseContainerUpdateInputs(restartPolicy = "no", memoryMb = "128")
        assertEquals(null, blankSwap.memorySwapBytes)
        assertEquals(0L, blankSwap.cpuPeriod)
        assertEquals(0L, blankSwap.cpuQuota)
        assertEquals("", blankSwap.cpusetCpus)
        assertEquals("", blankSwap.cpusetMems)
        assertEquals(0L, blankSwap.blkioWeight)
        assertEquals(null, blankSwap.memorySwappiness)

        val extended = parseContainerUpdateInputs(
            cpuPeriod = "100000",
            cpuQuota = "-1",
            cpusetCpus = "0-1,4",
            cpusetMems = "0",
            blkioWeight = "500",
            memorySwappiness = "60",
        )
        assertEquals(100000L, extended.cpuPeriod)
        assertEquals(-1L, extended.cpuQuota)
        assertEquals("0-1,4", extended.cpusetCpus)
        assertEquals("0", extended.cpusetMems)
        assertEquals(500L, extended.blkioWeight)
        assertEquals(60, extended.memorySwappiness)
    }

    @Test
    fun rejectsInvalidContainerUpdateLimits() {
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(memoryMb = "128", memoryReservationMb = "256")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(memoryReservationMb = "64")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(memoryMb = "256", memorySwapMb = "128")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(memorySwapMb = "128")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpuShares = "1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpuShares = "262145")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(pidsLimit = "0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(restartPolicy = "on-failure", restartRetries = "1001")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(restartPolicy = "bogus")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpuPeriod = "500")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpuPeriod = "1000001")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpuQuota = "500")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(blkioWeight = "5")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(blkioWeight = "1001")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(memorySwappiness = "101")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(memorySwappiness = "-2")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpusetCpus = "4-1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseContainerUpdateInputs(cpusetMems = "cpu0")
        }
    }

    @Test
    fun validatesContainerNetworkAndRunOptions() {
        assertEquals(true, isValidDomainname("example.local"))
        assertEquals(true, isValidDomainname(""))
        assertEquals(false, isValidDomainname("-bad"))
        assertEquals(false, isValidDomainname("bad domain"))
        assertEquals(true, isValidMacAddress("02:42:ac:11:00:02"))
        assertEquals(false, isValidMacAddress("02:42:ac:11:00"))
        assertEquals(false, isValidMacAddress("02:42:ac:11:00:zz"))
        assertEquals(listOf("80/tcp", "53/udp", "8000/udp", "8001/udp", "8002/udp"), parseExposePorts("80, 53/udp\n8000-8002/udp"))
        assertThrows(IllegalArgumentException::class.java) { parseExposePorts("0") }
        assertThrows(IllegalArgumentException::class.java) { parseExposePorts("65536") }
        assertThrows(IllegalArgumentException::class.java) { parseExposePorts("8002-8000") }
        assertThrows(IllegalArgumentException::class.java) { parseExposePorts("80/sctp-bad") }
        assertEquals(listOf("data:ro", "backup"), parseVolumesFrom("data:ro\n/backup\n\ndata:ro"))
        assertThrows(IllegalArgumentException::class.java) { parseVolumesFrom("name:bad") }
        assertThrows(IllegalArgumentException::class.java) { parseVolumesFrom("a:b:ro") }
        assertThrows(IllegalArgumentException::class.java) { parseVolumesFrom("bad name") }
        assertEquals("0-1,4", validateCpuset(" 0-1,4 ", "CPU set"))
        assertThrows(IllegalArgumentException::class.java) { validateCpuset("4-1", "CPU set") }
    }

    @Test
    fun parsesUlimitsProcessAndDnsOptions() {
        assertEquals(
            listOf(
                ContainerUlimit("nofile", 1024, 2048),
                ContainerUlimit("nproc", 512, 512),
                ContainerUlimit("memlock", -1, -1),
            ),
            parseUlimits("nofile=1024:2048\nNPROC=512\nmemlock=-1"),
        )
        assertThrows(IllegalArgumentException::class.java) { parseUlimits("bad name=1") }
        assertThrows(IllegalArgumentException::class.java) { parseUlimits("nofile=500:100") }
        assertThrows(IllegalArgumentException::class.java) { parseUlimits("nofile=-1:100") }
        assertThrows(IllegalArgumentException::class.java) { parseUlimits("nofile=1\nNOFILE=2") }
        assertEquals(null, validateOomScoreAdjText(" "))
        assertEquals(-1000, validateOomScoreAdjText("-1000"))
        assertEquals(1000, validateOomScoreAdjText("1000"))
        assertThrows(IllegalArgumentException::class.java) { validateOomScoreAdjText("-1001") }
        assertThrows(IllegalArgumentException::class.java) { validateOomScoreAdjText("abc") }
        assertEquals("/docker.slice", validateCgroupParent(" /docker.slice "))
        assertEquals("", validateCgroupParent(""))
        assertThrows(IllegalArgumentException::class.java) { validateCgroupParent("../escape") }
        assertThrows(IllegalArgumentException::class.java) { validateCgroupParent("bad parent") }
        assertEquals(listOf("example.local", "corp.internal"), parseDnsSearch("example.local, corp.internal\nexample.local"))
        assertThrows(IllegalArgumentException::class.java) { parseDnsSearch("bad domain") }
        assertEquals(listOf("ndots:2", "edns0"), parseDnsOptions("ndots:2, edns0\nndots:2"))
        assertThrows(IllegalArgumentException::class.java) { parseDnsOptions("bad option") }
    }

    @Test
    fun buildsVolumeArchiveFileNames() {
        assertEquals("volume-demo_data.tar", volumeArchiveFileName("demo_data"))
        assertEquals("volume-bad_name.tar", volumeArchiveFileName("bad name!"))
    }

    @Test
    fun resolvesDockerFileBrowserPaths() {
        assertEquals("/volumes/app/data.txt", joinDockerFilePath("/volumes/app", "data.txt"))
        assertEquals("/data.txt", joinDockerFilePath("/", "data.txt"))
        assertEquals("/", joinDockerFilePath("/", ""))
        assertEquals("/", dockerFileParentPath("/volumes"))
        assertEquals("/volumes", dockerFileParentPath("/volumes/app"))
        assertEquals("/", dockerFileParentPath("/"))
        assertEquals(true, isDockerFileVirtualRoot("/"))
        assertEquals(true, isDockerFileVirtualRoot("/volumes/app"))
        assertEquals(false, isDockerFileVirtualRoot("/volumes/app/data.txt"))
        assertEquals(false, isDockerFileVirtualRoot("/compose/demo-app.yaml"))
    }
}
