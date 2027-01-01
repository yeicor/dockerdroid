package com.github.yeicor.dockerdroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun UpdatesCard() {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsState()
    var autoCheck by remember { mutableStateOf(AppPrefs.autoUpdateCheck(context)) }
    val installed = remember { AppUpdater.currentVersion(context) }
    val release = state.release
    val lastChecked = state.lastCheckedAt.takeIf { it > 0 } ?: AppPrefs.lastUpdateCheck(context)

    LaunchedEffect(Unit) {
        AppUpdater.checkIfDue(context)
    }

    CollapsibleCard(
        title = "Updates",
        trailing = {
            val tag = when (state.phase) {
                UpdatePhase.CHECKING -> "Checking…" to DimText
                UpdatePhase.AVAILABLE -> "Update available" to WarnAmber
                UpdatePhase.DOWNLOADING -> "Downloading" to AccentBlue
                UpdatePhase.READY -> "Ready to install" to OkGreen
                UpdatePhase.UP_TO_DATE -> "Up to date" to OkGreen
                UpdatePhase.ERROR -> "Check failed" to ErrRed
                UpdatePhase.IDLE -> {
                    if (installed.isNotBlank()) "v$installed" to DimText else "—" to DimText
                }
            }
            SmallTag(tag.first, tag.second)
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Check automatically", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    "Check GitHub Releases at most once a day.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = autoCheck,
                onCheckedChange = {
                    autoCheck = it
                    AppPrefs.setAutoUpdateCheck(context, it)
                    if (it) AppUpdater.checkIfDue(context)
                },
            )
        }

        KV("Installed", if (installed.isBlank()) "Unknown" else "v$installed")
        if (release != null && state.phase != UpdatePhase.CHECKING && state.phase != UpdatePhase.ERROR) {
            KV("Latest", release.tag)
        }
        if (lastChecked > 0) {
            KV("Last checked", formatEpochMillis(lastChecked))
        }

        when (state.phase) {
            UpdatePhase.IDLE -> Text(
                "Checks the latest GitHub release, downloads the APK and verifies its checksum before installing.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UpdatePhase.CHECKING -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    "Checking GitHub Releases…",
                    fontSize = 12.sp,
                    color = DimText,
                )
            }
            UpdatePhase.UP_TO_DATE -> NoticeBanner(
                text = "DockerDroid ${if (installed.isBlank()) "is" else "v$installed is"} up to date.",
                color = OkGreen,
            )
            UpdatePhase.AVAILABLE -> NoticeBanner(
                text = "DockerDroid ${release?.tag ?: "update"} is available.",
                color = WarnAmber,
            )
            UpdatePhase.DOWNLOADING -> {
                NoticeBanner(
                    text = "Downloading ${release?.tag ?: "update"}…",
                    color = AccentBlue,
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (state.totalBytes > 0) {
                    Text(
                        "${formatBytes(state.downloadedBytes)} / ${formatBytes(state.totalBytes)}",
                        fontSize = 12.sp,
                        color = DimText,
                    )
                } else if (state.downloadedBytes > 0) {
                    Text(formatBytes(state.downloadedBytes), fontSize = 12.sp, color = DimText)
                }
            }
            UpdatePhase.READY -> NoticeBanner(
                text = "${release?.tag ?: "Update"} downloaded and SHA-256 verified.",
                color = OkGreen,
            )
            UpdatePhase.ERROR -> Unit
        }

        state.message?.let { NoticeBanner(it, AccentBlue) }
        state.error?.let { NoticeBanner(it, ErrRed) }

        if (release != null &&
            release.notes.isNotBlank() &&
            (state.phase == UpdatePhase.AVAILABLE ||
                state.phase == UpdatePhase.DOWNLOADING ||
                state.phase == UpdatePhase.READY)
        ) {
            Text("Release notes", fontSize = 11.sp, color = DimText)
            Text(
                text = release.notes,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 12,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val actions = buildList {
            if (state.phase == UpdatePhase.AVAILABLE ||
                state.phase == UpdatePhase.DOWNLOADING ||
                state.phase == UpdatePhase.READY
            ) {
                add(
                    ActionItem(
                        label = when (state.phase) {
                            UpdatePhase.READY -> "Install update"
                            UpdatePhase.DOWNLOADING -> "Downloading…"
                            else -> "Download & install"
                        },
                        enabled = state.phase != UpdatePhase.DOWNLOADING,
                        primary = true,
                        onClick = {
                            if (state.phase == UpdatePhase.READY) {
                                AppUpdater.install(context)
                            } else {
                                AppUpdater.downloadAndInstall(context)
                            }
                        },
                    )
                )
            }
            add(
                ActionItem(
                    label = if (state.phase == UpdatePhase.CHECKING) "Checking…" else "Check now",
                    enabled = state.phase != UpdatePhase.CHECKING && state.phase != UpdatePhase.DOWNLOADING,
                    primary = state.phase != UpdatePhase.AVAILABLE &&
                        state.phase != UpdatePhase.DOWNLOADING &&
                        state.phase != UpdatePhase.READY,
                    onClick = { AppUpdater.checkNow(context) },
                )
            )
        }
        ActionBar(actions = actions)

        Text(
            "Uses GitHub Releases over HTTPS, verifies SHA-256 and the APK signing certificate, then opens Android's package installer. Android asks you to confirm installation; no app store is involved.",
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = DimText,
        )
    }
}
