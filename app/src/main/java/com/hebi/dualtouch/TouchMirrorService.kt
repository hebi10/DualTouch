package com.hebi.dualtouch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import com.hebi.dualtouch.core.AppPairApproval
import com.hebi.dualtouch.core.AppPairPolicy
import com.hebi.dualtouch.core.CalibrationOffset
import com.hebi.dualtouch.core.AttachedOverlay
import com.hebi.dualtouch.core.ConnectionStage
import com.hebi.dualtouch.core.InspectionBreakdown
import com.hebi.dualtouch.core.isOwnOverlay
import com.hebi.dualtouch.core.planWindowInspection
import com.hebi.dualtouch.core.MENU_SETTLE_MS
import com.hebi.dualtouch.core.assessConnection
import com.hebi.dualtouch.core.failedConnectionRead
import com.hebi.dualtouch.core.ApprovalRead
import com.hebi.dualtouch.core.advancePendingStart
import com.hebi.dualtouch.core.gesturePixel
import com.hebi.dualtouch.core.CaptureTarget
import com.hebi.dualtouch.core.captureTarget
import com.hebi.dualtouch.core.mayAwaitMenuRemoval
import com.hebi.dualtouch.core.withDiagnostics
import com.hebi.dualtouch.core.InputInspection
import com.hebi.dualtouch.core.DispatchGeneration
import com.hebi.dualtouch.core.DispatchBudget
import com.hebi.dualtouch.core.ReplicaHandoff
import com.hebi.dualtouch.core.ReplicaResult
import com.hebi.dualtouch.core.RunSession
import com.hebi.dualtouch.core.ReplayPlan
import com.hebi.dualtouch.core.focusFirst
import com.hebi.dualtouch.core.tapDuration
import com.hebi.dualtouch.core.PostPairRefresh
import com.hebi.dualtouch.core.canRecheckCapture
import com.hebi.dualtouch.core.canRefreshIdlePair
import com.hebi.dualtouch.core.canRecheckFocusGap
import com.hebi.dualtouch.core.afterFocusGap
import com.hebi.dualtouch.core.canSkipBlockedContact
import com.hebi.dualtouch.core.checkContactStart
import com.hebi.dualtouch.core.ContactStart
import com.hebi.dualtouch.core.ReplicaStep
import com.hebi.dualtouch.core.DispatchPermission
import com.hebi.dualtouch.core.DispatchSnapshot
import com.hebi.dualtouch.core.GestureFlight
import com.hebi.dualtouch.core.NextTap
import com.hebi.dualtouch.core.TapStart
import com.hebi.dualtouch.core.Contact
import com.hebi.dualtouch.core.ContactBoundary
import com.hebi.dualtouch.core.checkedShortTap
import com.hebi.dualtouch.core.contactBoundary
import com.hebi.dualtouch.core.shortTapBoundary
import com.hebi.dualtouch.core.TapBlock
import com.hebi.dualtouch.core.firstBlockedBy
import com.hebi.dualtouch.core.inside
import com.hebi.dualtouch.core.includingExclusions
import com.hebi.dualtouch.core.GestureTracker
import com.hebi.dualtouch.core.onExcludedEdge
import com.hebi.dualtouch.core.clearSegments
import com.hebi.dualtouch.core.mappedPath
import com.hebi.dualtouch.core.TapProgress
import com.hebi.dualtouch.core.CaptureWindow
import com.hebi.dualtouch.core.TapCapture
import com.hebi.dualtouch.core.quickTapWait
import com.hebi.dualtouch.core.ThumbStatus
import com.hebi.dualtouch.core.ThumbUiState
import com.hebi.dualtouch.core.PairCalibration
import com.hebi.dualtouch.core.ObservedWindow
import com.hebi.dualtouch.core.WindowLayer
import com.hebi.dualtouch.core.WindowSafetyPolicy
import com.hebi.dualtouch.core.SafetyAssessment
import com.hebi.dualtouch.core.SafetyIssue
import com.hebi.dualtouch.core.CoordinateMapper
import com.hebi.dualtouch.core.ScreenRect
import com.hebi.dualtouch.core.SplitOrientation
import com.hebi.dualtouch.core.TapPoint
import com.hebi.dualtouch.core.TestPackages
import com.hebi.dualtouch.core.TouchSide
import com.hebi.dualtouch.core.source
import com.hebi.dualtouch.core.target
import com.hebi.dualtouch.core.SplitWorkArea
import com.hebi.dualtouch.core.WindowPair
import com.hebi.dualtouch.core.WindowTap
import com.hebi.dualtouch.core.canRetrySamePair
import com.hebi.dualtouch.core.InputFocus
import com.hebi.dualtouch.core.inspectCoordinateInput
import com.hebi.dualtouch.core.inspectInputTree
import com.hebi.dualtouch.core.isInconclusiveInspection
import com.hebi.dualtouch.core.requiresPackageIdentity
import com.hebi.dualtouch.core.SAFE_TAP_INSET_DP

enum class MirrorMode {
    THUMB,
    DUAL_STROKE,
    SEQUENTIAL,
    NODE_CLICK,
}

internal fun isPresentationOnlyContentChange(changeTypes: Int): Boolean {
    val presentationChanges = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or
        AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION or
        AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION
    return changeTypes != 0 && (changeTypes and presentationChanges.inv()) == 0
}

// Fetch the batch in the same request. A subsequent child read can otherwise interrupt it.
// Late siblings would repeatedly fetch the front of a wide list (parent + requested node + siblings).
internal fun childPrefetch(index: Int, count: Int): Int {
    val batch = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID or
        AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE
    return if (index < count - 1 && index < AccessibilityNodeInfo.MAX_NUMBER_OF_PREFETCHED_NODES - 2) {
        batch or AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS
    } else batch
}

internal fun isPaneFocusUpdate(
    pair: WindowPair, kind: Int, changes: Int, windowId: Int, owner: String?, password: Boolean,
): Boolean {
    if (password || windowId < 0 || owner.isNullOrEmpty()) return false
    val focusMask = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
    if (kind != AccessibilityEvent.TYPE_VIEW_FOCUSED &&
        (kind != AccessibilityEvent.TYPE_WINDOWS_CHANGED || changes == 0 || changes and focusMask.inv() != 0)) {
        return false
    }
    return (windowId == pair.left.windowId && owner == pair.left.packageName) ||
        (windowId == pair.right.windowId && owner == pair.right.packageName)
}

/**
 * WindowManager may omit a package on focus / layer changes. Between the completed
 * direct tap and the replica, capture is off and a full pair check is compulsory.
 * Only these notifications for the known pane IDs can share that check. A missing
 * owner here is never proof of identity for authorizing a tap.
 */
internal fun mayAwaitReplicaInspection(
    pair: WindowPair, kind: Int, changes: Int, windowId: Int, owner: String?, password: Boolean,
    progress: TapProgress?,
): Boolean {
    return progress == TapProgress.DIRECT_COMPLETED &&
        knownPaneLayerChange(pair, kind, changes, windowId, owner, password)
}

internal fun mayAwaitFollowingTapInspection(
    queued: Boolean, pair: WindowPair, kind: Int, changes: Int, windowId: Int, owner: String?, password: Boolean,
): Boolean = queued && knownPaneLayerChange(pair, kind, changes, windowId, owner, password)

private fun knownPaneLayerChange(
    pair: WindowPair, kind: Int, changes: Int, windowId: Int, owner: String?, password: Boolean,
): Boolean {
    if (kind != AccessibilityEvent.TYPE_WINDOWS_CHANGED || password || windowId < 0 || changes == 0) return false
    val allowed = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
        AccessibilityEvent.WINDOWS_CHANGE_LAYER
    if (changes and allowed.inv() != 0) return false
    val pane = when (windowId) {
        pair.left.windowId -> pair.left
        pair.right.windowId -> pair.right
        else -> return false
    }
    return owner == null || owner == pane.packageName
}

class TouchMirrorService : AccessibilityService() {
    companion object {
        var current: TouchMirrorService? = null
            private set

        private const val EXPERIMENT_SECONDS = 20
        private const val READY_WAIT_MS = 60_000L
        private const val TAP_MAX_MS = 500L
        private const val INSPECTION_BUDGET_MS = 500L
        private const val BLOCKER_OWNER_READ_BUDGET_MS = 100L
        private const val MAX_BLOCKER_OWNER_READS = 3
        private const val MAX_REGION_RECTS = 64
        private const val CONTENT_REFRESH_MS = 32L
        private const val IDLE_IDENTITY_RECHECK_MS = 160L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 2_000L
        // Android updates the input filter asynchronously and can discard its old injector.
        // Yield once after disabling capture, within the original authorization deadline.
        private const val INPUT_FILTER_SETTLE_MS = 12L
    }

    private val handler = Handler(Looper.getMainLooper())
    // Only read the pair on this worker. The service thread owns authorization and input.
    private var searchWorker: Handler? = null
    private var pendingApproval: ApprovalRead? = null
    private val postPairRefresh = PostPairRefresh()
    private var postTapRefreshAt: Long? = null
    private val listeningAfterTap get() = postTapRefreshAt != null
    private val contentRefresh = Runnable { checkActiveWindows() }
    private val readyTimeout = Runnable { stop("테스트 창 준비 시간이 초과되었습니다.") }
    private val activeTimeout = Runnable {
        if (session !== RunSession.Off && !session.active(SystemClock.uptimeMillis())) expireInputSession()
    }

    private var armed = false
    private var capturing = false
    private var captureEdges: List<ScreenRect> = emptyList()
    private var dispatching = false
    private val gestureFlight = GestureFlight()
    private val replicaHandoff = ReplicaHandoff()
    private var gestureWatchdog: Runnable? = null
    private var captureFaulted = false
    private var captureStartedAt = 0L
    private var lastThumbIssue: SafetyIssue? = null
    private var lastFailedRequest: SafetyAssessment? = null
    private var stopNotice: TextView? = null
    private val dismissStopNotice = Runnable { clearStopNotice() }
    private var tapProgress: TapProgress? = null
    internal var interruptedTapNotice: String? = null
        private set
    private var session: RunSession = RunSession.Off
    private var selectedSeconds = 0
    private val preferences by lazy { AppearanceSettings(this) }
    private var interceptedVolumeDown: Long? = null
    private var activeStarted = false
    private var mode = MirrorMode.DUAL_STROKE
    private var tapStart: TapStart? = null
    private val indicator by lazy { TouchIndicatorOverlay(this, handler) }
    private var contact: ThumbContact? = null
    private var pendingDrag: ReplayPlan? = null
    private val nextTap = NextTap()
    private var checkingSourceTap = false
    private var pendingEdges = emptyList<ScreenRect>()
    private var pendingFirstRead: Runnable? = null
    private var pendingFollowRead: Runnable? = null
    private var pendingIdlePairRead: Runnable? = null
    private var pendingFocusRead: Runnable? = null
    private var sourceReleasedAt = -1L
    private var sourceSubmittedAt = -1L
    private var afterRelease: (() -> Unit)? = null
    private val releaseTimeout = Runnable {
        if (afterRelease != null) stopForInspection(SafetyIssue.TAP_DELIVERY_TIMEOUT)
    }

    private fun pinEdges(edges: List<ScreenRect>): Boolean {
        val joined = pendingEdges.includingExclusions(edges)
        if (joined == null) {
            stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
            return false
        }
        pendingEdges = joined
        return true
    }

    private fun clearNextTap() {
        pendingFirstRead?.let(handler::removeCallbacks)
        pendingFirstRead = null
        pendingFollowRead?.let(handler::removeCallbacks)
        pendingFollowRead = null
        sourceReleasedAt = -1L
        sourceSubmittedAt = -1L
        checkingSourceTap = false
        nextTap.clear()
        pendingEdges = emptyList()
        afterRelease = null
        handler.removeCallbacks(releaseTimeout)
    }

