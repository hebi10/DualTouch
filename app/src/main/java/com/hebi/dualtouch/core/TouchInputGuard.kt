package com.hebi.dualtouch.core

import kotlin.math.abs

/** One clock for an unsent gesture, including callbacks, quiet time and the single recheck. */
internal class DispatchBudget(
    private val startedAt: Long, durationMs: Long,
    private val settleLimitMs: Long = MAX_SETTLE_MS,
) {
    val deadline = startedAt + durationMs
    private companion object {
        const val MAX_SETTLE_MS = 64L
        const val RECHECK_RESERVE_MS = 128L
        const val SCROLL_QUIET_MS = 112L
        const val SCROLL_SETTLE_LIMIT_MS = 144L
        const val SCROLL_READ_RESERVE_MS = 200L
    }

    // A late focus burst starts a new quiet interval, never a new delivery deadline.
    // When time is short, drain queued callbacks without adding another wait.
    fun settleAfterChange(now: Long): DispatchBudget {
        val remaining = deadline - now
        // A slow first read must not spend the last available frames waiting.
        val wait = (remaining - RECHECK_RESERVE_MS).coerceIn(0L, MAX_SETTLE_MS)
        return DispatchBudget(now, remaining, wait)
    }

    // The first read can lose a child while focus moves to the direct pane.
    // Only an unsent replica may spend its one recheck on that incomplete tree.
    fun retryIncompleteReplica(
        issue: SafetyIssue, layoutVerified: Boolean, recheck: Boolean, now: Long,
    ): DispatchBudget? {
        if (recheck || !layoutVerified || issue != SafetyIssue.INPUT_INSPECTION_INCOMPLETE ||
            now < startedAt || now >= deadline) return null
        return settleAfterChange(now)
    }

    fun snapshot(generation: DispatchGeneration, now: Long): DispatchSnapshot? =
        if (startedAt >= 0L && now >= startedAt && now < deadline) generation.snapshot(deadline) else null

    // Timers cannot send input. Query live Android permission and window state
    // when the actual inspection starts, and again at submission.
    fun replicaStep(generation: DispatchGeneration, token: Long, sessionEnd: Long?, now: Long,
                    checkAt: Long, draining: Boolean): ReplicaStep = when {
        !generation.valid(token) -> ReplicaStep.CANCELED
        sessionEnd != null && now >= sessionEnd -> ReplicaStep.EXPIRE_SESSION
        now >= deadline -> ReplicaStep.TIMEOUT
        now < checkAt -> ReplicaStep.WAIT
        draining -> ReplicaStep.DRAIN
        else -> ReplicaStep.INSPECT
    }

    // Scheduling never changes the original deadline or authorizes a gesture.
    fun replicaReadAt(
        generation: DispatchGeneration, awaitingFocus: Boolean = false, settlingScroll: Boolean = false,
    ): Long {
        if (settlingScroll) {
            // A scroll may publish several updates after UP. Only the single recheck
            // waits for these, preserving the last 200 ms for verification and handoff.
            val limit = (deadline - startedAt - SCROLL_READ_RESERVE_MS).coerceIn(0L, SCROLL_SETTLE_LIMIT_MS)
            return nextWindowCheckAt(generation, quietMs = SCROLL_QUIET_MS, maxWaitMs = limit)
        }
        if (!awaitingFocus) return nextWindowCheckAt(generation, quietMs = 32L, maxWaitMs = settleLimitMs)
        // Immediately querying both roots while WindowManager is switching panes
        // can block delivery of the focus updates that would invalidate that read.
        // Leave at least 372 ms of the 500 ms clock for both reads and submission.
        return minOf(deadline, maxOf(startedAt + 96L,
            nextWindowCheckAt(generation, quietMs = 32L, maxWaitMs = 128L)))
    }

    fun nextWindowCheckAt(generation: DispatchGeneration, quietMs: Long, maxWaitMs: Long): Long =
        minOf(deadline, generation.nextWindowCheckAt(startedAt, quietMs, maxWaitMs))
}

/** Main looper only. A window event may consume the pending handoff to run
 * its one full reinspection instead of a layout read followed by a second read.
 * The original posted callback then does nothing. Neither path grants input.
 */
