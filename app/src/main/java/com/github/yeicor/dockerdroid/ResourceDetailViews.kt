package com.github.yeicor.dockerdroid

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

internal data class ImageHistoryCommand(
    val instruction: String,
    val body: String,
)

private val imageHistoryInstructions = listOf(
    "RUN", "CMD", "ENTRYPOINT", "COPY", "ADD", "ENV", "ARG", "LABEL",
    "EXPOSE", "VOLUME", "WORKDIR", "USER", "SHELL", "STOPSIGNAL",
    "HEALTHCHECK", "ONBUILD", "MAINTAINER",
)

internal fun parseImageHistoryCommand(createdBy: String, comment: String): ImageHistoryCommand {
    var text = createdBy.trim()
    for (prefix in listOf("/bin/sh -c #(nop)", "/bin/sh -c")) {
        if (text.startsWith(prefix)) {
            text = text.removePrefix(prefix).trimStart()
            break
        }
    }
    val upper = text.uppercase(Locale.US)
    val instruction = imageHistoryInstructions.firstOrNull { keyword ->
        upper == keyword || upper.startsWith("$keyword ") || upper.startsWith("$keyword\t")
    }
    if (instruction != null) {
        var body = text.substring(instruction.length).trimStart()
        if (instruction == "RUN" && body.startsWith("/bin/sh -c ")) {
            body = body.removePrefix("/bin/sh -c ").trimStart()
        }
        return ImageHistoryCommand(instruction, body.ifBlank { text })
    }
    if (text.isBlank()) {
        return ImageHistoryCommand("", comment.trim().ifBlank { "(no command)" })
    }
    return ImageHistoryCommand("", text)
}

