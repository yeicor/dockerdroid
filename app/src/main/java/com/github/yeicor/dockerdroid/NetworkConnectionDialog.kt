package com.github.yeicor.dockerdroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun NetworkConnectionDialog(
    api: EngineApi,
    network: NetworkInfo,
    containers: List<ContainerInfo>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busyKey by remember(network.name) { mutableStateOf<String?>(null) }
    var error by remember(network.name) { mutableStateOf<String?>(null) }
    var staticIpv4 by remember(network.name) { mutableStateOf("") }
    var aliasesText by remember(network.name) { mutableStateOf("") }
    val restricted = network.name == "host" || network.name == "none"
    val trimmedIpv4 = staticIpv4.trim()
    val ipv4Valid = trimmedIpv4.isEmpty() || isValidIpv4Address(trimmedIpv4)
    val aliasesError = runCatching { parseNetworkAliases(aliasesText) }.exceptionOrNull()?.message
    val aliasesValid = aliasesError == null
    val trimmedAliases = if (aliasesValid) parseNetworkAliases(aliasesText) else emptyList()
    val subnetHint = network.ipam.firstOrNull { it.subnet.isNotBlank() }?.subnet.orEmpty()

    fun runAction(key: String, onSuccess: () -> Unit = {}, block: suspend () -> Unit) {
        scope.launch {
            busyKey = key
            error = null
            try {
                withContext(Dispatchers.IO) { block() }
                onSuccess()
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busyKey = null
            }
        }
    }

    val available = containers
        .filter { c -> network.endpoints.none { it.id == c.id || it.name == c.name } }
        .sortedBy { it.name }

    CompactDialog(
        onDismissRequest = { if (busyKey == null) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Connections · ${network.name}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${network.endpoints.size} connected · ${network.driver}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (busyKey != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                error?.let { NoticeBanner(it, ErrRed) }
                if (restricted) {
                    NoticeBanner("This built-in network cannot be changed.", DimText)
                }

                Text(
                    text = "Connected containers",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (network.endpoints.isEmpty()) {
                    Text(
                        text = "No containers connected.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                network.endpoints.forEach { ep ->
                    val linked = containers.firstOrNull { it.id == ep.id || it.name == ep.name }
                    val address = ep.ipv4.ifBlank { ep.ipv6 }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = ep.name.ifBlank { ep.id.take(12) },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val details = buildList {
                                if (address.isNotBlank()) add(address)
                                if (ep.aliases.isNotEmpty()) add(ep.aliases.joinToString(", "))
                                if (linked != null) add(linked.state)
                            }.joinToString(" · ")
                            if (details.isNotBlank()) {
                                Text(
                                    text = details,
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        CompactAction(
                            text = "Disconnect",
                            color = WarnAmber,
                            enabled = busyKey == null && !restricted,
                            onClick = {
                                runAction("dis:${ep.id}") {
                                    api.disconnectNetwork(network.name, linked?.id ?: ep.id)
                                }
                            },
                        )
                    }
                }

                Text(
                    text = "Add container",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (restricted) {
                    Text(
                        text = "Not available for this network.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (available.isEmpty()) {
                    Text(
                        text = "Every container is already connected.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    OutlinedTextField(
                        value = aliasesText,
                        onValueChange = { aliasesText = it },
                        label = { Text("Network aliases (optional)") },
                        placeholder = { Text("web, api.local") },
                        supportingText = if (!aliasesValid) {
                            { Text(aliasesError.orEmpty(), fontSize = 10.sp) }
                        } else {
                            null
                        },
                        singleLine = true,
                        enabled = busyKey == null,
                        isError = !aliasesValid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = staticIpv4,
                        onValueChange = { staticIpv4 = it.trim() },
                        label = { Text("Static IPv4 (optional)") },
                        placeholder = { Text("172.20.0.10") },
                        supportingText = {
                            Text(
                                text = when {
                                    !ipv4Valid -> "Enter a valid IPv4 address without a prefix length."
                                    subnetHint.isNotBlank() -> "Leave blank for automatic IPAM · subnet $subnetHint"
                                    else -> "Leave blank for automatic IPAM."
                                },
                                fontSize = 10.sp,
                                color = if (!ipv4Valid) ErrRed else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        singleLine = true,
                        enabled = busyKey == null,
                        isError = !ipv4Valid,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 12.sp,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                available.forEach { c ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = c.name,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${c.state} · ${c.image}",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        CompactAction(
                            text = "Connect",
                            color = AccentBlue,
                            enabled = busyKey == null && ipv4Valid && aliasesValid,
                            onClick = {
                                val requestedIp = trimmedIpv4
                                val requestedAliases = trimmedAliases
                                runAction(
                                    key = "con:${c.id}",
                                    onSuccess = {
                                        if (requestedIp.isNotEmpty()) staticIpv4 = ""
                                        if (requestedAliases.isNotEmpty()) aliasesText = ""
                                    },
                                ) {
                                    api.connectNetwork(network.name, c.id, requestedIp, requestedAliases)
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = busyKey == null) { Text("Close") }
        },
    )
}

private fun NetworkInfo.isAttachedTo(container: ContainerInfo): Boolean =
    endpoints.any { it.id == container.id || it.name == container.name } ||
        container.networks.containsKey(name) ||
        container.networkAliases.containsKey(name)

@Composable
fun ContainerNetworkDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var networks by remember(container.id) { mutableStateOf<List<NetworkInfo>?>(null) }
    var loadError by remember(container.id) { mutableStateOf<String?>(null) }
    var activeError by remember(container.id) { mutableStateOf<String?>(null) }
    var busyKey by remember(container.id) { mutableStateOf<String?>(null) }
    var reloadTick by remember(container.id) { mutableStateOf(0) }
    var staticIpv4 by remember(container.id) { mutableStateOf("") }
    var aliasesText by remember(container.id) { mutableStateOf("") }
    val trimmedIpv4 = staticIpv4.trim()
    val ipv4Valid = trimmedIpv4.isEmpty() || isValidIpv4Address(trimmedIpv4)
    val aliasesError = runCatching { parseNetworkAliases(aliasesText) }.exceptionOrNull()?.message
    val aliasesValid = aliasesError == null
    val trimmedAliases = if (aliasesValid) parseNetworkAliases(aliasesText) else emptyList()
    val allNetworks = networks.orEmpty()
    val attached = allNetworks.filter { it.isAttachedTo(container) }.sortedBy { it.name }
    val available = allNetworks
        .filter { it.name != "host" && it.name != "none" && !it.isAttachedTo(container) }
        .sortedBy { it.name }

    LaunchedEffect(container.id, reloadTick) {
        try {
            networks = withContext(Dispatchers.IO) { api.listNetworks() }
            loadError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = e.message ?: e.toString()
        }
    }

    fun runAction(key: String, onSuccess: () -> Unit = {}, block: suspend () -> Unit) {
        scope.launch {
            busyKey = key
            activeError = null
            try {
                withContext(Dispatchers.IO) { block() }
                onSuccess()
                reloadTick++
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                activeError = e.message ?: e.toString()
            } finally {
                busyKey = null
            }
        }
    }

    CompactDialog(
        onDismissRequest = { if (busyKey == null) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Networks · ${container.name}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${attached.size} connected · ${container.state}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (busyKey != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                activeError?.let { NoticeBanner(it, ErrRed) }
                loadError?.let { NoticeBanner(it, ErrRed) }
                if (networks == null && loadError == null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                Text(
                    text = "Connected networks",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (networks != null && attached.isEmpty()) {
                    Text(
                        text = "No user networks connected.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                attached.forEach { net ->
                    val endpoint = net.endpoints.firstOrNull { it.id == container.id || it.name == container.name }
                    val address = endpoint?.ipv4?.takeIf { it.isNotBlank() }
                        ?: endpoint?.ipv6.orEmpty().ifBlank { container.networks[net.name].orEmpty() }
                    val aliases = endpoint?.aliases?.takeIf { it.isNotEmpty() }
                        ?: container.networkAliases[net.name].orEmpty()
                    val restricted = net.name == "host" || net.name == "none"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = net.name,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val details = buildList {
                                add(net.driver)
                                if (address.isNotBlank()) add(address)
                                if (aliases.isNotEmpty()) add(aliases.joinToString(", "))
                                if (restricted) add("built-in")
                            }.joinToString(" · ")
                            Text(
                                text = details,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        CompactAction(
                            text = "Disconnect",
                            color = WarnAmber,
                            enabled = busyKey == null && !restricted,
                            onClick = {
                                runAction("dis:${net.name}") {
                                    api.disconnectNetwork(net.name, container.id)
                                }
                            },
                        )
                    }
                }

                Text(
                    text = "Connect network",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (networks != null && available.isEmpty()) {
                    Text(
                        text = "No other networks available.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (available.isNotEmpty()) {
                    OutlinedTextField(
                        value = aliasesText,
                        onValueChange = { aliasesText = it },
                        label = { Text("Network aliases (optional)") },
                        placeholder = { Text("web, api.local") },
                        supportingText = if (!aliasesValid) {
                            { Text(aliasesError.orEmpty(), fontSize = 10.sp) }
                        } else {
                            null
                        },
                        singleLine = true,
                        enabled = busyKey == null,
                        isError = !aliasesValid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = staticIpv4,
                        onValueChange = { staticIpv4 = it.trim() },
                        label = { Text("Static IPv4 (optional)") },
                        placeholder = { Text("172.20.0.10") },
                        supportingText = {
                            Text(
                                text = if (!ipv4Valid) {
                                    "Enter a valid IPv4 address without a prefix length."
                                } else {
                                    "Leave blank for automatic IPAM."
                                },
                                fontSize = 10.sp,
                                color = if (!ipv4Valid) ErrRed else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        singleLine = true,
                        enabled = busyKey == null,
                        isError = !ipv4Valid,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 12.sp,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    available.forEach { net ->
                        val subnet = net.ipam.firstOrNull { it.subnet.isNotBlank() }?.subnet.orEmpty()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                Text(
                                    text = net.name,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildList {
                                        add(net.driver)
                                        if (subnet.isNotBlank()) add(subnet)
                                        if (net.project.isNotBlank()) add("compose ${net.project}")
                                    }.joinToString(" · "),
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            CompactAction(
                                text = "Connect",
                                color = AccentBlue,
                                enabled = busyKey == null && ipv4Valid && aliasesValid,
                                onClick = {
                                    val requestedIp = trimmedIpv4
                                    val requestedAliases = trimmedAliases
                                    runAction(
                                        key = "con:${net.name}",
                                        onSuccess = {
                                            if (requestedIp.isNotEmpty()) staticIpv4 = ""
                                            if (requestedAliases.isNotEmpty()) aliasesText = ""
                                        },
                                    ) {
                                        api.connectNetwork(net.name, container.id, requestedIp, requestedAliases)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = busyKey == null) { Text("Close") }
        },
    )
}
