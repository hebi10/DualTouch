package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowSafetyPolicyTest {
    @Test fun tapInGapBetweenControlRegionsIsReachable() {
        val app = ObservedWindow(
            WindowLayer.APPLICATION, "com.example.target", ScreenRect(0, 0, 400, 500), windowId = 3,
        )
        val target = WindowSnapshot("com.example.target", app.bounds, windowId = app.windowId)
        val bounds = ScreenRect(0, 0, 240, 200)
        val control = ObservedWindow(
            WindowLayer.WINDOW_CONTROL, null, bounds, zOrder = 1,
            touchableRegion = listOf(ScreenRect(0, 0, 20, 200), ScreenRect(220, 0, 240, 200)),
        )
        val gapTap = WindowTap(target, TapPoint(120f, 100f))

        assertTrue(WindowSafetyPolicy.isTapUnobstructed(gapTap, listOf(app, control)))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap.copy(point = TapPoint(10f, 100f)), listOf(app, control),
        ))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap, listOf(app, control.copy(touchableRegion = null)),
        ))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap, listOf(app, control.copy(touchableRegion = listOf(ScreenRect(0, 0, 20, 200)))),
        ))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap, listOf(app, control.copy(bounds = ScreenRect(0, 0, 20, 200))),
        ))
    }

    private val leftBounds = ScreenRect(0, 44, 500, 1120)
    private val rightBounds = ScreenRect(520, 44, 1020, 1120)
    private val workArea = SplitWorkArea(
        ScreenRect(0, 0, 1020, 1170), ScreenRect(0, 44, 1020, 1120), 24,
    )

    private fun left(focused: Boolean = true, display: Int = 0) =
        ObservedWindow(WindowLayer.APPLICATION, TestPackages.LEFT, leftBounds, display, focused)
    private fun right(focused: Boolean = false, display: Int = 0) =
        ObservedWindow(WindowLayer.APPLICATION, TestPackages.RIGHT, rightBounds, display, focused)

    private fun assessment(vararg extra: ObservedWindow) =
        WindowSafetyPolicy.inspect(
            listOf(left(), right()) + extra.toList(),
            "com.hebi.dualtouch", workArea
        )

    @Test fun acceptsExactlyTwoFocusedTestApps() {
        assertTrue(assessment().allowed)
        assertEquals(SafetyIssue.NONE, assessment().issue)
    }

    @Test fun rejectsOtherAppsEvenWhenTwoProbesArePresent() {
        val other = ObservedWindow(
            WindowLayer.APPLICATION, "com.random.app",
            ScreenRect(200, 100, 600, 700), focused = true
        )
        assertEquals(SafetyIssue.OTHER_APPLICATION, assessment(other).issue)
    }

    @Test fun rejectsKeyboardAndOtherOverlays() {
        val keyboard = ObservedWindow(
            WindowLayer.INPUT_METHOD, "com.keyboard",
            ScreenRect(0, 700, 1020, 1120)
        )
        assertEquals(SafetyIssue.KEYBOARD, assessment(keyboard).issue)
        val foreignOverlay = ObservedWindow(
            WindowLayer.ACCESSIBILITY, "com.other.accessibility",
            ScreenRect(0, 500, 100, 600)
        )
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY, assessment(foreignOverlay).issue)
    }

    @Test fun allowsOwnControllerOverlay() {
        val overlay = ObservedWindow(
            WindowLayer.ACCESSIBILITY, "com.hebi.dualtouch",
            ScreenRect(20, 100, 100, 160)
        )
        assertTrue(assessment(overlay).allowed)
    }

    @Test fun blocksWideSystemDialogButNotThinSystemBars() {
        val dialog = ObservedWindow(
            WindowLayer.SYSTEM, "android",
            ScreenRect(60, 200, 900, 850)
        )
        assertEquals(SafetyIssue.COVERED_BY_SYSTEM, assessment(dialog).issue)
        val bar = ObservedWindow(
            WindowLayer.SYSTEM, "android",
            ScreenRect(0, 1050, 1020, 1120)
        )
        assertTrue(assessment(bar).allowed)
    }

    @Test fun bothPoliciesRequireProofOfCoverageForLargeBackgroundSystemWindows() {
        val panes = listOf(left(), right()).mapIndexed { index, app ->
            app.copy(windowId = index + 1, zOrder = 4, touchableRegion = listOf(
                app.bounds.copy(bottom = 600), app.bounds.copy(top = 600)))
        }
        val dialog = ObservedWindow(WindowLayer.SYSTEM, null, workArea.usable, windowId = 10,
            zOrder = 2, touchableRegion = listOf(workArea.usable))
        fun checkBoth(windows: List<ObservedWindow>, expected: SafetyIssue) {
            assertEquals(expected, WindowSafetyPolicy.inspect(windows, "com.hebi.dualtouch", workArea).issue)
            assertEquals(expected, AppPairPolicy.select(windows, "com.hebi.dualtouch", workArea).issue)
        }
        checkBoth(panes + dialog, SafetyIssue.NONE)
        checkBoth(panes + dialog.copy(zOrder = 4), SafetyIssue.COVERED_BY_SYSTEM)
        checkBoth(panes + dialog.copy(focused = true), SafetyIssue.COVERED_BY_SYSTEM)
        checkBoth(panes + dialog.copy(touchableRegion = null), SafetyIssue.COVERED_BY_SYSTEM)
        checkBoth(listOf(panes.first(), panes.last().copy(touchableRegion = null), dialog),
            SafetyIssue.COVERED_BY_SYSTEM)
        val clipped = panes.first().copy(touchableRegion = listOf(
            leftBounds.copy(bottom = 599), leftBounds.copy(top = 600)))
        checkBoth(listOf(clipped, panes.last(), dialog), SafetyIssue.COVERED_BY_SYSTEM)
        val strips = listOf(workArea.usable.copy(bottom = 60), workArea.usable.copy(top = 1100))
        checkBoth(panes + dialog.copy(zOrder = 6, touchableRegion = strips), SafetyIssue.NONE)
    }

    @Test fun rejectsUnfocusedAndDifferentDisplay() {
        val noFocus = WindowSafetyPolicy.inspect(
            listOf(left(false), right(false)), "com.hebi.dualtouch", workArea
        )
        assertEquals(SafetyIssue.NO_FOCUSED_TARGET, noFocus.issue)
        val different = WindowSafetyPolicy.inspect(
            listOf(left(display = 0), right(display = 2)), "com.hebi.dualtouch", workArea
        )
        assertEquals(SafetyIssue.DIFFERENT_DISPLAY, different.issue)
    }

    @Test fun rejectsMissingOrUnknownWindows() {
        assertFalse(
            WindowSafetyPolicy.inspect(
                listOf(left()), "com.hebi.dualtouch", workArea
            ).allowed
        )
        assertEquals(
            SafetyIssue.UNKNOWN_WINDOW,
            assessment(ObservedWindow(
                WindowLayer.OTHER, null, ScreenRect(0, 0, 100, 100)
            )).issue
        )
    }

    @Test fun generationInvalidatesPendingDispatches() {
        val generation = DispatchGeneration()
        val token = generation.current()
        assertTrue(generation.valid(token))
        generation.invalidate()
        assertFalse(generation.valid(token))
        assertTrue(generation.valid(generation.current()))
    }

    @Test fun blocksEvenSmallHigherWindowAtTapCoordinate() {
        val app = left().copy(windowId = 11, zOrder = 2)
        val smallBar = ObservedWindow(
            WindowLayer.SYSTEM, "android", ScreenRect(120, 200, 180, 220), zOrder = 3,
        )
        val window = WindowSnapshot(TestPackages.LEFT, leftBounds, windowId = 11)
        val tap = WindowTap(window, TapPoint(150f, 210f))
        assertTrue(assessment(smallBar).allowed)
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar)))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar.copy(zOrder = 2))))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar.copy(zOrder = 1))))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar.copy(displayId = 2))))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap.copy(point = TapPoint(190f, 210f)),
            listOf(app, smallBar)))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app.copy(windowId = 12))))
    }

    @Test fun canceledWideScanDoesNotRequestAnotherChild() {
        var childrenRead = 0
        val result = inspectInputTree(
            root = 0, isSensitive = { false },
            shouldContinue = { childrenRead < 2000 },
            children = { node ->
                if (node == 0) (1..10_000).asSequence().onEach { childrenRead++ }.iterator()
                else emptyList<Int>().iterator()
            },
        )
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, result)
        assertEquals(2000, childrenRead)
    }

    @Test fun aMissingChildCannotHideASensitiveSibling() {
        assertEquals(InputInspection.UNAVAILABLE,
            inspectInputTree(0, { false }, { true }) { listOf<Int?>(null).iterator() })
        assertEquals(InputInspection.SENSITIVE,
            inspectInputTree(0, { it == 1 }, { true }) { listOf<Int?>(null, 1).iterator() })
    }

    @Test fun deepTreesUseAnIterativeScanAndRejectCyclesWithoutSkippingSharedBranches() {
        var remaining = 40_000
        assertEquals(InputInspection.CLEAR, inspectInputTree(0, { false }, { --remaining > 0 }) { n ->
            if (n == 10_000) emptyList<Int>().iterator() else listOf(n + 1).iterator()
        })
        remaining = 50
        assertEquals(InputInspection.UNAVAILABLE, inspectInputTree(0, { false }, { --remaining > 0 }) { n ->
            listOf(1 - n).iterator()
        })
        var reads = 0
        assertEquals(InputInspection.SENSITIVE, inspectInputTree(0, { it == 1 && ++reads == 2 }, { true }) { n ->
            when (n) {
                0 -> listOf(1, 1)
                1 -> listOf(2)
                else -> emptyList()
            }.iterator()
        })
    }

    @Test fun onlyAppsAndAccessibilityOverlaysRequirePackageIdentity() {
        assertEquals(
            setOf(WindowLayer.APPLICATION, WindowLayer.ACCESSIBILITY),
            WindowLayer.values().filter { it.requiresPackageIdentity() }.toSet()
        )
    }

    @Test fun largeTreesRequireACompleteScanBeforeTheDeadline() {
        fun inspect(lastChild: Int, sensitive: Int? = null, deadlineAt: Int? = null): InputInspection {
            var lastRead = 0
            return inspectInputTree(
                root = 0,
                isSensitive = { it == sensitive },
                shouldContinue = { lastRead != deadlineAt },
            ) { node ->
                if (node == 0) (1..lastChild).asSequence().onEach { lastRead = it }.iterator()
                else emptyList<Int>().iterator()
            }
        }

        assertEquals(InputInspection.CLEAR, inspect(lastChild = 300))
        assertEquals(InputInspection.CLEAR, inspect(lastChild = 512))
        assertEquals(InputInspection.SENSITIVE, inspect(lastChild = 512, sensitive = 512))
        assertEquals(InputInspection.SENSITIVE, inspect(lastChild = 9999, sensitive = 9999))
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspect(lastChild = 640, deadlineAt = 512))
        assertEquals(InputInspection.SENSITIVE, inspect(lastChild = 300, sensitive = 299))
        assertEquals(InputInspection.CLEAR, inspect(lastChild = 10_000))
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspect(lastChild = 10_000, deadlineAt = 9999))
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspect(lastChild = 300, deadlineAt = 275))
    }

    @Test fun absentNonIdentityMetadataNeverRemovesObstructionOrUnknownOverlayProtection() {
        val thinBar = ObservedWindow(WindowLayer.SYSTEM, null, ScreenRect(0, 0, 1000, 24))
        assertEquals(assessment().issue, assessment(thinBar).issue)
        val unknownOverlay = ObservedWindow(
            WindowLayer.ACCESSIBILITY, null, ScreenRect(20, 80, 60, 120)
        )
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY, assessment(unknownOverlay).issue)
        val unknown = ObservedWindow(WindowLayer.OTHER, null, ScreenRect(20, 80, 60, 120))
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, assessment(unknown).issue)
    }

    @Test fun expiredCompleteWindowReadCannotAuthorizeInput() {
        val safe = assessment()
        assertTrue(safe.allowed)
        val late = WindowSafetyPolicy.enforceReadDeadline(safe, true)
        assertFalse(late.allowed)
        assertEquals(null, late.pair)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, late.issue)
    }

    @Test fun readDeadlinePreservesKnownUnsafeOrIncompleteReasons() {
        val blocked = listOf(
            SafetyIssue.SENSITIVE_INPUT,
            SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.ACCESSIBILITY_OVERLAY,
            SafetyIssue.PROTECTED_APP, SafetyIssue.PAIR_CHANGED
        )
        for (issue in blocked) {
            val result = SafetyAssessment(null, issue)
            assertEquals(result, WindowSafetyPolicy.enforceReadDeadline(result, true))
            assertFalse(WindowSafetyPolicy.enforceReadDeadline(result, true).allowed)
        }
    }

    @Test fun timelyReadPreservesExistingPolicyResult() {
        val safe = assessment()
        assertEquals(safe, WindowSafetyPolicy.enforceReadDeadline(safe, false))
        val failure = SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_TIMEOUT)
        assertEquals(failure, WindowSafetyPolicy.enforceReadDeadline(failure, false))
    }
}
