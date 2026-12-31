package com.hebi.dualtouch.core

internal const val MAX_CONTACT_EXCLUSIONS = 128

// Keep every covered pixel until the contact and any queued tap finish.
// Excessive churn must never drop an old exclusion to make room for a new one.
internal fun List<ScreenRect>.includingExclusions(latest: List<ScreenRect>): List<ScreenRect>? {
    val union = if (latest.isEmpty() || this == latest) this else (this + latest).distinct()
    return union.takeIf { it.size <= MAX_CONTACT_EXCLUSIONS }
}

/** Geometry is not authorization. Even a margin-only rejection requires a fresh safety read. */
internal sealed class ContactBoundary {
    class Accept(val taps: List<WindowTap>, val edgeTap: Boolean = false) : ContactBoundary() {
        val origin get() = taps.first()
    }
    class Margin(val taps: List<WindowTap>) : ContactBoundary()
    object Outside : ContactBoundary()
}

internal fun WindowTap.inside(padding: Float, area: ScreenRect = window.bounds): Boolean {
    val pixel = point.gesturePixel()
    return area.contains(point.x, point.y, padding) && area.contains(pixel.x, pixel.y, padding)
}

// Short taps can use the last app pixel only with current app and system geometry.
// Both the raw location and the actual gesture pixel must still clear the hit test.
internal fun WindowTap.shortTapInset(
    inset: Float, area: ScreenRect?, windows: List<ObservedWindow>,
): Float? {
    if (inside(inset)) return inset
    if (area == null || !inside(0f, area) || !inside(0f)) return null
    val target = windows.singleOrNull { it.windowId == window.windowId && it.displayId == window.displayId }
    if (target?.verifiedTouchableRegion == null) return null
    return 0f
}

// Only the physical contact can opt into a menu tap. Calibration or a narrower
// replica must not turn an interior tap into one on a different edge.
internal fun WindowPair.shortTapBoundary(
    point: TapPoint, side: TouchSide, inset: Float, offset: CalibrationOffset,
    excluded: List<ScreenRect> = emptyList(),
): ContactBoundary {
    val boundary = contactBoundary(point, side, inset, offset, excluded)
    if (boundary !is ContactBoundary.Margin) return boundary
    val direct = boundary.taps.first()

    fun WindowTap.nearLeft() = this.point.x < window.bounds.left + inset ||
        this.point.gesturePixel().x < window.bounds.left + inset
    fun WindowTap.nearTop() = this.point.y < window.bounds.top + inset ||
        this.point.gesturePixel().y < window.bounds.top + inset
    fun WindowTap.nearRight() = this.point.x >= window.bounds.right - inset ||
        this.point.gesturePixel().x >= window.bounds.right - inset
    fun WindowTap.nearBottom() = this.point.y >= window.bounds.bottom - inset ||
        this.point.gesturePixel().y >= window.bounds.bottom - inset

    // Keep the divider-only margin. A corner beside it also touches the outer
    // perimeter, but never overrides an actual divider, control or gesture mask.
    val nearPerimeter = when (orientation) {
        SplitOrientation.HORIZONTAL -> direct.nearTop() || direct.nearBottom() ||
            (if (direct.window == left) direct.nearLeft() else direct.nearRight())
        SplitOrientation.VERTICAL -> direct.nearLeft() || direct.nearRight() ||
            (if (direct.window == left) direct.nearTop() else direct.nearBottom())
    }
    if (!nearPerimeter) return boundary
    val other = boundary.taps.getOrNull(1)
    if (other != null && ((other.nearLeft() && !direct.nearLeft()) || (other.nearRight() && !direct.nearRight()) ||
            (other.nearTop() && !direct.nearTop()) || (other.nearBottom() && !direct.nearBottom()))) return boundary
    return ContactBoundary.Accept(boundary.taps, edgeTap = true)
}

// Recheck both endpoints against the current layout, pinned exclusions and
// touchable regions before submitting either pointer, including a queued tap.
internal fun WindowPair.checkedShortTap(
    down: TapPoint, up: TapPoint, side: TouchSide, inset: Float, offset: CalibrationOffset,
    excluded: List<ScreenRect>, reachable: (WindowTap) -> Boolean,
): ContactBoundary.Accept? {
    fun at(point: TapPoint) = shortTapBoundary(point, side, inset, offset, excluded) as? ContactBoundary.Accept
    val end = at(up) ?: return null
    if (down != up) {
        val start = at(down) ?: return null
        if (start.origin.window != end.origin.window || !start.taps.all(reachable)) return null
    }
    return end.takeIf { it.taps.all(reachable) }
}

internal fun WindowPair.contactBoundary(
    point: TapPoint, side: TouchSide, inset: Float, offset: CalibrationOffset,
    excluded: List<ScreenRect> = emptyList(),
): ContactBoundary {
    val selected = listOf(left, right).singleOrNull { it.bounds.contains(point.x, point.y) }
        ?: return ContactBoundary.Outside
    val origin = WindowTap(selected, point)
    val taps = if (selected == source(side)) {
        val opposite = target(side)
        val mapped = CoordinateMapper.map(selected.bounds, opposite.bounds, point.x, point.y, 0f, offset)
            ?: return ContactBoundary.Outside
        listOf(origin, WindowTap(opposite, mapped))
    } else listOf(origin)
    return when {
        taps.any { !it.inside(0f) || it.point.onExcludedEdge(excluded) } -> ContactBoundary.Outside
        taps.any { !it.inside(inset) } -> ContactBoundary.Margin(taps)
        else -> ContactBoundary.Accept(taps)
    }
}
