package com.github.yeicor.dockerdroid

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class AssistantResource {
    abstract val title: String
    abstract val summary: String
    abstract suspend fun buildContext(api: EngineApi): String

    data class Container(val container: ContainerInfo) : AssistantResource() {
        override val title: String = "Container ${container.name}"
        override val summary: String =
            "${container.image} · ${container.state} · ${container.shortId}"

        override suspend fun buildContext(api: EngineApi): String = withContext(Dispatchers.IO) {
            val info = optionalFetch(container) { api.inspectContainer(container.id) }
            val composeDetail = if (info.composeProject.isNotBlank()) {
                optionalFetch(null) { api.getComposeProject(info.composeProject) }
            } else {
                null
            }
            buildString {
                appendLine("### Container")
                appendLine("- Name: `${info.name}`")
                appendLine("- ID: `${info.id}`")
                appendLine("- Image: `${info.image}`")
                appendLine("- State: `${info.state}` (${info.status})")
                if (info.state == "exited" || info.exitCode != 0) {
                    appendLine("- Exit code: ${info.exitCode}")
                }
                if (info.agent.isNotBlank()) appendLine("- Agent label: `${info.agent}`")
                if (info.composeProject.isNotBlank()) {
                    appendLine(
                        "- Compose: `${info.composeProject}`" +
                            if (info.composeService.isNotBlank()) " / service `${info.composeService}`" else ""
                    )
                }
                if (info.command.isNotBlank()) appendLine("- Command: `${info.command}`")
                if (info.createdAt.isNotBlank()) {
                    appendLine("- Created: ${formatTimestamp(info.createdAt)}")
                }
                if (info.startedAt.isNotBlank()) {
                    appendLine("- Started: ${formatTimestamp(info.startedAt)}")
                }
                if (info.finishedAt.isNotBlank()) {
                    appendLine("- Finished: ${formatTimestamp(info.finishedAt)}")
                }
                if (info.restartCount > 0) appendLine("- Restart count: ${info.restartCount}")
                if (info.restartPolicy.isNotBlank()) {
                    appendLine("- Restart policy: `${info.restartPolicy}`")
                }
                if (info.ports.isNotEmpty()) {
                    appendLine("- Ports:")
                    info.ports.forEach { appendLine("  - `$it`") }
                }
                if (info.mounts.isNotEmpty()) {
                    appendLine("- Mounts:")
                    info.mounts.forEach { mount ->
                        appendLine(
                            "  - type=${mount.type} name=${mount.name.ifBlank { "-" }} " +
                                "source=${mount.source.ifBlank { "-" }} destination=${mount.destination} " +
                                "mode=${mount.mode.ifBlank { "-" }} rw=${mount.rw}"
                        )
                    }
                }
                if (composeDetail != null && composeDetail.content.isNotBlank()) {
                    appendLine()
                    appendLine("#### Compose file (${composeDetail.project.configFile})")
                    appendLine("```yaml")
                    appendLine(composeDetail.content.trim())
                    appendLine("```")
                }
            }
        }
    }

    data class Image(val image: ImageInfo) : AssistantResource() {
        override val title: String = "Image ${image.displayName}"
        override val summary: String =
            "ID ${image.shortId} · ${formatBytes(image.size)}" +
                if (image.platform.isNotBlank()) " · ${image.platform}" else ""

        override suspend fun buildContext(api: EngineApi): String = withContext(Dispatchers.IO) {
            val detail = optionalFetch(null) { api.inspectImage(image.repoTags.firstOrNull() ?: image.id) }
            buildString {
                appendLine("### Image")
                appendLine("- Reference: `${image.displayName}`")
                appendLine("- ID: `${image.id}`")
                appendLine("- Tags: ${image.repoTags.joinToString(", ") { "`$it`" }.ifBlank { "<none>" }}")
                if (image.platform.isNotBlank()) appendLine("- Platform: `${image.platform}`")
                appendLine("- Size: ${formatBytes(image.size)}")
                if (image.created.isNotBlank()) appendLine("- Created: ${formatTimestamp(image.created)}")
                if (image.source.isNotBlank()) appendLine("- Source: `${image.source}`")
                if (detail != null) {
                    if (detail.repoDigests.isNotEmpty()) {
                        appendLine("- Digests:")
                        detail.repoDigests.forEach { appendLine("  - `$it`") }
                    }
                    val platform = listOf(detail.os, detail.architecture, detail.variant)
                        .filter { it.isNotBlank() }
                        .joinToString("/")
                    if (platform.isNotBlank()) appendLine("- Image platform: `$platform`")
                    if (detail.author.isNotBlank()) appendLine("- Author: `${detail.author}`")
                    if (detail.comment.isNotBlank()) appendLine("- Comment: ${detail.comment}")
                    if (detail.workingDir.isNotBlank()) appendLine("- Working dir: `${detail.workingDir}`")
                    if (detail.user.isNotBlank()) appendLine("- User: `${detail.user}`")
                    if (detail.entrypoint.isNotEmpty()) {
                        appendLine("- Entrypoint: `${detail.entrypoint.joinToString(" ")}`")
                    }
                    if (detail.cmd.isNotEmpty()) appendLine("- Cmd: `${detail.cmd.joinToString(" ")}`")
                    if (detail.exposedPorts.isNotEmpty()) {
                        appendLine("- Exposed ports: ${detail.exposedPorts.joinToString(", ")}")
                    }
                    if (detail.labels.isNotEmpty()) {
                        appendLine("- Labels:")
                        detail.labels.toSortedMap().forEach { (key, value) ->
                            appendLine("  - `$key=$value`")
                        }
                    }
                }
            }
        }
    }

    data class Compose(
        val project: ComposeProject,
        val containers: List<ContainerInfo> = emptyList(),
    ) : AssistantResource() {
        override val title: String = "Compose ${project.name}"
        override val summary: String =
            "${project.running}/${project.total} running · ${project.status} · ${project.fileName.ifBlank { "no config" }}"

        override suspend fun buildContext(api: EngineApi): String = withContext(Dispatchers.IO) {
            val detail = optionalFetch(null) { api.getComposeProject(project.name) }
            val info = detail?.project ?: project
            val related = optionalFetch(containers) {
                api.listContainers(true).filter { it.composeProject == info.name }
            }.ifEmpty { containers }
            buildString {
                appendLine("### Compose project")
                appendLine("- Name: `${info.name}`")
                appendLine("- Status: `${info.status}` (${info.running}/${info.total} running)")
                appendLine("- Managed file: ${if (info.managed) "yes" else "no"}")
                if (info.configFile.isNotBlank()) appendLine("- Config file: `${info.configFile}`")
                if (info.services.isNotEmpty()) {
                    appendLine("- Services: ${info.services.joinToString(", ") { "`$it`" }}")
                }
                val updated = formatEpochMillis(info.updatedAt)
                if (updated.isNotBlank()) appendLine("- Updated: $updated")
                if (info.services.isEmpty() && related.isEmpty()) {
                    appendLine("- Containers: none")
                } else if (related.isNotEmpty()) {
                    appendLine("- Containers:")
                    related.forEach { c ->
                        val service = c.composeService.ifBlank { c.name }
                        appendLine(
                            "  - `$service` (${c.name}, id ${c.shortId}): ${c.state}, image `${c.image}`" +
                                if (c.ports.isNotEmpty()) ", ports ${c.ports.joinToString(", ")}" else ""
                        )
                    }
                }
                val config = detail?.content.orEmpty()
                if (config.isNotBlank()) {
                    appendLine()
                    appendLine("#### Compose file")
                    appendLine("```yaml")
                    appendLine(config.trim())
                    appendLine("```")
                }
            }
        }
    }

    data class Volume(val volume: VolumeInfo) : AssistantResource() {
        override val title: String = "Volume ${volume.name}"
        override val summary: String =
            "${volume.driver} · ${if (volume.inUse) "in use" else "unused"}" +
                if (volume.mountpoint.isNotBlank()) " · ${volume.mountpoint}" else ""

        override suspend fun buildContext(api: EngineApi): String = withContext(Dispatchers.IO) {
            val info = optionalFetch(volume) {
                api.listVolumes().firstOrNull { it.name == volume.name } ?: volume
            }
            val containers = optionalFetch(emptyList()) {
                api.listContainers(true).filter { c ->
                    c.mounts.any { it.name == info.name || it.source == info.mountpoint }
                }
            }
            buildString {
                appendLine("### Volume")
                appendLine("- Name: `${info.name}`")
                appendLine("- Driver: `${info.driver}`")
                appendLine("- In use: ${info.inUse}")
                if (info.mountpoint.isNotBlank()) appendLine("- Mountpoint: `${info.mountpoint}`")
                if (info.createdAt.isNotBlank()) {
                    appendLine("- Created: ${formatTimestamp(info.createdAt)}")
                }
                if (info.project.isNotBlank()) appendLine("- Compose project: `${info.project}`")
                if (info.usedBy.isNotEmpty()) {
                    appendLine("- Used by (reported): ${info.usedBy.joinToString(", ") { "`$it`" }}")
                }
                if (containers.isNotEmpty()) {
                    appendLine("- Mounted in containers:")
                    containers.forEach { c ->
                        val mount = c.mounts.firstOrNull { it.name == info.name || it.source == info.mountpoint }
                        appendLine(
                            "  - `${c.name}` (${c.state}) at `${mount?.destination.orEmpty()}`" +
                                (if (mount != null) " mode=${mount.mode.ifBlank { if (mount.rw) "rw" else "ro" }}" else "")
                        )
                    }
                } else {
                    appendLine("- Mounted in containers: none")
                }
            }
        }
    }

    data class Network(val network: NetworkInfo) : AssistantResource() {
        override val title: String = "Network ${network.name}"
        override val summary: String =
            "${network.driver} · ${network.shortId} · ${network.scope}" +
                if (network.builtin) " · built-in" else ""

        override suspend fun buildContext(api: EngineApi): String = withContext(Dispatchers.IO) {
            val info = optionalFetch(network) {
                api.listNetworks().firstOrNull { it.name == network.name || it.id == network.id } ?: network
            }
            buildString {
                appendLine("### Network")
                appendLine("- Name: `${info.name}`")
                appendLine("- ID: `${info.id}`")
                appendLine("- Driver: `${info.driver}`")
                appendLine("- Scope: `${info.scope}`")
                appendLine("- Built-in: ${info.builtin}")
                appendLine("- Internal: ${info.internal} · Attachable: ${info.attachable} · IPv6: ${info.ipv6}")
                if (info.createdAt.isNotBlank()) {
                    appendLine("- Created: ${formatTimestamp(info.createdAt)}")
                }
                if (info.project.isNotBlank()) appendLine("- Compose project: `${info.project}`")
                if (info.ipam.isNotEmpty()) {
                    appendLine("- IPAM:")
                    info.ipam.forEach { cfg ->
                        appendLine(
                            "  - subnet=${cfg.subnet.ifBlank { "-" }} gateway=${cfg.gateway.ifBlank { "-" }}"
                        )
                    }
                }
                if (info.endpoints.isNotEmpty()) {
                    appendLine("- Endpoints:")
                    info.endpoints.forEach { ep ->
                        val address = ep.ipv4.ifBlank { ep.ipv6 }
                        appendLine("  - `${ep.name}` (${ep.id}) ${address.ifBlank { "no address" }}")
                    }
                } else {
                    appendLine("- Endpoints: none")
                }
                if (info.usedBy.isNotEmpty()) {
                    appendLine("- Used by: ${info.usedBy.joinToString(", ") { "`$it`" }}")
                }
            }
        }
    }
}

private suspend fun <T> optionalFetch(fallback: T, block: suspend () -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        fallback
    }