internal class ReplicaHandoff {
    // Only the service thread mutates these fields. The read worker can check
    // cancellation between framework calls, never approve or dispatch a tap.
    @Volatile private var inFlight: DispatchSnapshot? = null
    private var pending: DispatchSnapshot? = null
    private var inspect: (() -> Unit)? = null

    val reading: Boolean get() = inFlight != null

    fun beginRead(snapshot: DispatchSnapshot): Boolean {
        if (inFlight != null || pending != null) return false
        inFlight = snapshot
        return true
    }

    fun reading(snapshot: DispatchSnapshot) = inFlight === snapshot

    fun finishRead(snapshot: DispatchSnapshot, generation: DispatchGeneration, now: Long,
                   recheck: Boolean): ReplicaResult {
        if (!reading(snapshot)) return ReplicaResult.DISCARD
        inFlight = null
        return when {
            !generation.valid(snapshot.token) -> ReplicaResult.DISCARD
            now >= snapshot.deadline -> ReplicaResult.TIMEOUT
            generation.valid(snapshot, now) -> ReplicaResult.CURRENT
            recheck -> ReplicaResult.CHANGED
            else -> ReplicaResult.RECHECK
        }
    }

    fun cancel() {
        inFlight = null
        pending = null
        inspect = null
    }

    fun queue(snapshot: DispatchSnapshot, inspectAgain: () -> Unit) {
        pending = snapshot
        inspect = inspectAgain
    }

    fun claim(snapshot: DispatchSnapshot): Boolean {
        if (pending !== snapshot) return false
        pending = null
        inspect = null
        return true
    }

    fun recheckChanged(generation: DispatchGeneration, now: Long, enqueue: (() -> Unit) -> Unit = { it() }): Boolean {
        val snapshot = pending ?: return false
        val freshRead = inspect ?: return false
        if (!generation.valid(snapshot.token) || now >= snapshot.deadline ||
            generation.valid(snapshot, now) || !claim(snapshot)) return false
        // Claim now. Read once behind the callbacks already in the main queue.
        // The posted read must check its token and the original deadline again.
        enqueue(freshRead)
        return true
    }
}

internal enum class ReplicaResult { DISCARD, TIMEOUT, CURRENT, RECHECK, CHANGED }

internal enum class ReplicaStep { CANCELED, EXPIRE_SESSION, TIMEOUT, WAIT, DRAIN, INSPECT }

internal enum class DispatchPermission {
    ALLOWED,
    BLOCKED,
    EXPIRED;

    companion object {
        fun resolve(eligible: Boolean, deadline: Long, now: Long): DispatchPermission = when {
            !eligible || deadline <= 0L -> BLOCKED
            now >= deadline -> EXPIRED
            else -> ALLOWED
        }
    }
}

internal enum class TapProgress(val interruptionNotice: String) {
    CHECKING_DIRECT("직접 탭을 보내지 않았습니다."),
    PAIRED_SUBMITTED("두 창에 함께 요청한 입력 결과를 확인해 주세요."),
    DIRECT_SUBMITTED("직접 탭 결과를 확인해 주세요. 자동 탭은 보내지 않았습니다."),
    DIRECT_COMPLETED("직접 탭 전송은 끝났습니다. 자동 탭은 보내지 않았습니다."),
    REPLICA_SUBMITTED("직접 탭 전송은 끝났습니다. 자동 탭 결과는 상대 앱에서 확인해 주세요."),
}

// A paired drag can complete and restore capture before the apps finish redrawing.
// Keep the first idle check eligible for the same one-time timeout handling as a tap.
internal class PostPairRefresh {
    private var restoredAt: Long? = null

    fun restored(step: TapProgress?, now: Long) {
        restoredAt = now.takeIf { step == TapProgress.PAIRED_SUBMITTED }
    }

    fun clear() { restoredAt = null }

    fun take(now: Long, budget: Long): Boolean {
        val start = restoredAt ?: return false
        clear()
        return now >= start && now - start < budget
    }
}

internal enum class ContactStart { ACCEPT, SKIP_STALE, STOP }

