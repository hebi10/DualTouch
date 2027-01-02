package com.hebi.dualtouch.core

internal const val MENU_SETTLE_MS = 300L

enum class ConnectionStage(val requiresInputCheck: Boolean) {
    SEARCH(false), REFRESH(false), APPROVAL(true), START(true),
}

data class InspectionBreakdown(
    val windowsMs: Long,
    val appRootMs: Long,
    val overlayRootMs: Long,
    val focusMs: Long,
    val checkedWindows: Int,
    val unavailableWindows: Int,
)

data class ApprovalTiming(val queueMs: Long, val inspectionMs: Long, val deliveryMs: Long)

/** On-device feedback only. No identifiers, window text or coordinates. */
data class ConnectionDiagnostics(
    val stage: ConnectionStage,
    val elapsedMs: Long,
    val appWindows: Int,
    val focusedApps: Int,
    val timedOut: Boolean,
    val unknownOverlayOwner: Boolean,
    val confirmedForeignOverlay: Boolean,
    val breakdown: InspectionBreakdown? = null,
    val freshReads: Int = 0,
    val approvalTiming: ApprovalTiming? = null,
)

internal fun failedConnectionRead(
    stage: ConnectionStage, elapsedMs: Long, expired: Boolean, breakdown: InspectionBreakdown? = null,
) =
    SafetyAssessment(
        null,
        if (expired) SafetyIssue.INPUT_INSPECTION_TIMEOUT else SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
        diagnostics = ConnectionDiagnostics(stage, elapsedMs, -1, -1, expired, false, false, breakdown),
    )

internal fun assessConnection(
    stage: ConnectionStage,
    windows: List<ObservedWindow>,
    controllerPackage: String,
    workArea: SplitWorkArea,
    approval: AppPairApproval?,
    elapsedMs: Long,
    expired: Boolean,
    breakdown: InspectionBreakdown? = null,
): SafetyAssessment {
    // Discovery is for the direction picker only. Both transitions require a new,
    // complete inspection against the exact pair the user actually saw.
    val assessment = when (stage) {
        ConnectionStage.SEARCH, ConnectionStage.REFRESH ->
            AppPairPolicy.discover(windows, controllerPackage, workArea)
        ConnectionStage.APPROVAL, ConnectionStage.START ->
            AppPairPolicy.verify(windows, controllerPackage, workArea, approval, describeBlockers = true)
    }
    return WindowSafetyPolicy.enforceReadDeadline(assessment, expired)
        .withDiagnostics(stage, windows, controllerPackage, elapsedMs, expired, breakdown)
}

internal fun SafetyAssessment.withDiagnostics(
    stage: ConnectionStage,
    windows: List<ObservedWindow>,
    controllerPackage: String,
    elapsedMs: Long,
    expired: Boolean,
    breakdown: InspectionBreakdown? = null,
): SafetyAssessment {
    val apps = windows.filter { it.layer == WindowLayer.APPLICATION }
    val overlays = windows.filter { it.layer == WindowLayer.ACCESSIBILITY }
    return copy(
        // An approval read verifies a candidate. There is no installed pair to keep yet.
        issue = if (stage == ConnectionStage.APPROVAL && issue == SafetyIssue.TEMPORARY_INTERRUPTION)
            SafetyIssue.COVERED_BY_SYSTEM else issue,
        diagnostics = ConnectionDiagnostics(
            stage, elapsedMs, apps.size, apps.count { it.focused }, expired,
            unknownOverlayOwner = overlays.any { it.packageName.isNullOrBlank() },
            confirmedForeignOverlay = overlays.any {
                !it.packageName.isNullOrBlank() && it.packageName != controllerPackage
            },
            breakdown = breakdown,
        ),
    )
}

internal fun SafetyAssessment.mayRefreshUnresolvedSearch(): Boolean {
    val info = diagnostics ?: return false
    if (info.stage.requiresInputCheck || info.confirmedForeignOverlay) return false
    return when (issue) {
        SafetyIssue.ACCESSIBILITY_OVERLAY -> info.unknownOverlayOwner
        SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.INPUT_INSPECTION_TIMEOUT -> true
        // Only refresh discovery, after the picker has gone away. The new read
        // must establish every identity and region again before offering a pair.
        SafetyIssue.BLOCKING_WINDOW_CONTROL, SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE ->
            info.stage == ConnectionStage.SEARCH
        SafetyIssue.UNKNOWN_WINDOW -> info.stage == ConnectionStage.SEARCH && blockedWindows != null &&
            blockedWindows.totalCount > 0 && blockedWindows.windows.size == blockedWindows.totalCount &&
            blockedWindows.windows.all { window ->
                window.platformType == -1 && when (window.samsungReason) {
                    SamsungWindowBlockReason.OWNER_UNAVAILABLE, SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT,
                    SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED,
                    SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED -> true
                    else -> false
                }
            }
        SafetyIssue.EXTRA_APPLICATION_WINDOWS ->
            extraAppWindows?.reason == ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED
        else -> false
    }
}

// Only a deferred menu transition leaves the timer pending. A clean layout
// advances the request to fresh window and input checks. A denial cancels it now.
internal fun SafetyAssessment?.advancePendingStart(reject: (SafetyAssessment) -> Unit): Boolean {
    val layout = this ?: return false
    if (!layout.allowed) reject(layout)
    return layout.allowed
}

/**
 * May postpone a passive rejection only while input is OFF. A positive result is
 * never used to grant approval, start capture, or dispatch a gesture.
 */
