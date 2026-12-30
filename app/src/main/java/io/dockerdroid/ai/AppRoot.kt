package io.dockerdroid.ai

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class AppTab(val title: String) {
    Engine("Engine"),
    Resources("Resources"),
    Assistant("Assistant"),
    Terminal("Terminal"),
    Settings("Settings"),
}

private fun AppTab.iconRes(): Int = when (this) {
    AppTab.Engine -> R.drawable.ic_tab_engine
    AppTab.Resources -> R.drawable.ic_tab_containers
    AppTab.Assistant -> R.drawable.ic_tab_opencode
    AppTab.Terminal -> R.drawable.ic_tab_terminal
    AppTab.Settings -> R.drawable.ic_tab_settings
}

data class ComposeImportDraft(
    val content: String,
    val suggestedName: String = "",
)

data class DockerFilesRequest(
    val rootId: String = "volumes",
    val documentPath: String? = null,
)

/** One-shot navigation requests from launcher shortcuts, widgets, tiles, dashboard tiles and share intents. */
object AppNavigation {
    private val _tabRequest = MutableStateFlow<String?>(null)
    val tabRequest: StateFlow<String?> = _tabRequest
    private val _resourceSectionRequest = MutableStateFlow<ResourceSection?>(null)
    val resourceSectionRequest: StateFlow<ResourceSection?> = _resourceSectionRequest
    private val _composeImportDraft = MutableStateFlow<ComposeImportDraft?>(null)
    val composeImportDraft: StateFlow<ComposeImportDraft?> = _composeImportDraft
    private val _dockerFilesRequest = MutableStateFlow<DockerFilesRequest?>(null)
    val dockerFilesRequest: StateFlow<DockerFilesRequest?> = _dockerFilesRequest

    fun requestTab(tab: AppTab) {
        _tabRequest.value = tab.name
    }

    fun consumeTabRequest() {
        _tabRequest.value = null
    }

    fun requestResourceSection(section: ResourceSection) {
        _resourceSectionRequest.value = section
        requestTab(AppTab.Resources)
    }

    fun consumeResourceSection() {
        _resourceSectionRequest.value = null
    }

    fun requestComposeImport(draft: ComposeImportDraft) {
        _composeImportDraft.value = draft
        requestResourceSection(ResourceSection.Compose)
    }

    fun consumeComposeImportDraft() {
        _composeImportDraft.value = null
    }

    fun requestDockerFiles(rootId: String = "volumes", documentPath: String? = null) {
        _dockerFilesRequest.value = DockerFilesRequest(rootId = rootId, documentPath = documentPath)
    }

    fun consumeDockerFilesRequest() {
        _dockerFilesRequest.value = null
    }
}

@Suppress("DEPRECATION")
private fun applyImmersive(activity: MainActivity, enabled: Boolean) {
    val decor = activity.window.decorView
    decor.systemUiVisibility = if (enabled) {
        View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    } else {
        View.SYSTEM_UI_FLAG_VISIBLE
    }
}

