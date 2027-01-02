package com.hebi.dualtouch.core

/** Geometry can resume listening after a confirmed UP. It can never authorize a dispatch. */
internal data class CaptureWindow(
    val id: Int, val display: Int, val type: Int, val bounds: ScreenRect, val region: List<ScreenRect>,
    val app: Boolean, val focused: Boolean, val blocked: Boolean,
)

internal class TapCapture(
    private val approval: SafetyAssessment,
    private val checked: List<CaptureWindow>,
    private val workArea: SplitWorkArea,
) {
    fun edgesForListening(
        pair: WindowPair?, current: List<CaptureWindow>, currentArea: SplitWorkArea,
    ): List<ScreenRect>? {
        // Bars and mandatory gestures may change without a window or region change.
        // Only a new inspection can replace the exclusions for the next contact.
        if (workArea.edgeTapArea == null || workArea != currentArea) return null
        if (!approval.allowed || pair == null || pair != approval.pair || current.size != checked.size) return null
        val apps = current.filter { it.app }
        if (apps.size != 2 || apps.none { it.focused } ||
            current.any { it.id < 0 || it.blocked || (!it.app && it.focused) } ||
            current.distinctBy { it.id }.size != current.size) return null
        // Both lists are front to back. Exclusions belong to the particular panes
        // covered during inspection, even when a handle changes only its layer.
        fun List<CaptureWindow>.covers(id: Int) =
            takeWhile { it.id != id }.filterNot { it.app }.map { it.id }
        for (pane in listOf(pair.left, pair.right)) {
            val match = apps.singleOrNull { it.id == pane.windowId } ?: return null
            if (pane.displayId != match.display || pane.bounds != match.bounds || match.region.isEmpty()) return null
            if (current.covers(match.id) != checked.covers(match.id)) return null
        }
        // A focus handoff may swap the two approved apps. No region, owner ID,
        // window type or overlay may be added, removed or moved.
        fun List<CaptureWindow>.layout() = map { it.copy(focused = false) }.toSet()
        return approval.excludedEdges.takeIf { current.layout() == checked.layout() }
    }
}
