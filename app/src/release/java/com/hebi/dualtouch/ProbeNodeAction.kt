package com.hebi.dualtouch

import android.view.accessibility.AccessibilityNodeInfo

internal object ProbeNodeAction {
    @Suppress("UNUSED_PARAMETER")
    fun click(root: AccessibilityNodeInfo, x: Int, y: Int, allowed: () -> Boolean) = false
}
