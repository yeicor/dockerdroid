package io.dockerdroid.ai

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class AppTab(val title: String) {
    Engine("Engine"),
    Images("Images"),
    Containers("Containers"),
    OpenCode("OpenCode"),
    Terminal("Terminal"),
    Settings("Settings"),
}

/** One-shot navigation requests from launcher shortcuts, widgets and tiles. */
object AppNavigation {
    private val _tabRequest = MutableStateFlow<String?>(null)
    val tabRequest: StateFlow<String?> = _tabRequest

    fun requestTab(tab: AppTab) {
        _tabRequest.value = tab.name
    }

    fun consumeTabRequest() {
        _tabRequest.value = null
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
    var tabName by rememberSaveable { mutableStateOf(AppTab.Engine.name) }
    val tab = AppTab.values().firstOrNull { it.name == tabName } ?: AppTab.Engine
    val immersive = tab == AppTab.Terminal && fullscreen

    LaunchedEffect(requestedTab) {
        val target = requestedTab ?: return@LaunchedEffect
        if (AppTab.values().any { it.name == target }) tabName = target
        AppNavigation.consumeTabRequest()
    }
    LaunchedEffect(tab) {
        if (tab != AppTab.Terminal) TerminalController.setFullscreen(false)
    }
    DisposableEffect(immersive) {
        applyImmersive(activity, immersive)
        onDispose {
            if (immersive) applyImmersive(activity, false)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                when (tab) {
                    AppTab.Engine -> DashboardScreen(status)
                    AppTab.Images -> ImagesScreen(status)
                    AppTab.Containers -> ContainersScreen(status) {
                        tabName = AppTab.Terminal.name
                    }
                    AppTab.OpenCode -> AgentScreen(status) {
                        tabName = AppTab.Terminal.name
                    }
                    AppTab.Terminal -> TerminalScreen()
                    AppTab.Settings -> SettingsScreen(status, activity)
                }
            }
            if (!immersive) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    AppTab.values().forEach { item ->
                        val selected = item == tab
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(
                                    if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .clickable { tabName = item.name },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = item.title,
                                fontSize = 9.sp,
                                letterSpacing = 0.sp,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 1.dp),
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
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
    }
}
