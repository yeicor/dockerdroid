package com.github.yeicor.dockerdroid

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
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

/**
 * Opens Android's Storage Access Framework browser on DockerDroid's
 * DocumentsProvider, at a root or document path when one is available.
 * The /compose root is intentionally API-only and falls back to volumes.
 */
fun openDockerFiles(
    context: Context,
    rootId: String = "volumes",
    documentPath: String? = null,
) {
    val authority = "${context.packageName}.documents"
    val safPath = documentPath?.takeUnless {
        it.isBlank() || it == "/" || it == "/compose" || it.startsWith("/compose/")
    }
    val virtualPath = safPath ?: when (rootId) {
        "containers" -> "/containers"
        "workspace" -> "/workspace"
        else -> "/volumes"
    }
    val documentUri = DocumentsContract.buildDocumentUri(
        authority,
        DockerFilesProvider.encodeDockerDocumentId(virtualPath),
    )
    // Open Android Files directly in the provider's root/directory. The
    // directory mime type makes DocumentsUI show the folder in browse mode
    // instead of falling back to its default Recent location.
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(documentUri, "vnd.android.document/directory")
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_ACTIVITY_NEW_TASK,
        )
    }
    try {
        context.startActivity(view)
        return
    } catch (_: Throwable) {
    }
    val open = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(DocumentsContract.EXTRA_INITIAL_URI, documentUri)
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_ACTIVITY_NEW_TASK,
        )
    }
    try {
        context.startActivity(open)
        return
    } catch (_: Throwable) {
    }
    val roots = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(DocumentsContract.buildRootsUri(authority), "vnd.android.document/root")
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK,
        )
    }
    try {
        context.startActivity(roots)
        return
    } catch (_: Throwable) {
    }
    Toast.makeText(
        context,
        "Open the Files app and choose DockerDroid",
        Toast.LENGTH_LONG,
    ).show()
}
