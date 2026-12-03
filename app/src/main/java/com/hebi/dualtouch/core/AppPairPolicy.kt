package com.hebi.dualtouch.core

import kotlin.math.max
import kotlin.math.min

internal fun SafetyIssue.canRetrySamePair(): Boolean = when (this) {
    SafetyIssue.KEYBOARD,
    SafetyIssue.BLOCKING_WINDOW_CONTROL,
    SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE,
    SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
    SafetyIssue.INPUT_INSPECTION_LIMIT,
    SafetyIssue.INPUT_INSPECTION_TIMEOUT -> true
    else -> false
}

internal fun SafetyIssue.isInconclusiveInspection(): Boolean =
    this == SafetyIssue.INPUT_INSPECTION_INCOMPLETE || this == SafetyIssue.INPUT_INSPECTION_TIMEOUT

/**
 * Only the two windows explicitly selected by the user are allowed.
 * Approvals are session-scoped and deliberately not stored across launches.
 */
data class AppPairApproval(
    val leftPackage: String,
    val rightPackage: String,
    val leftWindowId: Int,
    val rightWindowId: Int,
    val displayId: Int,
    val leftBounds: ScreenRect,
    val rightBounds: ScreenRect,
) {
    companion object {
        fun fromPair(pair: WindowPair): AppPairApproval = AppPairApproval(
            pair.left.packageName,
            pair.right.packageName,
            pair.left.windowId,
            pair.right.windowId,
            pair.left.displayId,
            pair.left.bounds,
            pair.right.bounds,
        )
    }

    fun matches(pair: WindowPair): Boolean =
        pair.left.packageName == leftPackage &&
            pair.right.packageName == rightPackage &&
            pair.left.windowId == leftWindowId &&
            pair.right.windowId == rightWindowId &&
            pair.left.displayId == displayId &&
            pair.right.displayId == displayId &&
            pair.left.bounds == leftBounds && pair.right.bounds == rightBounds
}

object AppPairPolicy {
    private val forbiddenExact = setOf(
        "android",
        "com.android.settings",
        "com.android.systemui",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.google.android.gms",
        "com.android.vending",
        "com.samsung.android.spay",
        "com.google.android.apps.walletnfcrel",
    )

    private val forbiddenParts = listOf(
        ".bank", ".wallet", ".payment", ".finance", ".password", ".authenticator",
        ".credential", ".security", ".identity", ".installer", ".permissioncontroller",
        ".spay", ".pay", ".otp",
    )

    fun isProtectedPackage(name: String, controllerPackage: String): Boolean {
        val normalized = name.lowercase()
        return normalized.isBlank() ||
            normalized == controllerPackage.lowercase() ||
            normalized in forbiddenExact ||
            forbiddenParts.any { normalized.contains(it) }
    }

    fun select(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
    ): SafetyAssessment = select(windows, controllerPackage, workArea, requireInputTree = true, describeBlockers = true)

