package com.github.yeicor.dockerdroid

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardVisibilityTest {
    @Test
    fun hiddenWhenWindowFillsUsableArea() {
        assertFalse(isImeVisible(rootHeight = 2400, visibleBottom = 2400, density = 2.625f))
    }

    @Test
    fun ignoresNavigationBarSizedInset() {
        // 48 dp navigation bar is well below the 100 dp minimum keyboard height.
        assertFalse(isImeVisible(rootHeight = 2400, visibleBottom = 2274, density = 2.625f))
        assertFalse(isImeVisible(rootHeight = 1080, visibleBottom = 954, density = 2.625f))
    }

    @Test
    fun visibleForPortraitAndLandscapeKeyboard() {
        assertTrue(isImeVisible(rootHeight = 2400, visibleBottom = 1550, density = 2.625f))
        assertTrue(isImeVisible(rootHeight = 1080, visibleBottom = 580, density = 2.625f))
    }

    @Test
    fun hiddenBeforeLayout() {
        assertFalse(isImeVisible(rootHeight = 0, visibleBottom = 0, density = 2.625f))
        assertFalse(isImeVisible(rootHeight = 2400, visibleBottom = 0, density = 2.625f))
    }
}
