package com.hebi.dualtouch.core

/** Only identity and input flags. No text, child enumeration or saved node handles. */
internal data class InputFocus(
    val windowId: Int,
    val owner: String?,
    val focused: Boolean,
    val editable: Boolean,
    val password: Boolean,
)

/**
 * Called only for a window whose root ID has been verified. Android returns null
 * when there is no input focus in this window (common in the other pane).
 * A missing root, an exception and a mismatched focus are never positive evidence.
 */
internal fun inspectCoordinateInput(
    window: ObservedWindow,
    active: () -> Boolean,
    currentRevision: () -> Boolean = { true },
    findFocus: () -> InputFocus?,
): InputInspection {
    if (window.inputInspection == InputInspection.SENSITIVE ||
        window.inputInspection == InputInspection.TIME_BUDGET_EXCEEDED) return window.inputInspection
    if (window.windowId < 0 || window.packageName.isNullOrBlank()) return InputInspection.UNAVAILABLE
    if (!active()) return InputInspection.TIME_BUDGET_EXCEEDED
    // Never authorize a stale read. Let the existing handoff perform its one fresh check.
    if (!currentRevision()) return InputInspection.UNAVAILABLE
    val focus = try { findFocus() } catch (_: RuntimeException) { return InputInspection.UNAVAILABLE }
    return when {
        // A late reply can still veto capture, but must never authorize it.
        focus != null && (focus.password || focus.editable) -> InputInspection.SENSITIVE
        !active() -> InputInspection.TIME_BUDGET_EXCEEDED
        focus == null -> InputInspection.CLEAR
        focus.windowId != window.windowId || focus.owner != window.packageName -> InputInspection.UNAVAILABLE
        !focus.focused -> InputInspection.UNAVAILABLE
        else -> InputInspection.CLEAR
    }
}
