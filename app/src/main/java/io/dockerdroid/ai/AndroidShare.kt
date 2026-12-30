package io.dockerdroid.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Clipboard and Android sharesheet bridges for logs and diagnostics. */
fun copyTextToClipboard(context: Context, label: String, text: String) {
    try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    } catch (_: Throwable) {
        Toast.makeText(context, "Could not copy", Toast.LENGTH_SHORT).show()
    }
}

fun shareText(context: Context, subject: String, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    try {
        context.startActivity(
            Intent.createChooser(intent, subject).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Throwable) {
        Toast.makeText(context, "No share target available", Toast.LENGTH_SHORT).show()
    }
}

/** Opens an http(s) URL in the device browser (used for published container ports). */
fun openUrlInBrowser(context: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: Throwable) {
        Toast.makeText(context, "No browser available", Toast.LENGTH_SHORT).show()
    }
}

/** Resolves the hosting MainActivity from a Compose LocalContext. */
fun Context.findMainActivity(): MainActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is MainActivity) return current
        current = current.baseContext
    }
    return null
}

/** Opens the in-app Docker file browser at a root or document path. */
@Suppress("UNUSED_PARAMETER")
fun openDockerFiles(
    context: Context,
    rootId: String = "volumes",
    documentPath: String? = null,
) {
    AppNavigation.requestDockerFiles(rootId, documentPath)
}
