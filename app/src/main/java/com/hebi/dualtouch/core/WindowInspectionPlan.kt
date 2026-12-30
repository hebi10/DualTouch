package com.hebi.dualtouch.core

/** A layout match is only permission to examine the panes, never permission to send a tap. */
internal data class WindowInspectionPlan(
    val denied: SafetyAssessment?,
    val applicationIndices: List<Int>,
)

internal fun planWindowInspection(
    windows: List<ObservedWindow>,
    controllerPackage: String,
    workArea: SplitWorkArea,
    approval: AppPairApproval?,
    describeBlockers: Boolean,
    expired: Boolean,
    running: Boolean = false,
): WindowInspectionPlan {
    val layout = if (running) {
        AppPairPolicy.verifyRunning(windows, controllerPackage, workArea, approval, layoutOnly = true)
    } else AppPairPolicy.verifyLayout(windows, controllerPackage, workArea, approval, describeBlockers)
    val checked = WindowSafetyPolicy.enforceReadDeadline(layout, expired)
    if (!checked.allowed) return WindowInspectionPlan(checked, emptyList())
    val pair = requireNotNull(checked.pair)
    // Keep every auxiliary in the final safety check. Inspect the two named panes first.
    val order = windows.indices.filter { windows[it].layer == WindowLayer.APPLICATION }
        .sortedBy { index ->
            when (windows[index].windowId) {
                pair.left.windowId, pair.right.windowId -> 0
                else -> 1
            }
        }
    return WindowInspectionPlan(null, order)
}

/** Evidence from an attached controller View, sampled anew on the UI thread for one read. */
internal data class AttachedOverlay(val windowId: Int, val displayId: Int)

internal fun isOwnOverlay(
    standardOverlay: Boolean,
    windowId: Int,
    displayId: Int,
    uniqueId: Boolean,
    attached: List<AttachedOverlay>,
): Boolean = standardOverlay && windowId >= 0 && displayId == 0 && uniqueId &&
    attached.singleOrNull { it.windowId == windowId }?.displayId == displayId

/** Main-thread request tokens keep canceled or superseded searches out of the picker. */
internal class PairSearch {
    private class Ticket(val approving: Boolean)
    @Volatile private var current: Ticket? = null
    val pending get() = current != null
    val approving get() = current?.approving == true

    fun begin(approving: Boolean = false): Any = Ticket(approving).also { current = it }
    fun cancel() { current = null }
    fun isCurrent(request: Any) = current === request
    fun accept(request: Any): Boolean {
        if (current !== request) return false
        current = null
        return true
    }
}