// A DOWN queued before the latest exclusion change must never use the new layout.
// A fresh touch can still start once the same idle pair has been verified again.
internal fun checkContactStart(
    downAt: Long, sampledAt: Long, captureStartedAt: Long, overlapping: Boolean, idleThumb: Boolean,
): ContactStart = when {
    overlapping || downAt < 0L || sampledAt < downAt -> ContactStart.STOP
    downAt >= captureStartedAt -> ContactStart.ACCEPT
    idleThumb -> ContactStart.SKIP_STALE
    else -> ContactStart.STOP
}

// Only a rejected contact before submission is local to that contact. Never
// treat an in-flight, partially delivered or unconfirmed gesture as a miss.
internal fun TapProgress?.canSkipBlockedContact(dispatching: Boolean, gesturePending: Boolean): Boolean =
    !gesturePending && if (dispatching) this == TapProgress.CHECKING_DIRECT else this == null

// Only the success callback has a completed step. A new capture check receives
// no step, so another timeout always suspends input. Never retry a gesture.
internal fun TapProgress?.canRecheckCapture(issue: SafetyIssue, capturing: Boolean, running: Boolean) =
    this == TapProgress.PAIRED_SUBMITTED && issue == SafetyIssue.INPUT_INSPECTION_TIMEOUT &&
        !capturing && running

// A missing focus flag can only suspend listening. An external or unresolved
// global focus result must never take the same path as a confirmed empty lookup.
internal fun SafetyIssue.canRecheckFocusGap(
    pair: WindowPair?, windows: List<ObservedWindow>?, controller: String, confirmedAbsent: Boolean,
): Boolean {
    if (this != SafetyIssue.NO_FOCUSED_TARGET || !confirmedAbsent || pair == null || windows == null) return false
    val apps = windows.filter { it.layer == WindowLayer.APPLICATION }
    if (apps.size != 2 || listOf(pair.left, pair.right).any { pane ->
            apps.singleOrNull { it.windowId == pane.windowId }?.let {
                it.packageName == pane.packageName && it.displayId == pane.displayId &&
                    it.bounds == pane.bounds && it.verifiedTouchableRegion != null
            } != true
        }) return false
    return windows.all { window ->
        !window.focused && !window.pictureInPicture && window.bounds.isValid &&
            window.displayId == pair.left.displayId &&
            window.inputInspection != InputInspection.SENSITIVE &&
            window.inputInspection != InputInspection.TIME_BUDGET_EXCEEDED && when (window.layer) {
                WindowLayer.APPLICATION, WindowLayer.SPLIT_DIVIDER -> true
                WindowLayer.SYSTEM -> !window.blocksSystemInput(apps)
                WindowLayer.ACCESSIBILITY -> window.packageName == controller
                WindowLayer.WINDOW_CONTROL, WindowLayer.OTHER -> window.isOutsideOrBehind(apps)
                WindowLayer.INPUT_METHOD -> false
            }
    }
}

// Even success returns a hold reason, never permission to resume a run.
internal fun SafetyAssessment.afterFocusGap(expected: WindowPair?): SafetyIssue = when {
    allowed && pair == expected -> SafetyIssue.TEMPORARY_INTERRUPTION
    allowed -> SafetyIssue.PAIR_CHANGED
    issue.canRetrySamePair() -> SafetyIssue.NO_FOCUSED_TARGET
    else -> issue
}

