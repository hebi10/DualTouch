package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic app trees and window events, with no Android service or device input. */
class ComplexAppConnectionTest {
    private class Node(val children: List<Node?> = emptyList(), val sensitive: Boolean = false)

    private val controller = "com.hebi.dualtouch"
    private val area = SplitWorkArea(ScreenRect(0, 0, 1020, 1200), ScreenRect(0, 48, 1020, 1152), 24)
    private val reader = ObservedWindow(WindowLayer.APPLICATION, "example.reader",
        ScreenRect(0, 48, 600, 1152), windowId = 17, focused = true, inputInspection = InputInspection.UNAVAILABLE)
    private val player = ObservedWindow(WindowLayer.APPLICATION, "example.player",
        ScreenRect(620, 48, 1020, 1152), windowId = 21, inputInspection = InputInspection.UNAVAILABLE)

    private fun article(vararg controls: Node?): Node {
        val cards = List(40) { Node(listOf(Node(), Node(List(6) { Node() }))) }
        return Node(listOf(Node(cards), Node(controls.toList())))
    }

    private fun ObservedWindow.inspected(root: Node?, deadlineAt: Node? = null): ObservedWindow {
        var expired = false
        val input = inspectInputTree(root, isSensitive = { it.sensitive },
            shouldContinue = { !expired }) { node ->
            if (node === deadlineAt) expired = true
            node.children.iterator()
        }
        return copy(inputInspection = input)
    }

    private fun assess(
        stage: ConnectionStage,
        windows: List<ObservedWindow>,
        approval: AppPairApproval? = null,
    ): SafetyAssessment {
        val expired = windows.any { it.inputInspection == InputInspection.TIME_BUDGET_EXCEEDED }
        return assessConnection(stage, windows, controller, area, approval, if (expired) 501L else 32L, expired)
    }

    private fun displayedPair(other: ObservedWindow = player): AppPairApproval {
        val search = assess(ConnectionStage.SEARCH, listOf(other, reader))
        assertTrue(search.allowed)
        return AppPairApproval.fromPair(requireNotNull(search.pair))
    }

