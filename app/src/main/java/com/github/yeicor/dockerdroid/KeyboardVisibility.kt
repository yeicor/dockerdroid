package com.github.yeicor.dockerdroid

import android.graphics.Rect
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView

internal fun isImeVisible(rootHeight: Int, visibleBottom: Int, density: Float): Boolean {
    if (rootHeight <= 0 || visibleBottom <= 0 || density <= 0f) return false
    val obscured = rootHeight - visibleBottom
    val threshold = maxOf(rootHeight * 0.15f, 100f * density)
    return obscured > threshold
}

/**
 * Tracks soft-keyboard visibility with a layout listener so it also works on
 * Android 8/9 (API 26-28), where Compose's IME insets are not exposed.
 */
@Composable
fun rememberImeVisible(): Boolean {
    val view = LocalView.current
    var visible by remember { mutableStateOf(false) }
    DisposableEffect(view) {
        val root = view.rootView
        val density = view.resources.displayMetrics.density
        val rect = Rect()
        fun update() {
            root.getWindowVisibleDisplayFrame(rect)
            val next = isImeVisible(root.height, rect.bottom, density)
            if (visible != next) visible = next
        }
        val listener = ViewTreeObserver.OnGlobalLayoutListener { update() }
        root.viewTreeObserver.addOnGlobalLayoutListener(listener)
        update()
        onDispose { root.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
    }
    return visible
}
