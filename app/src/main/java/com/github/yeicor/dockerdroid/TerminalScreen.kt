package com.github.yeicor.dockerdroid

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private data class SpecialKey(val id: String, val label: String)

private data class TerminalRowAction(
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

@Composable
private fun TerminalToolbarRow(
    fontSize: Int,
    onFontSizeChange: (Int) -> Unit,
    actions: List<TerminalRowAction>,
    menuActions: List<TerminalRowAction>,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val labelStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium)
        val gap = 6.dp
        fun actionWidth(label: String) = with(density) {
            measurer.measure(label, labelStyle, maxLines = 1).size.width.toDp()
        } + 20.dp
        val available = if (maxWidth.value.isFinite()) maxWidth else 10_000.dp
        val moreWidth = actionWidth("More ▾")
        val fontStepperWidth = 69.dp
        var remaining = available - fontStepperWidth - moreWidth - gap * 2
        var visibleCount = 0
        for (action in actions) {
            val width = actionWidth(action.label)
            if (width > remaining) break
            visibleCount += 1
            remaining -= width + gap
        }
        val visible = actions.take(visibleCount)
        val hidden = actions.drop(visibleCount)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FontSizeStepper(
                fontSize = fontSize,
                onFontSizeChange = onFontSizeChange,
            )
            visible.forEach { action ->
                CompactAction(
                    text = action.label,
                    enabled = action.enabled,
                    onClick = action.onClick,
                )
            }
            CompactMenuButton(label = "More") { dismiss ->
                hidden.forEach { action ->
                    MenuActionItem(
                        text = action.label,
                        enabled = action.enabled,
                        onClick = {
                            dismiss()
                            action.onClick()
                        },
                    )
                }
                menuActions.forEach { action ->
                    MenuActionItem(
                        text = action.label,
                        enabled = action.enabled,
                        onClick = {
                            dismiss()
                            action.onClick()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun FontSizeStepper(
    fontSize: Int,
    onFontSizeChange: (Int) -> Unit,
) {
    val canDecrease = fontSize > AppPrefs.MIN_TERMINAL_FONT_SIZE
    val canIncrease = fontSize < AppPrefs.MAX_TERMINAL_FONT_SIZE
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f),
        ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .height(30.dp)
                    .semantics { contentDescription = "Decrease font size" }
                    .clickable(enabled = canDecrease) { onFontSizeChange(fontSize - 1) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "A-",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (canDecrease) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    },
                )
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(16.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)),
            )
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .height(30.dp)
                    .semantics { contentDescription = "Increase font size" }
                    .clickable(enabled = canIncrease) { onFontSizeChange(fontSize + 1) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "A+",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (canIncrease) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    },
                )
            }
        }
    }
}

private val specialKeys = listOf(
    SpecialKey("esc", "ESC"),
    SpecialKey("tab", "TAB"),
    SpecialKey("up", "↑"),
    SpecialKey("down", "↓"),
    SpecialKey("left", "←"),
    SpecialKey("right", "→"),
    SpecialKey("home", "HOME"),
    SpecialKey("end", "END"),
    SpecialKey("pageup", "PGUP"),
    SpecialKey("pagedown", "PGDN"),
    SpecialKey("delete", "DEL"),
)

private fun tabStatusColor(status: String): ComposeColor = when {
    status == "Connected" || status.startsWith("Live") -> OkGreen
    status.startsWith("Connecting") || status.startsWith("Loading") ||
        status.startsWith("Resuming") -> WarnAmber
    status == "Paused" || status == "No terminal session" ||
        status.startsWith("Exited") -> DimText
    else -> ErrRed
}

