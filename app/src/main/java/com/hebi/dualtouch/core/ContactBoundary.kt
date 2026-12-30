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
    class Accept(val taps: List<WindowTap>) : ContactBoundary() {
        val origin get() = taps.first()
    }
    class Margin(val taps: List<WindowTap>) : ContactBoundary()
    object Outside : ContactBoundary()
}

internal fun WindowPair.shortTapBoundary(
    point: TapPoint, side: TouchSide, inset: Float, offset: CalibrationOffset,
    excluded: List<ScreenRect> = emptyList(),
): ContactBoundary = contactBoundary(point, side, inset, offset, excluded)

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
    fun WindowTap.inside(padding: Float): Boolean {
        val pixel = this.point.gesturePixel()
        return window.bounds.contains(this.point.x, this.point.y, padding) &&
            window.bounds.contains(pixel.x, pixel.y, padding)
    }
    return when {
        taps.any { !it.inside(0f) || it.point.onExcludedEdge(excluded) } -> ContactBoundary.Outside
        taps.any { !it.inside(inset) } -> ContactBoundary.Margin(taps)
        else -> ContactBoundary.Accept(taps)
    }
}
