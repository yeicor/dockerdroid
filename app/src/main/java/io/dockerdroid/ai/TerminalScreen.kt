package io.dockerdroid.ai

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TerminalScreen() {
    val request by TerminalController.request.collectAsState()
    val connectionStatus by TerminalController.connectionStatus.collectAsState()
    var pageReady by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val extraKeys = listOf(
        "ESC" to "\u001b",
        "TAB" to "\t",
        "CTRL-C" to "\u0003",
        "CTRL-D" to "\u0004",
        "CTRL-L" to "\u000c",
        "CTRL-R" to "\u0012",
        "↑" to "\u001b[A",
        "↓" to "\u001b[B",
        "←" to "\u001b[D",
        "→" to "\u001b[C",
        "ENTER" to "\r",
        "CTRL-Z" to "\u001a",
    )

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = request?.label ?: "Terminal",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = connectionStatus,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                onClick = {
                    webViewRef?.evaluateJavascript("window.reconnectSession()", null)
                },
                enabled = request != null,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) { Text("Reconnect", fontSize = 12.sp) }
            TextButton(
                onClick = {
                    webViewRef?.evaluateJavascript("window.clearTerminal()", null)
                },
                enabled = request != null,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) { Text("Clear", fontSize = 12.sp) }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        // Ignore system font scale in the terminal: xterm.js measures
                        // glyphs in CSS pixels, so WebView font boosting otherwise
                        // stretches DOM glyphs and causes overlapping/clipped text.
                        settings.textZoom = 100
                        settings.domStorageEnabled = false
                        settings.allowFileAccess = true
                        settings.allowContentAccess = false
                        settings.javaScriptCanOpenWindowsAutomatically = false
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
                            },
                            "AndroidTerminal"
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
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No terminal session yet.\nOpen the Agent tab and tap “OpenCode TUI”, or start a shell from a running container.",
                        color = DimText,
                        fontSize = 13.sp,
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            extraKeys.forEach { (label, sequence) ->
                OutlinedButton(
                    onClick = {
                        webViewRef?.evaluateJavascript(
                            "window.terminalInput(${JSONObject.quote(sequence)})",
                            null,
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(label, fontSize = 11.sp)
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