internal fun mayAwaitMenuRemoval(
    windows: List<ObservedWindow>,
    controllerPackage: String,
    approval: AppPairApproval,
    workArea: SplitWorkArea,
    confirmedFocusGap: Boolean = false,
): Boolean {
    val reported = windows.filter { it.layer == WindowLayer.APPLICATION }
    if (reported.any { it.pictureInPicture || it.inputInspection == InputInspection.SENSITIVE }) return false
    val selected = AppPairPolicy.selectedSplit(reported, windows, workArea) ?: return false
    val apps = selected.apps
    if (apps.size != 2) return false
    fun matches(id: Int, pkg: String, bounds: ScreenRect) = apps.singleOrNull { it.windowId == id }?.let {
        it.displayId == approval.displayId && it.packageName == pkg && it.bounds == bounds
    } == true
    if (!matches(approval.leftWindowId, approval.leftPackage, approval.leftBounds) ||
        !matches(approval.rightWindowId, approval.rightPackage, approval.rightBounds)) return false

    var unknownOverlay = false
    for (window in windows) {
        if (window.layer == WindowLayer.APPLICATION) continue
        if (window.focused) return false
        when (window.layer) {
            WindowLayer.ACCESSIBILITY -> {
                if (window.packageName.isNullOrBlank()) unknownOverlay = true
                else if (window.packageName != controllerPackage) return false
            }
            WindowLayer.SYSTEM -> if (window.blocksSystemInput(apps)) return false
            WindowLayer.SPLIT_DIVIDER -> Unit
            WindowLayer.OTHER -> if (!window.isOutsideOrBehind(apps) &&
                !window.isBenignSamsungChrome(apps, workArea, windows)) return false
            WindowLayer.WINDOW_CONTROL -> if (window.windowControlBlock(
                    apps, workArea, windows, pairedPlayStrips = selected.pairedPlayStrips,
                ) != null) return false
            else -> return false
        }
    }
    // Missing window flags alone cannot distinguish a removed menu from a
    // foreign or sensitive focus node, or a failed global focus query.
    return if (apps.none { it.focused }) confirmedFocusGap else unknownOverlay
}

/**
 * Decisions stay on the main thread. The worker only marks two timing boundaries.
 * Null from finish requests a new full read, never an approval.
 * Every revision must be accounted for by a presentation event on a selected pane.
 * An unrelated event, a rejected read or a changed session ends the request.
 */
internal class ApprovalRead(
    private val selected: AppPairApproval,
    private val generation: DispatchGeneration,
    private val startedAt: Long,
    val deadline: Long,
) {
    private var snapshot = generation.snapshot(deadline)
    private var presentationEvents = 0L
    private var freshReads = 0

    private var queuedAt = startedAt
    private var timing = ApprovalTiming(0, 0, 0)
    @Volatile private var readingAt = Long.MAX_VALUE
    @Volatile private var postingAt = Long.MAX_VALUE

    fun readStarted(now: Long) { readingAt = now }
    fun readFinished(now: Long) { postingAt = now }

    // If a deadline fired while still waiting for Android, account for just
    // the time spent so far. Timings are diagnostic and never extend validity.
    private fun measure(now: Long) {
        val posted = minOf(postingAt, now)
        val started = minOf(readingAt, posted)
        timing = ApprovalTiming(
            timing.queueMs + (started - queuedAt),
            timing.inspectionMs + (posted - started),
            timing.deliveryMs + (now - posted),
        )
    }

    fun notePresentation(windowId: Int, owner: String?) {
        if (owner.isNullOrBlank() || windowId < 0) return
        if ((windowId == selected.leftWindowId && owner == selected.leftPackage) ||
            (windowId == selected.rightWindowId && owner == selected.rightPackage)) {
            presentationEvents++
        }
    }

    fun finish(result: SafetyAssessment, now: Long): SafetyAssessment? {
        measure(now)
        val checked = result.forApproval(selected, generation, snapshot, startedAt, now)
        if (result.allowed && checked.issue == SafetyIssue.APPROVAL_SCREEN_CHANGED &&
            presentationEvents > 0 && freshReads < 2) {
            val current = generation.snapshot(deadline)
            if (current.windowRevision - snapshot.windowRevision == presentationEvents) {
                snapshot = current
                presentationEvents = 0
                freshReads++
                queuedAt = now
                readingAt = Long.MAX_VALUE
                postingAt = Long.MAX_VALUE
                return null
            }
        }
        return checked.copy(diagnostics = checked.diagnostics?.copy(freshReads = freshReads, approvalTiming = timing))
    }
}

/** A successful worker read is usable only by this selection, in the original session. */
internal fun SafetyAssessment.forApproval(
    selected: AppPairApproval,
    generation: DispatchGeneration,
    snapshot: DispatchSnapshot,
    startedAt: Long,
    now: Long,
): SafetyAssessment {
    val elapsed = now - startedAt
    val expired = now >= snapshot.deadline
    val timing = diagnostics?.copy(elapsedMs = elapsed, timedOut = expired || diagnostics.timedOut)
    if (!allowed) return copy(diagnostics = timing)
    val failure = when {
        diagnostics?.stage != ConnectionStage.APPROVAL -> SafetyIssue.INPUT_INSPECTION_INCOMPLETE
        !selected.matches(requireNotNull(pair)) -> SafetyIssue.PAIR_CHANGED
        expired -> SafetyIssue.INPUT_INSPECTION_TIMEOUT
        !generation.valid(snapshot.token) -> SafetyIssue.INPUT_INSPECTION_INCOMPLETE
        !generation.valid(snapshot, now) -> SafetyIssue.APPROVAL_SCREEN_CHANGED
        else -> return copy(diagnostics = timing)
    }
    return copy(pair = null, issue = failure, diagnostics = timing)
}
