package com.hebi.dualtouch

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.hebi.dualtouch.core.TestPackages

internal object ProbeNodeAction {
    fun click(root: AccessibilityNodeInfo, x: Int, y: Int, allowed: () -> Boolean): Boolean {
        if (root.packageName?.toString() !in setOf(TestPackages.LEFT, TestPackages.RIGHT) || !allowed()) return false
        val target = findClickableNode(root, x, y, 0) ?: return false
        return allowed() && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findClickableNode(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        depth: Int,
    ): AccessibilityNodeInfo? {
        if (depth > 20) return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (child.windowId != node.windowId || child.packageName != node.packageName) continue
            val found = findClickableNode(child, x, y, depth + 1)
            if (found != null) return found
        }
        return node.takeIf { it.isClickable && it.isEnabled && it.isVisibleToUser }
    }
}