    private var abortContinuation: (() -> Unit)? = null
    private var activeWindowPair: WindowPair? = null
    private var overlay: ThumbOverlayController? = null
    private var sourceSide = TouchSide.LEFT
    private var approvedAppPair: AppPairApproval? = null
    private var thumbRunning = false
    private var thumbRunExpired = false
    private var menuPaused = false
    private var menuSettleUntil = 0L
    private val menuLayoutCheck = Runnable {
        menuSettleUntil = 0L
        if (armed && !thumbRunning && !capturing && !dispatching && approvedAppPair != null &&
            overlay?.isStartPending != true) {
            refreshCapture(refreshLayout = true)
        }
    }
    private val dispatchGeneration = DispatchGeneration()
    private var receiverRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                clearStopNotice()
                if (armed) stop("화면이 꺼져 터치 입력을 중단했습니다.", notifyUser = false)
            }
        }
    }
    private val calibrationPrefs by lazy { getSharedPreferences("thumb_zero_v1", MODE_PRIVATE) }

    private val calibration = PairCalibration()
    private val safeTapInset: Float get() = SAFE_TAP_INSET_DP * resources.displayMetrics.density
    private val touchSlop: Int get() = ViewConfiguration.get(this).scaledTouchSlop

    private fun saveCalibration(pair: WindowPair, side: TouchSide, offset: CalibrationOffset): Boolean {
        if (side != sourceSide || pair != inspectApprovedLayout().pair) return false
        return calibration.save(pair, side, offset)
    }

    private fun resetCalibration(pair: WindowPair, side: TouchSide): Boolean {
        if (side != sourceSide || pair != inspectApprovedLayout().pair) return false
        return calibration.reset(pair, side)
    }

    private fun invalidateDispatch(keepIndicator: Boolean = false) {
        pendingFocusRead?.let(handler::removeCallbacks)
        pendingFocusRead = null
        pendingIdlePairRead?.let(handler::removeCallbacks)
        pendingIdlePairRead = null
        clearNextTap()
        contact = null
        pendingDrag = null
        if (keepIndicator) indicator.clear() else indicator.release()
        dispatchGeneration.invalidate()
        abortContinuation?.invoke()
        replicaHandoff.cancel()
    }

    private fun startInputTimeout() {
        selectedSeconds = if (mode == MirrorMode.THUMB) preferences.runDurationSeconds else EXPERIMENT_SECONDS
        session = RunSession.start(SystemClock.uptimeMillis(), selectedSeconds)
        session.endsAt?.let { handler.postAtTime(activeTimeout, it) }
    }

    private fun expireInputSession() {
        if (pendingFocusRead != null) return holdThumbInput(SafetyIssue.NO_FOCUSED_TARGET)
        if (mode != MirrorMode.THUMB) {
            stop("20초 실험 시간이 끝났습니다.")
            return
        }
        handler.removeCallbacks(activeTimeout)
        recordInterruptedTap()
        invalidateDispatch()
        thumbRunning = false
        thumbRunExpired = true
        dispatching = false
        session = RunSession.Off
        tapStart = null
        if (!setCapture(false)) return
        if (!environmentAllowsInput()) {
            recordEnvironmentStop()
            return
        }
        // Keep only the previous approval. A manual start still checks the current windows.
        val duration = if (selectedSeconds < 60) "${selectedSeconds}초가" else "${selectedSeconds / 60}분이"
        statusText = "$duration 끝나 입력을 중지했습니다."
        showStopNotice("$duration 끝났습니다. 계속하려면 플로팅 버튼에서 연결 후 실행을 누르세요.")
    }

    private fun setThumbRunning(enabled: Boolean): SafetyIssue {
        if (mode != MirrorMode.THUMB || !armed) return SafetyIssue.UNAPPROVED_PAIR
        if (captureFaulted) return SafetyIssue.CAPTURE_UNAVAILABLE
        val startEdges = if (enabled) {
            clearStopNotice()
            resetMenuSettle()
            gestureFlight.blockingIssue?.let { return it }
            val token = dispatchGeneration.current()
            if (!checkCaptureConditions(token)) return SafetyIssue.CAPTURE_UNAVAILABLE
            val assessment = readConnection(ConnectionStage.START, approvedAppPair)
            if (!checkCaptureConditions(token)) return SafetyIssue.CAPTURE_UNAVAILABLE
            val issue = activePairIssue(assessment)
            if (issue != null) {
                lastFailedRequest = assessment.takeIf { it.issue == issue }
                holdThumbInput(issue)
                return issue
            }
            assessment.excludedEdges
        } else emptyList()
        invalidateDispatch()
        dispatching = false
        thumbRunning = enabled
        thumbRunExpired = false
        handler.removeCallbacks(activeTimeout)
        if (enabled) {
            // The start request runs after the menu has been removed. The
            // fresh inspection above authorizes this transition on this thread.
            menuPaused = false
            startInputTimeout()
            if (!setCapture(true, startEdges)) {
                if (armed) stop("접근성 입력을 준비할 수 없어 중지했습니다.")
                return SafetyIssue.CAPTURE_UNAVAILABLE
            }
            interruptedTapNotice = null
            statusText = "실행 중 · ${RunDurations.menuLabel(selectedSeconds)} · 긴급 중지는 볼륨 아래"
        } else {
            recordInterruptedTap()
            session = RunSession.Off
            if (!setCapture(false)) return SafetyIssue.CAPTURE_UNAVAILABLE
            tapStart = null
            statusText = "입력 중지 · 플로팅 버튼은 계속 표시"
        }
        return SafetyIssue.NONE
    }

    private fun requestThumbRunning(enabled: Boolean): SafetyIssue {
        lastFailedRequest = null
        // A stale menu action must never toggle or extend a running session.
        if (enabled == thumbRunning) return SafetyIssue.NONE
        val issue = setThumbRunning(enabled)
        if (gestureFlight.blockingIssue != issue && issue != SafetyIssue.CAPTURE_UNAVAILABLE) {
            lastThumbIssue = issue.takeUnless { it == SafetyIssue.NONE }
        }
        return issue
    }

    private fun attachedOverlays(): List<AttachedOverlay> =
        overlay?.attachedWindows().orEmpty() + listOfNotNull(stopNotice?.attachedOverlay(packageName))

    private fun candidateAppPair(
        refreshWindows: Boolean, active: () -> Boolean, done: (SafetyAssessment) -> Unit,
    ) = readPairAsync(if (refreshWindows) ConnectionStage.REFRESH else ConnectionStage.SEARCH, null, active, done)

    private fun inspectionWorker(): Handler = searchWorker
        ?: Handler(HandlerThread("DualTouch-Search").apply { start() }.looper).also { searchWorker = it }

    private fun readPairAsync(
        stage: ConnectionStage, selection: AppPairApproval?,
        active: () -> Boolean, done: (SafetyAssessment) -> Unit,
    ) {
        fun blocker(): SafetyIssue? = gestureFlight.blockingIssue ?: if (
            !armed || mode != MirrorMode.THUMB || !menuPaused || capturing || captureFaulted || !environmentAllowsInput()
        ) SafetyIssue.CAPTURE_UNAVAILABLE else null
        blocker()?.let { done(SafetyAssessment(null, it)); return }
        val requested = SystemClock.uptimeMillis()
        val approval = selection?.let {
            ApprovalRead(it, dispatchGeneration, requested, requested + INSPECTION_BUDGET_MS)
        }
        pendingApproval = approval
        val worker = inspectionWorker()
        // An in-flight framework call cannot be canceled. Only the latest picker
        // ticket can consume a result or request another inspection.
        worker.removeCallbacksAndMessages(null)
        // A framework call can outlive its budget. Do not keep the UI waiting for
        // it or let its eventual answer revive the already consumed picker ticket.
        val timeout = approval?.let { attempt ->
            Runnable {
                if (pendingApproval === attempt && active()) {
                    pendingApproval = null
                    val now = SystemClock.uptimeMillis()
                    val failure = failedConnectionRead(stage, now - requested, expired = true)
                    done(requireNotNull(attempt.finish(failure, now)))
                }
            }.also { handler.postAtTime(it, attempt.deadline) }
        }
        fun complete(result: SafetyAssessment) {
            timeout?.let { handler.removeCallbacks(it) }
            pendingApproval = null
            done(result)
        }
        fun inspect() {
            val attached = attachedOverlays()
            val deadline = approval?.deadline ?: Long.MAX_VALUE
            val queued = worker.post read@{
                if (!active()) return@read
                val started = SystemClock.uptimeMillis()
                approval?.readStarted(started)
                val result = try {
                    if (started >= deadline) {
                        failedConnectionRead(stage, started - requested, expired = true)
                    } else {
                        readConnection(stage, selection, attached, active, validUntil = deadline)
                    }
                } catch (_: RuntimeException) {
                    val now = SystemClock.uptimeMillis()
                    failedConnectionRead(stage, now - started, now >= deadline || now - started >= INSPECTION_BUDGET_MS)
                }
                approval?.readFinished(SystemClock.uptimeMillis())
                if (!active()) return@read
                handler.post deliver@{
                    if (searchWorker !== worker || !active() || pendingApproval !== approval) return@deliver
                    val blocked = blocker()
                    if (blocked != null) complete(SafetyAssessment(null, blocked))
                    else if (approval == null) complete(result)
                    else {
                        val checked = approval.finish(result, SystemClock.uptimeMillis())
                        if (checked == null) inspect() else complete(checked)
                    }
                }
            }
            if (!queued && active()) complete(SafetyAssessment(null, SafetyIssue.CAPTURE_UNAVAILABLE))
        }
        inspect()
    }

    private fun readConnection(
        stage: ConnectionStage,
        approval: AppPairApproval?,
        attached: List<AttachedOverlay> = attachedOverlays(),
        active: () -> Boolean = { true },
        validUntil: Long = Long.MAX_VALUE,
    ): SafetyAssessment {
        val started = SystemClock.uptimeMillis()
        val timing = InspectionTiming()
        val environment = readWindowEnvironment(
            checkInputs = stage.requiresInputCheck,
            describeBlockers = true,
            refreshWindows = stage != ConnectionStage.SEARCH,
            use = when (stage) {
                ConnectionStage.SEARCH -> InspectionUse.SEARCH
                ConnectionStage.REFRESH -> InspectionUse.REFRESH
                ConnectionStage.APPROVAL -> InspectionUse.APPROVAL
                ConnectionStage.START -> InspectionUse.START
            },
            approval = approval, thumbMode = true, attached = attached, timing = timing, active = active,
            validUntil = validUntil,
        )
        val elapsed = SystemClock.uptimeMillis() - started
        val breakdown = timing.breakdown()
        if (environment == null) return failedConnectionRead(stage, elapsed, elapsed >= INSPECTION_BUDGET_MS, breakdown)
        val visible = environment.windows.map { it.metadata }
        val expired = environment.expired || elapsed >= INSPECTION_BUDGET_MS
        val assessment = environment.deniedLayout?.withDiagnostics(
            stage, visible, packageName, elapsed, expired, breakdown,
        ) ?: assessConnection(stage, visible, packageName, environment.workArea, approval, elapsed, expired, breakdown)
        val outsideFocus = assessment.issue == SafetyIssue.NO_FOCUSED_TARGET
        if (!stage.requiresInputCheck && !expired && (assessment.issue == SafetyIssue.UNKNOWN_WINDOW || outsideFocus)) {
            // Candidate discovery already denied connection. These optional reads
            // only enrich the diagnostics shown on request.
            val deadline = SystemClock.uptimeMillis() + BLOCKER_OWNER_READ_BUDGET_MS
            val owners = environment.windows.asSequence()
                .filter { read ->
                    val window = read.metadata
                    window.layer == WindowLayer.OTHER && window.windowId >= 0 && window.packageName == null &&
                        (!outsideFocus || (window.focused && window.displayId == 0 && window.platformType == -1)) &&
                        visible.count { it.windowId == window.windowId } == 1
                }
                .sortedByDescending { it.metadata.zOrder }
                .take(MAX_BLOCKER_OWNER_READS)
                .takeWhile { active() && SystemClock.uptimeMillis() < deadline }
                .mapNotNull { observed ->
                    val root = runCatching { observed.native.getRoot(0) }.getOrNull()
                    val owner = root?.takeIf { it.windowId == observed.metadata.windowId }
                        ?.packageName?.toString()?.takeIf(String::isNotBlank)
                    owner?.let { observed.metadata.windowId to it }
                }.toMap()
            if (owners.isNotEmpty()) {
                val forDisplay = environment.windows.map { observed ->
                    val window = observed.metadata
                    val owner = owners[window.windowId]
                    if (owner != null && window.layer == WindowLayer.OTHER) window.copy(packageName = owner)
                    else window
                }
                val details = AppPairPolicy.discover(forDisplay, packageName, environment.workArea).blockedWindows
                return assessment.copy(blockedWindows = details)
            }
        }
        return assessment
    }

    private fun beginDirectionSelection(): SafetyIssue {
        // Revoke before the menu disappears, including if the user cancels during settling.
        val stopped = requestThumbRunning(false)
        handler.removeCallbacks(contentRefresh)
        resetMenuSettle()
        invalidateDispatch()
        activeStarted = false
        activeWindowPair = null
        approvedAppPair = null
        lastFailedRequest = null
        if (stopped == SafetyIssue.NONE) {
            lastThumbIssue = null
            statusText = "두 앱을 확인하는 중입니다."
        }
        return stopped
    }

    private fun connectVisibleApps(
        side: TouchSide, displayedPair: AppPairApproval, active: () -> Boolean, done: (SafetyIssue) -> Unit,
    ) {
        if (!active()) return
        if (!armed || mode != MirrorMode.THUMB || !menuPaused || thumbRunning || capturing ||
            dispatching || captureFaulted || approvedAppPair != null) return done(SafetyIssue.CAPTURE_UNAVAILABLE)
        readPairAsync(ConnectionStage.APPROVAL, displayedPair, active) { assessment ->
            if (active()) done(applyApproval(side, displayedPair, assessment))
        }
    }

    private fun applyApproval(
        side: TouchSide, displayedPair: AppPairApproval, assessment: SafetyAssessment,
    ): SafetyIssue {
        if (inspectionDiagnosticsEnabled) {
            val info = assessment.diagnostics
            info?.approvalTiming?.let { times ->
                android.util.Log.i("DualTouchApproval", "total_ms=${info.elapsedMs} queue_ms=${times.queueMs} " +
                    "inspection_ms=${times.inspectionMs} delivery_ms=${times.deliveryMs} " +
                    "fresh_reads=${info.freshReads} outcome=${assessment.issue.name}")
            }
        }
        val pair = assessment.pair
        if (!assessment.allowed || pair == null) {
            lastFailedRequest = assessment
            lastThumbIssue = assessment.issue
            statusText = "연결 불가: " + WindowSafetyPolicy.message(assessment.issue)
            return assessment.issue
        }
        if (!armed || mode != MirrorMode.THUMB || !menuPaused || thumbRunning || capturing ||
            dispatching || captureFaulted || !environmentAllowsInput()) return SafetyIssue.CAPTURE_UNAVAILABLE
        invalidateDispatch()
        dispatching = false
        thumbRunning = false
        thumbRunExpired = false
        tapStart = null
        if (!setCapture(false)) return SafetyIssue.CAPTURE_UNAVAILABLE
        session = RunSession.Off
        handler.removeCallbacks(activeTimeout)
        approvedAppPair = displayedPair
        lastThumbIssue = null
        interruptedTapNotice = null
        activeWindowPair = pair
        calibration.setPair(pair)
        activeStarted = true
        sourceSide = side
        calibrationPrefs.edit().putString("source_side", side.name).apply()
        val arrangement = if (pair.orientation == SplitOrientation.HORIZONTAL) "좌·우" else "상·하"
        statusText = "$arrangement 연결 완료: ${pair.left.packageName} / ${pair.right.packageName}. 플로팅 버튼에서 실행하세요."
        return SafetyIssue.NONE
    }

    private fun prepareCalibration(): SafetyIssue {
        if (!armed || mode != MirrorMode.THUMB) return SafetyIssue.UNAPPROVED_PAIR
        if (captureFaulted || !environmentAllowsInput()) return SafetyIssue.CAPTURE_UNAVAILABLE
        gestureFlight.blockingIssue?.let { return it }
        return setThumbRunning(false)
    }

    private fun finishCalibrationDismissal(allowRetry: Boolean): Boolean {
        if (!armed || !menuPaused || thumbRunning) return false
        val token = dispatchGeneration.current()
        if (!checkCaptureConditions(token)) return false
        val layout = inspectApprovedLayout()
        if (!checkCaptureConditions(token)) return false
        // Android may briefly omit a window while our panel is being removed.
        // Keep capture off and accept only a fresh match of the existing approval.
        if (allowRetry && layout.issue == SafetyIssue.MISSING_PAIR) return true
        menuPaused = false
        refreshCapture(layout)
        return false
    }

    private fun resetMenuSettle() {
        handler.removeCallbacks(menuLayoutCheck)
        menuSettleUntil = 0L
    }

    private fun setMenuVisible(visible: Boolean) {
        pendingApproval = null
        if (visible && pendingFocusRead != null) holdThumbInput(SafetyIssue.NO_FOCUSED_TARGET)
        if (!visible && !menuPaused) return
        resetMenuSettle()
        if (armed && !thumbRunning && approvedAppPair != null) {
            menuSettleUntil = SystemClock.uptimeMillis() + MENU_SETTLE_MS
        }
        menuPaused = visible
        if (visible) {
            val interrupted = thumbRunning && (dispatching || gestureFlight.pending)
            if (dispatching || gestureFlight.pending) {
                recordInterruptedTap()
                thumbRunning = false
                session = RunSession.Off
                handler.removeCallbacks(activeTimeout)
                statusText = "터치 처리 중 메뉴를 열어 실행을 중지했습니다. 다시 실행해 주세요."
            }
            invalidateDispatch()
            dispatching = false
            tapStart = null
            if (setCapture(false) && interrupted) showStopNotice(statusText)
        } else if (armed) {
            refreshCapture()
        }
    }

    var statusText: String = "서비스 대기"
        private set

    val phase: com.hebi.dualtouch.core.InteractionPhase
        get() = com.hebi.dualtouch.core.InteractionPhaseResolver.resolve(
            armed = armed,
            pairAvailable = activeStarted && activeWindowPair != null,
            running = if (mode == MirrorMode.THUMB) thumbRunning else activeStarted,
            captureEnabled = capturing,
            modalOpen = menuPaused || overlay?.isCalibrating == true,
        )

    internal val connectedPair: WindowPair?
        get() = activeWindowPair?.takeIf { isFloatingVisible && approvedAppPair?.matches(it) == true }

    internal val connectedSourceSide: TouchSide get() = sourceSide
    internal val displayedThumbState: ThumbUiState get() = thumbUiState()

    private fun thumbUiState(): ThumbUiState = ThumbUiState.resolve(
        connected = connectedPair != null,
        running = thumbRunning,
        processing = dispatching || gestureFlight.pending,
        paused = menuPaused || !capturing,
        calibrating = overlay?.let { it.isCalibrating || it.isClosingCalibration } == true,
        issue = when {
            captureFaulted -> SafetyIssue.CAPTURE_UNAVAILABLE
            gestureFlight.expired -> SafetyIssue.INPUT_RECOVERY_REQUIRED
            lastThumbIssue == SafetyIssue.TOUCH_EXPLORATION_ENABLED && touchExplorationEnabled() == false -> null
            else -> lastThumbIssue
        },
        deadline = session.displayDeadline,
        now = SystemClock.uptimeMillis(),
        runExpired = thumbRunExpired,
        durationSeconds = selectedSeconds,
    ).let { state ->
        val notice = interruptedTapNotice
        if (notice == null) state else state.copy(description = state.description + "\n" + notice)
    }

    val isArmed: Boolean get() = armed
    val isFloatingVisible: Boolean get() =
        armed && mode == MirrorMode.THUMB && overlay != null

    fun refreshFloatingAppearance() {
        if (thumbRunning && !menuPaused) indicator.start(preferences.showTouchIndicator)
        overlay?.updateAppearance()
    }

    fun hideFloatingControl() {
        stop("사용자가 플로팅 숨김", notifyUser = false)
    }

    fun showFloatingControl(): Boolean {
        clearStopNotice()
        if (captureFaulted) return false
        if (!AppearanceSettings(this).accessibilityDisclosureAccepted) {
            statusText = "접근성 사용 고지 확인과 명시적 동의가 필요합니다."
            return false
        }
        if (isFloatingVisible) return true
        if (gestureFlight.pending) return false
        if (!environmentAllowsInput()) {
            recordEnvironmentStop()
            return false
        }
        if (armed) stop("이전 기술 실험 종료")
        invalidateDispatch()
        mode = MirrorMode.THUMB
        lastThumbIssue = null
        sourceSide = runCatching {
            TouchSide.valueOf(
                calibrationPrefs.getString("source_side", TouchSide.LEFT.name)
                    ?: TouchSide.LEFT.name
            )
        }.getOrDefault(TouchSide.LEFT)
        armed = true
        thumbRunning = false
        menuPaused = false
        dispatching = false
        activeStarted = false
        activeWindowPair = null
        approvedAppPair = null
        tapStart = null
        if (!setCapture(false)) return false
        handler.removeCallbacks(activeTimeout)
        handler.removeCallbacks(readyTimeout)
        val shown = ensureThumbOverlay()
        if (!shown) {
            stop("플로팅 버튼을 열 수 없습니다. 접근성 설정을 확인해 주세요.")
            return false
        }
        statusText = "플로팅 표시됨 · 플로팅 버튼을 눌러 실행·중지 / 좌·우 / 영점 조절"
        refreshCapture()
        return isFloatingVisible
    }

    private fun ensureThumbOverlay(): Boolean {
        if (overlay != null) return true
        overlay = ThumbOverlayController(
            context = this,
            pairProvider = { inspectApprovedLayout() },
            sideProvider = { sourceSide },
            runningProvider = { thumbRunning },
            connectedPairProvider = { connectedPair },
            stateProvider = ::thumbUiState,
            calibrationProvider = calibration::offsetFor,
            calibrationSavedProvider = calibration::hasSaved,
            onRunRequest = ::requestThumbRunning,
            onCheckMenuRemoval = {
                // A settled layout only advances the original request. Starting
                // capture still requires a full fresh read and live permission.
                if (!armed || !menuPaused || thumbRunning || capturing || dispatching || captureFaulted ||
                    gestureFlight.pending || approvedAppPair == null) false
                else readApprovedLayout(InspectionUse.START, passive = true, refreshWindows = true)
                    .advancePendingStart { denied ->
                        holdThumbInput(denied.issue)
                        overlay?.rejectPendingStart(denied)
                    }
            },
            candidateProvider = ::candidateAppPair,
            failureAssessmentProvider = { issue ->
                lastFailedRequest?.takeIf { it.issue == issue } ?: SafetyAssessment(null, issue)
            },
            onDirectionSelected = ::beginDirectionSelection,
            onConnectApps = ::connectVisibleApps,
            onCalibrationStart = ::prepareCalibration,
            onCalibrationSaved = ::saveCalibration,
            onCalibrationReset = ::resetCalibration,
            onMenuVisibilityChanged = ::setMenuVisible,
            onCalibrationDismissed = ::finishCalibrationDismissal,
        )
        if (overlay?.show(activeWindowPair) == true) return true
        overlay?.hide()
        overlay = null
        return false
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        clearGestureWatchdog()
        gestureFlight.reset()
        captureFaulted = false
        current = this
        stop("접근성 서비스 연결됨. 기본 OFF")
        if (!receiverRegistered) {
            registerReceiver(
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                Context.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
        if (captureFaulted) return
        try {
            val info = checkNotNull(serviceInfo)
            info.flags = info.flags or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            info.setMotionEventSources(0)
            serviceInfo = info
            capturing = false
            captureStartedAt = 0L
            statusText = "접근성 서비스 연결됨. 기본 OFF."
        } catch (_: RuntimeException) {
            failCapture()
        }
    }

    fun startExperiment(selectedMode: MirrorMode): Boolean {
        if (!AppearanceSettings(this).accessibilityDisclosureAccepted) {
            statusText = "접근성 사용 고지 확인과 명시적 동의가 필요합니다."
            return false
        }
        if (selectedMode == MirrorMode.THUMB) return showFloatingControl()
        if (!BuildConfig.DEBUG || armed || gestureFlight.pending || captureFaulted) return false
        invalidateDispatch()
        mode = selectedMode
        sourceSide = runCatching {
            TouchSide.valueOf(calibrationPrefs.getString("source_side", TouchSide.LEFT.name) ?: TouchSide.LEFT.name)
        }.getOrDefault(TouchSide.LEFT)
        thumbRunning = false
        menuPaused = false
        armed = true
        dispatching = false
        activeStarted = false
        activeWindowPair = null
        approvedAppPair = null
        overlay?.hide()
        overlay = null
        tapStart = null
        statusText = "왼쪽·오른쪽 테스트 앱 창을 기다리는 중 (60초 제한)"
        handler.removeCallbacks(readyTimeout)
        handler.removeCallbacks(activeTimeout)
        handler.postDelayed(readyTimeout, READY_WAIT_MS)
        refreshCapture()
        return armed
    }

    fun stop(message: String = "사용자 중지", notifyUser: Boolean = true) {
        val notify = notifyUser && isFloatingVisible
        val interruption = tapProgress?.interruptionNotice
        clearStopNotice()
        recordInterruptedTap()
        invalidateDispatch()
        armed = false
        resetMenuSettle()
        activeStarted = false
        activeWindowPair = null
        calibration.setPair(null)
        approvedAppPair = null
        dispatching = false
        thumbRunning = false
        thumbRunExpired = false
        menuPaused = false
        pendingApproval = null
        searchWorker?.removeCallbacksAndMessages(null)
        val previousOverlay = overlay
        overlay = null
        tapStart = null
        handler.removeCallbacks(contentRefresh)
        handler.removeCallbacks(readyTimeout)
        handler.removeCallbacks(activeTimeout)
        session = RunSession.Off
        lastThumbIssue = null
        lastFailedRequest = null
        if (setCapture(false)) statusText = "OFF: $message"
        previousOverlay?.hide()
        if (notify) {
            val reason = if (captureFaulted) WindowSafetyPolicy.message(SafetyIssue.CAPTURE_UNAVAILABLE) else message
            showStopNotice(listOfNotNull(reason, interruption).joinToString("\n"))
        }
    }

    private fun showStopNotice(message: String) {
        if (capturing || captureFaulted || !AppearanceSettings(this).accessibilityDisclosureAccepted ||
            getSystemService(PowerManager::class.java)?.isInteractive != true ||
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return
        clearStopNotice()
        val palette = UiPalette(this)
        val view = UiKit.text(this, palette, message, 15f, bold = true).apply {
            val padding = UiKit.dp(context, 12)
            setPadding(padding, padding, padding, padding)
            maxWidth = UiKit.dp(context, 360)
            gravity = Gravity.CENTER
            background = UiKit.rounded(context, palette.surface, 14, palette.actionLine)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        // A text toast from this background service can be suppressed by Android.
        // This status window has no input surface and is removed before capture resumes.
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = UiKit.dp(this@TouchMirrorService, 40)
        }
        try {
            getSystemService(WindowManager::class.java).addView(view, params)
            stopNotice = view
            handler.postDelayed(dismissStopNotice, 5_000L)
        } catch (_: WindowManager.BadTokenException) {
            // The service may already have lost its overlay token. The home screen retains the reason.
        } catch (_: SecurityException) {
            // Accessibility can be revoked while a stop is in progress.
        }
    }

    private fun clearStopNotice() {
        handler.removeCallbacks(dismissStopNotice)
        val view = stopNotice ?: return
        stopNotice = null
        try {
            getSystemService(WindowManager::class.java).removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // Android already removed the window when the service disconnected.
        }
    }

    private fun expeditePostTapRefresh() {
        val scheduled = postTapRefreshAt ?: return
        val earlier = SystemClock.uptimeMillis() + CONTENT_REFRESH_MS
        // A stream of layout changes must never postpone inspection of the input focus.
        if (earlier >= scheduled) return
        postTapRefreshAt = earlier
        handler.removeCallbacks(contentRefresh)
        handler.postAtTime(contentRefresh, earlier)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!armed) return
        val contentChange = event?.takeIf { it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED }
        if (mode == MirrorMode.THUMB && event?.isPassword == true) {
            val issue = SafetyIssue.SENSITIVE_INPUT
            if (thumbRunning || dispatching) {
                stopForInspection(issue)
                return
            }
            if (approvedAppPair != null) {
                // Revoke without closing a picker the user is already using to
                // reconnect. A later approval still requires a fresh full read.
                holdThumbInput(issue)
                overlay?.rejectPendingStart(SafetyAssessment(null, issue))
                overlay?.updateThumbState()
                return
            }
        }
        if (contentChange?.packageName?.toString() == packageName) return
        if (listeningAfterTap && !dispatching && event != null) {
            val pair = activeWindowPair
            // The idle read is already scheduled. No dispatch can use this shortcut.
            if (pair != null && (isPaneFocusUpdate(pair, event.eventType, event.windowChanges,
                    event.windowId, event.packageName?.toString(), event.isPassword) ||
                knownPaneLayerChange(pair, event.eventType, event.windowChanges, event.windowId,
                    event.packageName?.toString(), event.isPassword))) {
                if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                    event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_LAYER != 0) {
                    expeditePostTapRefresh()
                }
                return
            }
        }
        if (dispatching) {
            // An event can accompany an unreported change to a node's safety properties.
            // Even presentation updates invalidate an inspection already in handoff.
            val extendsReplicaQuiet = contentChange == null || !isApprovedPanePresentationUpdate(contentChange)
            dispatchGeneration.windowsChanged(SystemClock.uptimeMillis(), extendsReplicaQuiet)
            if (BuildConfig.DEBUG) probeEvent(when {
                contentChange != null -> "content"
                event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED -> "view_focus"
                event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                    activeWindowPair?.let { knownPaneLayerChange(it, event.eventType, event.windowChanges,
                        event.windowId, event.packageName?.toString(), event.isPassword) } == true -> "pane_focus_layer"
                else -> "other_window"
            })
            if (contentChange != null && extendsReplicaQuiet && mode == MirrorMode.THUMB &&
                !capturing && tapProgress == TapProgress.DIRECT_COMPLETED && !gestureFlight.pending) {
                // Do not defer a password, subtree or unknown-owner change as a
                // harmless focus burst. Pending submissions still have one recheck.
                queueReplicaRecheck()
                return
            }
            // A focus handoff within the approved pair is checked by the mandatory full
            // replica read or capture restoration. It still invalidates a read already in flight.
            val pair = activeWindowPair
            // After the first UP both panes can report focus changes while drawing.
            // windowsChanged above invalidates even a finished read waiting for submission.
            // Only while the unsent tap still has a mandatory full read available can
            // these pane notifications share it. Structural events are checked below.
            if (pair != null && event != null && mayAwaitFollowingTapInspection(
                    pendingFollowRead != null, pair, event.eventType, event.windowChanges,
                    event.windowId, event.packageName?.toString(), event.isPassword)) return
            if (mode == MirrorMode.THUMB && !capturing && pair != null && event != null &&
                (tapProgress == TapProgress.DIRECT_SUBMITTED || tapProgress == TapProgress.DIRECT_COMPLETED ||
                    tapProgress == TapProgress.PAIRED_SUBMITTED)) {
                val owner = event.packageName?.toString()
                if (isPaneFocusUpdate(pair, event.eventType, event.windowChanges, event.windowId,
                        owner, event.isPassword)) return
                // Only focus/layer changes of these two IDs can wait until the next
                // mandatory path or capture read. Never defer structure or IME changes.
                if (tapProgress == TapProgress.PAIRED_SUBMITTED &&
                    knownPaneLayerChange(pair, event.eventType, event.windowChanges, event.windowId,
                        owner, event.isPassword)) return
                if (mayAwaitReplicaInspection(pair, event.eventType, event.windowChanges, event.windowId,
                        owner, event.isPassword, tapProgress)) {
                    if (inspectionDiagnosticsEnabled) {
                        android.util.Log.i("DualTouchInspection", "layout deferred_to_replica")
                    }
                    return
                }
            }
        } else {
            // A result still on the approval worker must not survive a changed window.
            dispatchGeneration.windowsChanged(SystemClock.uptimeMillis(), extendsReplicaQuiet = false)
            if (contentChange != null && !contentChange.isPassword &&
                isPresentationOnlyContentChange(contentChange.contentChangeTypes)) {
                pendingApproval?.notePresentation(contentChange.windowId, contentChange.packageName?.toString())
            }
            // No input is possible while choosing a new pair. Avoid an idle read racing the worker.
            if (mode == MirrorMode.THUMB && !thumbRunning && menuPaused && !capturing &&
                approvedAppPair == null && overlay?.isReadingPair == true) return
        }
        if (contentChange != null) {
            if (listeningAfterTap && !isApprovedPanePresentationUpdate(contentChange)) {
                expeditePostTapRefresh()
            }
            // No pending tap can be submitted without a fresh pair inspection.
            if (dispatching) return
            if (!handler.hasCallbacks(contentRefresh)) handler.postDelayed(contentRefresh, CONTENT_REFRESH_MS)
        } else {
            handler.removeCallbacks(contentRefresh)
            val windowsChanged = event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            checkActiveWindows(freshWindows = windowsChanged)
        }
    }

    private fun isApprovedPanePresentationUpdate(event: AccessibilityEvent): Boolean {
        val pair = activeWindowPair ?: return false
        if (mode != MirrorMode.THUMB || event.isPassword ||
            !isPresentationOnlyContentChange(event.contentChangeTypes)) return false
        val window = when (event.windowId) {
            pair.left.windowId -> pair.left
            pair.right.windowId -> pair.right
            else -> return false
        }
        return event.packageName?.toString() == window.packageName
    }

    private fun queueReplicaRecheck() =
        replicaHandoff.recheckChanged(dispatchGeneration, SystemClock.uptimeMillis()) { read ->
            handler.post { read() }
        }

    private fun checkActiveWindows(freshWindows: Boolean = false) {
        if (!armed) return
        if (dispatching) {
            val token = dispatchGeneration.current()
            if (!checkCaptureConditions(token)) return
            // Events during the worker read already invalidated its revision.
            // Reject it or request a fresh full inspection on the service thread.
            if (replicaHandoff.reading) return
            if (pendingFocusRead != null) {
                // The timer owns the only recovery attempt. Intervening events can
                // revoke it but cannot restore input or extend the wait.
                val inspection = inspectWindows(InspectionUse.EVENT_INPUT)
                if (!checkCaptureConditions(token)) return
                if (activePairIssue(inspection.assessment) == null) return
                if (!inspection.canWaitForFocus()) {
                    holdThumbInput(inspection.assessment.afterFocusGap(activeWindowPair))
                }
                return
            }
            if (pendingIdlePairRead != null) {
                // Keep checking for a confirmed blocker while capture is disabled.
                // Only the same incomplete split view may wait for the scheduled read.
                val inspection = inspectWindows(InspectionUse.EVENT_INPUT)
                if (!checkCaptureConditions(token)) return
                val assessment = inspection.assessment
                val issue = activePairIssue(assessment) ?: return
                if (issue.canRefreshIdlePair(activeWindowPair, inspection.currentWindows, packageName,
                        assessment.extraAppWindows?.reason)) return
                logDispatchBlock("idle_recheck", issue.name)
                stopForInspection(issue)
                return
            }
            // Invalidate the pending result now and enqueue one complete layout
            // and focus read behind the current burst, with no added timer.
            // Any new change after that read still cancels the queued submission.
            if (mode == MirrorMode.THUMB && !capturing && !gestureFlight.pending &&
                tapProgress == TapProgress.DIRECT_COMPLETED &&
                queueReplicaRecheck()) return
            // Layout-only inspection is permitted only with capture off.
            val layoutOnly = mode == MirrorMode.THUMB && !capturing
            val assessment = if (layoutOnly) inspectApprovedLayout(InspectionUse.EVENT_LAYOUT)
                else inspectWindows(InspectionUse.EVENT_INPUT).assessment
            if (!checkCaptureConditions(token)) return
            val issue = activePairIssue(assessment)
            if (issue == null) {
                if (mode == MirrorMode.THUMB) pinEdges(assessment.excludedEdges)
            } else if (layoutOnly && issue.isInconclusiveInspection()) {
                logDispatchBlock("event", "DEFERRED_" + issue.name)
            } else {
                logDispatchBlock("event", issue.name)
                stopForInspection(issue)
            }
        } else {
            refreshCapture(freshWindows = freshWindows)
        }
    }

    private fun probeIdleWindowRead(windows: List<ObservedWindow>?, idle: Boolean, recheck: Boolean) {
        val pair = activeWindowPair ?: return
        probeEvent(when {
            windows == null -> "idle_read_unavailable"
            recheck -> "idle_read_rechecking"
            idle -> "idle_read_denied"
            else -> "idle_read_ineligible"
        })
        val panes = listOf(pair.left, pair.right)
        windows?.take(12)?.forEach { window ->
            val kind = if (window.layer == WindowLayer.APPLICATION) {
                val expected = panes.firstOrNull {
                    it.windowId == window.windowId && it.displayId == window.displayId
                }
                when {
                    expected == null -> "app_other"
                    expected.bounds != window.bounds -> "app_bounds_changed"
                    window.packageName.isNullOrBlank() -> "app_owner_unavailable"
                    expected.packageName != window.packageName -> "app_owner_changed"
                    else -> "app_approved"
                }
            } else when (window.layer) {
                WindowLayer.ACCESSIBILITY -> if (window.packageName == packageName) "local_overlay" else "other_overlay"
                WindowLayer.SYSTEM -> "system"
                WindowLayer.INPUT_METHOD -> "ime"
                WindowLayer.WINDOW_CONTROL -> "control"
                WindowLayer.SPLIT_DIVIDER -> "divider"
                else -> "unknown"
            }
            val relation = when {
                window.focused -> "focused"
                panes.any { it.bounds.overlaps(window.bounds) } -> "overlap"
                else -> "outside"
            }
            probeEvent("idle_window_" + kind + "_" + relation)
        }
    }

    private fun activePairIssue(assessment: SafetyAssessment): SafetyIssue? = when {
        !assessment.allowed -> assessment.issue
        assessment.pair != activeWindowPair -> SafetyIssue.PAIR_CHANGED
        else -> null
    }

    private fun isProbePair(): Boolean = BuildConfig.DEBUG && activeWindowPair?.let {
        setOf(it.left.packageName, it.right.packageName) == setOf(TestPackages.LEFT, TestPackages.RIGHT)
    } == true

    // Only fixed labels and the same guest clock as capture transitions on synthetic probes.
    private fun probeEvent(kind: String) {
        if (isProbePair()) android.util.Log.i("DualTouchProbeQA",
            "event=$kind uptime_ms=" + SystemClock.uptimeMillis())
    }

    private fun stopForInspection(issue: SafetyIssue) {
        probeEvent("stop_" + issue.name)
        if (mode == MirrorMode.THUMB && approvedAppPair != null && issue.canRetrySamePair()) {
            holdThumbInput(issue)
        } else {
            stop(WindowSafetyPolicy.message(issue))
            if (!captureFaulted && mode == MirrorMode.THUMB) lastThumbIssue = issue
        }
    }

    private fun recordEnvironmentStop() {
        if (touchExplorationEnabled() == true) {
            val issue = SafetyIssue.TOUCH_EXPLORATION_ENABLED
            stop(WindowSafetyPolicy.message(issue))
            if (!captureFaulted) lastThumbIssue = issue
        } else {
            stop("잠금·화면 꺼짐·동의 철회 상태로 입력 중지")
        }
    }

    private fun holdThumbInput(issue: SafetyIssue) {
        // A post-UP refresh can hold the session without passing through stopForInspection.
        // Log the fixed reason on the two debug probes before releasing their pair.
        if (BuildConfig.DEBUG && isProbePair()) {
            probeEvent("hold_" + issue.name)
            probeEvent(when {
                gestureFlight.pending -> "hold_in_flight"
                dispatching -> "hold_pending"
                contact != null -> "hold_contact"
                else -> "hold_idle"
            })
            probeEvent(if (issue.canRetrySamePair() && approvedAppPair != null) "pair_retained" else "pair_revoked")
        }
        resetMenuSettle()
        val notify = thumbRunning || (approvedAppPair != null && lastThumbIssue != issue && !menuPaused)
        val interruption = tapProgress?.interruptionNotice
        recordInterruptedTap()
        thumbRunning = false
        thumbRunExpired = false
        invalidateDispatch()
        dispatching = false
        handler.removeCallbacks(activeTimeout)
        session = RunSession.Off
        tapStart = null
        if (issue != SafetyIssue.UNAPPROVED_PAIR) lastThumbIssue = issue
        if (!issue.canRetrySamePair() || approvedAppPair == null) {
            approvedAppPair = null
            activeWindowPair = null
            activeStarted = false
            calibration.setPair(null)
        }
        if (!setCapture(false)) return
        overlay?.cancelCalibration()
        statusText = "플로팅 버튼 대기: " + WindowSafetyPolicy.message(issue)
        if (notify) showStopNotice(listOfNotNull(WindowSafetyPolicy.message(issue), interruption).joinToString("\n"))
    }

    private fun recordInterruptedTap() {
        val progress = tapProgress ?: return
        interruptedTapNotice = progress.interruptionNotice
        tapProgress = null
    }

    override fun onInterrupt() {
        stop("서비스가 중단되었습니다.")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (armed) stopForInspection(SafetyIssue.PAIR_CHANGED)
    }

    override fun onUnbind(intent: Intent): Boolean {
        stop("접근성 권한 또는 서비스 종료", notifyUser = false)
        clearGestureWatchdog()
        gestureFlight.reset()
        removeScreenOffReceiver()
        current = null
        return super.onUnbind(intent)
    }

    private fun removeScreenOffReceiver() {
        if (receiverRegistered) {
            unregisterReceiver(screenOffReceiver)
            receiverRegistered = false
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!armed && interceptedVolumeDown == null) return false
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (interceptedVolumeDown == event.downTime) {
            if (event.action == KeyEvent.ACTION_UP) interceptedVolumeDown = null
            return true
        }
        if (!armed || event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        interceptedVolumeDown = event.downTime
        // Fixed, fixture-only evidence from the real hardware-key callback.
        if (inspectionDiagnosticsEnabled) android.util.Log.i("DualTouchStopQA", "volume_down_received")
        stop("볼륨 아래 긴급 중지")
        if (inspectionDiagnosticsEnabled) {
            val inputOff = !armed && !capturing && !thumbRunning && overlay == null &&
                !captureFaulted && !gestureFlight.pending &&
                runCatching { serviceInfo?.motionEventSources == 0 }.getOrDefault(false)
            android.util.Log.i("DualTouchStopQA", "volume_down_completed input_off=$inputOff")
        }
        return true
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (!armed || !capturing || gestureFlight.pending || (dispatching && !checkingSourceTap)) return
        if (!session.active(SystemClock.uptimeMillis())) {
            expireInputSession()
            return
        }
        if (event.pointerCount != 1 || !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            stop("단일 손가락 터치만 지원합니다.")
            return
        }
        val point = TapPoint(event.rawX, event.rawY)
        if (!point.x.isFinite() || !point.y.isFinite()) {
            stop("잘못된 터치 좌표로 중단")
            return
        }
        val down = event.actionMasked == MotionEvent.ACTION_DOWN
        if (down) {
            if (BuildConfig.DEBUG) probeEvent("contact_down")
            postPairRefresh.clear()
            val start = checkContactStart(event.downTime, event.eventTime, captureStartedAt,
                overlapping = tapStart != null || contact != null,
                idleThumb = mode == MirrorMode.THUMB && !dispatching)
            when (start) {
                ContactStart.STOP -> return stop("이전 입력과 겹치는 터치로 중지했습니다. 다시 실행해 주세요.")
                ContactStart.SKIP_STALE -> return skipBlockedContact()
                ContactStart.ACCEPT -> Unit
            }
        }
        // Once a contact is rejected, ignore its remaining samples until a new DOWN.
        if (mode == MirrorMode.THUMB && !down && !dispatching && contact == null) return
        val thumbDown = down && mode == MirrorMode.THUMB && overlay?.isControlAt(point.x, point.y) == true
        when (point.captureTarget(captureEdges, thumbDown)) {
            CaptureTarget.THUMB -> {
                if (setCapture(false)) overlay?.openMenuFromCapturedTouch()
                return
            }
            CaptureTarget.OBSTRUCTED -> return skipBlockedContact(TapBlock.DIRECT)
            CaptureTarget.APP -> Unit
        }
        if (mode == MirrorMode.THUMB) {
            if (dispatching) trackNextTap(event, point) else trackThumb(event, point)
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pair = activeWindowPair
                if (pair == null || listOf(pair.left, pair.right).none {
                        it.bounds.contains(point.x, point.y, safeTapInset)
                    }) {
                    stop("분할 앱의 안전 입력 영역 밖에서 터치해 중지했습니다.")
                    return
                }
                tapStart = TapStart(point, event.downTime, event.eventTime)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val start = tapStart
                if (start == null) {
                    stop("터치 시작을 확인할 수 없어 중지했습니다.")
                    return
                }
                val reason = start.rejection(point, event.downTime, event.eventTime, touchSlop, TAP_MAX_MS)
                if (reason != null) {
                    logDispatchBlock("contact", reason.name)
                    stop(reason.notice)
                    return
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    tapStart = null
                    // MotionEvent.eventTime uses the same uptime clock as the handler.
                    handleTap(start.point, point, DispatchBudget(event.eventTime, INSPECTION_BUDGET_MS))
                }
            }
            MotionEvent.ACTION_CANCEL -> stop("원본 터치 취소 감지")
            else -> stop("지원하지 않는 터치 입력으로 중지했습니다.")
        }
    }

    private inner class ThumbContact(val pair: WindowPair, initial: ContactBoundary.Accept, downTime: Long) {
        val start = initial.origin
        private var dragMargin = if (initial.edgeTap) ContactBoundary.Margin(initial.taps) else null
        val token = dispatchGeneration.current()
        val tracker = GestureTracker(start.point, downTime, touchSlop)
        val mirrored = start.window == pair.source(sourceSide)
        val target = pair.target(sourceSide)
        val offset = calibration.offsetFor(pair, sourceSide)
        private var controlBounds = overlay?.controlBounds()

        fun map(p: TapPoint) = if (!mirrored) null else CoordinateMapper.map(
            start.window.bounds, target.bounds, p.x, p.y, safeTapInset, offset,
        )

        fun inside(p: TapPoint, bounds: ScreenRect): Boolean {
            val pixel = p.gesturePixel()
            return bounds.contains(p.x, p.y, safeTapInset) && bounds.contains(pixel.x, pixel.y, safeTapInset) &&
                !p.onExcludedEdge(captureEdges) && controlBounds?.contains(p.x, p.y) != true &&
                controlBounds?.contains(pixel.x, pixel.y) != true
        }

        fun preview(sample: ContactBoundary.Accept) {
            val mapped = sample.taps.getOrNull(1)
            if (mapped != null && !underControl(mapped)) indicator.show(mapped.point)
            else indicator.clear()
        }

        private fun underControl(tap: WindowTap): Boolean {
            val bounds = controlBounds ?: return false
            val pixel = tap.point.gesturePixel()
            return bounds.contains(tap.point.x, tap.point.y) || bounds.contains(pixel.x, pixel.y)
        }

        fun discard() {
            tracker.route.reject()
            indicator.clear()
        }

        fun update(event: MotionEvent, point: TapPoint) {
            val up = event.actionMasked == MotionEvent.ACTION_UP
            if (up) contact = null
            if (tracker.route.rejected) return
            if (event.downTime != tracker.downAt || pair != activeWindowPair || !dispatchGeneration.valid(token)) {
                discard()
                return
            }
            controlBounds = overlay?.controlBounds()
            var kind = Contact.POSSIBLE
            val segment = arrayListOf(tracker.latest)
            for (i in 0..event.historySize) {
                val current = i == event.historySize
                val p = if (current) point else TapPoint(
                    event.getHistoricalX(i) + (event.rawX - event.x),
                    event.getHistoricalY(i) + (event.rawY - event.y),
                )
                val at = if (current) event.eventTime else event.getHistoricalEventTime(i)
                kind = tracker.record(p, at, current && up)
                if (kind == Contact.INVALID) return discard()
                val sample = if (kind == Contact.DRAG) {
                    pair.contactBoundary(p, sourceSide, safeTapInset, offset, captureEdges)
                } else {
                    pair.shortTapBoundary(p, sourceSide, safeTapInset, offset, captureEdges)
                }
                val blocked = when (sample) {
                    is ContactBoundary.Accept -> sample.taps.firstBlockedBy { underControl(it) }
                    is ContactBoundary.Outside -> sample.blocked
                    is ContactBoundary.Margin -> null
                }
                if (sample !is ContactBoundary.Accept || sample.origin.window != start.window || blocked != null) {
                    discard()
                    if (sample is ContactBoundary.Margin && sample.taps.first().window == start.window) {
                        skipMargin(sample)
                    } else skipBlockedContact(blocked)
                    return
                }
                // Remember the whole contact, even if a swipe moves back inwards.
                if (sample.edgeTap && dragMargin == null) dragMargin = ContactBoundary.Margin(sample.taps)
                if (kind == Contact.DRAG) dragMargin?.let {
                    discard()
                    return skipMargin(it)
                }
                if (current && (kind == Contact.TAP || kind == Contact.POSSIBLE)) preview(sample)
                segment.add(p)
            }
            when (kind) {
                Contact.POSSIBLE -> Unit
                Contact.TAP -> {
                    val wait = if (mirrored) quickTapWait(event.downTime, event.eventTime, SystemClock.uptimeMillis(),
                        ViewConfiguration.getTapTimeout(), ViewConfiguration.getDoubleTapTimeout()) else 0L
                    handleTap(start.point, point, DispatchBudget(event.eventTime, INSPECTION_BUDGET_MS),
                        releasedAt = event.eventTime, wait = wait)
                }
                Contact.DRAG -> drag(segment, up)
                Contact.INVALID, Contact.HELD -> discard()
            }
        }

        private fun drag(segment: List<TapPoint>, up: Boolean) {
            val current = tracker.latest
            val mapped = map(current)
            if (!segment.clearSegments(captureEdges) { inside(it, start.window.bounds) } ||
                (mirrored && (mapped == null || !inside(mapped, target.bounds)))) {
                discard()
                val edge = pair.contactBoundary(current, sourceSide, safeTapInset, offset)
                if (edge is ContactBoundary.Margin) skipMargin(edge)
                else skipBlockedContact()
                return
            }
            if (mapped != null) indicator.show(mapped) else indicator.clear()
            if (!up || !tracker.route.beginReplay()) return
            val path = tracker.path()
            val other = if (mirrored) path.mappedPath(
                start.window.bounds, target.bounds, safeTapInset, offset,
            ) ?: return discard() else null
            pendingDrag = tracker.replayPlan(other) ?: run {
                discard()
                overlay?.showInputHint(ThumbStatus.DRAG_FURTHER, "한쪽에서 탭으로 처리될 수 있어 건너뛰었습니다. 조금 더 길게 끌어 주세요.")
                return
            }
            // Verify both paths in one inspection, as for a paired tap.
            handleTap(start.point, start.point, DispatchBudget(SystemClock.uptimeMillis(), INSPECTION_BUDGET_MS))
        }
    }

    private fun trackNextTap(event: MotionEvent, point: TapPoint) {
        val pair = activeWindowPair ?: return stopForInspection(SafetyIssue.PAIR_CHANGED)
        val control = overlay?.controlBounds()
        val offset = calibration.offsetFor(pair, sourceSide)
        val alreadySkipped = nextTap.skippedMargin
        var margin: ContactBoundary.Margin? = null
        var blocked = false
        var blockedSide: TapBlock? = null
        fun clear(p: TapPoint): Boolean {
            // As with a first DOWN, the opposite pane is a single-pane contact.
            // Classify every sample, including the rounded destination pixel.
            val taps = when (val boundary = pair.shortTapBoundary(p, sourceSide, safeTapInset, offset, captureEdges)) {
                is ContactBoundary.Outside -> {
                    blockedSide = boundary.blocked
                    blocked = true
                    return false
                }
                is ContactBoundary.Accept -> {
                    nextTap.noteEdge(boundary)
                    boundary.taps
                }
                is ContactBoundary.Margin -> {
                    if (margin == null) margin = boundary
                    boundary.taps
                }
            }
            blockedSide = taps.firstBlockedBy { (_, pos) ->
                val pixel = pos.gesturePixel()
                control?.contains(pos.x, pos.y) == true || control?.contains(pixel.x, pixel.y) == true
            }
            blocked = blockedSide != null
            return !blocked
        }
        val down = event.downTime
        val up = event.actionMasked == MotionEvent.ACTION_UP
        val valid = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> clear(point) &&
                nextTap.begin(point, down, event.eventTime, dispatchGeneration.current(), pair)
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> (0..event.historySize).all { i ->
                val latest = i == event.historySize
                val p = if (latest) point else TapPoint(event.getHistoricalX(i) + event.rawX - event.x,
                    event.getHistoricalY(i) + event.rawY - event.y)
                clear(p) && nextTap.sample(p, down, if (latest) event.eventTime else event.getHistoricalEventTime(i),
                    latest && up, touchSlop) { blocked = true }
            }
            else -> false
        }
        if (!valid) {
            if (blocked) return skipBlockedContact(blockedSide)
            return stop("입력이 겹쳐 전송을 중지했습니다. 두 창을 확인한 뒤 다시 연결하세요.")
        }
        if (!alreadySkipped) (margin ?: nextTap.skippedEdge)?.let {
            if (!marginIsClear(it)) return
            nextTap.skipMargin()
        }
        if (up) {
            // The second physical UP is known. Start the first safety read once,
            // without waiting out the rest of the double-tap window.
            pendingFirstRead?.let {
                handler.removeCallbacks(it)
                pendingFirstRead = null
                handler.post(it)
            }
            val resume = afterRelease
            afterRelease = null
            handler.removeCallbacks(releaseTimeout)
            resume?.invoke()
        }
    }

    private fun marginIsClear(margin: ContactBoundary.Margin): Boolean {
        val token = dispatchGeneration.current()
        val inspection = inspectWindows(InspectionUse.OTHER)
        if (!checkCaptureConditions(token)) return false
        activePairIssue(inspection.assessment)?.let {
            stopForInspection(it)
            return false
        }
        // A skipped second contact must not erase a cover seen over the pending first tap.
        if (dispatching && !pinEdges(inspection.assessment.excludedEdges)) return false
        val previous = if (dispatching) pendingEdges else captureEdges
        margin.taps.firstBlockedBy { !inspection.clearMargin(it, previous) }?.let {
            skipBlockedContact(it)
            return false
        }
        return true
    }

    // A local hit-test failure is not a window verdict. Drop the entire unsent
    // contact (including queued taps) before checking whether we can keep listening.
    // Actual inspection failures must still go through the normal stop/pause path.
    private fun skipBlockedContact(side: TapBlock? = null) {
        if (BuildConfig.DEBUG && side != null) probeEvent("blocked_" + side.name)
        if (mode != MirrorMode.THUMB || !armed || !activeStarted || !thumbRunning || menuPaused ||
            approvedAppPair == null || activeWindowPair == null || overlay?.isCalibrating != false ||
            !tapProgress.canSkipBlockedContact(dispatching, gestureFlight.pending)) {
            return stopForInspection(SafetyIssue.TAP_OBSTRUCTED)
        }
        invalidateDispatch(keepIndicator = true)
        dispatching = false
        tapProgress = null
        postPairRefresh.clear()
        postTapRefreshAt = null
        handler.removeCallbacks(contentRefresh)

        // No new session, deadline or replay. Re-read both approved windows and
        // sensitive input, then use only the new exclusions for the next DOWN.
        val token = dispatchGeneration.current()
        refreshCapture(refreshLayout = true)
        if (dispatchGeneration.valid(token) && capturing && thumbRunning && !menuPaused) {
            val detail = when (side) {
                TapBlock.DIRECT -> "누른 쪽의 입력 영역을 확인할 수 없습니다. 가려지지 않은 곳을 눌러 주세요."
                TapBlock.REPLICA -> "반대쪽 입력 위치가 막혔습니다. 가려진 곳과 영점 조절을 확인해 주세요."
                null -> "이번 터치를 건너뛰었습니다. 양쪽 창에서 가려지지 않은 곳을 눌러 주세요."
            }
            overlay?.showInputHint(ThumbStatus.MOVE_INWARD, detail, side)
        }
    }

    private fun skipMargin(margin: ContactBoundary.Margin) {
        indicator.clear()
        if (marginIsClear(margin)) showMarginHint(margin.taps.firstBlockedBy { !it.inside(safeTapInset) })
    }

    private fun showMarginHint(side: TapBlock? = null) {
        val detail = if (side == TapBlock.REPLICA) "반대쪽 창 가장자리입니다. 영점 조절을 확인해 주세요."
            else "가장자리 입력을 건너뛰었습니다. 창 안쪽을 눌러 주세요."
        overlay?.showInputHint(ThumbStatus.MOVE_INWARD, detail, side)
    }

    private fun trackThumb(event: MotionEvent, point: TapPoint) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pair = activeWindowPair ?: return
                val start = pair.shortTapBoundary(point, sourceSide, safeTapInset,
                    calibration.offsetFor(pair, sourceSide), captureEdges)
                when (start) {
                    is ContactBoundary.Outside -> skipBlockedContact(start.blocked)
                    is ContactBoundary.Margin -> skipMargin(start)
                    is ContactBoundary.Accept -> {
                        indicator.begin()
                        pendingEdges = captureEdges
                        contact = ThumbContact(pair, start, event.downTime).also { it.preview(start) }
                    }
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> contact?.update(event, point)
            else -> {
                contact?.discard()
                contact = null
            }
        }
        if (contact == null && !dispatching) pendingEdges = emptyList()
    }

    private fun handleTap(
        down: TapPoint, touch: TapPoint, budget: DispatchBudget,
        releasedAt: Long = -1L, wait: Long = 0L, following: Boolean = false,
    ) {
        // A second short tap can arrive during a slow cross-process inspection.
        // Stop capture just before injection. Never overlap physical and synthetic input.
        val token = dispatchGeneration.current()
        if (!pinEdges(captureEdges)) return
        val readAt = SystemClock.uptimeMillis() + wait
        postTapRefreshAt = null
        if (mode == MirrorMode.THUMB) tapProgress = TapProgress.CHECKING_DIRECT
        checkingSourceTap = !following && mode == MirrorMode.THUMB && pendingDrag == null &&
            activeWindowPair?.source(sourceSide)?.bounds?.contains(down.x, down.y) == true
        if (checkingSourceTap) sourceReleasedAt = releasedAt
        if (!following && !checkingSourceTap && !setCapture(false)) return
        dispatching = true
        overlay?.updateThumbState()
        handler.removeCallbacks(contentRefresh)
        if (mode == MirrorMode.THUMB) {
            // A queued UP already has the filter off. A focus handoff may still
            // be in progress after Android acknowledges the first gesture.
            val read = Runnable {
                if (dispatchGeneration.valid(token) && dispatching) {
                    pendingFirstRead = null
                    if (following) {
                        // Count from the physical UP. A slow callback spends the
                        // wait itself. Keep layout checks and the same 500 ms cutoff.
                        waitForWindowSettle(token, budget, recheck = false, stage = "follow_focus",
                            awaitingFocus = true) {
                            // Keep the marker through handoff. A pane change queued during
                            // the read invalidates its snapshot and forces the single recheck.
                            verifyDirectTap(down, touch, token, budget, following = true)
                        }
                    } else verifyDirectTap(down, touch, token, budget)
                }
            }
            if (following) pendingFollowRead = read
            else if (checkingSourceTap && wait > 0L) pendingFirstRead = read
            if (checkingSourceTap || following) handler.postAtTime(read, maxOf(readAt, SystemClock.uptimeMillis()))
            else handler.postDelayed(read, INPUT_FILTER_SETTLE_MS)
        } else verifyDirectTap(down, touch, token, budget)
    }

    private fun verifyDirectTap(
        down: TapPoint, touch: TapPoint, token: Long, budget: DispatchBudget,
        recheck: Boolean = false, following: Boolean = false,
    ) {
        if (!allowDispatch(token) { stop("입력 조건이 바뀌어 중지했습니다.") }) return
        if (following) probeEvent(if (recheck) "follow_recheck" else "follow_read")
        val snapshot = budget.snapshot(dispatchGeneration, SystemClock.uptimeMillis())
            ?: return deliveryTimeout("direct")
        if (pendingDrag != null) probeEvent("drag_inspect")
        val inspection = inspectWindows(
            when {
                mode == MirrorMode.THUMB -> if (recheck) InspectionUse.PAIRED_RECHECK else InspectionUse.PAIRED
                recheck -> InspectionUse.DIRECT_RECHECK
                else -> InspectionUse.DIRECT
            }, snapshot.deadline,
        )
        if (!allowDispatch(token) { stop("입력 조건이 바뀌어 중지했습니다.") }) return
        val issue = dispatchInspectionIssue(inspection.assessment, snapshot)
        if (issue != null) {
            logDispatchBlock("direct", issue.name)
            stopForInspection(issue)
            return
        }
        val pair = requireNotNull(inspection.assessment.pair)
        // Releasing capture clears its exclusions. Never turn a previously
        // covered replica into an app tap just because a handle disappeared.
        if (!pinEdges(inspection.assessment.excludedEdges)) return
        val excludedAtCapture = pendingEdges
        val revalidate: (() -> Unit)? = if (recheck) null else if (following) {
            // The first gesture's focus burst can invalidate the second read and
            // an immediate recheck. Drain it before spending the one recheck.
            // This gesture is still unsent. Keep its original UP deadline.
            {
                val retry = budget.settleAfterChange(SystemClock.uptimeMillis())
                waitForWindowSettle(token, retry, recheck = true, stage = "follow_wait") {
                    pendingFollowRead = null
                    verifyDirectTap(down, touch, token, retry, recheck = true, following = true)
                }
            }
        } else {
            { verifyDirectTap(down, touch, token, budget, recheck = true) }
        }

        if (mode == MirrorMode.THUMB && pendingDrag == null) {
            var blocked: TapBlock? = null
            val route = pair.checkedShortTap(down, touch, sourceSide, safeTapInset,
                calibration.offsetFor(pair, sourceSide), excludedAtCapture, onBlocked = { blocked = it }) {
                inspection.canReachShortTap(it, excludedAtCapture)
            }
            if (!allowDispatch(token) { stop("입력 조건이 바뀌어 중지했습니다.") }) return
            if (route == null) return skipBlockedContact(blocked)
            val replica = route.taps.getOrNull(1)
            if (BuildConfig.DEBUG) probeEvent(if (replica == null) "direct_clear" else "both_clear")
            val listen = if (replica != null) inspection.tapCapture(::captureLayout) else null
            replayGesture(route.origin, replica, snapshot, revalidate, listen = listen,
                replicaFocused = replica != null && inspection.windowFor(replica)?.isFocused == true)
            return
        }

        val side = if (mode == MirrorMode.THUMB) sourceSide else TouchSide.LEFT
        val source = pair.source(side)
        val target = pair.target(side)
        val inset = safeTapInset
        val original = when {
            source.bounds.contains(down.x, down.y, inset) && source.bounds.contains(touch.x, touch.y, inset) ->
                WindowTap(source, touch)
            target.bounds.contains(down.x, down.y, inset) && target.bounds.contains(touch.x, touch.y, inset) ->
                WindowTap(target, touch)
            else -> {
                stop("터치가 같은 창의 안전 입력 영역 안에 있지 않아 중지했습니다.")
                return
            }
        }
        // A short movement can start on One UI's edge and end inside the app.
        if (pendingDrag != null) probeEvent("drag_source")
        val reachable = inspection.canReach(original, excludedAtCapture) &&
            (down == touch || inspection.canReach(original.copy(point = down), excludedAtCapture)) &&
            (pendingDrag?.let { inspection.clearTrace(original, it.direct, excludedAtCapture) } != false)
        if (!allowDispatch(token) { stop("입력 조건이 바뀌어 중지했습니다.") }) return
        if (!reachable) return skipBlockedContact()

        if (original.window == target) {
            replayGesture(original, null, snapshot, revalidate)
            return
        }
        // Check both ends again against the fresh snapshot. A handle may have
        // moved over the mapped DOWN while the finger drifted into a clear UP.
        if (pendingDrag != null) probeEvent("drag_target")
        val offset = calibration.offsetFor(pair, side)
        fun mappedTap(p: TapPoint) = CoordinateMapper.map(source.bounds, target.bounds, p.x, p.y, inset, offset)
            ?.let { WindowTap(target, it) }
        val replica = mappedTap(touch)
        val replicaDown = if (down == touch) replica else mappedTap(down)
        val blockedReason = when {
            replica == null || replicaDown == null -> "영점 보정 뒤 자동 터치가 앱의 안전 입력 영역을 벗어났습니다."
            !inspection.canReach(replica, excludedAtCapture) ||
                (down != touch && !inspection.canReach(replicaDown, excludedAtCapture)) ||
                pendingDrag?.replica?.let { !inspection.clearTrace(replica, it, excludedAtCapture) } == true ->
                WindowSafetyPolicy.message(SafetyIssue.TAP_OBSTRUCTED)
            else -> null
        }
        if (blockedReason != null) {
            indicator.clear()
            if (mode == MirrorMode.THUMB) return skipBlockedContact()
            if (pendingDrag != null) return stop(blockedReason)
            replayGesture(original, null, snapshot, revalidate, blockedReason)
            return
        }

        val checkedReplica = requireNotNull(replica)
        if (mode == MirrorMode.NODE_CLICK) {
            // Probe-only. Never fall back to a click after an unconfirmed gesture.
            val directClicked = clickProbeNode(original, snapshot)
            val second = if (directClicked && dispatchGeneration.valid(token)) {
                dispatchGeneration.snapshot(SystemClock.uptimeMillis() + INSPECTION_BUDGET_MS)
            } else null
            val replicaClicked = second != null && clickProbeNode(checkedReplica, second)
            if (!allowDispatch(token) { stop("입력 조건이 바뀌어 중지했습니다.") }) return
            if (!replicaClicked) {
                if (SystemClock.uptimeMillis() >= (second ?: snapshot).deadline) {
                    stopForInspection(SafetyIssue.TAP_DELIVERY_TIMEOUT)
                } else stop("양쪽 노드 클릭을 완료할 수 없어 중지했습니다.")
            } else {
                pendingEdges = emptyList()
                dispatching = false
                refreshCapture()
            }
            return
        }
        if (pendingDrag != null) probeEvent("drag_queue")
        replayGesture(original, checkedReplica, snapshot, revalidate,
            replicaFocused = inspection.windowFor(checkedReplica)?.isFocused == true)
    }

    private fun dispatchPermission(token: Long): DispatchPermission {
        val eligible = dispatchGeneration.valid(token) && armed && !gestureFlight.pending && !captureFaulted &&
            (mode != MirrorMode.THUMB || (thumbRunning && !menuPaused && overlay?.isCalibrating != true)) &&
            environmentAllowsInput()
        return session.permission(eligible, SystemClock.uptimeMillis())
    }

    private fun dispatchInspectionIssue(assessment: SafetyAssessment, snapshot: DispatchSnapshot): SafetyIssue? {
        val issue = activePairIssue(assessment)
        // Preserve definite blockers, especially changes that invalidate the approved pair.
        if (issue != null && issue != SafetyIssue.INPUT_INSPECTION_TIMEOUT) return issue
        return if (SystemClock.uptimeMillis() >= snapshot.deadline) SafetyIssue.TAP_DELIVERY_TIMEOUT else issue
    }

    private fun canDispatch(snapshot: DispatchSnapshot): Boolean =
        dispatchPermission(snapshot.token) == DispatchPermission.ALLOWED &&
            dispatchGeneration.valid(snapshot, SystemClock.uptimeMillis())

    private fun allowDispatch(token: Long, onBlocked: () -> Unit): Boolean = when (dispatchPermission(token)) {
        DispatchPermission.ALLOWED -> true
        DispatchPermission.BLOCKED -> {
            if (dispatchGeneration.valid(token)) onBlocked()
            false
        }
        DispatchPermission.EXPIRED -> {
            expireInputSession()
            false
        }
    }

    private fun clickProbeNode(tap: WindowTap, snapshot: DispatchSnapshot): Boolean {
        if (!canDispatch(snapshot)) return false
        val latest = inspectWindows(InspectionUse.OTHER, snapshot.deadline)
        if (!latest.assessment.allowed || latest.assessment.pair != activeWindowPair || !latest.canReach(tap)) {
            return false
        }
        if (!canDispatch(snapshot)) return false
        val root = latest.windowFor(tap)?.getRoot(0) ?: return false
        val (x, y) = tap.point.gesturePixel()
        return ProbeNodeAction.click(root, x.toInt(), y.toInt()) { canDispatch(snapshot) }
    }

    private fun replayGesture(
        direct: WindowTap,
        replica: WindowTap?,
        snapshot: DispatchSnapshot,
        revalidate: (() -> Unit)?,
        blockedReason: String? = null,
        replicaFocused: Boolean = false,
        listen: TapCapture? = null,
    ) {
        val token = snapshot.token
        if (replica != null && (mode == MirrorMode.THUMB || mode == MirrorMode.DUAL_STROKE)) {
            // One Android request. No second dispatch or retry after either pointer has started.
            val progress = if (mode == MirrorMode.THUMB) TapProgress.PAIRED_SUBMITTED else null
            queueVerifiedGesture(listOf(direct.point, replica.point), snapshot, revalidate, progress,
                replicaFocused = replicaFocused) { success ->
                if (progress != null) {
                    if (success && dispatchGeneration.valid(token) && session.active(SystemClock.uptimeMillis())) {
                        val end = pendingDrag?.replica?.lastOrNull() ?: replica.point
                        indicator.show(end, confirmed = true, finished = true)
                    } else indicator.clear()
                }
                completeDispatch(success, token, listen)
            }
        } else {
            queueVerifiedGesture(listOf(direct.point), snapshot, revalidate, TapProgress.DIRECT_SUBMITTED) { success ->
                if (success && tapProgress != null) tapProgress = TapProgress.DIRECT_COMPLETED
                when {
                    !success -> completeDispatch(false, token)
                    blockedReason != null -> stop(blockedReason)
                    replica == null -> completeDispatch(true, token)
                    else -> {
                        val now = SystemClock.uptimeMillis()
                        // The pre-tap focus is only a timing hint. Both panes are
                        // always identified and inspected anew before delivery.
                        waitForReplicaWindowSettle(replica, token, DispatchBudget(now, INSPECTION_BUDGET_MS),
                            awaitingFocus = replicaFocused && dispatchGeneration.valid(snapshot, now))
                    }
                }
            }
        }
    }

    private fun waitForReplicaWindowSettle(
        replica: WindowTap, token: Long, budget: DispatchBudget, recheck: Boolean = false,
        awaitingFocus: Boolean = false,
    ) {
        // Android's gesture callback can arrive before the app has posted its
        // content/focus events. Briefly coalesce the burst before a fresh full
        // inspection. A busy queue can delay the read but cannot replace it.
        waitForWindowSettle(token, budget, recheck, "replica_wait", awaitingFocus) {
            replayReplica(replica, token, budget, recheck)
        }
    }

    private fun waitForWindowSettle(
        token: Long, budget: DispatchBudget, recheck: Boolean, stage: String,
        awaitingFocus: Boolean = false, inspect: () -> Unit,
    ) {
        val settlingScroll = recheck && pendingDrag != null
        fun nextCheckAt() = budget.replicaReadAt(dispatchGeneration, awaitingFocus, settlingScroll)
        val verify = object : Runnable {
            private var drainPending = true
            override fun run() {
                val checkAt = nextCheckAt()
                val now = SystemClock.uptimeMillis()
                when (budget.replicaStep(dispatchGeneration, token, session.endsAt, now, checkAt, drainPending)) {
                    ReplicaStep.CANCELED -> return
                    ReplicaStep.EXPIRE_SESSION -> expireInputSession()
                    ReplicaStep.TIMEOUT -> deliveryTimeout(stage)
                    ReplicaStep.WAIT -> handler.postAtTime(this, checkAt)
                    ReplicaStep.DRAIN -> {
                        // A delayed timer may precede already queued focus/stop callbacks.
                        // Yield once, then check both the session and the original clock again.
                        drainPending = false
                        handler.post(this)
                    }
                    ReplicaStep.INSPECT -> inspect()
                }
            }
        }
        // Do not jump ahead of stop or window callbacks already on the looper.
        val now = SystemClock.uptimeMillis()
        val checkAt = nextCheckAt()
        // With no quiet time left, start the drain here instead of posting twice.
        // DRAIN still posts once behind already queued stop and window callbacks.
        if (recheck && checkAt <= now) verify.run() else handler.postAtTime(verify, maxOf(now, checkAt))
    }

    private fun deliveryTimeout(stage: String) {
        logDispatchBlock(stage, "TAP_DELIVERY_TIMEOUT")
        stopForInspection(SafetyIssue.TAP_DELIVERY_TIMEOUT)
    }

    private fun replayReplica(replica: WindowTap, token: Long, budget: DispatchBudget, recheck: Boolean) {
        if (!allowDispatch(token) {
            stop("원래 탭 이후 입력 상태가 바뀌어 자동 탭을 생략했습니다.")
        }) return
        val snapshot = budget.snapshot(dispatchGeneration, SystemClock.uptimeMillis())
            ?: return deliveryTimeout("replica_start")
        if (inspectionDiagnosticsEnabled) {
            val remaining = (budget.deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)
            android.util.Log.i("DualTouchInspection", "replica remaining_ms=$remaining recheck=$recheck")
        }
        val use = if (recheck) InspectionUse.REPLICA_RECHECK else InspectionUse.REPLICA
        if (mode != MirrorMode.THUMB) {
            finishReplica(replica, budget, recheck, snapshot, inspectWindows(use, snapshot.deadline))
            return
        }

        // WindowManager can stall during the first change of input focus. Keep
        // the looper available for window revisions, stop and expiry while the
        // existing reader performs a fresh inspection of BOTH approved panes.
        val approval = approvedAppPair ?: return stopForInspection(SafetyIssue.UNAPPROVED_PAIR)
        val attached = attachedOverlays()
        val worker = inspectionWorker()
        if (!replicaHandoff.beginRead(snapshot)) return stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        val timeout = Runnable {
            if (replicaHandoff.reading(snapshot)) deliveryTimeout("replica_read")
        }
        handler.postAtTime(timeout, snapshot.deadline)
        val queued = worker.post read@{
            if (!replicaHandoff.reading(snapshot) || SystemClock.uptimeMillis() >= snapshot.deadline) return@read
            val inspection = try {
                inspectWindows(use, snapshot.deadline, approval, true, attached,
                    currentRevision = { dispatchGeneration.sameWindowRevision(snapshot) }) {
                    replicaHandoff.reading(snapshot)
                }
            } catch (_: RuntimeException) {
                WindowInspection(SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_INCOMPLETE), emptyList(), null)
            }
            if (!replicaHandoff.reading(snapshot)) return@read
            handler.post {
                handler.removeCallbacks(timeout)
                val now = SystemClock.uptimeMillis()
                val result = replicaHandoff.finishRead(snapshot, dispatchGeneration, now, recheck)
                when (result) {
                    ReplicaResult.DISCARD -> Unit
                    ReplicaResult.TIMEOUT -> deliveryTimeout("replica_result")
                    ReplicaResult.CURRENT, ReplicaResult.RECHECK, ReplicaResult.CHANGED ->
                        finishReplica(replica, budget, recheck, snapshot, inspection, result)
                }
            }
        }
        if (!queued) {
            handler.removeCallbacks(timeout)
            stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        }
    }

    private fun finishReplica(
        replica: WindowTap, budget: DispatchBudget, recheck: Boolean, snapshot: DispatchSnapshot,
        inspection: WindowInspection, read: ReplicaResult = ReplicaResult.CURRENT,
    ) {
        val token = snapshot.token
        val issue = dispatchInspectionIssue(inspection.assessment, snapshot)
        val reachable = issue == null && inspection.canReach(replica) &&
            (pendingDrag?.replica?.let { inspection.clearTrace(replica, it) } != false)
        if (!allowDispatch(token) { stop("원래 탭 이후 입력 상태가 바뀌어 자동 탭을 생략했습니다.") }) return
        when {
            issue != null -> {
                val retry = budget.retryIncompleteReplica(issue, inspection.verifiedReplicaLayout,
                    recheck, SystemClock.uptimeMillis())
                if (retry != null) {
                    // The direct gesture already completed. Discard the incomplete read and
                    // validate both panes from scratch before any replica submission.
                    if (inspectionDiagnosticsEnabled) android.util.Log.i("DualTouchInspection",
                        "replica recheck=incomplete_tree")
                    waitForReplicaWindowSettle(replica, token, retry, recheck = true)
                    return
                }
                logDispatchBlock(if (recheck) "replica_recheck" else "replica", issue.name)
                stopForInspection(issue)
            }
            !reachable -> stop(WindowSafetyPolicy.message(SafetyIssue.TAP_OBSTRUCTED))
            read == ReplicaResult.CHANGED -> stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
            read == ReplicaResult.RECHECK -> {
                // No gesture was sent. Re-read at most once within the original deadline.
                waitForReplicaWindowSettle(replica, token,
                    budget.settleAfterChange(SystemClock.uptimeMillis()), recheck = true)
            }
            else -> {
                // Structural changes immediately queue a full inspection. A queued
                // handoff invalidated by focus/content callbacks can first drain
                // that burst. Only one path may consume this snapshot.
                val structural: (() -> Unit)? = if (recheck) null else {
                    { replayReplica(replica, token, budget, recheck = true) }
                }
                val afterBurst: (() -> Unit)? = if (recheck) null else {
                    { waitForReplicaWindowSettle(replica, token,
                        budget.settleAfterChange(SystemClock.uptimeMillis()), recheck = true) }
                }
                queueVerifiedGesture(listOf(replica.point), snapshot, afterBurst, TapProgress.REPLICA_SUBMITTED, structural) {
                    if (it && dispatchGeneration.valid(token) && session.active(SystemClock.uptimeMillis())) {
                        val end = pendingDrag?.replica?.lastOrNull() ?: replica.point
                        indicator.show(end, confirmed = true, finished = true)
                    } else indicator.clear()
                    completeDispatch(it, token)
                }
            }
        }
    }

    private fun queueVerifiedGesture(
        points: List<TapPoint>,
        snapshot: DispatchSnapshot,
        revalidate: (() -> Unit)?,
        submitted: TapProgress? = null,
        onStructuralChange: (() -> Unit)? = null,
        replicaFocused: Boolean = false,
        result: (Boolean) -> Unit,
    ) {
        // A stop, expiry, or window callback already queued during inspection
        // must run before we submit another gesture to Android.
        if (onStructuralChange != null) replicaHandoff.queue(snapshot, onStructuralChange)
        handler.post {
            if (onStructuralChange != null && !replicaHandoff.claim(snapshot)) return@post
            dispatchPoints(points, snapshot, revalidate, submitted, replicaFocused, result)
        }
    }

    /** One shared clock for all pointers. Continue and release the same stroke IDs together. */
    private inner class DragPlayback(
        private val plan: ReplayPlan,
        private val token: Long,
        private val tracks: List<List<TapPoint>>,
        private val replicaFocused: Boolean,
    ) {
        private val motion = plan.strokes()
        private var index = 0
        private val strokes = DragStrokes(tracks, replicaFocused)
        private val part get() = motion[index]
        val duration get() = part.duration

        fun description() = strokes.description(part, index < motion.lastIndex)

        fun started() {
            strokes.markerPath?.let { indicator.replay(it, duration) }
        }

        private fun stillAllowed(): Boolean = dispatchGeneration.valid(token) && pendingDrag === plan &&
            armed && dispatching && thumbRunning && !menuPaused && !capturing && !captureFaulted &&
            !gestureFlight.expired && environmentAllowsInput() &&
            session.active(SystemClock.uptimeMillis() + duration)

        private fun nextPartIsSafe(): Boolean {
            if (!stillAllowed()) return false
            val inspection = inspectWindows(InspectionUse.DRAG_PART,
                SystemClock.uptimeMillis() + INSPECTION_BUDGET_MS)
            if (activePairIssue(inspection.assessment) != null) return false
            pendingEdges = pendingEdges.includingExclusions(inspection.assessment.excludedEdges) ?: return false
            val pair = inspection.assessment.pair ?: return false
            return tracks.indices.all { pointer ->
                val pixels = tracks[pointer]
                val window = if (pointer == 0 && plan.replica != null) pair.source(sourceSide) else pair.target(sourceSide)
                inspection.clearTrace(WindowTap(window, pixels[part.first]),
                    pixels.subList(part.first, part.last + 1), pendingEdges)
            } && stillAllowed()
        }

        fun completed(done: (Boolean) -> Unit): Unit {
            if (index == motion.lastIndex) {
                done(true)
                return
            }
            val finishedStrokes = strokes.previous
            val last = part.last
            index++
            // Only lift existing contacts. A stopped gesture must not generate another DOWN.
            fun release() {
                abortContinuation = null
                val lifted = try {
                    val builder = GestureDescription.Builder()
                    val releases = finishedStrokes.mapIndexed { pointer, stroke ->
                        val end = tracks[pointer][last]
                        val atEnd = Path().apply { moveTo(end.x, end.y) }
                        stroke.continueStroke(atEnd, 0L, 1L, false)
                    }
                    releases.focusFirst(replicaFocused).forEach { builder.addStroke(it) }
                    dispatchGesture(builder.build(),
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) = done(false)
                            override fun onCancelled(gestureDescription: GestureDescription?) = done(false)
                        }, handler)
                } catch (_: RuntimeException) { false }
                if (!lifted) done(false)
            }
            if (!stillAllowed()) return release()
            val next = Runnable {
                abortContinuation = null
                if (!nextPartIsSafe()) return@Runnable release()
                val accepted = try {
                    val nextDescription = description()
                    stillAllowed() && dispatchGesture(nextDescription, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) = completed(done)
                        override fun onCancelled(gestureDescription: GestureDescription?) = done(false)
                    }, handler)
                } catch (_: RuntimeException) { false }
                if (accepted) started() else release()
            }
            abortContinuation = {
                handler.removeCallbacks(next)
                release()
            }
            gestureWatchdog?.let {
                handler.removeCallbacks(it)
                handler.postDelayed(it, part.pauseBefore + duration + GESTURE_CALLBACK_TIMEOUT_MS)
            }
            handler.postDelayed(next, part.pauseBefore)
        }
    }

    private fun dispatchPoints(
        points: List<TapPoint>,
        snapshot: DispatchSnapshot,
        revalidate: (() -> Unit)?,
        submitted: TapProgress?,
        replicaFocused: Boolean,
        result: (Boolean) -> Unit,
    ) {
        val token = snapshot.token
        if (!dispatchGeneration.valid(token)) return
        if (capturing && checkingSourceTap) {
            if (nextTap.pressed) {
                // Only the real UP can continue. The timeout may cancel, never submit.
                afterRelease = {
                    if (dispatchGeneration.valid(token)) {
                        if (revalidate != null) revalidate() else stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
                    }
                }
                handler.postAtTime(releaseTimeout, snapshot.deadline)
                return
            }
            checkingSourceTap = false
            if (!setCapture(false)) return
            // The binder write can finish before the system replaces the filter.
            // No injection yet. Re-enter the regular stop, window and expiry checks
            // with the same snapshot. Never resubmit a rejected/cancelled gesture.
            handler.postDelayed({
                if (dispatchGeneration.valid(token) && dispatching) {
                    dispatchPoints(points, snapshot, revalidate, submitted, replicaFocused, result)
                }
            }, INPUT_FILTER_SETTLE_MS)
            return
        }
        if (capturing) {
            result(false)
            return
        }
        if (pendingDrag != null) probeEvent("drag_prepare")
        val drag = pendingDrag
        val pixels = points.map { it.gesturePixel() }
        val tracks = if (drag == null) emptyList() else drag.pixelTracks(points) ?: return result(false)
        val playback = drag?.let { DragPlayback(it, token, tracks, replicaFocused) }
        val duration = playback?.duration ?: tapDuration(paired = submitted == TapProgress.PAIRED_SUBMITTED)
        val description = try {
            playback?.description() ?: GestureDescription.Builder().apply {
                pixels.focusFirst(replicaFocused).forEach { point ->
                    val path = Path().apply { moveTo(point.x, point.y) }
                    addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
                }
            }.build()
        } catch (_: RuntimeException) {
            result(false)
            return
        }
        val control = overlay?.controlBounds()
        val obstructed = control != null && (points.any { control.contains(it.x, it.y) } ||
            tracks.any { trace -> !trace.clearSegments { !control.contains(it.x, it.y) } } ||
            pixels.any { control.contains(it.x, it.y) })
        if (pendingDrag != null) probeEvent("drag_built")
        if (!allowDispatch(token) { result(false) }) return
        val now = SystemClock.uptimeMillis()
        if (!dispatchGeneration.valid(snapshot, now)) {
            val stage = if (submitted == TapProgress.REPLICA_SUBMITTED) "replica" else "direct"
            probeEvent(if (now >= snapshot.deadline) "handoff_expired" else "handoff_changed")
            logDispatchBlock(stage, if (now >= snapshot.deadline) "HANDOFF_DEADLINE" else "HANDOFF_WINDOW_CHANGE")
            if (now >= snapshot.deadline) {
                stopForInspection(SafetyIssue.TAP_DELIVERY_TIMEOUT)
            } else if (revalidate != null) {
                revalidate()
            } else {
                stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
            }
            return
        }
        pendingFollowRead = null
        if (obstructed) return skipBlockedContact()
        val flightId = gestureFlight.begin() ?: run {
            result(false)
            return
        }
        fun finish(success: Boolean) {
            val recovering = gestureFlight.expired
            if (!gestureFlight.complete(flightId)) return
            clearGestureWatchdog()
            if (dispatchGeneration.valid(token)) {
                result(success)
            } else if (recovering && !armed &&
                statusText == "OFF: " + WindowSafetyPolicy.message(SafetyIssue.INPUT_RECOVERY_REQUIRED)) {
                statusText = "OFF: 이전 터치 처리가 끝났습니다. 앱을 다시 연결해 주세요."
            }
            // A stopped session never schedules its remaining tap or restarts capture here.
        }
        val watchdog = Runnable {
            if (gestureFlight.expire(flightId) && dispatchGeneration.valid(token)) {
                stop(WindowSafetyPolicy.message(SafetyIssue.INPUT_RECOVERY_REQUIRED))
            }
        }
        gestureWatchdog = watchdog
        handler.postDelayed(watchdog, GESTURE_CALLBACK_TIMEOUT_MS + duration)
        // Gesture construction and posting the watchdog are part of this tap.
        val submitAt = SystemClock.uptimeMillis()
        val fits = drag?.fits(submitAt, session.endsAt) != false
        if (!fits || !session.active(submitAt) || !dispatchGeneration.valid(snapshot, submitAt)) {
            gestureFlight.complete(flightId)
            clearGestureWatchdog()
            when {
                !dispatchGeneration.valid(token) -> return
                !session.active(submitAt) -> expireInputSession()
                !fits -> stop("남은 실행 시간보다 드래그가 길어 전달을 중지했습니다.")
                submitAt >= snapshot.deadline -> deliveryTimeout("submit")
                else -> stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
            }
            return
        }
        val accepted = try {
            dispatchGesture(
                description,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (playback != null) playback.completed(::finish) else finish(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        logDispatchBlock(if (drag == null) "tap" else "drag", "ANDROID_CANCELLED")
                        finish(false)
                    }
                },
                handler,
            )
        } catch (_: RuntimeException) {
            false
        }
        if (accepted) {
            if (BuildConfig.DEBUG && drag == null) probeEvent("tap_submitted")
            playback?.started()
            if (submitted == TapProgress.PAIRED_SUBMITTED && drag == null) sourceSubmittedAt = submitAt
            if (tapProgress != null) tapProgress = submitted
        } else {
            logDispatchBlock(if (drag == null) "tap" else "drag", "ANDROID_REJECTED")
            finish(false)
        }
    }

    private fun clearGestureWatchdog() {
        gestureWatchdog?.let { handler.removeCallbacks(it) }
        gestureWatchdog = null
    }

    private fun captureLayout(current: List<AccessibilityWindowInfo>): List<CaptureWindow>? {
        val deadline = SystemClock.uptimeMillis() + 16L
        // Match acceptedPair: a control at the same layer as a pane covers it.
        val frontFirst = compareByDescending<AccessibilityWindowInfo> { it.layer }
            .thenBy { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        return current.sortedWith(frontFirst).map { w ->
            val box = Rect().also(w::getBoundsInScreen)
            CaptureWindow(w.id, w.displayId, w.type, ScreenRect(box.left, box.top, box.right, box.bottom),
                readTouchableRegion(w, deadline) ?: return null,
                w.type == AccessibilityWindowInfo.TYPE_APPLICATION, w.isFocused,
                w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD || w.isInPictureInPictureMode)
        }
    }

    private fun resumeListeningAfterTap(listen: TapCapture, token: Long) {
        if (mode != MirrorMode.THUMB || tapProgress != TapProgress.PAIRED_SUBMITTED ||
            !dispatchGeneration.valid(token) || !thumbRunning || menuPaused || approvedAppPair == null ||
            capturing || gestureFlight.pending || overlay?.isCalibrating != false) return
        val layout = runCatching { captureLayout(windows) }.getOrNull() ?: return
        val area = runCatching { splitWorkArea() }.getOrNull() ?: return
        val edges = listen.edgesForListening(activeWindowPair, layout, area) ?: return
        if (!setCapture(true, edges)) return
        // The app's UI thread may still be drawing the preceding tap. Only listen.
        // The next UP must pass a full input, identity, obstruction and session check.
        // Without a new input, perform the same refresh once the redraw settles.
        val at = SystemClock.uptimeMillis() + 300L
        postTapRefreshAt = at
        handler.removeCallbacks(contentRefresh)
        handler.postAtTime(contentRefresh, at)
    }

    private fun completeDispatch(success: Boolean, token: Long, listen: TapCapture? = null) {
        if (!dispatchGeneration.valid(token)) return
        if (BuildConfig.DEBUG) probeEvent(if (success) "delivery_complete" else "delivery_failed")
        val completed = tapProgress
        val pairedTap = completed == TapProgress.PAIRED_SUBMITTED && pendingDrag == null
        pendingDrag = null
        dispatching = false
        if (!success) {
            stop("Android에서 터치 전송을 취소했거나 전송할 수 없어 중지했습니다.")
            return
        }
        val skipped = nextTap.skippedMargin
        val now = SystemClock.uptimeMillis()
        val step = if (pairedTap) nextTap.afterPair(token, activeWindowPair, now,
            INSPECTION_BUDGET_MS, sourceReleasedAt, sourceSubmittedAt) else NextTap.Restore
        val originalEdges = pendingEdges
        clearNextTap()
        when (step) {
            NextTap.Reject -> return stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
            is NextTap.Inspect -> {
                // Keep the filter off between two completed contacts. Restoring
                // it here can consume the second UP's entire dispatch budget.
                if (capturing || mode != MirrorMode.THUMB || approvedAppPair == null ||
                    overlay?.isCalibrating != false) return stopForInspection(SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
                if (!allowDispatch(token) { stop("입력 조건이 바뀌어 중지했습니다.") }) return
                pendingEdges = originalEdges
                indicator.begin()
                val tap = step.tap
                handleTap(tap.down, tap.up, DispatchBudget(tap.at, INSPECTION_BUDGET_MS),
                    wait = (now + step.waitMs - SystemClock.uptimeMillis()).coerceAtLeast(0L), following = true)
                return
            }
            NextTap.Restore -> {
                if (listen != null) resumeListeningAfterTap(listen, token)
                tapProgress = null
                if (!listeningAfterTap) refreshCapture(completed = completed)
                if (skipped && dispatchGeneration.valid(token) && capturing && thumbRunning && !menuPaused) {
                    showMarginHint()
                }
                overlay?.updateThumbState()
            }
        }
    }

    private fun WindowInspection.canWaitForFocus() = assessment.issue.canRecheckFocusGap(
        activeWindowPair, currentWindows, packageName, confirmedFocusGap,
    )

    private fun pauseForFocusRead() {
        invalidateDispatch()
        if (!setCapture(false)) return
        val token = dispatchGeneration.current()
        dispatching = true
        probeEvent("focus_gap_wait")
        val read = Runnable {
            if (!checkCaptureConditions(token) || pendingFocusRead == null) return@Runnable
            val fresh = inspectWindows(InspectionUse.CAPTURE_RECHECK)
            if (!checkCaptureConditions(token)) return@Runnable
            // Finish in manual standby even if both windows immediately regain focus.
            holdThumbInput(fresh.assessment.afterFocusGap(activeWindowPair))
            overlay?.updateThumbState()
        }
        pendingFocusRead = read
        handler.postDelayed(read, IDLE_IDENTITY_RECHECK_MS)
    }

    private fun refreshCapture(
        settledLayout: SafetyAssessment? = null,
        refreshLayout: Boolean = false,
        completed: TapProgress? = null,
        freshWindows: Boolean = false,
    ) {
        if (!armed || dispatching) return
        val afterRestore = postPairRefresh.take(SystemClock.uptimeMillis(), INSPECTION_BUDGET_MS)
        val noPendingTouch = contact == null && tapStart == null && !nextTap.occupied && pendingDrag == null
        val idleAfterPair = (listeningAfterTap || (afterRestore && capturing && !refreshLayout)) && noPendingTouch
        postTapRefreshAt = null
        if (gestureFlight.pending) {
            setCapture(false)
            return
        }
        val token = dispatchGeneration.current()
        if (!checkCaptureConditions(token)) return
        // Calibration already stopped input. Verify the current windows once the
        // overlay's existing dismissal pause finishes, outside transient snapshots.
        if (!thumbRunning && menuPaused && overlay?.isClosingCalibration == true) return
        val passive = mode == MirrorMode.THUMB && !thumbRunning
        // Window events can arrive while the accessibility window cache still has
        // the layout from the preceding tap. Read the current list before deciding
        // whether to keep capture. Content-only updates use the regular read.
        val clearWindowCache = refreshLayout || (mode == MirrorMode.THUMB && thumbRunning &&
            noPendingTouch && (freshWindows || idleAfterPair))
        val inspection = if (settledLayout == null && !passive) {
            inspectWindows(if (clearWindowCache) InspectionUse.CAPTURE_RECHECK else InspectionUse.OTHER)
        } else null
        val assessment = settledLayout ?: inspection?.assessment ?:
            readApprovedLayout(InspectionUse.OTHER, passive = true, refreshWindows = refreshLayout) ?: return
        if (!checkCaptureConditions(token)) return
        val pair = assessment.pair
        if (mode == MirrorMode.THUMB) {
            // Apply the same one-read recovery to an idle refresh after paired UP.
            // Drop capture first. A partial physical contact never crosses this boundary.
            var step = completed
            if (idleAfterPair && assessment.issue == SafetyIssue.INPUT_INSPECTION_TIMEOUT) {
                if (!setCapture(false)) return
                step = TapProgress.PAIRED_SUBMITTED
            }
            // Android can briefly omit panes while refreshing its window list after a click.
            // Never reuse the old layout or keep the filter on during the new read.
            val idleCapture = !refreshLayout && activeStarted && thumbRunning && capturing && !menuPaused &&
                approvedAppPair != null && completed == null && tapProgress == null && noPendingTouch
            if (idleCapture && inspection?.canWaitForFocus() == true) {
                pauseForFocusRead()
                return
            }
            val extraReason = assessment.extraAppWindows?.reason
            val recheckIdlePair = idleCapture && inspection != null &&
                assessment.issue.canRefreshIdlePair(activeWindowPair, inspection.currentWindows, packageName, extraReason)
            if (BuildConfig.DEBUG && assessment.issue == SafetyIssue.MISSING_PAIR) {
                val snapshot = inspection?.currentWindows
                probeEvent(when {
                    refreshLayout -> "missing_recheck"
                    snapshot == null -> "missing_expired"
                    snapshot.isEmpty() -> "missing_empty"
                    snapshot.count { it.layer == WindowLayer.APPLICATION } < 2 -> "missing_partial"
                    else -> "missing_ambiguous"
                })
            }
            if (BuildConfig.DEBUG && assessment.issue == SafetyIssue.EXTRA_APPLICATION_WINDOWS) {
                assessment.extraAppWindows?.let { extra ->
                    extra.reason?.let { probeEvent("extra_" + it.name) }
                    probeEvent(if (clearWindowCache) "extra_cache_refresh_requested" else "extra_cached_read")
                }
            }
            if (BuildConfig.DEBUG && (assessment.issue == SafetyIssue.MISSING_PAIR ||
                    assessment.issue == SafetyIssue.EXTRA_APPLICATION_WINDOWS) && isProbePair()) {
                probeIdleWindowRead(inspection?.currentWindows, idleCapture, recheckIdlePair)
            }
            if (recheckIdlePair) {
                if (!setCapture(false)) return
                if (BuildConfig.DEBUG) probeEvent("idle_pair_refresh")
            }
            if (recheckIdlePair || step.canRecheckCapture(assessment.issue, capturing, thumbRunning && !menuPaused)) {
                // The apps can be busy redrawing both panes after UP. Keep capture off,
                // discard the expired read, and drain pending stops before one fresh
                // check. There is no pending path or authorization to submit a touch.
                dispatching = true
                val read = Runnable {
                    if (!dispatchGeneration.valid(token)) return@Runnable
                    pendingIdlePairRead = null
                    if (!dispatching) return@Runnable
                    dispatching = false
                    refreshCapture(refreshLayout = true)
                    overlay?.updateThumbState()
                }
                if (recheckIdlePair && extraReason != null) {
                    // Let the transient layout finish while capture is disabled.
                    pendingIdlePairRead = read
                    handler.postDelayed(read, IDLE_IDENTITY_RECHECK_MS)
                } else if (recheckIdlePair) handler.postDelayed(read, CONTENT_REFRESH_MS) else handler.post(read)
                return
            }
            if (!ensureThumbOverlay()) {
                stop("플로팅 버튼을 열 수 없습니다. 접근성 설정을 확인해 주세요.")
                return
            }
            if (!assessment.allowed || pair == null) {
                holdThumbInput(assessment.issue)
                overlay?.rejectPendingStart(assessment)
                return
            }

            if (activeStarted && activeWindowPair != pair) {
                if (thumbRunning) {
                    stopForInspection(SafetyIssue.PAIR_CHANGED)
                    return
                }
                overlay?.cancelCalibration()
                overlay?.updateSourceSide(pair)
            }
            if (!activeStarted) overlay?.updateSourceSide(pair)
            activeStarted = true
            activeWindowPair = pair
            calibration.setPair(pair)
            val capture = thumbRunning && !menuPaused && overlay?.isCalibrating != true
            if (!setCapture(capture, assessment.excludedEdges)) return
            if (capture) postPairRefresh.restored(completed, SystemClock.uptimeMillis())
            statusText = when {
                overlay?.isCalibrating == true ->
                    "영점 편집 중 · 직접 기준점과 자동 기준점 정렬"
                thumbRunning -> {
                    val direction = if (pair.orientation == SplitOrientation.HORIZONTAL) {
                        if (sourceSide == TouchSide.LEFT) "좌 → 우" else "우 → 좌"
                    } else {
                        if (sourceSide == TouchSide.LEFT) "상 → 하" else "하 → 상"
                    }
                    "실행 중: $direction · ${RunDurations.menuLabel(selectedSeconds)}"
                }
                thumbRunExpired -> thumbUiState().description
                lastThumbIssue == SafetyIssue.TEMPORARY_INTERRUPTION -> thumbUiState().description
                else -> "플로팅 버튼 대기 · 메뉴에서 실행·중지 / 앱 연결 / 영점"
            }
            return
        }

        if (!assessment.allowed || pair == null) {
            if (activeStarted) {
                stop("다른 창 감지: " + WindowSafetyPolicy.message(assessment.issue))
            } else {
                setCapture(false)
                statusText = "화면 준비 대기: " + WindowSafetyPolicy.message(assessment.issue)
            }
            return
        }
        if (activeStarted && activeWindowPair != pair) {
            stop("분할 창의 위치·크기가 변경되어 자동 중지")
            return
        }
        if (!activeStarted) {
            activeWindowPair = pair
            activeStarted = true
            handler.removeCallbacks(readyTimeout)
            startInputTimeout()
        }
        if (!setCapture(true, assessment.excludedEdges)) return
        statusText = "고급 실험 ACTIVE (최대 20초) · 볼륨 아래 긴급 중지"
    }

    private fun splitWorkArea(): SplitWorkArea {
        val metrics = (getSystemService(Context.WINDOW_SERVICE) as WindowManager).maximumWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val reserved = metrics.windowInsets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.mandatorySystemGestures()
        )
        val cutout = metrics.windowInsets.displayCutout
        val curved = cutout?.waterfallInsets ?: android.graphics.Insets.NONE
        val safe = ScreenRect(bounds.left + maxOf(reserved.left, curved.left),
            bounds.top + maxOf(reserved.top, curved.top), bounds.right - maxOf(reserved.right, curved.right),
            bounds.bottom - maxOf(reserved.bottom, curved.bottom))
        val holes = cutout?.boundingRects.orEmpty().map { ScreenRect(it.left, it.top, it.right, it.bottom) }
        return SplitWorkArea(
            ScreenRect(bounds.left, bounds.top, bounds.right, bounds.bottom),
            ScreenRect(bounds.left + insets.left, bounds.top + insets.top,
                bounds.right - insets.right, bounds.bottom - insets.bottom),
            (SAFE_TAP_INSET_DP * resources.displayMetrics.density).toInt(),
        ).withTapArea(safe, holes)
    }

    // Only numeric timings and fixed outcome labels in debuggable builds.
    // No packages, window identifiers, bounds, text, nodes, or touch data.
    private val inspectionDiagnosticsEnabled by lazy {
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }
    private fun logDispatchBlock(stage: String, reason: String) {
        if (inspectionDiagnosticsEnabled) {
            android.util.Log.i("DualTouchInspection", "dispatch_block stage=$stage reason=$reason")
        }
    }
    private var lastInspectionTimingReportAt = -1_000L

    private enum class InspectionUse {
        SEARCH, REFRESH, APPROVAL, START, PAIRED, PAIRED_RECHECK, DRAG_PART,
        DIRECT, DIRECT_RECHECK, REPLICA, REPLICA_RECHECK, CAPTURE_RECHECK, EVENT_LAYOUT, EVENT_INPUT, IDLE, OTHER,
    }

    private enum class InspectionPhase { WINDOWS, APP_ROOT, OVERLAY_ROOT, TREE, WORK_AREA }

    private class InspectionTiming {
        var checkedWindows = 0
        var unavailableWindows = 0
        fun breakdown() = InspectionBreakdown(
            get(InspectionPhase.WINDOWS), get(InspectionPhase.APP_ROOT), get(InspectionPhase.OVERLAY_ROOT),
            get(InspectionPhase.TREE), checkedWindows, unavailableWindows,
        )
        private val elapsed = LongArray(InspectionPhase.values().size)
        fun add(phase: InspectionPhase, duration: Long) {
            elapsed[phase.ordinal] += duration
        }
        fun get(phase: InspectionPhase): Long = elapsed[phase.ordinal]
    }

    private inline fun <T> InspectionTiming?.measure(phase: InspectionPhase, block: () -> T): T {
        if (this == null) return block()
        val start = SystemClock.uptimeMillis()
        return try { block() } finally { add(phase, SystemClock.uptimeMillis() - start) }
    }

    private data class WindowObservation(val rows: List<ReadWindow>, val confirmedFocusGap: Boolean)

    private data class ReadEnvironment(
        val windows: List<ReadWindow>,
        val workArea: SplitWorkArea,
        val expired: Boolean,
        val deniedLayout: SafetyAssessment?,
        val confirmedFocusGap: Boolean,
    )

    private fun readWindowEnvironment(
        checkInputs: Boolean = true,
        running: Boolean = false,
        use: InspectionUse = InspectionUse.OTHER,
        describeBlockers: Boolean = false,
        refreshWindows: Boolean = false,
        approval: AppPairApproval? = approvedAppPair,
        thumbMode: Boolean = mode == MirrorMode.THUMB,
        attached: List<AttachedOverlay> = attachedOverlays(),
        timing: InspectionTiming? = if (inspectionDiagnosticsEnabled) InspectionTiming() else null,
        validUntil: Long = Long.MAX_VALUE,
        currentRevision: () -> Boolean = { true },
        active: () -> Boolean = { true },
    ): ReadEnvironment? {
        val started = SystemClock.uptimeMillis()
        val deadline = minOf(started + INSPECTION_BUDGET_MS, validUntil)
        var outcome = "exception"
        return try {
            val workArea = timing.measure(InspectionPhase.WORK_AREA) { splitWorkArea() }
            val (observed, confirmedFocusGap) = observeWindows(
                deadline, timing, checkInputs, refreshWindows, workArea, thumbMode, attached, active,
            )
            // Discovery, approval and manual start still verify the split. Once running,
            // unclassified windows contribute only their geometry, never an owner lookup.
            val layout = if (running) observed else {
                identifySamsungChrome(observed, workArea, deadline, timing, describeBlockers, active)
            }
            // Layout gates focus queries. The final assessment also requires all input checks.
            val plan = if (checkInputs && thumbMode) {
                planWindowInspection(layout.map { it.metadata }, packageName, workArea, approval,
                    describeBlockers, SystemClock.uptimeMillis() >= deadline, running = running)
            } else null
            val snapshot = if (!checkInputs || plan?.denied != null) layout else {
                val scans = plan?.applicationIndices ?: layout.indices.filter { layout[it].root != null }
                checkWindowInputs(layout, scans, thumbMode, deadline, timing, active, currentRevision)
            }
            val expired = SystemClock.uptimeMillis() >= deadline ||
                snapshot.any { it.metadata.inputInspection == InputInspection.TIME_BUDGET_EXCEEDED }
            outcome = if (expired) "timeout" else "complete"
            ReadEnvironment(snapshot, workArea, expired, plan?.denied, confirmedFocusGap)
        } catch (_: RuntimeException) {
            null
        } finally {
            if (timing != null && inspectionDiagnosticsEnabled) {
                val now = SystemClock.uptimeMillis()
                val total = now - started
                val timedOut = now >= deadline || outcome == "timeout"
                val phaseTiming = use != InspectionUse.OTHER && use != InspectionUse.IDLE
                if (phaseTiming || (timedOut && now - lastInspectionTimingReportAt >= 250L)) {
                    if (!phaseTiming) lastInspectionTimingReportAt = now
                    val windowsMs = timing.get(InspectionPhase.WINDOWS)
                    val appRootMs = timing.get(InspectionPhase.APP_ROOT)
                    val overlayRootMs = timing.get(InspectionPhase.OVERLAY_ROOT)
                    val treeMs = timing.get(InspectionPhase.TREE)
                    val workAreaMs = timing.get(InspectionPhase.WORK_AREA)
                    val otherMs = (total - windowsMs - appRootMs - overlayRootMs - treeMs - workAreaMs).coerceAtLeast(0L)
                    val stage = use.name.lowercase()
                    android.util.Log.i("DualTouchInspection",
                        "inspection total_ms=$total windows_ms=$windowsMs app_root_ms=$appRootMs overlay_root_ms=$overlayRootMs tree_ms=$treeMs work_area_ms=$workAreaMs other_ms=$otherMs outcome=$outcome stage=$stage")
                }
            }
        }
    }

    private inline fun readAppNode(
        deadline: Long,
        prefetch: Int,
        read: (Int) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        if (SystemClock.uptimeMillis() >= deadline) return null
        val node = read(prefetch)
        if (node != null || prefetch == 0 || SystemClock.uptimeMillis() >= deadline) return node
        return read(0)
    }

    private fun readTouchableRegion(window: AccessibilityWindowInfo, deadline: Long): List<ScreenRect>? {
        if (SystemClock.uptimeMillis() >= deadline) return null
        return try {
            val region = Region()
            window.getRegionInScreen(region)
            val iterator = RegionIterator(region)
            val rect = Rect()
            val parts = mutableListOf<ScreenRect>()
            while (iterator.next(rect)) {
                if (parts.size >= MAX_REGION_RECTS || SystemClock.uptimeMillis() >= deadline) return null
                parts.add(ScreenRect(rect.left, rect.top, rect.right, rect.bottom))
            }
            parts
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun List<AccessibilityWindowInfo>.needsInputFocusCheck(): Boolean =
        none { it.isFocused || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } &&
            count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } >= 2

    private fun observeWindows(
        deadline: Long,
        timing: InspectionTiming?,
        checkInputs: Boolean,
        refreshWindows: Boolean,
        workArea: SplitWorkArea,
        thumbMode: Boolean,
        attached: List<AttachedOverlay>,
        active: () -> Boolean,
    ): WindowObservation {
        check(active())
        val clearedForSearch = refreshWindows && runCatching { clearCache() }.getOrDefault(false)
        check(active())
        val initial = timing.measure(InspectionPhase.WINDOWS) { windows }
        val checkInputFocus = active() && thumbMode && initial.needsInputFocusCheck() &&
            SystemClock.uptimeMillis() < deadline
        val cacheCleared = checkInputFocus &&
            (clearedForSearch || runCatching { clearCache() }.getOrDefault(false))
        val current = if (active() && cacheCleared && !clearedForSearch) {
            timing.measure(InspectionPhase.WINDOWS) { windows }
        } else initial
        // Query the platform before reading any app root, so a locally focused
        // view cached during tree inspection cannot stand in for global input focus.
        val focusRead = if (active() && cacheCleared && current.needsInputFocusCheck() &&
            SystemClock.uptimeMillis() < deadline) {
            timing.measure(InspectionPhase.APP_ROOT) {
                runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            }
        } else null
        val focusNode = focusRead?.getOrNull()?.takeIf {
            it.isFocused && it.isVisibleToUser && !it.isEditable && !it.isPassword
        }
        // Read window identities and regions before querying input focus in any pane.
        val observed = current.map { window ->
            check(active())
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            val platformType = window.type
            val layer = when (platformType) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> WindowLayer.APPLICATION
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowLayer.INPUT_METHOD
                AccessibilityWindowInfo.TYPE_SYSTEM -> WindowLayer.SYSTEM
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> WindowLayer.ACCESSIBILITY
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowLayer.SPLIT_DIVIDER
                AccessibilityWindowInfo.TYPE_WINDOW_CONTROL -> WindowLayer.WINDOW_CONTROL
                else -> WindowLayer.OTHER
            }
            // Avoid IPC for package identities never used by either policy.
            // Keep every window in the geometry/obstruction snapshot.
            val budgetAvailable = SystemClock.uptimeMillis() < deadline
            val localOverlay = layer == WindowLayer.ACCESSIBILITY && isOwnOverlay(
                platformType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, window.id, window.displayId,
                current.count { it.id == window.id } == 1, attached,
            )
            val root = if (layer.requiresPackageIdentity() && !localOverlay && budgetAvailable) {
                timing.measure(if (layer == WindowLayer.APPLICATION) InspectionPhase.APP_ROOT else InspectionPhase.OVERLAY_ROOT) {
                    // A blocked window must never trigger descendant prefetch during identification.
                    window.getRoot(0)
                }
            } else null
            val verifiedRoot = root?.takeIf { it.windowId == window.id }
            val input = when {
                layer != WindowLayer.APPLICATION -> InputInspection.CLEAR
                verifiedRoot != null && isSensitiveInput(verifiedRoot) -> InputInspection.SENSITIVE
                !budgetAvailable || SystemClock.uptimeMillis() >= deadline -> InputInspection.TIME_BUDGET_EXCEEDED
                else -> InputInspection.UNAVAILABLE
            }
            ReadWindow(window, ObservedWindow(
                layer = layer,
                packageName = if (localOverlay) packageName else verifiedRoot?.packageName?.toString(),
                bounds = ScreenRect(bounds.left, bounds.top, bounds.right, bounds.bottom),
                displayId = window.displayId,
                focused = window.isFocused,
                windowId = window.id,
                inputInspection = input,
                zOrder = window.layer,
                pictureInPicture = window.isInPictureInPictureMode,
                touchableRegion = when (layer) {
                    WindowLayer.APPLICATION, WindowLayer.WINDOW_CONTROL, WindowLayer.OTHER, WindowLayer.SYSTEM ->
                        readTouchableRegion(window, deadline)
                    else -> null
                },
                platformType = platformType,
            ), root = verifiedRoot?.takeIf { checkInputs && layer == WindowLayer.APPLICATION })
        }
        val focused = focusNode?.packageName?.toString()?.let { focusedPackage ->
            AppPairPolicy.windowWithVerifiedInputFocus(
                observed.map { it.metadata }, focusNode.windowId, focusedPackage, workArea,
            )
        }
        if (focused == null) return WindowObservation(observed,
            confirmedFocusGap = focusRead?.isSuccess == true && focusRead.getOrNull() == null)
        return WindowObservation(observed.map { read ->
            if (read.metadata === focused) read.copy(metadata = focused.copy(focused = true)) else read
        }, confirmedFocusGap = false)
    }

    private fun checkWindowInputs(
        layout: List<ReadWindow>,
        order: List<Int>,
        thumbMode: Boolean,
        deadline: Long,
        timing: InspectionTiming?,
        active: () -> Boolean,
        currentRevision: () -> Boolean,
    ): List<ReadWindow> {
        val result = layout.toMutableList()
        for (index in order) {
            val read = layout[index]
            val root = read.root ?: continue
            if (read.metadata.inputInspection != InputInspection.UNAVAILABLE) continue
            // Keep the existing tree_ms diagnostics field for the evidence reader.
            val input = timing.measure(InspectionPhase.TREE) {
                if (thumbMode) {
                    if (timing != null) timing.checkedWindows++
                    inspectCoordinateInput(read.metadata, { active() && SystemClock.uptimeMillis() < deadline },
                        currentRevision) {
                        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
                            InputFocus(it.windowId, it.packageName?.toString(), it.isFocused, it.isEditable, it.isPassword)
                        }
                    }
                } else {
                    // Explicit developer experiments are confined to the two test packages.
                    inspectInputTree(
                        root,
                        isSensitive = ::isSensitiveInput,
                        shouldContinue = { active() && SystemClock.uptimeMillis() < deadline },
                        children = { node ->
                            val count = node.childCount
                            // Most nodes are leaves. Avoid creating a range, sequence and
                            // mapping closure for each node; never fetch unvisited children.
                            if (count == 0) emptyList<AccessibilityNodeInfo>().iterator()
                            else object : Iterator<AccessibilityNodeInfo?> {
                                private var nextChild = 0
                                override fun hasNext() = nextChild < count
                                override fun next(): AccessibilityNodeInfo? {
                                    val child = nextChild++
                                    return readAppNode(deadline, childPrefetch(child, count)) { node.getChild(child, it) }
                                }
                            }
                        },
                    )
                }
            }
            if (timing != null && input == InputInspection.UNAVAILABLE) timing.unavailableWindows++
            result[index] = read.copy(metadata = read.metadata.copy(inputInspection = input), root = null)
            if (input == InputInspection.SENSITIVE || input == InputInspection.TIME_BUDGET_EXCEEDED) break
        }
        return result
    }

    private fun isSensitiveInput(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || (node.isEditable && node.isFocused)

    private fun identifySamsungChrome(
        windows: List<ReadWindow>,
        workArea: SplitWorkArea,
        deadline: Long,
        timing: InspectionTiming?,
        describeBlockers: Boolean,
        active: () -> Boolean,
    ): List<ReadWindow> {
        if (!android.os.Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return windows
        val snapshot = windows.map { it.metadata }
        if (snapshot.none { it.layer == WindowLayer.OTHER && it.platformType == -1 }) return windows
        val apps = snapshot.filter { it.layer == WindowLayer.APPLICATION }
        if (apps.size < 2) return windows
        // Use the same pane candidates as the final safety assessment. Keep auxiliary windows in the snapshot.
        val targets = AppPairPolicy.splitAppWindows(apps, snapshot, workArea) ?: return windows
        // Window ownership and input checks share a single deadline.
        return windows.map { observed ->
            check(active())
            val window = observed.metadata
            if (window.layer != WindowLayer.OTHER || window.platformType != -1) return@map observed
            val resolved = window.resolveSamsungChrome(
                targets, workArea,
                uniqueId = snapshot.count { it.windowId == window.windowId } == 1,
                expired = SystemClock.uptimeMillis() >= deadline,
                describeBlockers = describeBlockers,
            ) {
                timing.measure(InspectionPhase.OVERLAY_ROOT) {
                    runCatching { observed.native.getRoot(0) }.getOrNull()?.let {
                        it.windowId to it.packageName?.toString()
                    }
                }
            }
            if (resolved === window) observed else observed.copy(metadata = resolved)
        }
    }

    private fun environmentAllowsInput(): Boolean =
        AppearanceSettings(this).accessibilityDisclosureAccepted &&
            getSystemService(PowerManager::class.java)?.isInteractive == true &&
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            touchExplorationEnabled() == false

    private fun touchExplorationEnabled(): Boolean? =
        getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled

    private fun inspectWindows(
        use: InspectionUse = InspectionUse.OTHER,
        deadline: Long = Long.MAX_VALUE,
        approval: AppPairApproval? = approvedAppPair,
        thumbMode: Boolean = mode == MirrorMode.THUMB,
        attached: List<AttachedOverlay> = attachedOverlays(),
        currentRevision: () -> Boolean = { true },
        active: () -> Boolean = { true },
    ): WindowInspection {
        if (thumbMode && approval == null) {
            return WindowInspection(SafetyAssessment(null, SafetyIssue.UNAPPROVED_PAIR), emptyList(), null)
        }
        val environment = readWindowEnvironment(use = use, validUntil = deadline, approval = approval,
            running = thumbMode,
            refreshWindows = use == InspectionUse.PAIRED || use == InspectionUse.REPLICA_RECHECK ||
                use == InspectionUse.PAIRED_RECHECK ||
                use == InspectionUse.CAPTURE_RECHECK,
            thumbMode = thumbMode, attached = attached, currentRevision = currentRevision, active = active)
            ?: return WindowInspection(SafetyAssessment(null, if (SystemClock.uptimeMillis() >= deadline) {
                SafetyIssue.TAP_DELIVERY_TIMEOUT
            } else SafetyIssue.INPUT_INSPECTION_INCOMPLETE), emptyList(), null)
        val (snapshots, workArea, expired) = environment
        val visible = snapshots.map { it.metadata }
        val assessed = environment.deniedLayout ?: if (thumbMode) {
            AppPairPolicy.verifyRunning(visible, packageName, workArea, approval, layoutOnly = false)
        } else {
            WindowSafetyPolicy.inspect(visible, packageName, workArea)
        }
        val assessment = WindowSafetyPolicy.enforceReadDeadline(assessed, expired)
        if (expired) return WindowInspection(assessment, emptyList(), null)
        return WindowInspection(assessment, snapshots, visible, safeTapInset, { overlay?.controlBounds() },
            verifiedReplicaLayout = thumbMode && use == InspectionUse.REPLICA && environment.deniedLayout == null,
            workArea = workArea, confirmedFocusGap = environment.confirmedFocusGap)
    }

    private fun inspectApprovedLayout(use: InspectionUse = InspectionUse.OTHER): SafetyAssessment =
        checkNotNull(readApprovedLayout(use, passive = false))

    // Only an idle menu transition can postpone a passive read. A real start,
    // calibration operation or dispatch never consumes a postponed result.
    private fun readApprovedLayout(
        use: InspectionUse,
        passive: Boolean,
        refreshWindows: Boolean = false,
    ): SafetyAssessment? {
        if (capturing) return SafetyAssessment(null, SafetyIssue.CAPTURE_UNAVAILABLE)
        val approval = approvedAppPair ?: return SafetyAssessment(null, SafetyIssue.UNAPPROVED_PAIR)
        val starting = passive && overlay?.isStartPending == true
        val running = thumbRunning && !starting
        val started = SystemClock.uptimeMillis()
        val timing = if (starting || inspectionDiagnosticsEnabled) InspectionTiming() else null
        val environment = readWindowEnvironment(
            checkInputs = false, running = running, use = when {
                starting -> InspectionUse.START
                passive -> InspectionUse.IDLE
                else -> use
            }, describeBlockers = starting, refreshWindows = refreshWindows, timing = timing,
        )
        val elapsed = SystemClock.uptimeMillis() - started
        if (environment == null) {
            return if (starting) failedConnectionRead(ConnectionStage.START, elapsed, elapsed >= INSPECTION_BUDGET_MS, timing?.breakdown())
            else SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        }
        val visible = environment.windows.map { it.metadata }
        val assessment = if (running) {
            AppPairPolicy.verifyRunning(visible, packageName, environment.workArea, approval, layoutOnly = true)
        } else {
            AppPairPolicy.verifyLayout(visible, packageName, environment.workArea, approval, describeBlockers = starting)
        }
        if (passive && !thumbRunning && !dispatching && !environment.expired &&
            (starting || SystemClock.uptimeMillis() < menuSettleUntil) &&
            (assessment.issue == SafetyIssue.ACCESSIBILITY_OVERLAY || assessment.issue == SafetyIssue.NO_FOCUSED_TARGET) &&
            mayAwaitMenuRemoval(visible, packageName, approval, environment.workArea, environment.confirmedFocusGap)) {
            // A pending manual start already performs a fresh, complete read after removal.
            if (!starting && !handler.hasCallbacks(menuLayoutCheck)) {
                handler.postAtTime(menuLayoutCheck, menuSettleUntil)
            }
            return null
        }
        val checked = WindowSafetyPolicy.enforceReadDeadline(assessment, environment.expired)
        return if (starting && !checked.allowed) {
            checked.withDiagnostics(ConnectionStage.START, visible, packageName, elapsed, environment.expired, timing?.breakdown())
        } else checked
    }

    private fun checkCaptureConditions(token: Long): Boolean {
        if (!dispatchGeneration.valid(token) || !armed || captureFaulted) return false
        if (!environmentAllowsInput()) {
            recordEnvironmentStop()
            return false
        }
        if ((thumbRunning || (mode != MirrorMode.THUMB && activeStarted)) && !session.active(SystemClock.uptimeMillis())) {
            expireInputSession()
            return false
        }
        return true
    }

    private fun setCapture(enabled: Boolean, edges: List<ScreenRect> = emptyList()): Boolean {
        if (captureFaulted) return false
        if (!enabled) {
            postTapRefreshAt = null
            postPairRefresh.clear()
        }
        if (enabled && stopNotice != null) clearStopNotice()
        if (enabled && (gestureFlight.pending || !checkCaptureConditions(dispatchGeneration.current()))) return false
        if (enabled && capturing && captureEdges != edges) {
            if (tapStart != null) {
                stop(WindowSafetyPolicy.message(SafetyIssue.TAP_OBSTRUCTED))
                return false
            }
            // The current contact keeps its masks through UP. Even after CANCEL,
            // a queued DOWN from the previous layout cannot start a new contact.
            if (contact != null && !pinEdges(edges)) return false
            captureStartedAt = SystemClock.uptimeMillis()
        }
        captureEdges = if (enabled) edges else emptyList()
        if (capturing == enabled) return true
        return try {
            val info = checkNotNull(serviceInfo)
            if (enabled && !session.active(SystemClock.uptimeMillis())) {
                expireInputSession()
                return false
            }
            info.setMotionEventSources(if (enabled) InputDevice.SOURCE_TOUCHSCREEN else 0)
            // The framework can begin accepting a new touch before the binder call returns.
            val startTime = if (enabled) SystemClock.uptimeMillis() else 0L
            serviceInfo = info
            capturing = enabled
            if (enabled && mode == MirrorMode.THUMB) indicator.prepare(preferences.showTouchIndicator)
            if (!enabled) contact = null
            tapStart = null
            captureStartedAt = startTime
            if (isProbePair()) {
                // Only session transitions for the two developer probes. Never record user touches.
                android.util.Log.i("DualTouchProbeQA", "capture=" + enabled + " uptime_ms=" + SystemClock.uptimeMillis())
            }
            true
        } catch (_: RuntimeException) {
            failCapture()
            false
        }
    }

    private fun failCapture() {
        captureFaulted = true
        capturing = false
        // If the framework still owns touch capture, request a service shutdown before removing the UI.
        try { disableSelf() } catch (_: RuntimeException) { /* User can disable it in Settings. */ }
        stop("접근성 입력 상태를 변경할 수 없습니다.")
        statusText = "OFF: 접근성 입력 오류. 시스템 설정에서 서비스를 다시 활성화해 주세요."
    }

    override fun onDestroy() {
        searchWorker?.looper?.quitSafely()
        searchWorker = null
        stop("서비스 해제", notifyUser = false)
        clearGestureWatchdog()
        gestureFlight.reset()
        removeScreenOffReceiver()
        current = null
        super.onDestroy()
    }
}

