package com.hebi.dualtouch.core

/** First failed condition in the paired caption check, after both ordinary edge checks failed. */
enum class CaptionMismatch {
    NOT_AT_TOP, PARTIAL_WIDTH, TOO_TALL, SIDE_BOUNDS, ABOVE_DISPLAY, EXTENDS_BELOW, NOT_SOLID,
    MISSING_PEER, NOT_SIDE_BY_SIDE, PANE_TOP, PEER_HEIGHT, NO_SPACE, NO_PEER_SPACE,
    CONTROL_COUNT, PEER_FOCUSED, PEER_PIP, PEER_LAYER, PEER_ID, PEER_WIDTH, PEER_TOP,
    PEER_BOTTOM, PEER_REGION, PEER_NOT_SOLID,
}

/** Dimensions of the tested overlap, never absolute positions or input samples. */
data class CaptionDiagnostic(
    val mismatch: CaptionMismatch,
    val area: BlockedWindowArea,
    val widthPx: Int,
    val heightPx: Int,
    val ordinaryLimitPx: Int,
    val pairedLimitPx: Int,
)

internal data class WindowControlBlock(
    val reason: WindowControlBlockReason,
    val caption: CaptionDiagnostic? = null,
)

/** Describes the envelope of the reported pieces, not the area of an intercepted gesture. */
data class PaneOverlap(
    val area: BlockedWindowArea,
    val relation: BlockedWindowLayerRelation,
    val touchOverlap: Boolean?,
    val widthPx: Int,
    val heightPx: Int,
    val atTop: Boolean,
    val atBottom: Boolean,
    val atLeft: Boolean,
    val atRight: Boolean,
    val parts: Int,
    val solid: Boolean,
)

internal fun WindowPair.areaOf(pane: ObservedWindow): BlockedWindowArea {
    val first = pane.windowId == left.windowId
    return if (orientation == SplitOrientation.HORIZONTAL) {
        if (first) BlockedWindowArea.LEFT else BlockedWindowArea.RIGHT
    } else {
        if (first) BlockedWindowArea.TOP else BlockedWindowArea.BOTTOM
    }
}

// Only for rejected rows on the local panel. Use the original snapshot, never query the apps again.
internal fun ObservedWindow.describeOverlap(pane: ObservedWindow, pair: WindowPair): PaneOverlap? {
    if (pane.displayId != displayId) return null
    val region = verifiedTouchableRegion ?: return null
    val parts = region.mapNotNull { it.intersection(pane.bounds) }
    if (parts.isEmpty()) return null
    val box = parts.envelope()
    val relation = when {
        zOrder > pane.zOrder -> BlockedWindowLayerRelation.AHEAD
        zOrder < pane.zOrder -> BlockedWindowLayerRelation.BEHIND
        else -> BlockedWindowLayerRelation.EQUAL
    }
    val shared = pane.verifiedTouchableRegion?.let { app -> parts.any { part -> app.any { it.overlaps(part) } } }
    return PaneOverlap(
        pair.areaOf(pane), relation, shared, box.width, box.height,
        atTop = box.top == pane.bounds.top, atBottom = box.bottom == pane.bounds.bottom,
        atLeft = box.left == pane.bounds.left, atRight = box.right == pane.bounds.right,
        parts = parts.size, solid = box.isCoveredBy(parts),
    )
}