private fun appendTerminalText(view: WebView?, tabId: String, text: String) {
    if (view == null || text.isEmpty()) return
    val idJson = JSONObject.quote(tabId)
    var index = 0
    while (index < text.length) {
        val hardEnd = minOf(text.length, index + 16_000)
        var end = hardEnd
        if (hardEnd < text.length) {
            val newline = text.lastIndexOf('\n', hardEnd - 1)
            if (newline > index) end = newline + 1
        }
        val chunk = text.substring(index, end)
        view.evaluateJavascript(
            "window.appendTerminal($idJson, ${JSONObject.quote(chunk)})",
            null,
        )
        index = end
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TerminalScreen(active: Boolean = true) {
    val context = LocalContext.current
    val tabs by TerminalController.tabs.collectAsState()
    val activeTabId by TerminalController.activeTabId.collectAsState()
    val fullscreen by TerminalController.fullscreen.collectAsState()
    val logRevision by TerminalController.logRevision.collectAsState()
    val engineStatus by EngineController.status.collectAsState()
    val api = (engineStatus as? EngineStatus.Running)?.let { EngineApi(it.handshake) }
    val activeTab = tabs.firstOrNull { it.id == activeTabId }
    val activeLogSnapshot = remember(activeTab?.id, logRevision) {
        activeTab?.takeIf { it.kind == TerminalTabKind.LOG }
            ?.let { TerminalController.logSnapshot(it.id) }
            .orEmpty()
    }

    var pageReady by remember { mutableStateOf(false) }
    var mountWebView by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var openedTabIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var hasSelection by remember { mutableStateOf(false) }
    var modCtrl by remember { mutableStateOf(false) }
    var modAlt by remember { mutableStateOf(false) }
    var modShift by remember { mutableStateOf(false) }
    var showNewShell by remember { mutableStateOf(false) }
    var fontSize by remember { mutableStateOf(AppPrefs.terminalFontSize(context)) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    fun applyTerminalFontSize(size: Int) {
        val clamped = size.coerceIn(
            AppPrefs.MIN_TERMINAL_FONT_SIZE,
            AppPrefs.MAX_TERMINAL_FONT_SIZE,
        )
        fontSize = clamped
        AppPrefs.setTerminalFontSize(context, clamped)
        webViewRef?.evaluateJavascript("window.setTerminalFontSize($clamped)", null)
    }

    LaunchedEffect(activeTabId) {
        hasSelection = false
    }

    LaunchedEffect(Unit) {
        // Paint the tab strip/toolbar first; cold WebView creation can stall
        // the main thread on software-rendered emulators.
        delay(48)
        mountWebView = true
    }

    fun copyClipboardText(text: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("DockerDroid terminal", text))
            Toast.makeText(context, "Copied ${text.length} character(s)", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(context, "Could not access clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    fun pasteFromClipboard() {
        val text = try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(context)?.toString() ?: ""
            } else {
                ""
            }
        } catch (_: Throwable) {
            ""
        }
        if (text.isEmpty()) {
            Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        } else {
            webViewRef?.evaluateJavascript(
                "window.pasteTerminalText(${JSONObject.quote(text)})",
                null,
            )
        }
    }

    fun syncModifiers(ctrl: Boolean, alt: Boolean, shift: Boolean) {
        webViewRef?.evaluateJavascript(
            "window.setTerminalModifiers($ctrl,$alt,$shift)",
            null,
        )
    }

    fun showTerminalKeyboard(view: WebView?) {
        if (view == null) return
        try {
            if (!view.isFocused) view.requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            view.evaluateJavascript(
                "(function(){ if (window.focusTerminalInput) window.focusTerminalInput(); })()",
            ) {
                try {
                    imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Throwable) {
                }
            }
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            view.postDelayed({
                try {
                    if (view.isFocused) {
                        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                            ?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                    }
                } catch (_: Throwable) {
                }
            }, 150)
        } catch (_: Throwable) {
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(if (fullscreen) Modifier.imePadding() else Modifier),
    ) {
        if (!fullscreen) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (tabs.isNotEmpty()) {
                        OverflowRow(
                            modifier = Modifier.weight(1f),
                            spacing = 5.dp,
                            reserveChevronSpace = true,
                        ) {
                            tabs.forEach { tab ->
                                val selected = tab.id == activeTab?.id
                                val dotColor = tabStatusColor(tab.status)
                                var showFullName by remember(tab.id) { mutableStateOf(false) }
                                Box {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant
                                        },
                                        border = BorderStroke(
                                            1.dp,
                                            if (selected) {
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                            },
                                        ),
                                        modifier = Modifier.height(30.dp),
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Row(
                                                modifier = Modifier
                                                    .combinedClickable(
                                                        onLongClickLabel = "Show full tab name",
                                                        onLongClick = { showFullName = true },
                                                        onClick = { TerminalController.selectTab(tab.id) },
                                                    )
                                                    .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(5.dp)
                                                        .clip(CircleShape)
                                                        .background(dotColor),
                                                )
                                                Text(
                                                    text = tab.label,
                                                    fontSize = 11.sp,
                                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                    color = if (selected) {
                                                        MaterialTheme.colorScheme.onPrimaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurface
                                                    },
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.widthIn(max = 128.dp),
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .semantics { contentDescription = "Close tab ${tab.label}" }
                                                    .clickable { TerminalController.closeTab(tab.id) }
                                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = "×",
                                                    fontSize = 14.sp,
                                                    lineHeight = 14.sp,
                                                    color = if (selected) {
                                                        MaterialTheme.colorScheme.onPrimaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    DropdownMenu(
                                        expanded = showFullName,
                                        onDismissRequest = { showFullName = false },
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ) {
                                        Text(
                                            text = tab.label,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier
                                                .widthIn(max = 280.dp)
                                                .padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_add,
                        contentDescription = "+ Shell",
                        color = AccentBlue,
                        onClick = { showNewShell = true },
                    )
                    CompactIconAction(
                        iconRes = R.drawable.ic_action_fullscreen,
                        contentDescription = "Fullscreen",
                        enabled = activeTab != null,
                        onClick = { TerminalController.setFullscreen(true) },
                    )
                }
                activeTab?.let { active ->
                    val actions = when (active.kind) {
                        TerminalTabKind.SHELL -> listOf(
                            TerminalRowAction("Keyboard") { showTerminalKeyboard(webViewRef) },
                            TerminalRowAction("Paste") { pasteFromClipboard() },
                        )
                        TerminalTabKind.LOG -> listOf(
                            TerminalRowAction(
                                label = "Copy all",
                                enabled = activeLogSnapshot.isNotBlank(),
                                onClick = {
                                    val snapshot = TerminalController.logSnapshot(active.id)
                                    if (snapshot.isNotBlank()) {
                                        copyTextToClipboard(context, active.label, snapshot)
                                    }
                                },
                            ),
                            TerminalRowAction(
                                label = "Share",
                                enabled = activeLogSnapshot.isNotBlank(),
                                onClick = {
                                    val snapshot = TerminalController.logSnapshot(active.id)
                                    if (snapshot.isNotBlank()) {
                                        shareText(context, active.label, snapshot)
                                    }
                                },
                            ),
                            TerminalRowAction(
                                label = if (active.tailing) "Pause tail" else "Resume tail",
                                onClick = { TerminalController.setLogTailing(active.id, !active.tailing) },
                            ),
                        )
                    }
                    val menuActions = buildList {
                        add(
                            TerminalRowAction(
                                label = "Copy selection",
                                enabled = hasSelection,
                                onClick = {
                                    webViewRef?.evaluateJavascript("window.copySelection()", null)
                                },
                            )
                        )
                        add(
                            TerminalRowAction(
                                label = "Select all",
                                onClick = {
                                    webViewRef?.evaluateJavascript("window.selectAllTerminal()", null)
                                },
                            )
                        )
                        add(
                            TerminalRowAction(
                                label = "Clear",
                                onClick = {
                                    if (active.kind == TerminalTabKind.LOG) {
                                        webViewRef?.evaluateJavascript(
                                            "window.clearTerminalById(${JSONObject.quote(active.id)})",
                                            null,
                                        )
                                    } else {
                                        webViewRef?.evaluateJavascript("window.clearTerminal()", null)
                                    }
                                },
                            )
                        )
                        if (active.kind == TerminalTabKind.SHELL) {
                            add(
                                TerminalRowAction(
                                    label = "Reconnect",
                                    onClick = {
                                        webViewRef?.evaluateJavascript("window.reconnectSession()", null)
                                    },
                                )
                            )
                        }
                        if (active.kind == TerminalTabKind.LOG && active.log?.kind != TerminalLogKind.ENGINE) {
                            add(
                                TerminalRowAction(
                                    label = if (active.timestamps) "Hide timestamps" else "Show timestamps",
                                    onClick = {
                                        webViewRef?.evaluateJavascript(
                                            "window.clearTerminalById(${JSONObject.quote(active.id)})",
                                            null,
                                        )
                                        TerminalController.resetLogSnapshot(active.id)
                                        TerminalController.setLogTimestamps(active.id, !active.timestamps)
                                    },
                                )
                            )
                        }
                    }
                    TerminalToolbarRow(
                        fontSize = fontSize,
                        onFontSizeChange = { applyTerminalFontSize(it) },
                        actions = actions,
                        menuActions = menuActions,
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (mountWebView) AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        settings.javaScriptEnabled = true
                        // Ignore system font scale in the terminal: xterm.js measures
                        // glyphs in CSS pixels, so WebView font boosting otherwise
                        // stretches DOM glyphs and causes overlapping/clipped text.
                        settings.textZoom = 100
                        settings.domStorageEnabled = false
                        settings.allowFileAccess = true
                        settings.allowContentAccess = false
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.setSupportZoom(false)
                        settings.builtInZoomControls = false
                        settings.displayZoomControls = false
                        @Suppress("DEPRECATION")
                        settings.allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        settings.allowUniversalAccessFromFileURLs = false
                        settings.mediaPlaybackRequiresUserGesture = false
                        setBackgroundColor(Color.parseColor("#0B0F14"))
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: android.webkit.WebResourceRequest,
                            ): Boolean = !request.url.toString().startsWith("file:///android_asset/")

                            override fun onPageFinished(view: WebView?, url: String?) {
                                pageReady = true
                            }
                        }
                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun reportStatus(id: String, status: String) {
                                    TerminalController.reportStatus(id, status)
                                }

                                @JavascriptInterface
                                fun reportExit(id: String, code: Int) {
                                    TerminalController.reportExit(id, code)
                                }

                                @JavascriptInterface
                                fun reportError(id: String, message: String) {
                                    TerminalController.reportError(id, message)
                                }

                                @JavascriptInterface
                                fun reportPrefillComplete(id: String) {
                                    TerminalController.clearPrefill(id)
                                }

                                @JavascriptInterface
                                fun reportSelection(id: String, has: Boolean) {
                                    mainHandler.post {
                                        if (TerminalController.activeTabId.value == id) {
                                            hasSelection = has
                                        }
                                    }
                                }

                                @JavascriptInterface
                                fun reportModifiers(ctrl: Boolean, alt: Boolean, shift: Boolean) {
                                    mainHandler.post {
                                        modCtrl = ctrl
                                        modAlt = alt
                                        modShift = shift
                                    }
                                }

                                @JavascriptInterface
                                fun copyToClipboard(text: String) {
                                    mainHandler.post { copyClipboardText(text) }
                                }

                                @JavascriptInterface
                                fun readClipboard(): String {
                                    var result = ""
                                    val latch = CountDownLatch(1)
                                    mainHandler.post {
                                        try {
                                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            val clip = cm.primaryClip
                                            if (clip != null && clip.itemCount > 0) {
                                                val item = clip.getItemAt(0)
                                                result = (item.coerceToText(ctx) ?: item.text)?.toString() ?: ""
                                            }
                                        } catch (_: Throwable) {
                                        }
                                        latch.countDown()
                                    }
                                    try {
                                        latch.await(500, TimeUnit.MILLISECONDS)
                                    } catch (_: InterruptedException) {
                                    }
                                    return result
                                }

                                @JavascriptInterface
                                fun showMessage(message: String) {
                                    mainHandler.post {
                                        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            "AndroidTerminal",
                        )
                        loadUrl("file:///android_asset/terminal.html")
                        webViewRef = this
                    }
                },
                update = { view ->
                    webViewRef = view
                    val targetVisibility = if (active) View.VISIBLE else View.INVISIBLE
                    if (view.visibility != targetVisibility) {
                        view.visibility = targetVisibility
                        if (active) {
                            view.post {
                                view.evaluateJavascript(
                                    "window.dispatchEvent(new Event('resize'))",
                                    null,
                                )
                            }
                        }
                    }
                },
            )
            if (tabs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "No terminal session",
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "Open a container shell or logs from Containers, Compose or Assistant, or start a new shell tab.",
                            color = DimText,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                        )
                        CompactAction(
                            text = "+ New shell",
                            color = AccentBlue,
                            onClick = { showNewShell = true },
                        )
                    }
                }
            }
            if (fullscreen) {
                Surface(
                    onClick = { TerminalController.setFullscreen(false) },
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(8.dp),
                ) {
                    Text(
                        text = "Exit fullscreen",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    )
                }
            }
        }

        if (!fullscreen && activeTab?.kind == TerminalTabKind.SHELL) {
            OverflowRow(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                spacing = 5.dp,
                reserveChevronSpace = true,
            ) {
                TerminalChip("Ctrl", active = modCtrl) {
                    val next = !modCtrl
                    modCtrl = next
                    syncModifiers(next, modAlt, modShift)
                }
                TerminalChip("Alt", active = modAlt) {
                    val next = !modAlt
                    modAlt = next
                    syncModifiers(modCtrl, next, modShift)
                }
                TerminalChip("Shift", active = modShift) {
                    val next = !modShift
                    modShift = next
                    syncModifiers(modCtrl, modAlt, next)
                }
                Box(
                    modifier = Modifier
                        .padding(horizontal = 2.dp)
                        .size(width = 1.dp, height = 22.dp)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.outlineVariant,
                        content = {},
                    )
                }
                specialKeys.forEach { key ->
                    TerminalChip(key.label, active = false, mono = true) {
                        webViewRef?.evaluateJavascript(
                            "window.terminalSpecialKey(${JSONObject.quote(key.id)})",
                            null,
                        )
                    }
                }
            }
        }
    }

    val tabSpecs = tabs.map { listOf(it.id, it.kind.name, it.wsUrl) }
    LaunchedEffect(pageReady, tabSpecs, fontSize) {
        val view = webViewRef ?: return@LaunchedEffect
        if (!pageReady) return@LaunchedEffect
        view.evaluateJavascript("window.setTerminalFontSize($fontSize)", null)
        val currentIds = tabs.map { it.id }.toSet()
        (openedTabIds - currentIds).forEach { id ->
            view.evaluateJavascript("window.closeTerminal(${JSONObject.quote(id)})", null)
        }
        tabs.filter { it.id !in openedTabIds }.forEach { tab ->
            val mode = if (tab.kind == TerminalTabKind.SHELL) "shell" else "log"
            view.evaluateJavascript(
                "window.openTerminal(" +
                    "${JSONObject.quote(tab.id)}, " +
                    "${JSONObject.quote(mode)}, " +
                    "${JSONObject.quote(tab.wsUrl)}, " +
                    "${JSONObject.quote(tab.label)}, " +
                    "${JSONObject.quote(tab.prefill.orEmpty())})",
                null,
            )
        }
        openedTabIds = currentIds
        view.evaluateJavascript(
            "window.selectTerminal(${JSONObject.quote(activeTabId.orEmpty())})",
            null,
        )
    }

    LaunchedEffect(pageReady, activeTabId, openedTabIds) {
        val view = webViewRef ?: return@LaunchedEffect
        if (!pageReady) return@LaunchedEffect
        view.evaluateJavascript(
            "window.selectTerminal(${JSONObject.quote(activeTabId.orEmpty())})",
            null,
        )
    }

    tabs.forEach { tab ->
        if (tab.kind == TerminalTabKind.LOG && tab.log != null &&
            pageReady && tab.id in openedTabIds
        ) {
            key(tab.id, tab.tailing, tab.timestamps) {
                LogTabPoller(tab = tab, api = api, webView = webViewRef)
            }
        }
    }

    if (showNewShell) {
        NewShellDialog(
            api = api,
            onDismiss = { showNewShell = false },
            onOpened = { showNewShell = false },
        )
    }
}

private fun logPayload(kind: TerminalLogKind, lines: List<String>): String =
    if (lines.isEmpty()) {
        ""
    } else {
        buildString {
            formatLogLinesForTerminal(kind, lines).forEach { line ->
                append(line)
                append("\r\n")
            }
        }
    }

@OptIn(InternalCoroutinesApi::class)
private suspend fun streamLogChunks(
    api: EngineApi,
    kind: TerminalLogKind,
    ref: String,
    tail: Int,
    timestamps: Boolean,
    onConnected: () -> Unit,
    onLines: suspend (List<String>) -> Unit,
) = withContext(Dispatchers.IO) {
    val conn: HttpURLConnection = when (kind) {
        TerminalLogKind.CONTAINER -> api.openContainerLogStream(ref, tail, timestamps)
        TerminalLogKind.COMPOSE -> api.openComposeLogStream(ref, tail, timestamps)
        else -> return@withContext
    }
    val job = currentCoroutineContext()[Job]
    val cancelHandle = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) {
        try {
            conn.disconnect()
        } catch (_: Exception) {
        }
    }
    try {
        onConnected()
        conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buffer = LogStreamLineBuffer()
            val chars = CharArray(8192)
            while (true) {
                val n = reader.read(chars)
                if (n < 0) break
                if (n > 0) {
                    val lines = buffer.append(String(chars, 0, n))
                    if (lines.isNotEmpty()) onLines(lines)
                }
            }
            val rest = buffer.flush()
            if (rest.isNotEmpty()) onLines(rest)
        }
    } finally {
        cancelHandle?.dispose()
        try {
            conn.disconnect()
        } catch (_: Exception) {
        }
    }
}

