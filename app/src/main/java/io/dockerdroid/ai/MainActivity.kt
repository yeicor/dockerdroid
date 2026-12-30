package io.dockerdroid.ai

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EngineController.init(applicationContext)
        AppPrefs.clearLegacyOpenCodeEnv(applicationContext)
        handleIntent(intent)
        if (AppPrefs.autoStart(this)) {
            EngineService.start(this)
        }
        setContent {
            DockerDroidTheme {
                AppRoot(this)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onPostResume() {
        super.onPostResume()
        maybeRequestNotificationPermission()
    }

    override fun onStop() {
        super.onStop()
        EngineWidgetProvider.requestRefresh(this)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            EngineService.ACTION_CONFIRM_STOP -> {
                EngineController.requestStopConfirmation()
                intent.removeExtra(EngineService.EXTRA_CONFIRM_STOP)
            }
            ACTION_SHORTCUT_START_ENGINE -> {
                EngineService.start(this)
                AppNavigation.requestTab(AppTab.Engine)
                intent.action = null
            }
            ACTION_SHORTCUT_OPENCODE -> {
                AppNavigation.requestTab(AppTab.Assistant)
                intent.action = null
            }
            ACTION_SHORTCUT_CONTAINERS -> {
                AppNavigation.requestResourceSection(ResourceSection.Containers)
                intent.action = null
            }
            ACTION_SHORTCUT_BROWSE_FILES -> {
                AppNavigation.requestDockerFiles()
                intent.action = null
            }
        }
        if (intent.getBooleanExtra(EngineService.EXTRA_CONFIRM_STOP, false)) {
            EngineController.requestStopConfirmation()
            intent.removeExtra(EngineService.EXTRA_CONFIRM_STOP)
        }
        handleComposeImportIntent(intent)
    }

    private fun handleComposeImportIntent(intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND) return
        val uri: Uri? = when (action) {
            Intent.ACTION_VIEW -> intent.data
            else -> {
                val fromExtra = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                fromExtra ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
        }
        if (uri != null) {
            intent.action = null
            val fileName = displayNameForUri(this, uri) ?: uri.lastPathSegment
            val appContext = applicationContext
            Thread {
                try {
                    val content = readComposeFile(appContext, uri)
                    runOnUiThread {
                        AppNavigation.requestComposeImport(
                            ComposeImportDraft(
                                content = content,
                                suggestedName = projectNameFromFileName(fileName),
                            )
                        )
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(
                            appContext,
                            e.message ?: "Could not read Compose file",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }.start()
            return
        }
        if (action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) {
                if (text.toByteArray(Charsets.UTF_8).size > MAX_COMPOSE_BYTES) {
                    Toast.makeText(this, "Compose file exceeds 256 KiB", Toast.LENGTH_LONG).show()
                } else if (text.contains('\u0000')) {
                    Toast.makeText(this, "Not a text Compose file", Toast.LENGTH_LONG).show()
                } else {
                    AppNavigation.requestComposeImport(ComposeImportDraft(content = text))
                }
                intent.action = null
            }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (AppPrefs.notificationPrompted(this)) return
        AppPrefs.setNotificationPrompted(this, true)
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    fun requestStoragePermissions() {
        val permissions = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (permissions.isNotEmpty()) {
            requestPermissions(permissions.toTypedArray(), REQUEST_STORAGE)
        }
    }

    fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName"),
                    )
                )
            } catch (_: Throwable) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Throwable) {
                }
            }
        } else {
            requestStoragePermissions()
        }
    }

    /**
     * Opens Android's Storage Access Framework browser on this app's
     * DocumentsProvider so Docker volumes, running container filesystems and
     * the workspace can be browsed in Files on demand.
     */
    fun openDockerFiles(rootId: String = "volumes", documentPath: String? = null) {
        val authority = "$packageName.documents"
        val safPath = documentPath?.takeUnless {
            it.isBlank() || it == "/" || it == "/compose" || it.startsWith("/compose/")
        }
        val initialUri = if (safPath != null) {
            DocumentsContract.buildDocumentUri(
                authority,
                DockerFilesProvider.encodeDockerDocumentId(safPath),
            )
        } else {
            DocumentsContract.buildRootUri(authority, rootId)
        }
        val open = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        try {
            startActivity(open)
            return
        } catch (_: Throwable) {
        }
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(DocumentsContract.buildRootsUri(authority), "vnd.android.document/root")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(view)
            return
        } catch (_: Throwable) {
        }
        Toast.makeText(
            this,
            "Open the Files app and choose DockerDroid",
            Toast.LENGTH_LONG,
        ).show()
    }

    fun pinEngineWidget() {
        val manager = AppWidgetManager.getInstance(this)
        if (!manager.isRequestPinAppWidgetSupported) {
            Toast.makeText(this, "Home screen does not support widgets", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = manager.requestPinAppWidget(
            ComponentName(this, EngineWidgetProvider::class.java),
            null,
            null,
        )
        if (!ok) Toast.makeText(this, "Could not pin widget", Toast.LENGTH_SHORT).show()
    }

    fun openAppInfo() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"),
                )
            )
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open app info", Toast.LENGTH_SHORT).show()
        }
    }

    fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS_SETTINGS,
            )
            return
        }
        openNotificationSettingsPage()
    }

    private fun openNotificationSettingsPage() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (_: Throwable) {
            openAppInfo()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS_SETTINGS &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            openNotificationSettingsPage()
        }
    }

    fun openBatterySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val power = getSystemService(PowerManager::class.java)
            if (power?.isIgnoringBatteryOptimizations(packageName) != true) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        )
                    )
                    return
                } catch (_: Throwable) {
                }
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Throwable) {
            openAppInfo()
        }
    }

    companion object {
        private const val REQUEST_STORAGE = 41
        private const val REQUEST_NOTIFICATIONS = 42
        private const val REQUEST_NOTIFICATIONS_SETTINGS = 43
        const val ACTION_SHORTCUT_START_ENGINE = "io.dockerdroid.ai.action.SHORTCUT_START_ENGINE"
        const val ACTION_SHORTCUT_OPENCODE = "io.dockerdroid.ai.action.SHORTCUT_OPENCODE"
        const val ACTION_SHORTCUT_CONTAINERS = "io.dockerdroid.ai.action.SHORTCUT_CONTAINERS"
        const val ACTION_SHORTCUT_BROWSE_FILES = "io.dockerdroid.ai.action.SHORTCUT_BROWSE_FILES"
    }
}