    private fun select(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        requireInputTree: Boolean,
        describeBlockers: Boolean,
    ): SafetyAssessment {
        val apps = windows.filter { it.layer == WindowLayer.APPLICATION }
        if (apps.any { it.pictureInPicture }) return SafetyAssessment(null, SafetyIssue.PICTURE_IN_PICTURE)
        if (apps.size > 2) {
            val knownPackages = apps.mapNotNull { it.packageName?.takeIf(String::isNotBlank) }
            return SafetyAssessment(
                pair = null,
                issue = SafetyIssue.EXTRA_APPLICATION_WINDOWS,
                extraAppWindows = ExtraAppWindowDetails(
                    reportedWindowCount = apps.size,
                    knownAppCount = knownPackages.toSet().size,
                    unidentifiedWindowCount = apps.size - knownPackages.size,
                ),
                blockedWindows = if (describeBlockers) describeWindows(apps, null) else null,
            )
        }
        if (apps.size != 2) return SafetyAssessment(null, SafetyIssue.MISSING_PAIR)
        if (windows.any { it.layer == WindowLayer.INPUT_METHOD }) {
            return SafetyAssessment(null, SafetyIssue.KEYBOARD)
        }
        // A root not queried before the read deadline is a timeout, not a
        // confirmed missing identity. Neither state may authorize a pair.
        if (apps.any {
                it.packageName.isNullOrBlank() &&
                    (!requireInputTree || it.inputInspection != InputInspection.TIME_BUDGET_EXCEEDED)
            }) {
            return SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        }
        if (apps.any { it.packageName.equals(controllerPackage, ignoreCase = true) }) {
            return SafetyAssessment(null, SafetyIssue.CONTROLLER_AS_TARGET)
        }
        if (apps.any { app ->
                app.packageName?.takeIf { it.isNotBlank() }?.let {
                    isProtectedPackage(it, controllerPackage)
                } == true
            }) {
            return SafetyAssessment(null, SafetyIssue.PROTECTED_APP)
        }
        if (requireInputTree) {
            WindowSafetyPolicy.inputIssue(apps)?.let { return SafetyAssessment(null, it) }
        }
        // Retain an explicit final identity check for every accepted snapshot.
        if (apps.any { it.packageName.isNullOrBlank() }) {
            return SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        }
        if (apps.any { it.windowId < 0 } || apps[0].windowId == apps[1].windowId) {
            return SafetyAssessment(null, SafetyIssue.MISSING_PAIR)
        }
        if (apps[0].displayId != apps[1].displayId) {
            return SafetyAssessment(null, SafetyIssue.DIFFERENT_DISPLAY)
        }
        if (apps[0].displayId != 0) {
            return SafetyAssessment(null, SafetyIssue.UNSUPPORTED_DISPLAY)
        }
        val first = apps[0]
        val second = apps[1]
        val dividers = windows.filter { it.layer == WindowLayer.SPLIT_DIVIDER && it.displayId == first.displayId }
        if (dividers.size > 1) return SafetyAssessment(null, SafetyIssue.SPLIT_DIVIDER_MISMATCH)
        val pair = SplitGeometry.detect(
            WindowSnapshot(first.packageName!!, first.bounds, first.displayId, first.windowId),
            WindowSnapshot(second.packageName!!, second.bounds, second.displayId, second.windowId),
            dividers.singleOrNull()?.bounds,
            workArea,
        ) ?: return SafetyAssessment(null, if (dividers.isEmpty()) {
            SafetyIssue.NOT_SPLIT_LAYOUT
        } else {
            SafetyIssue.SPLIT_DIVIDER_MISMATCH
        })

        if (apps.none { it.focused }) {
            return SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET)
        }
        fun blockingWindows(issue: SafetyIssue, blocks: (ObservedWindow) -> Boolean): SafetyAssessment? =
            if (windows.any(blocks)) SafetyAssessment(
                null, issue,
                blockedWindows = if (describeBlockers) describeWindows(windows.filter(blocks), pair) else null,
            ) else null

