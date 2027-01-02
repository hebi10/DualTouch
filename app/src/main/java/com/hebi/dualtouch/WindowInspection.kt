package com.hebi.dualtouch

import android.graphics.Region
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.hebi.dualtouch.core.CaptureWindow
import com.hebi.dualtouch.core.TapCapture
import com.hebi.dualtouch.core.ObservedWindow
import com.hebi.dualtouch.core.SafetyAssessment
import com.hebi.dualtouch.core.ScreenRect
import com.hebi.dualtouch.core.SplitWorkArea
import com.hebi.dualtouch.core.TapPoint
import com.hebi.dualtouch.core.WindowLayer
import com.hebi.dualtouch.core.WindowSafetyPolicy
import com.hebi.dualtouch.core.WindowTap
import com.hebi.dualtouch.core.clearSegments
import com.hebi.dualtouch.core.gesturePixel
import com.hebi.dualtouch.core.onExcludedEdge
import com.hebi.dualtouch.core.shortTapInset

internal data class ReadWindow(
    val native: AccessibilityWindowInfo,
    val metadata: ObservedWindow,
    val root: AccessibilityNodeInfo? = null,
)

internal class WindowInspection(
    val assessment: SafetyAssessment,
    private val windows: List<ReadWindow>,
    val currentWindows: List<ObservedWindow>?,
    private val safeTapInset: Float = Float.POSITIVE_INFINITY,
    private val controlBounds: () -> ScreenRect? = { null },
    val verifiedReplicaLayout: Boolean = false,
    private val workArea: SplitWorkArea? = null,
    val confirmedFocusGap: Boolean = false,
) {
    // null indicates a discarded read. Only a completed snapshot may show zero windows.
    private val metadata = currentWindows.orEmpty()

    init {
        require(!assessment.allowed || (currentWindows != null && safeTapInset.isFinite() && safeTapInset > 0f))
    }

    fun tapCapture(read: (List<AccessibilityWindowInfo>) -> List<CaptureWindow>?): TapCapture? {
        val area = workArea ?: return null
        return read(windows.map { it.native })?.let { TapCapture(assessment, it, area) }
    }

    fun windowFor(tap: WindowTap): AccessibilityWindowInfo? = windows.singleOrNull {
        it.metadata.layer == WindowLayer.APPLICATION &&
            it.metadata.windowId == tap.window.windowId &&
            it.metadata.displayId == tap.window.displayId &&
            it.metadata.packageName == tap.window.packageName &&
            it.metadata.bounds == tap.window.bounds
    }?.native

    private val regions = mutableMapOf<Int, Region>()

    fun clearTrace(
        tap: WindowTap, path: List<TapPoint>, excluded: List<ScreenRect> = emptyList(),
    ): Boolean {
        val control = controlBounds()
        val hit = WindowSafetyPolicy.prepareHitTest(tap.window, metadata, safeTapInset, excluded) ?: return false
        fun reachable(point: TapPoint) = unobstructed(tap, point, control, hit)
        return path.all(::reachable) && path.clearSegments(excluded + assessment.excludedEdges, ::reachable)
    }

    fun canReach(
        tap: WindowTap, excludedAtCapture: List<ScreenRect> = emptyList(),
        control: ScreenRect? = controlBounds(),
    ) = unobstructed(tap, excludedAtCapture, control, safeTapInset)

    fun canReachShortTap(tap: WindowTap, excludedAtCapture: List<ScreenRect>): Boolean {
        val inset = tap.shortTapInset(safeTapInset, workArea?.edgeTapArea, metadata) ?: return false
        return unobstructed(tap, excludedAtCapture, controlBounds(), inset)
    }

    // Used only to decide whether to stay connected after rejecting the whole contact.
    fun clearMargin(tap: WindowTap, previous: List<ScreenRect>) =
        unobstructed(tap, previous, controlBounds(), 0f)

    private fun unobstructed(
        tap: WindowTap, excludedAtCapture: List<ScreenRect>, control: ScreenRect?, inset: Float,
    ): Boolean {
        val hit = WindowSafetyPolicy.prepareHitTest(tap.window, metadata, inset, excludedAtCapture) ?: return false
        return unobstructed(tap, tap.point, control, hit)
    }

    private fun unobstructed(tap: WindowTap, point: TapPoint, control: ScreenRect?, hit: (TapPoint) -> Boolean): Boolean {
        val (x, y) = point
        val pixel = point.gesturePixel()
        if (control?.contains(x, y) == true || control?.contains(pixel.x, pixel.y) == true ||
            point.onExcludedEdge(assessment.excludedEdges) || !hit(point)
        ) return false
        return try {
            val region = regions.getOrPut(tap.window.windowId) {
                val target = windowFor(tap) ?: return false
                Region().also { target.getRegionInScreen(it) }
            }
            region.contains(x.toInt(), y.toInt()) && region.contains(pixel.x.toInt(), pixel.y.toInt())
        } catch (_: RuntimeException) {
            false
        }
    }
}
