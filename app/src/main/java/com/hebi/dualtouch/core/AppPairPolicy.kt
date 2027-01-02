package com.hebi.dualtouch.core

internal fun SafetyIssue.canRetrySamePair(): Boolean = when (this) {
    SafetyIssue.TEMPORARY_INTERRUPTION,
    SafetyIssue.KEYBOARD,
    SafetyIssue.BLOCKING_WINDOW_CONTROL,
    SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE,
    SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
    SafetyIssue.TAP_DELIVERY_TIMEOUT,
    SafetyIssue.TAP_HELD,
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
        PLAY_STORE_PACKAGE,
        "com.samsung.android.spay",
        SAMSUNG_GESTURE_PACKAGE,
        SAMSUNG_LAUNCHER_PACKAGE,
        SAMSUNG_GAME_BOOSTER_PACKAGE,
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

    // Only for displaying direction choices. Approval and input always require verify().
    internal fun discover(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
    ): SafetyAssessment = select(windows, controllerPackage, workArea, requireInputTree = false, describeBlockers = true)

    private fun select(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        requireInputTree: Boolean,
        describeBlockers: Boolean,
        running: Boolean = false,
    ): SafetyAssessment {
        val reportedApps = windows.filter { it.layer == WindowLayer.APPLICATION }
        if (reportedApps.any { it.pictureInPicture }) return SafetyAssessment(null, SafetyIssue.PICTURE_IN_PICTURE)
        val selected = when (val selection = resolveSplitAppWindows(reportedApps, windows, workArea)) {
            is SplitSelection.Selected -> selection
            is SplitSelection.Rejected -> {
                val knownPackages = reportedApps.mapNotNull { it.packageName?.takeIf(String::isNotBlank) }
                return SafetyAssessment(
                    pair = null,
                    issue = if (selection.reason == ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED) {
                        missingIdentityIssue(reportedApps, windows, controllerPackage)
                    } else SafetyIssue.EXTRA_APPLICATION_WINDOWS,
                    extraAppWindows = ExtraAppWindowDetails(
                        reportedWindowCount = reportedApps.size,
                        knownAppCount = knownPackages.toSet().size,
                        unidentifiedWindowCount = reportedApps.size - knownPackages.size,
                        reason = selection.reason,
                    ),
                    blockedWindows = if (describeBlockers) {
                        describeWindows(
                            reportedApps, selection.candidatePair,
                            requireVerifiedRegion = true,
                            extraReason = selection.reason,
                        )
                    } else null,
                )
            }
        }
        val apps = selected.apps
        if (apps.size != 2) return SafetyAssessment(null, SafetyIssue.MISSING_PAIR)
        if (windows.any { it.layer == WindowLayer.INPUT_METHOD }) {
            return SafetyAssessment(null, SafetyIssue.KEYBOARD)
        }
        // A root not queried before the read deadline is a timeout, not a
        // confirmed missing identity. Neither state may authorize a pair.
        if (apps.any {
                it.packageName.isNullOrBlank() && it.inputInspection != InputInspection.TIME_BUDGET_EXCEEDED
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
            // A proven auxiliary remains in the obstruction snapshot. Only an inconclusive
            // tree for an entirely covered auxiliary can be disregarded.
            val inputWindows = if (reportedApps.size == apps.size) reportedApps else {
                reportedApps.filterNot { window ->
                    window.inputInspection == InputInspection.UNAVAILABLE &&
                        apps.none { it === window } && window.isFullyCoveredBy(apps)
                }
            }
            WindowSafetyPolicy.inputIssue(inputWindows)?.let { return SafetyAssessment(null, it) }
        } else {
            // An unread tree is expected during discovery. Never disregard a known unsafe result.
            WindowSafetyPolicy.inputIssue(reportedApps)?.takeUnless { it == SafetyIssue.INPUT_INSPECTION_INCOMPLETE }
                ?.let { return SafetyAssessment(null, it) }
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
            val outsideFocus = if (describeBlockers) {
                windows.filter { it.focused && it.displayId == first.displayId }
                    .takeIf { it.isNotEmpty() }?.let {
                        describeWindows(it, pair, requireVerifiedRegion = true, splitTargets = apps)
                    }
            } else null
            return SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET, blockedWindows = outsideFocus)
        }
        fun blockingWindows(issue: SafetyIssue, blocks: (ObservedWindow) -> Boolean): SafetyAssessment? =
            if (windows.any(blocks)) SafetyAssessment(
                null, issue,
                blockedWindows = if (describeBlockers) {
                    describeWindows(windows.filter(blocks), pair, splitTargets = apps, workArea = workArea) { window ->
                        if (issue == SafetyIssue.UNKNOWN_WINDOW &&
                            (window.samsungCheckFailure != null || window.samsungChromeOwner)) {
                            window.samsungChromeBlockReason(apps, workArea, windows)
                        } else null
                    }
                } else null,
            ) else null

        blockingWindows(SafetyIssue.ACCESSIBILITY_OVERLAY) {
            it.layer == WindowLayer.ACCESSIBILITY && it.packageName != controllerPackage
        }?.let { return it }
        if (!running) {
            blockingWindows(SafetyIssue.UNKNOWN_WINDOW) {
                it.layer == WindowLayer.OTHER && !it.isOutsideOrBehind(apps) &&
                    !it.isBenignSamsungChrome(apps, workArea, windows)
            }?.let { return it }
        }
        blockingWindows(SafetyIssue.COVERED_BY_SYSTEM) { it.blocksSystemInput(apps) }?.let { return it }
        val controls = windows.mapNotNull { window ->
            if (window.layer != WindowLayer.WINDOW_CONTROL || window.displayId != first.displayId) return@mapNotNull null
            window.windowControlBlock(apps, workArea, windows, if (describeBlockers) pair else null,
                pairedPlayStrips = selected.pairedPlayStrips)?.let { window to it }
        }
        if (controls.isNotEmpty()) {
            return SafetyAssessment(null, controls.first().second.reason.issue, blockedWindows = if (describeBlockers) {
                describeWindows(controls.map { it.first }, pair, requireVerifiedRegion = true,
                    splitTargets = apps, controlBlocks = controls.toMap())
            } else null)
        }
        return WindowSafetyPolicy.acceptedPair(pair, apps, windows, runningArea = workArea.takeIf { running },
            tapArea = workArea)
    }

    private fun missingIdentityIssue(
        apps: List<ObservedWindow>,
        windows: List<ObservedWindow>,
        controllerPackage: String,
    ): SafetyIssue {
        // Only the deadline prevented identification. Do not mask invalid IDs, a real missing
        // root, or an already identified third party with a retryable timeout.
        if (apps.any { it.displayId != 0 || it.windowId < 0 } ||
            apps.distinctBy { it.windowId }.size != apps.size ||
            apps.any { it.packageName.isNullOrBlank() && it.inputInspection != InputInspection.TIME_BUDGET_EXCEEDED }
        ) return SafetyIssue.EXTRA_APPLICATION_WINDOWS
        val known = apps.mapNotNull { it.packageName?.takeIf(String::isNotBlank) }.distinct()
        return when {
            windows.any { it.layer == WindowLayer.INPUT_METHOD } -> SafetyIssue.KEYBOARD
            controllerPackage in known -> SafetyIssue.CONTROLLER_AS_TARGET
            known.any { isProtectedPackage(it, controllerPackage) } -> SafetyIssue.PROTECTED_APP
            apps.any { it.inputInspection == InputInspection.SENSITIVE } -> SafetyIssue.SENSITIVE_INPUT
            known.size > 2 -> SafetyIssue.EXTRA_APPLICATION_WINDOWS
            else -> SafetyIssue.INPUT_INSPECTION_TIMEOUT
        }
    }

    // Only a fresh, global Android input-focus lookup can supplement an absent window flag.
    // Both candidate windows still need their own identities, geometry and regular safety checks.
    internal fun windowWithVerifiedInputFocus(
        windows: List<ObservedWindow>,
        focusedWindowId: Int,
        focusedPackage: String,
        workArea: SplitWorkArea,
    ): ObservedWindow? {
        if (focusedWindowId < 0 || focusedPackage.isBlank() ||
            windows.any { it.focused || it.layer == WindowLayer.INPUT_METHOD } ||
            windows.count { it.windowId == focusedWindowId } != 1) return null
        val apps = windows.filter { it.layer == WindowLayer.APPLICATION }
        if (apps.size < 2 || apps.distinctBy { it.windowId }.size != apps.size ||
            apps.any {
                it.displayId != 0 || it.windowId < 0 || it.packageName.isNullOrBlank() ||
                    it.pictureInPicture || it.verifiedTouchableRegion == null
            }) return null
        val focused = apps.singleOrNull { it.windowId == focusedWindowId && it.packageName == focusedPackage }
            ?: return null
        return when (resolveSplitAppWindows(apps, windows, workArea, verifiedFocusedApp = focused)) {
            is SplitSelection.Selected -> focused
            is SplitSelection.Rejected -> null
        }
    }

    internal sealed interface SplitSelection {
        data class Selected(val apps: List<ObservedWindow>, val pairedPlayStrips: Boolean = false) : SplitSelection
        data class Rejected(
            val reason: ExtraAppWindowBlockReason,
            val candidatePair: WindowPair? = null,
        ) : SplitSelection
    }

    internal fun splitAppWindows(
        reportedApps: List<ObservedWindow>,
        windows: List<ObservedWindow>,
        workArea: SplitWorkArea,
    ): List<ObservedWindow>? = selectedSplit(reportedApps, windows, workArea)?.apps

    internal fun selectedSplit(
        reportedApps: List<ObservedWindow>, windows: List<ObservedWindow>, workArea: SplitWorkArea,
    ): SplitSelection.Selected? = resolveSplitAppWindows(reportedApps, windows, workArea) as? SplitSelection.Selected

    // Resolve a unique split before treating any same-owner app window as auxiliary.
    // Focus or a higher layer alone cannot prove which window is the split app.
    private fun resolveSplitAppWindows(
        apps: List<ObservedWindow>,
        windows: List<ObservedWindow>,
        workArea: SplitWorkArea,
        verifiedFocusedApp: ObservedWindow? = null,
    ): SplitSelection {
        if (apps.size <= 2) return SplitSelection.Selected(apps)
        if (apps.any { it.displayId != 0 || it.windowId < 0 || it.packageName.isNullOrBlank() } ||
            apps.distinctBy { it.windowId }.size != apps.size) {
            return SplitSelection.Rejected(ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED)
        }
        val focused = verifiedFocusedApp ?: apps.singleOrNull { it.focused }
            ?: return SplitSelection.Rejected(ExtraAppWindowBlockReason.FOCUS_UNVERIFIED)
        // Prove both full panes and both unreachable Play strips together before
        // a strip crossing the divider midpoint can look like a third candidate.
        // Keep all four windows in the input inspection and obstruction checks.
        if (apps.size == 4) {
            val (strips, panes) = apps.partition { it.packageName == PLAY_STORE_PACKAGE }
            if (panes.size == 2 && panes.any { it === focused } && panes[0].packageName == panes[1].packageName &&
                workArea.matchesSplitHandles(panes, strips, windows)
            ) return SplitSelection.Selected(panes, pairedPlayStrips = true)
        }
        val divider = windows.filter { it.layer == WindowLayer.SPLIT_DIVIDER && it.displayId == 0 }
            .singleOrNull()?.bounds
        // A thin background strip can cross the divider midpoint, which alone is enough
        // to pass divider-based detection. Keep it in all subsequent obstruction checks.
        val coveredStrips: Set<Int> = if (divider == null) emptySet() else apps.filter { app ->
            app !== focused && app.isCoveredStrip(apps, divider, workArea)
        }.mapTo(mutableSetOf()) { it.windowId }
        val snapshots = apps.map { WindowSnapshot(requireNotNull(it.packageName), it.bounds, it.displayId, it.windowId) }
        var targets = emptyList<ObservedWindow>()
        var candidatePair: WindowPair? = null
        for (i in snapshots.indices) {
            for (j in i + 1 until snapshots.size) {
                val geometry = SplitGeometry.detect(snapshots[i], snapshots[j], workArea = workArea)
                    ?: divider?.takeUnless { apps[i].windowId in coveredStrips || apps[j].windowId in coveredStrips }
                        ?.let { SplitGeometry.detect(snapshots[i], snapshots[j], systemDivider = it) }
                    ?: continue
                // Even a lower unfocused full-size window can be the underlying pane of a modal.
                if (candidatePair != null) {
                    return SplitSelection.Rejected(ExtraAppWindowBlockReason.MULTIPLE_SPLIT_CANDIDATES)
                }
                candidatePair = geometry
                targets = listOf(apps[i], apps[j])
            }
        }
        val pair = candidatePair ?: return SplitSelection.Rejected(ExtraAppWindowBlockReason.NO_SPLIT_CANDIDATE)
        if (targets.none { it === focused }) {
            return SplitSelection.Rejected(ExtraAppWindowBlockReason.FOCUSED_WINDOW_OUTSIDE_PAIR, pair)
        }
        for (app in apps) {
            if (targets.any { it === app }) continue
            // A third background window cannot establish coverage on behalf of a selected pane.
            if (divider != null && app.windowId in coveredStrips && !app.isCoveredStrip(targets, divider, workArea)) {
                return SplitSelection.Rejected(ExtraAppWindowBlockReason.MULTIPLE_SPLIT_CANDIDATES)
            }
            val reason = auxiliaryBlockReason(app, targets) ?: continue
            return SplitSelection.Rejected(reason, pair)
        }
        return SplitSelection.Selected(targets)
    }

    private fun ObservedWindow.isCoveredStrip(
        apps: List<ObservedWindow>,
        divider: ScreenRect,
        workArea: SplitWorkArea,
    ): Boolean {
        val verticalDivider = divider.height >= divider.width
        val span = if (verticalDivider) bounds.height else bounds.width
        val fullSpan = if (verticalDivider) workArea.usable.height else workArea.usable.width
        // Edge alignment tolerance does not measure a strip's length along the divider.
        if (workArea.tolerancePx < 1 || span !in 1..(fullSpan / 5)) return false
        val parts = verifiedTouchableRegion ?: return false
        return apps.any { pane ->
            pane.packageName == packageName && pane.zOrder > zOrder &&
                (if (verticalDivider) pane.bounds.height else pane.bounds.width) >= fullSpan - workArea.tolerancePx &&
                pane.verifiedTouchableRegion?.let { covers -> parts.all { it.isCoveredBy(covers) } } == true
        }
    }

    private fun auxiliaryBlockReason(
        app: ObservedWindow,
        targets: List<ObservedWindow>,
    ): ExtraAppWindowBlockReason? {
        if (targets.none { it.packageName == app.packageName }) {
            return ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW
        }
        val region = app.verifiedTouchableRegion
            ?: return ExtraAppWindowBlockReason.AUXILIARY_TOUCH_REGION_UNVERIFIED
        for (target in targets) {
            for (part in region) {
                val overlap = target.bounds.intersection(part) ?: continue
                if (target.zOrder <= app.zOrder) {
                    return ExtraAppWindowBlockReason.AUXILIARY_NOT_BEHIND_PANES
                }
                val covers = target.verifiedTouchableRegion
                    ?: return ExtraAppWindowBlockReason.AUXILIARY_TOUCH_REGION_UNVERIFIED
                if (!overlap.isCoveredBy(covers)) {
                    return ExtraAppWindowBlockReason.AUXILIARY_TOUCH_AREA_EXPOSED
                }
            }
        }
        return null
    }

    private fun ObservedWindow.isFullyCoveredBy(panes: List<ObservedWindow>): Boolean {
        val region = verifiedTouchableRegion ?: return false
        val coverage = panes.filter { it.zOrder > zOrder }.flatMap { it.verifiedTouchableRegion.orEmpty() }
        return region.all { it.isCoveredBy(coverage) }
    }

    private fun describeWindows(
        windows: List<ObservedWindow>,
        pair: WindowPair?,
        requireVerifiedRegion: Boolean = false,
        extraReason: ExtraAppWindowBlockReason? = null,
        splitTargets: List<ObservedWindow> = emptyList(),
        workArea: SplitWorkArea? = null,
        controlBlocks: Map<ObservedWindow, WindowControlBlock> = emptyMap(),
        samsungReasonFor: (ObservedWindow) -> SamsungWindowBlockReason? = { null },
    ): BlockedWindowsDetails {
        val panes = if (extraReason != null && pair != null) {
            windows.filter { it.windowId == pair.left.windowId || it.windowId == pair.right.windowId }
        } else emptyList()
        return BlockedWindowsDetails(windows.size, windows.sortedByDescending { it.zOrder }
            .take(BlockedWindowsDetails.MAX_ROWS).map { window ->
                val samsungReason = samsungReasonFor(window)
                val touchableRegion = window.verifiedTouchableRegion
                val area = if (pair == null || window.displayId != pair.left.displayId || !window.bounds.isValid ||
                    ((requireVerifiedRegion || samsungReason != null) && touchableRegion == null)) {
                    BlockedWindowArea.UNDETERMINED
                } else {
                    val region = touchableRegion ?: listOf(window.bounds)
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
                val extra = panes.size == 2 && panes.none { it === window }
                val unrelatedApp = extra && extraReason == ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW &&
                    panes.none { it.packageName == window.packageName }
                val control = controlBlocks[window]
                val overlaps = when {
                    pair == null -> emptyList()
                    extra -> panes.mapNotNull { window.describeOverlap(it, pair) }
                    control != null || window.platformType == -1 ->
                        splitTargets.mapNotNull { window.describeOverlap(it, pair) }
                    else -> emptyList()
                }
                BlockedWindowDetail(
                    window.platformType, window.packageName?.takeIf(String::isNotBlank), area, samsungReason,
                    unrelatedAppWindow = unrelatedApp,
                    focusedOutsidePair = extra && window.focused &&
                        extraReason == ExtraAppWindowBlockReason.FOCUSED_WINDOW_OUTSIDE_PAIR,
                    atOrAboveSplitPane = unrelatedApp && overlaps.any { it.relation != BlockedWindowLayerRelation.BEHIND },
                    samsungOwnerVerified = window.samsungChromeOwner,
                    controlReason = control?.reason, caption = control?.caption, overlaps = overlaps,
                    samsungPaneLayers = if (pair != null && touchableRegion != null && workArea != null &&
                        (samsungReason == SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER ||
                            samsungReason == SamsungWindowBlockReason.NOT_BEHIND_TARGETS)) {
                        describeSamsungPaneLayers(window, touchableRegion, pair, splitTargets, workArea.launcherInterior())
                    } else emptyList(),
                )
            })
    }

    private fun describeSamsungPaneLayers(
        window: ObservedWindow,
        region: List<ScreenRect>,
        pair: WindowPair,
        targets: List<ObservedWindow>,
        interior: ScreenRect,
    ): List<SamsungPaneLayer> {
        val horizontal = pair.orientation == SplitOrientation.HORIZONTAL
        return listOf(pair.left, pair.right).mapIndexedNotNull { index, pane ->
            val target = targets.singleOrNull { it.windowId == pane.windowId } ?: return@mapIndexedNotNull null
            if (window.displayId != target.displayId || region.none { it.overlaps(target.bounds) }) {
                return@mapIndexedNotNull null
            }
            val area = if (index == 0) {
                if (horizontal) BlockedWindowArea.LEFT else BlockedWindowArea.TOP
            } else {
                if (horizontal) BlockedWindowArea.RIGHT else BlockedWindowArea.BOTTOM
            }
            val relation = when {
                window.zOrder < target.zOrder -> BlockedWindowLayerRelation.BEHIND
                window.zOrder == target.zOrder -> BlockedWindowLayerRelation.EQUAL
                else -> BlockedWindowLayerRelation.AHEAD
            }
            val touchOverlap = target.verifiedTouchableRegion?.let { app ->
                region.any { part -> app.any { it.overlaps(part) } }
            }
            val inside = if (interior.isValid) {
                region.any { part -> part.intersection(target.bounds)?.overlaps(interior) == true }
            } else null
            SamsungPaneLayer(area, relation, touchOverlap, inside)
        }
    }

    fun verify(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
        describeBlockers: Boolean = false,
    ): SafetyAssessment = verify(windows, controllerPackage, workArea, approval, requireInputTree = true,
        describeBlockers = describeBlockers)

    // Read-only layout checks cannot authorize a tap or restore input capture.
    internal fun verifyLayout(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
        describeBlockers: Boolean = false,
    ): SafetyAssessment = verify(windows, controllerPackage, workArea, approval, requireInputTree = false,
        describeBlockers = describeBlockers)

    // The service checks layout on a window event and input before sending either stroke.
    internal fun verifyRunning(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
        layoutOnly: Boolean,
    ): SafetyAssessment = verify(windows, controllerPackage, workArea, approval,
        requireInputTree = !layoutOnly, describeBlockers = false, running = true)

    private fun verify(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
        approval: AppPairApproval?,
        requireInputTree: Boolean,
        describeBlockers: Boolean,
        running: Boolean = false,
    ): SafetyAssessment {
        if (approval == null) {
            return SafetyAssessment(null, SafetyIssue.UNAPPROVED_PAIR)
        }
        val assessment = select(windows, controllerPackage, workArea, requireInputTree, describeBlockers, running)
        // Classify a denial only. Never return an allowed layout with a system window removed.
        if (assessment.issue == SafetyIssue.COVERED_BY_SYSTEM &&
            canKeepPairUnderBanner(windows, controllerPackage, workArea, approval, requireInputTree, running)) {
            return assessment.copy(issue = SafetyIssue.TEMPORARY_INTERRUPTION)
        }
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

    private fun canKeepPairUnderBanner(
        windows: List<ObservedWindow>, controller: String, area: SplitWorkArea, approval: AppPairApproval,
        requireInputTree: Boolean, running: Boolean,
    ): Boolean {
        val apps = windows.filter { it.layer == WindowLayer.APPLICATION }
        val targets = apps.filter { it.windowId == approval.leftWindowId || it.windowId == approval.rightWindowId }
        if (targets.size != 2 || targets.count { it.focused } != 1 ||
            targets.any { it.verifiedTouchableRegion == null } ||
            windows.any { it.displayId != approval.displayId || it.pictureInPicture ||
                (it.focused && it !in targets) }) return false
        val banner = windows.singleOrNull { it.blocksSystemInput(targets) } ?: return false
        if (banner.windowId < 0 || windows.count { it.windowId == banner.windowId } != 1 ||
            banner.verifiedTouchableRegion == null || banner.bounds.intersection(area.display) != banner.bounds ||
            targets.any { banner.zOrder <= it.zOrder }) return false
        // Limit recovery to a single upper strip. A shade, dialog or lower popup stays blocked.
        val top = minOf(approval.leftBounds.top, approval.rightBounds.top)
        val bottom = maxOf(approval.leftBounds.bottom, approval.rightBounds.bottom)
        if (banner.bounds.top > top + 2 * area.tolerancePx || banner.bounds.bottom > top + (bottom - top) / 2) {
            return false
        }
        val remaining = select(windows - banner, controller, area, requireInputTree,
            describeBlockers = false, running = running)
        return remaining.allowed && remaining.pair?.let(approval::matches) == true
    }

    private fun matchesKnownWindows(windows: List<ObservedWindow>, approval: AppPairApproval): Boolean {
        val applications = windows.filter { it.layer == WindowLayer.APPLICATION }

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