        blockingWindows(SafetyIssue.ACCESSIBILITY_OVERLAY) {
            it.layer == WindowLayer.ACCESSIBILITY && it.packageName != controllerPackage
        }?.let { return it }
        blockingWindows(SafetyIssue.UNKNOWN_WINDOW) { it.layer == WindowLayer.OTHER }?.let { return it }
        blockingWindows(SafetyIssue.COVERED_BY_SYSTEM) {
            it.layer == WindowLayer.SYSTEM && (covers(it.bounds, pair.left.bounds) || covers(it.bounds, pair.right.bounds))
        }?.let { return it }
        for (window in windows) {
            if (window.layer != WindowLayer.WINDOW_CONTROL || window.displayId != first.displayId) continue
            val region = window.verifiedWindowControlRegion
                ?: return SafetyAssessment(
                    null, SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE,
                    blockedWindows = if (describeBlockers) describeWindows(listOf(window), null) else null,
                )
            if (region.any { it.overlaps(pair.left.bounds) || it.overlaps(pair.right.bounds) }) {
                return SafetyAssessment(
                    null, SafetyIssue.BLOCKING_WINDOW_CONTROL,
                    blockedWindows = if (describeBlockers) describeWindows(listOf(window), pair) else null,
                )
            }
        }
        return SafetyAssessment(pair, SafetyIssue.NONE)
    }

    private fun describeWindows(windows: List<ObservedWindow>, pair: WindowPair?): BlockedWindowsDetails =
        BlockedWindowsDetails(windows.size, windows.sortedByDescending { it.zOrder }
            .take(BlockedWindowsDetails.MAX_ROWS).map { window ->
                val area = if (pair == null || window.displayId != pair.left.displayId || !window.bounds.isValid) {
                    BlockedWindowArea.UNDETERMINED
                } else {
                    val region = window.verifiedWindowControlRegion ?: listOf(window.bounds)
                    val overlapsFirst = region.any { it.overlaps(pair.left.bounds) }
                    val overlapsSecond = region.any { it.overlaps(pair.right.bounds) }
                    val horizontal = pair.orientation == SplitOrientation.HORIZONTAL
                    when {
                        overlapsFirst && overlapsSecond -> BlockedWindowArea.BOTH
                        overlapsFirst -> if (horizontal) BlockedWindowArea.LEFT else BlockedWindowArea.TOP
                        overlapsSecond -> if (horizontal) BlockedWindowArea.RIGHT else BlockedWindowArea.BOTTOM
                        else -> BlockedWindowArea.OUTSIDE
                    }
                }
                BlockedWindowDetail(window.platformType, window.packageName?.takeIf(String::isNotBlank), area)
            })

    fun verify(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
    ): SafetyAssessment = verify(windows, controllerPackage, workArea, approval, requireInputTree = true)

    // Read-only layout checks cannot authorize a tap or restore input capture.
    internal fun verifyLayoutForCalibration(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
    ): SafetyAssessment = verify(windows, controllerPackage, workArea, approval, requireInputTree = false)

    private fun verify(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
        requireInputTree: Boolean,
    ): SafetyAssessment {
        if (approval == null) {
            return SafetyAssessment(null, SafetyIssue.UNAPPROVED_PAIR)
        }
        val assessment = select(windows, controllerPackage, workArea, requireInputTree, describeBlockers = false)
        if (assessment.issue.canRetrySamePair() && !matchesKnownWindows(windows, approval)) {
            return SafetyAssessment(null, SafetyIssue.PAIR_CHANGED)
        }
        return if (!assessment.allowed || assessment.pair == null) {
            assessment
        } else if (!approval.matches(assessment.pair)) {
            SafetyAssessment(null, SafetyIssue.PAIR_CHANGED)
        } else {
            assessment
        }
    }

    private fun matchesKnownWindows(windows: List<ObservedWindow>, approval: AppPairApproval): Boolean {
        val applications = windows.filter { it.layer == WindowLayer.APPLICATION }
        if (applications.size != 2) return false

        fun matches(id: Int, packageName: String, bounds: ScreenRect): Boolean {
            val window = applications.singleOrNull { it.windowId == id } ?: return false
            return window.displayId == approval.displayId && window.bounds == bounds &&
                (window.packageName.isNullOrBlank() || window.packageName == packageName)
        }

        // A missing package is still an inspection failure. It only prevents
        // this check from proving the approved pair has changed.
        return matches(approval.leftWindowId, approval.leftPackage, approval.leftBounds) &&
            matches(approval.rightWindowId, approval.rightPackage, approval.rightBounds)
    }

    private fun covers(overlay: ScreenRect, target: ScreenRect): Boolean {
        if (!overlay.isValid || !target.isValid) return false
        val horizontal = (min(overlay.right, target.right) -
            max(overlay.left, target.left)).coerceAtLeast(0)
        val vertical = (min(overlay.bottom, target.bottom) -
            max(overlay.top, target.top)).coerceAtLeast(0)
        return horizontal.toLong() * vertical >=
            target.width.toLong() * target.height / 5
    }
}


internal class PairCalibration {
    private var pair: WindowPair? = null
    private val offsets = mutableMapOf<TouchSide, CalibrationOffset>()

    fun setPair(current: WindowPair?) {
        if (pair == current) return
        pair = current
        offsets.clear()
    }

    fun offsetFor(current: WindowPair, side: TouchSide): CalibrationOffset =
        if (current == pair) offsets[side] ?: CalibrationOffset.ZERO else CalibrationOffset.ZERO

    fun hasSaved(current: WindowPair, side: TouchSide): Boolean = current == pair && offsets.containsKey(side)

    fun save(current: WindowPair, side: TouchSide, offset: CalibrationOffset): Boolean {
        if (current != pair || !offset.isSafe()) return false
        offsets[side] = offset
        return true
    }

    fun reset(current: WindowPair, side: TouchSide): Boolean {
        if (current != pair) return false
        offsets.remove(side)
        return true
    }
}
