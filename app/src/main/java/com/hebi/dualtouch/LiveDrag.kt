package com.hebi.dualtouch

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction as Action
import com.hebi.dualtouch.core.TapPoint
import com.hebi.dualtouch.core.WindowTap
import com.hebi.dualtouch.core.scrollFraction
import com.hebi.dualtouch.core.sliderValue
import kotlin.math.abs

/**
 * Keep receiving the physical stream. A new dispatchGesture would cancel it.
 * Only use controls that explicitly expose a continuous accessibility operation.
 * No click, page scroll, text matching, or repeated touch injection.
 */
internal class LiveDrag private constructor(
    private val node: AccessibilityNodeInfo,
    private val bounds: Rect,
    private val window: Int,
    private val owner: String,
    val kind: Kind,
    private val rtl: Boolean,
) {
    enum class Kind { SLIDER, VERTICAL, HORIZONTAL }

    fun valid(): Boolean = try {
        node.refresh() && eligible(node, window, owner) &&
            Rect().apply { node.getBoundsInScreen(this) } == bounds
    } catch (_: RuntimeException) { false }

    fun move(previous: TapPoint, next: TapPoint): Boolean {
        val args = Bundle()
        val action = if (kind == Kind.SLIDER) {
            val range = node.rangeInfo ?: return false
            val value = sliderValue((next.x - bounds.left) / bounds.width(), range.min, range.max, rtl)
            args.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
            Action.ACTION_SET_PROGRESS
        } else {
            if (Build.VERSION.SDK_INT < 35 || !node.isGranularScrollingSupported) return false
            val horizontal = kind == Kind.HORIZONTAL
            val delta = if (horizontal) next.x - previous.x else next.y - previous.y
            if (delta == 0f) return true
            val fraction = scrollFraction(delta, if (horizontal) bounds.width() else bounds.height())
            args.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, fraction)
            scrollAction(node, horizontal, delta < 0f) ?: return false
        }
        return try {
            action in node.actionList && node.performAction(action.id, args)
        } catch (_: RuntimeException) { false }
    }

    companion object {
        private fun eligible(n: AccessibilityNodeInfo, id: Int, pkg: String) =
            n.windowId == id && n.packageName?.toString() == pkg && n.isVisibleToUser &&
                n.isEnabled && !n.isEditable && !n.isPassword

        private fun scrollAction(n: AccessibilityNodeInfo, horizontal: Boolean, forward: Boolean): Action? {
            val directional = when {
                horizontal && forward -> Action.ACTION_SCROLL_RIGHT
                horizontal -> Action.ACTION_SCROLL_LEFT
                forward -> Action.ACTION_SCROLL_DOWN
                else -> Action.ACTION_SCROLL_UP
            }
            if (directional in n.actionList) return directional
            if (horizontal || n.actionList.any { it == Action.ACTION_SCROLL_LEFT || it == Action.ACTION_SCROLL_RIGHT }) return null
            val relative = if (forward) Action.ACTION_SCROLL_FORWARD else Action.ACTION_SCROLL_BACKWARD
            return relative.takeIf { it in n.actionList }
        }

        fun find(root: AccessibilityNodeInfo?, start: WindowTap, next: TapPoint, rtl: Boolean): LiveDrag? {
            val win = start.window
            val p = start.point
            val dx = next.x - p.x
            val dy = next.y - p.y
            val horizontal = abs(dx) > abs(dy)
            var remaining = 96
            fun visit(node: AccessibilityNodeInfo, depth: Int): LiveDrag? {
                if (--remaining < 0 || depth > 24 || !eligible(node, win.windowId, win.packageName)) return null
                val r = Rect().apply { node.getBoundsInScreen(this) }
                if (!r.contains(p.x.toInt(), p.y.toInt())) return null
                for (i in minOf(node.childCount, remaining) - 1 downTo 0) {
                    if (remaining <= 0) return null
                    val child = node.getChild(i) ?: continue
                    visit(child, depth + 1)?.let { return it }
                }
                val kind = when {
                    horizontal && node.className?.toString() == "android.widget.SeekBar" &&
                        r.width() > r.height() && node.rangeInfo != null &&
                        Action.ACTION_SET_PROGRESS in node.actionList -> Kind.SLIDER
                    Build.VERSION.SDK_INT >= 35 && node.isGranularScrollingSupported &&
                        node.isScrollable && scrollAction(node, horizontal, (if (horizontal) dx else dy) < 0f) != null ->
                        if (horizontal) Kind.HORIZONTAL else Kind.VERTICAL
                    else -> return null
                }
                return LiveDrag(node, r, win.windowId, win.packageName, kind, rtl)
            }
            return try { root?.let { visit(it, 0) } } catch (_: RuntimeException) { null }
        }
    }
}