@Composable
fun ImageHistoryList(entries: List<ImageHistoryEntry>) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        entries.forEach { entry ->
            val command = parseImageHistoryCommand(entry.createdBy, entry.comment)
            val shortId = entry.id.removePrefix("sha256:").take(12).ifBlank { "layer" }
            val whenText = if (entry.createdAt.isNotBlank()) formatTimestamp(entry.createdAt) else ""
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SmallTag(shortId, AccentBlue)
                        if (whenText.isNotBlank()) {
                            Text(
                                text = whenText,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                        if (entry.size > 0) {
                            SmallTag(formatBytes(entry.size), DimText)
                        }
                    }
                    if (entry.tags.isNotEmpty()) {
                        DetailChips(
                            label = "Tags",
                            items = entry.tags,
                            color = OkGreen,
                        )
                    }
                    if (command.instruction.isNotBlank() || command.body.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (command.instruction.isNotBlank()) {
                                    Text(
                                        text = command.instruction,
                                        fontSize = 10.sp,
                                        lineHeight = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 0.4.sp,
                                        color = AccentBlue,
                                    )
                                }
                                SelectionContainer {
                                    Text(
                                        text = command.body,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                    if (entry.comment.isNotBlank() && entry.createdBy.isNotBlank()) {
                        Text(
                            text = entry.comment,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ImageDetailSections(d: ImageDetail) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DetailSection(title = "Overview") {
            if (d.created.isNotBlank()) DetailRow("Created", formatTimestamp(d.created))
            DetailRow("Size", formatBytes(d.size))
            val platform = listOf(d.os, d.architecture, d.variant)
                .filter { it.isNotBlank() }
                .joinToString("/")
            if (platform.isNotBlank()) DetailRow("Platform", platform)
            if (d.author.isNotBlank()) DetailRow("Author", d.author, stacked = d.author.length > 32)
            if (d.comment.isNotBlank()) DetailRow("Comment", d.comment, stacked = true)
        }
        DetailSection(title = "Identity") {
            DetailRow(
                label = "ID",
                value = d.id,
                mono = true,
                stacked = true,
            )
            if (d.repoTags.isNotEmpty()) {
                DetailChips("Tags", d.repoTags, color = OkGreen)
            }
            d.repoDigests.forEach { digest ->
                val at = digest.indexOf('@')
                DetailRow(
                    label = if (at > 0) digest.substring(0, at) else "Digest",
                    value = if (at > 0) digest.substring(at + 1) else digest,
                    mono = true,
                    stacked = true,
                )
            }
        }
        if (d.entrypoint.isNotEmpty() || d.cmd.isNotEmpty() ||
            d.workingDir.isNotBlank() || d.user.isNotBlank() ||
            d.exposedPorts.isNotEmpty()
        ) {
            DetailSection(title = "Runtime") {
                if (d.entrypoint.isNotEmpty()) {
                    DetailRow("Entrypoint", d.entrypoint.joinToString(" "), mono = true, stacked = true)
                }
                if (d.cmd.isNotEmpty()) {
                    DetailRow("Cmd", d.cmd.joinToString(" "), mono = true, stacked = true)
                }
                if (d.workingDir.isNotBlank()) DetailRow("Working dir", d.workingDir, mono = true)
                if (d.user.isNotBlank()) DetailRow("User", d.user, mono = true)
                if (d.exposedPorts.isNotEmpty()) {
                    DetailChips("Exposed ports", d.exposedPorts, mono = true)
                }
            }
        }
        if (d.labels.isNotEmpty()) {
            DetailSection(title = "Labels", trailing = d.labels.size.toString()) {
                DetailEntries(d.labels.toSortedMap().toList())
            }
        }
    }
}

@Composable
fun ContainerDetailSections(c: ContainerInfo) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DetailSection(title = "Identity") {
            DetailRow("ID", c.id, mono = true, stacked = true)
            DetailRow("Image", c.image, mono = true, stacked = true)
            if (c.imageId.isNotBlank()) {
                DetailRow("Image ID", c.imageId, mono = true, stacked = true)
            }
            if (c.composeProject.isNotBlank()) {
                DetailRow(
                    "Compose project",
                    c.composeProject +
                        if (c.composeService.isNotBlank()) " / ${c.composeService}" else "",
                )
            }
            if (c.command.isNotBlank()) {
                DetailRow("Command", c.command, mono = true, stacked = true)
            }
        }

        val healthcheckConfig = healthcheckConfigText(c)
        val healthLog = healthLogText(c.healthLog)
        if (healthcheckConfig.isNotBlank() || healthLog.isNotBlank()) {
            DetailSection(
                title = "Health",
                trailing = c.health.ifBlank { null },
            ) {
                if (healthcheckConfig.isNotBlank()) {
                    DetailRow("Healthcheck", healthcheckConfig, mono = true, stacked = true)
                }
                if (healthLog.isNotBlank()) {
                    DetailRow(
                        "Health log (${c.healthLog.size})",
                        healthLog,
                        mono = true,
                        stacked = true,
                    )
                }
            }
        }

        val runtimeRows = buildList {
            if (c.createdAt.isNotBlank()) add("Created" to formatTimestamp(c.createdAt))
            if (c.startedAt.isNotBlank()) add("Started" to formatTimestamp(c.startedAt))
            if (c.finishedAt.isNotBlank()) add("Finished" to formatTimestamp(c.finishedAt))
            if (c.restartCount > 0) add("Restarts" to c.restartCount.toString())
            if (c.restartPolicy.isNotBlank()) add("Restart policy" to c.restartPolicy)
            if (c.pid > 0) add("PID" to c.pid.toString())
            if (c.oomKilled) add("OOM killed" to "yes")
            if (c.error.isNotBlank()) add("Error" to c.error)
            if (c.hostname.isNotBlank()) add("Hostname" to c.hostname)
            if (c.domainname.isNotBlank()) add("Domain name" to c.domainname)
            if (c.macAddress.isNotBlank()) add("MAC address" to c.macAddress)
            if (c.user.isNotBlank()) add("User" to c.user)
            if (c.workingDir.isNotBlank()) add("Working dir" to c.workingDir)
        }
        val flags = buildList {
            if (c.tty) add("tty")
            if (c.openStdin) add("open stdin")
            if (c.readOnlyRootfs) add("read-only rootfs")
            if (c.autoRemove) add("auto-remove")
            if (c.privileged) add("privileged")
            if (c.init) add("docker-init")
        }
        val stopBehavior = buildList {
            if (c.stopSignal.isNotBlank()) add("signal ${c.stopSignal}")
            if (c.stopTimeout > 0) add("timeout ${c.stopTimeout}s")
        }.joinToString(" · ")
        if (runtimeRows.isNotEmpty() || flags.isNotEmpty() || stopBehavior.isNotBlank()) {
            DetailSection(title = "Runtime") {
                DetailEntries(runtimeRows, mono = false)
                if (flags.isNotEmpty()) {
                    DetailChips("Runtime flags", flags, color = AccentBlue)
                }
                if (stopBehavior.isNotBlank()) {
                    DetailRow("Stop behavior", stopBehavior, mono = true)
                }
            }
        }

        val resourceRows = buildList {
            if (c.memoryBytes > 0) add("Memory limit" to formatBytes(c.memoryBytes))
            if (c.memoryReservationBytes > 0) {
                add("Memory reservation" to formatBytes(c.memoryReservationBytes))
            }
            if (c.memorySwapBytes == -1L) {
                add("Memory swap" to "unlimited")
            } else if (c.memorySwapBytes > 0) {
                add("Memory swap" to formatBytes(c.memorySwapBytes))
            }
            if (c.nanoCpus > 0) {
                add("CPU limit" to String.format(Locale.US, "%.2f cores", c.cpuLimitCores))
            }
            if (c.cpuShares > 0) add("CPU shares" to c.cpuShares.toString())
            if (c.cpuPeriod > 0) add("CPU period" to "${c.cpuPeriod}µs")
            if (c.cpuQuota != 0L) {
                add("CPU quota" to if (c.cpuQuota == -1L) "unlimited" else "${c.cpuQuota}µs")
            }
            if (c.cpusetCpus.isNotBlank()) add("CPU set" to c.cpusetCpus)
            if (c.cpusetMems.isNotBlank()) add("Memory nodes" to c.cpusetMems)
            if (c.blkioWeight > 0) add("Block I/O weight" to c.blkioWeight.toString())
            if (c.memorySwappiness >= 0) add("Memory swappiness" to c.memorySwappiness.toString())
            if (c.pidsLimit > 0) add("PIDs limit" to c.pidsLimit.toString())
            if (c.shmSizeBytes > 0) add("Shared memory" to formatBytes(c.shmSizeBytes))
            if (c.oomScoreAdj != 0) add("OOM score adjustment" to c.oomScoreAdj.toString())
            if (c.ulimits.isNotEmpty()) {
                add(
                    "Ulimits" to c.ulimits.sortedBy { it.name }.joinToString("\n") { item ->
                        if (item.soft == item.hard) "${item.name}=${item.soft}"
                        else "${item.name}=${item.soft}:${item.hard}"
                    },
                )
            }
        }
        if (resourceRows.isNotEmpty()) {
            DetailSection(title = "Resources") {
                DetailEntries(resourceRows)
            }
        }

        val namespaceModes = buildList {
            if (c.ipcMode.isNotBlank()) add("IPC ${c.ipcMode}")
            if (c.pidMode.isNotBlank()) add("PID ${c.pidMode}")
            if (c.utsMode.isNotBlank()) add("UTS ${c.utsMode}")
            if (c.cgroupnsMode.isNotBlank()) add("Cgroup ${c.cgroupnsMode}")
        }
        if (c.capAdd.isNotEmpty() || c.capDrop.isNotEmpty() || c.groupAdd.isNotEmpty() ||
            c.securityOpt.isNotEmpty() || namespaceModes.isNotEmpty() ||
            c.devices.isNotEmpty() || c.cgroupParent.isNotBlank()
        ) {
            DetailSection(title = "Security") {
                if (c.capAdd.isNotEmpty()) {
                    DetailChips("Capabilities added", c.capAdd, color = WarnAmber, mono = true)
                }
                if (c.capDrop.isNotEmpty()) {
                    DetailChips("Capabilities dropped", c.capDrop, color = AccentBlue, mono = true)
                }
                if (c.groupAdd.isNotEmpty()) {
                    DetailRow("Supplementary groups", c.groupAdd.joinToString(", "), mono = true, stacked = true)
                }
                if (c.securityOpt.isNotEmpty()) {
                    DetailRow("Security options", c.securityOpt.joinToString("\n"), mono = true, stacked = true)
                }
                if (namespaceModes.isNotEmpty()) {
                    DetailRow("Namespaces", namespaceModes.joinToString("\n"), mono = true, stacked = true)
                }
                if (c.devices.isNotEmpty()) {
                    DetailRow("Devices", c.devices.joinToString("\n"), mono = true, stacked = true)
                }
                if (c.cgroupParent.isNotBlank()) {
                    DetailRow("Cgroup parent", c.cgroupParent, mono = true)
                }
            }
        }

        val storageRows = buildList {
            if (c.mounts.isNotEmpty()) add("Mounts" to c.mounts.joinToString("\n") { it.summary })
            if (c.volumesFrom.isNotEmpty()) add("Volumes from" to c.volumesFrom.joinToString("\n"))
            if (c.tmpfs.isNotEmpty()) {
                add(
                    "Tmpfs" to c.tmpfs.toSortedMap().entries.joinToString("\n") { (path, opts) ->
                        if (opts.isBlank()) path else "$path=$opts"
                    },
                )
            }
        }
        if (storageRows.isNotEmpty()) {
            DetailSection(title = "Storage") {
                DetailEntries(storageRows, mono = true)
            }
        }

        val networkNames = (c.networks.keys + c.networkAliases.keys).toSortedSet()
        if (c.networkMode.isNotBlank() || networkNames.isNotEmpty() ||
            c.extraHosts.isNotEmpty() || c.dns.isNotEmpty() || c.dnsSearch.isNotEmpty() ||
            c.dnsOptions.isNotEmpty() || c.exposedPorts.isNotEmpty() || c.ports.isNotEmpty()
        ) {
            DetailSection(title = "Networking") {
                if (c.networkMode.isNotBlank()) {
                    DetailRow("Network mode", c.networkMode, mono = true)
                }
                if (networkNames.isNotEmpty()) {
                    DetailRow(
                        "Networks",
                        networkNames.joinToString("\n") { name ->
                            val address = c.networks[name].orEmpty()
                            val aliases = c.networkAliases[name].orEmpty()
                            buildList {
                                add(name)
                                if (address.isNotBlank()) add(address)
                                if (aliases.isNotEmpty()) add("aliases: ${aliases.joinToString(", ")}")
                            }.joinToString(" · ")
                        },
                        mono = true,
                        stacked = true,
                    )
                }
                if (c.extraHosts.isNotEmpty()) {
                    DetailRow("Extra hosts", c.extraHosts.joinToString("\n"), mono = true, stacked = true)
                }
                if (c.dns.isNotEmpty()) DetailRow("DNS", c.dns.joinToString(", "), mono = true)
                if (c.dnsSearch.isNotEmpty()) {
                    DetailRow("DNS search", c.dnsSearch.joinToString(", "), mono = true)
                }
                if (c.dnsOptions.isNotEmpty()) {
                    DetailRow("DNS options", c.dnsOptions.joinToString(", "), mono = true)
                }
                if (c.exposedPorts.isNotEmpty()) {
                    DetailChips("Exposed ports", c.exposedPorts, mono = true)
                }
                if (c.ports.isNotEmpty()) {
                    DetailRow("Ports", c.ports.joinToString("\n"), mono = true, stacked = true)
                }
            }
        }

        if (c.logDriver.isNotBlank() || c.logOptions.isNotEmpty()) {
            DetailSection(title = "Logging") {
                if (c.logDriver.isNotBlank()) DetailRow("Log driver", c.logDriver, mono = true)
                if (c.logOptions.isNotEmpty()) {
                    DetailEntries(c.logOptions.toSortedMap().toList(), mono = true)
                }
            }
        }

        if (c.env.isNotEmpty()) {
            DetailSection(title = "Environment", trailing = c.env.size.toString()) {
                DetailEntries(
                    c.env.map { entry ->
                        val eq = entry.indexOf('=')
                        if (eq > 0) entry.substring(0, eq) to entry.substring(eq + 1)
                        else entry to ""
                    },
                    mono = true,
                )
            }
        }
        if (c.labels.isNotEmpty()) {
            DetailSection(title = "Labels", trailing = c.labels.size.toString()) {
                DetailEntries(c.labels.toSortedMap().toList())
            }
        }
    }
}

@Composable
fun VolumeDetailSections(v: VolumeInfo) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DetailSection(title = "General") {
            DetailRow("Name", v.name, mono = true)
            DetailRow("Driver", v.driver)
            if (v.scope.isNotBlank()) DetailRow("Scope", v.scope)
            if (v.project.isNotBlank()) DetailRow("Compose project", v.project)
            DetailRow("In use", if (v.inUse) "yes" else "no")
            if (v.usedBy.isNotEmpty()) {
                DetailRow("Used by", v.usedBy.joinToString(", "), stacked = v.usedBy.size > 2)
            }
            if (v.createdAt.isNotBlank()) DetailRow("Created", formatTimestamp(v.createdAt))
            if (v.mountpoint.isNotBlank()) {
                DetailRow("Mountpoint", v.mountpoint, mono = true, stacked = true)
            }
        }
        if (v.options.isNotEmpty()) {
            DetailSection(title = "Driver options", trailing = v.options.size.toString()) {
                DetailEntries(v.options.toSortedMap().toList(), mono = true)
            }
        }
        if (v.labels.isNotEmpty()) {
            DetailSection(title = "Labels", trailing = v.labels.size.toString()) {
                DetailEntries(v.labels.toSortedMap().toList())
            }
        }
    }
}

@Composable
fun NetworkDetailSections(n: NetworkInfo) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val flags = buildList {
            if (n.internal) add("internal")
            if (n.attachable) add("attachable")
            if (n.ipv6) add("ipv6")
            if (n.builtin) add("built-in")
        }
        DetailSection(title = "General") {
            DetailRow("Name", n.name, mono = true)
            DetailRow("ID", n.id, mono = true, stacked = true)
            DetailRow("Driver", n.driver)
            DetailRow("Scope", n.scope)
            if (n.createdAt.isNotBlank()) DetailRow("Created", formatTimestamp(n.createdAt))
            if (flags.isNotEmpty()) {
                DetailChips("Flags", flags, color = AccentBlue, mono = true)
            }
            if (n.project.isNotBlank()) DetailRow("Compose project", n.project)
        }
        if (n.ipam.isNotEmpty()) {
            DetailSection(title = "IPAM", trailing = n.ipam.size.toString()) {
                n.ipam.forEach { cfg ->
                    val extras = listOfNotNull(
                        cfg.ipRange.takeIf { it.isNotBlank() }?.let { "range $it" },
                        cfg.gateway.takeIf { it.isNotBlank() }?.let { "gateway $it" },
                    ).joinToString(" · ")
                    DetailRow(
                        label = cfg.subnet.ifBlank { "(auto subnet)" },
                        value = extras.ifBlank { "automatic" },
                        mono = true,
                        stacked = extras.length > 32,
                    )
                }
            }
        }
        if (n.endpoints.isNotEmpty()) {
            DetailSection(title = "Connected containers", trailing = n.endpoints.size.toString()) {
                n.endpoints.forEach { ep ->
                    val value = buildList {
                        if (ep.ipv4.isNotBlank()) add(ep.ipv4)
                        if (ep.ipv6.isNotBlank()) add(ep.ipv6)
                        if (ep.aliases.isNotEmpty()) add("aliases: ${ep.aliases.joinToString(", ")}")
                    }.joinToString(" · ").ifBlank { ep.id.take(12) }
                    DetailRow(
                        label = ep.name.ifBlank { ep.id.take(12) },
                        value = value,
                        mono = true,
                        stacked = value.length > 32,
                    )
                }
            }
        }
        if (n.options.isNotEmpty()) {
            DetailSection(title = "Options", trailing = n.options.size.toString()) {
                DetailEntries(n.options.toSortedMap().toList(), mono = true)
            }
        }
        if (n.labels.isNotEmpty()) {
            DetailSection(title = "Labels", trailing = n.labels.size.toString()) {
                DetailEntries(n.labels.toSortedMap().toList())
            }
        }
    }
}