// An inconsistent idle snapshot can request a new read with capture off. It
// never authorizes a tap or a change to the approved pane identities.
internal fun SafetyIssue.canRefreshIdlePair(
    pair: WindowPair?, windows: List<ObservedWindow>?, controller: String,
    extraReason: ExtraAppWindowBlockReason? = null,
): Boolean {
    val partial = this == SafetyIssue.MISSING_PAIR
    val duplicate = this == SafetyIssue.EXTRA_APPLICATION_WINDOWS
    if ((!partial && !duplicate) || pair == null || windows == null) return false
    // No Z-order or touchable region may be inferred for an absent pane.
    val panes = listOf(pair.left, pair.right).map {
        ObservedWindow(WindowLayer.APPLICATION, it.packageName, it.bounds, it.displayId, windowId = it.windowId)
    }
    val seenIds = mutableSetOf<Int>()
    val verifiedIds = mutableSetOf<Int>()
    var appRows = 0
    var unidentifiedRows = 0
    var dividerCount = 0
    var dividerOverlap = false
    for (w in windows) {
        if (w.pictureInPicture || w.displayId != pair.left.displayId ||
            w.inputInspection == InputInspection.SENSITIVE ||
            w.inputInspection == InputInspection.TIME_BUDGET_EXCEEDED) return false
        if (w.layer == WindowLayer.APPLICATION) {
            appRows++
            val ownerPending = w.packageName.isNullOrBlank() && w.inputInspection == InputInspection.UNAVAILABLE
            val expected = panes.firstOrNull { it.windowId == w.windowId }
            if (expected == null) {
                // A known third app or an additional focused window revokes this
                // recovery. One unresolved row may only request a new inspection.
                if (!duplicate || extraReason != ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED ||
                    !ownerPending || w.focused || !w.bounds.isValid || ++unidentifiedRows > 1) return false
                continue
            }
            if (w.windowId < 0 || w.bounds != expected.bounds ||
                (!ownerPending && w.packageName != expected.packageName)) return false
            if (!ownerPending) verifiedIds.add(w.windowId)
            if (!seenIds.add(w.windowId) && partial) return false
        } else {
            if (w.focused || !w.bounds.isValid) return false
            when (w.layer) {
                WindowLayer.SYSTEM -> if (w.blocksSystemInput(panes)) return false
                WindowLayer.ACCESSIBILITY -> if (w.packageName != controller) return false
                WindowLayer.SPLIT_DIVIDER -> {
                    if (++dividerCount > 1) return false
                    dividerOverlap = panes.any { it.bounds.overlaps(w.bounds) }
                }
                WindowLayer.WINDOW_CONTROL, WindowLayer.OTHER -> {
                    val region = w.verifiedTouchableRegion ?: return false
                    if (panes.any { pane -> region.any { it.overlaps(pane.bounds) } }) return false
                }
                else -> return false
            }
        }
    }
    // The platform can report a divider overlapping the approved layout while
    // one pane is briefly missing. Only a verified surviving pane and a single
    // unfocused divider can request a read in this state. The fresh read still
    // has to confirm both approved panes and the actual split geometry.
    if (unidentifiedRows > 0) {
        // Both original identities and the standard divider must be present.
        // Keep capture off until the full read verifies the same approval.
        return appRows == 3 && verifiedIds.size == 2 && dividerCount == 1
    }
    if (dividerOverlap && (!partial || seenIds.size != 1 || verifiedIds.size != 1)) return false
    return if (partial) seenIds.size < 2 else appRows > 2 && seenIds.size == 2
}

internal enum class TapRejection(val notice: String) {
    INTERRUPTED("터치가 이어지지 않아 중지했습니다."),
    SCROLL("스크롤이 감지되어 중지했습니다."),
    LONG_PRESS("길게 누르기가 감지되어 중지했습니다."),
}

internal data class TapStart(
    val point: TapPoint,
    val downTime: Long,
    val eventTime: Long,
) {
    fun rejection(current: TapPoint, currentDownTime: Long, currentEventTime: Long,
                  touchSlop: Int, maxDurationMs: Long): TapRejection? = when {
        currentDownTime != downTime || currentEventTime < eventTime -> TapRejection.INTERRUPTED
        abs(current.x - point.x) > touchSlop || abs(current.y - point.y) > touchSlop -> TapRejection.SCROLL
        currentEventTime - downTime > maxDurationMs -> TapRejection.LONG_PRESS
        else -> null
    }
}

/** A stopped logical session does not release an Android gesture still in flight. */
internal class GestureFlight {
    private var nextId = 0L
    private var currentId: Long? = null
    var expired = false
        private set
    val pending: Boolean get() = currentId != null
    val blockingIssue: SafetyIssue?
        get() = when {
            expired -> SafetyIssue.INPUT_RECOVERY_REQUIRED
            pending -> SafetyIssue.INPUT_FINISHING
            else -> null
        }

    fun begin(): Long? {
        if (pending) return null
        expired = false
        nextId += 1
        currentId = nextId
        return nextId
    }

    fun complete(id: Long): Boolean {
        if (id != currentId) return false
        currentId = null
        expired = false
        return true
    }

    fun expire(id: Long): Boolean {
        if (id != currentId || expired) return false
        expired = true
        return true
    }

    fun reset() {
        currentId = null
        expired = false
    }
}
