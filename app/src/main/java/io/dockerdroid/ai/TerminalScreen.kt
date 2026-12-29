package io.dockerdroid.ai

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private data class SpecialKey(val id: String, val label: String)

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

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TerminalScreen() {
    val context = LocalContext.current
    val request by TerminalController.request.collectAsState()
    val connectionStatus by TerminalController.connectionStatus.collectAsState()
    val fullscreen by TerminalController.fullscreen.collectAsState()

    var pageReady by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var hasSelection by remember { mutableStateOf(false) }
    var modCtrl by remember { mutableStateOf(false) }
    var modAlt by remember { mutableStateOf(false) }
    var modShift by remember { mutableStateOf(false) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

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

    val connectionColor = when {
        connectionStatus == "Connected" -> OkGreen
        connectionStatus.startsWith("Connecting") -> WarnAmber
        connectionStatus == "No terminal session" || connectionStatus.startsWith("Exited") -> DimText
        else -> ErrRed
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (!fullscreen) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = request?.label ?: "Terminal",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(connectionColor),
                            )
                            Text(
                                text = connectionStatus,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    CompactAction(
                        text = "⛶ Fullscreen",
                        onClick = { TerminalController.setFullscreen(true) },
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CompactAction(
                        text = "Keyboard",
                        enabled = request != null,
                        onClick = { showTerminalKeyboard(webViewRef) },
                    )
                    CompactAction(
                        text = "Copy",
                        enabled = request != null && hasSelection,
                        onClick = { webViewRef?.evaluateJavascript("window.copySelection()", null) },
                    )
                    CompactAction(
                        text = "Paste",
                        enabled = request != null,
                        onClick = { pasteFromClipboard() },
                    )
                    CompactAction(
                        text = "Select all",
                        enabled = request != null,
                        onClick = { webViewRef?.evaluateJavascript("window.selectAllTerminal()", null) },
                    )
                    CompactAction(
                        text = "Clear",
                        enabled = request != null,
                        onClick = { webViewRef?.evaluateJavascript("window.clearTerminal()", null) },
                    )
                    CompactAction(
                        text = "Reconnect",
                        enabled = request != null,
                        onClick = { webViewRef?.evaluateJavascript("window.reconnectSession()", null) },
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        val self = this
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
                                fun reportStatus(status: String) {
                                    TerminalController.reportStatus(status)
                                }

                                @JavascriptInterface
                                fun reportExit(code: Int) {
                                    TerminalController.reportExit(code)
                                }

                                @JavascriptInterface
                                fun reportError(message: String) {
                                    TerminalController.reportError(message)
                                }

                                @JavascriptInterface
                                fun reportSelection(has: Boolean) {
                                    mainHandler.post { hasSelection = has }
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
                },
            )
            if (request == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "No terminal session",
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "Open one from Containers or Assistant.",
                            color = DimText,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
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

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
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

    LaunchedEffect(pageReady, request) {
        val req = request
        val view = webViewRef
        if (pageReady && req != null && view != null) {
            view.evaluateJavascript(
                "window.startSession(${JSONObject.quote(req.wsUrl)}, ${JSONObject.quote(req.label)})",
                null,
            )
        }
    }
    LaunchedEffect(request) {
        if (request == null) {
            webViewRef?.evaluateJavascript("window.closeSession()", null)
        }
    }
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