    @Test fun nestedArticleAndSingleSurfaceCanConnectAndMapATapAfterFocusChanges() {
        val approval = displayedPair()
        val page = reader.inspected(article(Node()))
        val surface = player.inspected(Node())
        assertTrue(assess(ConnectionStage.APPROVAL, listOf(page, surface), approval).allowed)
        val latest = listOf(surface.copy(focused = true), page.copy(focused = false))
        val pair = requireNotNull(assess(ConnectionStage.START, latest, approval).pair)
        assertTrue(approval.matches(pair))
        val tap = requireNotNull(CoordinateMapper.map(pair.left.bounds, pair.right.bounds, 300f, 600f, 8f))
        assertEquals(TapPoint(820f, 600f), tap)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.right, tap), latest))
    }

    @Test fun aProtectedLowerPaneOrExternalOverlayPreventsStartingAnApprovedVerticalSplit() {
        val upper = reader.copy(bounds = ScreenRect(0, 48, 1020, 480))
        val lower = player.copy(bounds = ScreenRect(0, 500, 1020, 1152))
        val pair = requireNotNull(assess(ConnectionStage.SEARCH, listOf(lower, upper)).pair)
        assertEquals(SplitOrientation.VERTICAL, pair.orientation)
        val approval = AppPairApproval.fromPair(pair)
        val original = listOf(upper.inspected(article()), lower.inspected(Node()))
        assertTrue(assess(ConnectionStage.APPROVAL, original, approval).allowed)
        val overlay = ObservedWindow(WindowLayer.ACCESSIBILITY, "example.overlay",
            ScreenRect(80, 120, 240, 300), windowId = 49)
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY,
            assess(ConnectionStage.START, original + overlay, approval).issue)
        val protected = original.last().copy(packageName = "example.bank", windowId = 51)
        val changed = listOf(original.first(), protected)
        assertEquals(SafetyIssue.PROTECTED_APP, assess(ConnectionStage.START, changed, approval).issue)
        assertFalse(assess(ConnectionStage.REFRESH, changed).allowed)
    }

    @Test fun missingChildNeverHidesALaterSensitiveControl() {
        val approval = displayedPair()
        val surface = player.inspected(Node())
        for ((root, issue) in listOf(
            article(null, Node()) to SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
            article(null, Node(listOf(Node(sensitive = true)))) to SafetyIssue.SENSITIVE_INPUT,
        )) {
            val windows = listOf(reader.inspected(root), surface)
            assertEquals(issue, assess(ConnectionStage.APPROVAL, windows, approval).issue)
            assertEquals(issue, AppPairPolicy.verify(windows, controller, area, approval).issue)
        }
    }

    // Count the root as well as the leaves, like the on-device diagnostic.
    private fun feed(size: Int, last: Node? = Node()) = Node(List(size - 2) { Node() } + last)

    @Test fun densePanesCanBeApprovedStartedAndCheckedAgainInEitherOrder() {
        val approval = displayedPair()
        for (size in listOf(1024, 1025, 1174, 10_000)) {
            val left = reader.inspected(feed(size))
            val right = player.inspected(feed(150))
            for (windows in listOf(listOf(left, right), listOf(right, left))) {
                assertTrue("approval at $size", assess(ConnectionStage.APPROVAL, windows, approval).allowed)
                assertTrue("start at $size", assess(ConnectionStage.START, windows, approval).allowed)
                assertTrue("input at $size", AppPairPolicy.verify(windows, controller, area, approval).allowed)
            }
        }
    }

    @Test fun aNewSensitiveLastItemInEitherLargePaneBlocksStartAndInput() {
        val approval = displayedPair()
        val safe = listOf(reader.inspected(feed(10_000)), player.inspected(feed(10_000)))
        assertTrue(assess(ConnectionStage.APPROVAL, safe, approval).allowed)
        for (index in safe.indices) {
            val current = safe.toMutableList()
            current[index] = current[index].inspected(feed(10_000, Node(sensitive = true)))
            assertEquals(SafetyIssue.SENSITIVE_INPUT, assess(ConnectionStage.START, current, approval).issue)
            assertEquals(SafetyIssue.SENSITIVE_INPUT, AppPairPolicy.verify(current, controller, area, approval).issue)
        }
    }

    @Test fun aMissingLastItemOrExpiredSecondPaneStillPreventsApproval() {
        val approval = displayedPair()
        val first = reader.inspected(feed(10_000))
        val missing = player.inspected(feed(10_000, null))
        val last = Node()
        val late = player.inspected(feed(10_000, last), deadlineAt = last)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
            assess(ConnectionStage.APPROVAL, listOf(first, missing), approval).issue)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT,
            assess(ConnectionStage.APPROVAL, listOf(first, late), approval).issue)
    }

    @Test fun anExpiredReadDuringNestedTraversalDoesNotReuseTheApprovedTree() {
        val approval = displayedPair()
        val widget = Node(listOf(Node()))
        val root = article(widget)
        val surface = player.inspected(Node())
        assertTrue(assess(ConnectionStage.APPROVAL, listOf(reader.inspected(root), surface), approval).allowed)
        val latest = listOf(reader.inspected(root, deadlineAt = widget), surface)
        val start = assess(ConnectionStage.START, latest, approval)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, start.issue)
        assertTrue(requireNotNull(start.diagnostics).timedOut)
        assertFalse(start.allowed)
    }

    @Test fun aKeyboardEventAndReplacementOfOneSamePackageWindowInvalidateQueuedInput() {
        val other = player.copy(packageName = reader.packageName)
        val approval = displayedPair(other)
        val original = listOf(reader.inspected(article()), other.inspected(article()))
        assertTrue(assess(ConnectionStage.APPROVAL, original, approval).allowed)
        val pair = requireNotNull(assess(ConnectionStage.START, original, approval).pair)
        val replica = WindowTap(pair.right, TapPoint(820f, 600f))
        val generation = DispatchGeneration()
        val queued = generation.snapshot(deadline = 1000L)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(replica, original))
        generation.windowsChanged(now = 750L)
        assertFalse(generation.valid(queued, now = 751L))
        val keyboard = ObservedWindow(WindowLayer.INPUT_METHOD, null, ScreenRect(0, 680, 1020, 1200))
        assertEquals(SafetyIssue.KEYBOARD,
            AppPairPolicy.verify(original + keyboard, controller, area, approval).issue)
        val replacement = listOf(original.first(), original.last().copy(windowId = 32))
        assertEquals(SafetyIssue.PAIR_CHANGED,
            AppPairPolicy.verify(replacement + keyboard, controller, area, approval).issue)
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(replica, replacement))
        assertEquals(SafetyIssue.PAIR_CHANGED, assess(ConnectionStage.START, replacement, approval).issue)
    }
}