@Composable
private fun LogTabPoller(tab: TerminalTab, api: EngineApi?, webView: WebView?) {
    val context = LocalContext.current
    val log = tab.log ?: return
    LaunchedEffect(
        tab.id,
        tab.tailing,
        tab.timestamps,
        api?.handshake?.token,
        log.running,
        webView,
    ) {
        val engineLog = log.kind == TerminalLogKind.ENGINE
        if (!engineLog && api == null) {
            TerminalController.setLogStatus(tab.id, "Engine stopped")
            return@LaunchedEffect
        }
        if (!tab.tailing) {
            TerminalController.setLogStatus(tab.id, "Paused")
            return@LaunchedEffect
        }
        TerminalController.setLogStatus(tab.id, "Loading…")
        val streamable = log.running &&
            (log.kind == TerminalLogKind.CONTAINER || log.kind == TerminalLogKind.COMPOSE)
        if (streamable) {
            while (isActive) {
                try {
                    val tail = if (TerminalController.logSnapshot(tab.id).isBlank()) 1000 else 0
                    streamLogChunks(
                        api = api!!,
                        kind = log.kind,
                        ref = log.ref,
                        tail = tail,
                        timestamps = tab.timestamps,
                        onConnected = {
                            TerminalController.setLogStatus(tab.id, "Live · tailing")
                        },
                    ) { lines ->
                        withContext(Dispatchers.Main) {
                            appendTerminalText(webView, tab.id, logPayload(log.kind, lines))
                            TerminalController.appendLogLines(tab.id, lines)
                        }
                    }
                    // Follow stream ended normally (container/project stopped).
                    // Fall back to stable snapshot polling below.
                    TerminalController.setLogStatus(tab.id, "Live · snapshot")
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) throw CancellationException(e.message ?: e.toString())
                    TerminalController.setLogStatus(tab.id, "Error: ${e.message ?: e.toString()}")
                    delay(1500L)
                }
            }
        }
        while (isActive) {
            try {
                val text = withContext(Dispatchers.IO) {
                    when (log.kind) {
                        TerminalLogKind.CONTAINER ->
                            api!!.logs(log.ref, 1000, tab.timestamps)
                        TerminalLogKind.COMPOSE ->
                            api!!.composeLogs(log.ref, 1000, tab.timestamps)
                        TerminalLogKind.ENGINE ->
                            EngineController.readLogTail(context).ifBlank { EngineController.lastLog }
                        TerminalLogKind.SECURE_SESSION ->
                            api!!.secureSessionLogs(1000, tab.timestamps)
                    }
                }
                val lines = TerminalController.consumeLogUpdate(tab.id, text)
                if (lines.isNotEmpty()) {
                    appendTerminalText(webView, tab.id, logPayload(log.kind, lines))
                }
                TerminalController.setLogStatus(
                    tab.id,
                    when {
                        log.kind == TerminalLogKind.ENGINE ->
                            if (text.isBlank()) "Waiting for log…" else "Live · tailing"
                        log.kind == TerminalLogKind.SECURE_SESSION && log.running ->
                            "Live · tailing"
                        else -> "Live · snapshot"
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) throw CancellationException(e.message ?: e.toString())
                TerminalController.setLogStatus(tab.id, "Error: ${e.message ?: e.toString()}")
            }
            delay(if (log.running || engineLog) 1500L else 5000L)
        }
    }
}