@Composable
fun AppRoot(activity: MainActivity) {
    val context = LocalContext.current
    val status by EngineController.status.collectAsState()
    val stopConfirm by EngineController.stopConfirmation.collectAsState()
    val fullscreen by TerminalController.fullscreen.collectAsState()
    val requestedTab by AppNavigation.tabRequest.collectAsState()
    val filesRequest by AppNavigation.dockerFilesRequest.collectAsState()
    val activeHandshake = (status as? EngineStatus.Running)?.handshake
    val filesApi = remember(activeHandshake) { activeHandshake?.let { EngineApi(it) } }
    val assistantRevision by AssistantState.revision.collectAsState()
    val assistantProvider = remember(assistantRevision) { AppPrefs.assistantProvider(context) }
    var tabName by rememberSaveable { mutableStateOf(AppTab.Engine.name) }
    var showAssistantQuick by rememberSaveable { mutableStateOf(false) }
    val tab = AppTab.values().firstOrNull { it.name == tabName } ?: AppTab.Engine
    var terminalMounted by rememberSaveable { mutableStateOf(tab == AppTab.Terminal) }
    val immersive = tab == AppTab.Terminal && fullscreen

    LaunchedEffect(status, assistantProvider) {
        if (status !is EngineStatus.Running || assistantProvider == AssistantProvider.NONE) {
            showAssistantQuick = false
        }
    }

    LaunchedEffect(requestedTab) {
        val target = requestedTab ?: return@LaunchedEffect
        if (AppTab.values().any { it.name == target }) tabName = target
        AppNavigation.consumeTabRequest()
    }
    LaunchedEffect(tab) {
        if (tab == AppTab.Terminal) {
            terminalMounted = true
        } else {
            TerminalController.setFullscreen(false)
        }
    }
    DisposableEffect(immersive) {
        applyImmersive(activity, immersive)
        onDispose {
            if (immersive) applyImmersive(activity, false)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF070B10),
                        MaterialTheme.colorScheme.background,
                        Color(0xFF0B1219),
                    )
                )
            ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (terminalMounted) {
                    Box(
                        modifier = if (tab == AppTab.Terminal) {
                            Modifier.fillMaxSize()
                        } else {
                            Modifier.size(0.dp)
                        },
                    ) {
                        TerminalScreen(active = tab == AppTab.Terminal)
                    }
                }
                if (tab != AppTab.Terminal) {
                    when (tab) {
                        AppTab.Engine -> DashboardScreen(
                            status = status,
                            onOpenImages = { AppNavigation.requestResourceSection(ResourceSection.Images) },
                            onOpenContainers = { section -> AppNavigation.requestResourceSection(section) },
                        )
                        AppTab.Resources -> ResourcesScreen(
                            status = status,
                            onOpenTerminal = { tabName = AppTab.Terminal.name },
                            onOpenAssistant = { tabName = AppTab.Assistant.name },
                        )
                        AppTab.Assistant -> AssistantScreen(status) {
                            tabName = AppTab.Terminal.name
                        }
                        AppTab.Settings -> SettingsScreen(status, activity)
                        AppTab.Terminal -> Unit
                    }
                }
            }
            if (!immersive) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            AppTab.values().forEach { item ->
                                val selected = item == tab
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .selectable(
                                            selected = selected,
                                            onClick = { tabName = item.name },
                                            role = Role.Tab,
                                        )
                                        .padding(vertical = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(
                                                if (selected) {
                                                    MaterialTheme.colorScheme.primaryContainer
                                                } else {
                                                    Color.Transparent
                                                }
                                            )
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            painter = painterResource(item.iconRes()),
                                            contentDescription = null,
                                            tint = if (selected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Text(
                                        text = item.title,
                                        fontSize = 9.5.sp,
                                        lineHeight = 12.sp,
                                        letterSpacing = 0.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val showAssistantFab = assistantProvider != AssistantProvider.NONE &&
            status is EngineStatus.Running &&
            (tab == AppTab.Engine || tab == AppTab.Resources) &&
            !immersive
        if (showAssistantFab) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 78.dp),
            ) {
                AssistantFab { showAssistantQuick = true }
            }
        }

        if (showAssistantQuick) {
            val running = status as? EngineStatus.Running
            if (running != null && assistantProvider != AssistantProvider.NONE) {
                AssistantQuickDialog(
                    api = EngineApi(running.handshake),
                    onDismiss = { showAssistantQuick = false },
                    onOpenTerminal = { tabName = AppTab.Terminal.name },
                    onOpenAssistant = { tabName = AppTab.Assistant.name },
                )
            }
        }

        if (stopConfirm) {
            ConfirmActionDialog(
                title = "Stop engine?",
                message = "Running containers stop; data is kept.",
                confirmLabel = "Stop",
                onDismiss = { EngineController.clearStopConfirmation() },
                onConfirm = {
                    EngineController.clearStopConfirmation()
                    EngineService.stop(context)
                },
            )
        }

        filesRequest?.let { request ->
            DockerFilesBrowserDialog(
                api = filesApi,
                initialPath = request.documentPath?.takeIf { it.isNotBlank() } ?: "/",
                onDismiss = { AppNavigation.consumeDockerFilesRequest() },
            )
        }
    }
}