@Composable
private fun ShellExecFields(
    command: String,
    onCommandChange: (String) -> Unit,
    workdir: String,
    onWorkdirChange: (String) -> Unit,
    user: String,
    onUserChange: (String) -> Unit,
    envText: String,
    onEnvChange: (String) -> Unit,
    enabled: Boolean,
) {
    OutlinedTextField(
        value = command,
        onValueChange = onCommandChange,
        label = { Text("Command", fontSize = 12.sp) },
        placeholder = { Text("/bin/sh", fontSize = 12.sp) },
        singleLine = true,
        enabled = enabled,
        textStyle = TextStyle(fontSize = 13.sp),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedTextField(
            value = workdir,
            onValueChange = onWorkdirChange,
            label = { Text("Working dir", fontSize = 12.sp) },
            placeholder = { Text("Image default", fontSize = 11.sp) },
            singleLine = true,
            enabled = enabled,
            textStyle = TextStyle(fontSize = 13.sp),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = user,
            onValueChange = onUserChange,
            label = { Text("User", fontSize = 12.sp) },
            placeholder = { Text("Image default", fontSize = 11.sp) },
            singleLine = true,
            enabled = enabled,
            textStyle = TextStyle(fontSize = 13.sp),
            modifier = Modifier.weight(1f),
        )
    }
    OutlinedTextField(
        value = envText,
        onValueChange = onEnvChange,
        label = { Text("Environment (KEY=VALUE per line)", fontSize = 12.sp) },
        placeholder = { Text("TERM=xterm-256color", fontSize = 11.sp) },
        enabled = enabled,
        textStyle = TextStyle(fontSize = 12.sp),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun ContainerShellDialog(
    api: EngineApi,
    container: ContainerInfo,
    onDismiss: () -> Unit,
    onOpened: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var command by remember(container.id) { mutableStateOf("/bin/sh") }
    var workdir by remember(container.id) { mutableStateOf("") }
    var user by remember(container.id) { mutableStateOf("") }
    var envText by remember(container.id) { mutableStateOf("") }
    var opening by remember(container.id) { mutableStateOf(false) }
    var error by remember(container.id) { mutableStateOf<String?>(null) }

    CompactDialog(
        onDismissRequest = { if (!opening) onDismiss() },
        title = { Text("Shell · ${container.name}", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { NoticeBanner(it, ErrRed) }
                if (opening) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Column(
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Runs an interactive command in ${container.name}. Defaults to /bin/sh in the image's working directory.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ShellExecFields(
                        command = command,
                        onCommandChange = { command = it },
                        workdir = workdir,
                        onWorkdirChange = { workdir = it },
                        user = user,
                        onUserChange = { user = it },
                        envText = envText,
                        onEnvChange = { envText = it },
                        enabled = !opening,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !opening,
                onClick = {
                    val options = try {
                        parseShellExecOptions(command, workdir, user, envText)
                    } catch (e: IllegalArgumentException) {
                        error = e.message ?: "Invalid shell options"
                        return@TextButton
                    }
                    scope.launch {
                        opening = true
                        error = null
                        try {
                            val session = withContext(Dispatchers.IO) {
                                api.exec(
                                    containerId = container.id,
                                    cmd = options.command,
                                    tty = true,
                                    openStdin = true,
                                    workdir = options.workdir,
                                    env = options.env,
                                    user = options.user,
                                )
                            }
                            TerminalController.open(
                                wsUrl = api.buildSessionWebSocketUrl(session.id),
                                label = "shell · ${container.name}",
                                sessionId = session.id,
                            )
                            onOpened()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        } finally {
                            opening = false
                        }
                    }
                },
            ) { Text(if (opening) "Opening…" else "Open shell") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !opening) { Text("Cancel") }
        },
    )
}

@Composable
private fun NewShellDialog(
    api: EngineApi?,
    onDismiss: () -> Unit,
    onOpened: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var containers by remember { mutableStateOf<List<ContainerInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var opening by remember { mutableStateOf<String?>(null) }
    var command by remember { mutableStateOf("/bin/sh") }
    var workdir by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var envText by remember { mutableStateOf("") }

    LaunchedEffect(api?.handshake?.token) {
        loading = true
        error = null
        if (api == null) {
            containers = emptyList()
            error = "Start the engine first."
            loading = false
            return@LaunchedEffect
        }
        try {
            containers = withContext(Dispatchers.IO) { api.listContainers(false) }
                .filter { it.state.equals("running", ignoreCase = true) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        } finally {
            loading = false
        }
    }

    CompactDialog(
        onDismissRequest = { if (opening == null) onDismiss() },
        title = { Text("New shell tab", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { NoticeBanner(it, ErrRed) }
                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Column(
                    modifier = Modifier
                        .heightIn(max = 540.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Runs an interactive command in a running container (default /bin/sh).",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ShellExecFields(
                        command = command,
                        onCommandChange = { command = it },
                        workdir = workdir,
                        onWorkdirChange = { workdir = it },
                        user = user,
                        onUserChange = { user = it },
                        envText = envText,
                        onEnvChange = { envText = it },
                        enabled = opening == null,
                    )
                    if (!loading && error == null && containers.isEmpty()) {
                        Text(
                            "No running containers.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (containers.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            containers.forEach { container ->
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
                                            text = container.name,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = container.image,
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    CompactAction(
                                        text = if (opening == container.id) "Opening…" else "Shell",
                                        color = AccentBlue,
                                        enabled = opening == null && api != null,
                                        onClick = {
                                            if (api == null) return@CompactAction
                                            val options = try {
                                                parseShellExecOptions(command, workdir, user, envText)
                                            } catch (e: IllegalArgumentException) {
                                                error = e.message ?: "Invalid shell options"
                                                return@CompactAction
                                            }
                                            scope.launch {
                                                opening = container.id
                                                error = null
                                                try {
                                                    val session = withContext(Dispatchers.IO) {
                                                        api.exec(
                                                            containerId = container.id,
                                                            cmd = options.command,
                                                            tty = true,
                                                            openStdin = true,
                                                            workdir = options.workdir,
                                                            env = options.env,
                                                            user = options.user,
                                                        )
                                                    }
                                                    TerminalController.open(
                                                        wsUrl = api.buildSessionWebSocketUrl(session.id),
                                                        label = "shell · ${container.name}",
                                                        sessionId = session.id,
                                                    )
                                                    onOpened()
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = e.message ?: e.toString()
                                                } finally {
                                                    opening = null
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = opening == null) { Text("Close") }
        },
    )
}

@Composable
private fun TerminalChip(
    label: String,
    active: Boolean,
    mono: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    val bg = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Surface(
        shape = shape,
        color = bg,
        border = BorderStroke(
            1.dp,
            if (active) ComposeColor.Transparent
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
        ),
        modifier = Modifier
            .height(34.dp)
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = if (mono) 9.dp else 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                color = fg,
            )
        }
    }
}
