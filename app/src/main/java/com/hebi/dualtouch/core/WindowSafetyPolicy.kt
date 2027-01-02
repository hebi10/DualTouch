package com.hebi.dualtouch.core

import kotlin.math.max
import kotlin.math.min

internal fun ScreenRect.intersection(other: ScreenRect): ScreenRect? {
    if (!overlaps(other)) return null
    return ScreenRect(max(left, other.left), max(top, other.top),
        min(right, other.right), min(bottom, other.bottom))
}

private fun ScreenRect.insetBy(pixels: Int) =
    ScreenRect(left + pixels, top + pixels, right - pixels, bottom - pixels)

internal fun List<ScreenRect>.envelope() = ScreenRect(
    minOf { it.left }, minOf { it.top }, maxOf { it.right }, maxOf { it.bottom },
)

internal fun SplitWorkArea.launcherInterior() = usable.insetBy(2 * tolerancePx)

internal fun ScreenRect.isCoveredBy(region: List<ScreenRect>): Boolean {
    forEachGap(region) { return false }
    return true
}

// Between consecutive rectangle edges, the contributing rectangles never change.
// Report just the exposed pieces, even when a single lower window spans both panes.
private inline fun ScreenRect.forEachGap(region: List<ScreenRect>, visit: (ScreenRect) -> Unit) {
    val fragments = region.mapNotNull { intersection(it) }
    if (this in fragments) return
    if (fragments.isEmpty()) return visit(this)
    val edges = (fragments.flatMap { listOf(it.left, it.right) } + left + right).distinct().sorted()
    val byTop = fragments.sortedBy { it.top }
    for ((start, end) in edges.zipWithNext()) {
        var coveredTo = top
        for (fragment in byTop) {
            if (fragment.left > start || fragment.right < end) continue
            if (fragment.top > coveredTo) visit(ScreenRect(start, coveredTo, end, fragment.top))
            coveredTo = max(coveredTo, fragment.bottom)
            if (coveredTo == bottom) break
        }
        if (coveredTo < bottom) visit(ScreenRect(start, coveredTo, end, bottom))
    }
}

// This can only remove a layout obstruction. The full regions remain excluded from input.
internal fun SplitWorkArea.matchesSplitHandles(
    panes: List<ObservedWindow>, handles: List<ObservedWindow>, windows: List<ObservedWindow>,
    pairedPlayStrips: Boolean = false,
): Boolean {
    if (panes.size != 2 || handles.size !in 1..2 || display.intersection(usable) != usable) return false
    val ordered = panes.sortedBy { it.bounds.left }
    if (!supports(ordered[0].bounds, ordered[1].bounds, SplitOrientation.HORIZONTAL)) return false
    // A focus handoff can leave one grip or vertically stagger the two. Only
    // the independently proven pair of Play strips in THIS read permits that.
    val first = handles.first()
    val handoff = pairedPlayStrips && first.layer == WindowLayer.WINDOW_CONTROL
    if (handles.size == 1 && !handoff) return false
    if (handles.any { it.layer != first.layer || it.bounds.width != first.bounds.width ||
            it.bounds.height != first.bounds.height }) return false
    val coveredPanes = if (handles.size == 2) ordered else ordered.filter { it.bounds.overlaps(first.bounds) }
    if (coveredPanes.size != handles.size) return false

    val inset = tolerancePx // 24dp, rounded down just like the existing edge checks
    val slack = inset / 12 // 2dp
    return coveredPanes.zip(handles.sortedBy { it.bounds.left }).all { (pane, handle) ->
        val box = handle.bounds
        val visible = pane.bounds.intersection(usable) ?: return@all false
        val app = pane.verifiedTouchableRegion ?: return@all false
        if (pane.displayId != 0 || handle.displayId != 0 || pane.pictureInPicture ||
            handle.focused || handle.pictureInPicture || handle.zOrder <= pane.zOrder ||
            pane.windowId < 0 || handle.windowId < 0 ||
            windows.count { it.windowId == pane.windowId } != 1 ||
            windows.count { it.windowId == handle.windowId } != 1 ||
            handle.verifiedTouchableRegion?.singleOrNull() != box
        ) return@all false
        if (box.intersection(visible) != box) {
            // A right-side camera must not hide a separately verified Play strip
            // above or below it. Neither the strip nor the cutout can receive input.
            if (handle.layer != WindowLayer.APPLICATION || box.right <= usable.right ||
                box.intersection(pane.bounds) != box || edgeTapArea?.intersection(box) != box ||
                cutoutBounds.none { it.right == display.right } || cutoutBounds.any { it.overlaps(box) }
            ) return@all false
        }

        val inner = visible.insetBy(2 * inset)
        if (!inner.isValid) return@all false
        when (handle.layer) {
            WindowLayer.WINDOW_CONTROL -> {
                // Detached grip (about 95 x 25dp), at most one per pane.
                val below = inner.copy(top = max(inner.top, box.bottom))
                handle.platformType == 7 && (handoff || box.top == first.bounds.top) &&
                    box.width in (4 * inset - slack)..(4 * inset) && box.width <= visible.width / 3 &&
                    box.height in inset..(inset + slack) &&
                    box.left > visible.left && box.right < visible.right && (handoff || box.top > visible.top) &&
                    box.bottom - visible.top <= min(4 * inset, visible.height / 8) &&
                    below.isValid && app.any { it.overlaps(below) }
            }
            WindowLayer.APPLICATION -> {
                // The two Play strips can slide independently. Every pixel
                // must already be outside the pane's safe input rectangle.
                handle.platformType == 1 && handle.packageName == PLAY_STORE_PACKAGE &&
                    box.right == pane.bounds.right && box.width in (inset - slack)..inset &&
                    box.height in (4 * inset - slack)..(4 * inset + slack) &&
                    box.top > visible.top && box.bottom < visible.bottom &&
                    app.any { it.overlaps(inner) }
            }
            else -> false
        }
    }
}

enum class WindowLayer {
    APPLICATION,
    INPUT_METHOD,
    SYSTEM,
    ACCESSIBILITY,
    SPLIT_DIVIDER,
    WINDOW_CONTROL,
    OTHER,
}

// Read application and accessibility overlay owners first. Narrow OEM chrome
// identification is a separate, bounded pass; all windows remain in the snapshot.
internal fun WindowLayer.requiresPackageIdentity(): Boolean =
    this == WindowLayer.APPLICATION || this == WindowLayer.ACCESSIBILITY

// The geometry check rounds down, so it can never exclude more than the actual tap guard.
internal const val SAFE_TAP_INSET_DP = 24
internal const val PLAY_STORE_PACKAGE = "com.android.vending"
internal const val SAMSUNG_GAME_BOOSTER_PACKAGE = "com.samsung.android.game.gametools"
internal const val SAMSUNG_GESTURE_PACKAGE = "com.samsung.android.sidegesturepad"
internal const val SAMSUNG_LAUNCHER_PACKAGE = "com.sec.android.app.launcher"

enum class SamsungWindowBlockReason {
    UNCLASSIFIED_TYPE_UNSUPPORTED,
    DISPLAY_UNSUPPORTED,
    WINDOW_ID_UNAVAILABLE,
    FOCUSED,
    PICTURE_IN_PICTURE,
    WINDOW_TOUCH_REGION_UNVERIFIED,
    OWNER_LOOKUP_TIMEOUT,
    OWNER_LOOKUP_SKIPPED_BEHIND_WINDOW,
    OWNER_LOOKUP_BLOCKED_BY_LAYER,
    OWNER_UNAVAILABLE,
    OWNER_WINDOW_MISMATCH,
    OWNER_NOT_RECOGNIZED,
    TARGET_CONFIGURATION_UNVERIFIED,
    TARGET_TOUCH_REGION_UNVERIFIED,
    NOT_BEHIND_TARGETS,
    NOT_OUTER_GESTURE_STRIP,
    NOT_GAME_BOOSTER_HANDLE,
}

data class ObservedWindow(
    val layer: WindowLayer,
    val packageName: String?,
    val bounds: ScreenRect,
    val displayId: Int = 0,
    val focused: Boolean = false,
    val windowId: Int = -1,
    val inputInspection: InputInspection = InputInspection.CLEAR,
    val zOrder: Int = 0,
    val pictureInPicture: Boolean = false,
    val touchableRegion: List<ScreenRect>? = null,
    val platformType: Int? = null,
    val samsungChromeOwner: Boolean = false,
    val samsungCheckFailure: SamsungWindowBlockReason? = null,
) {
    // Android reports the bounding rectangle of the touchable region. Only a complete
    // region from the same window snapshot can prove that pixels inside it are clear.
    internal val verifiedTouchableRegion: List<ScreenRect>? = touchableRegion?.takeIf { rects ->
        bounds.isValid && rects.isNotEmpty() && rects.all { it.isValid } && rects.envelope() == bounds
    }

    internal fun isOutsideOrBehind(targets: List<ObservedWindow>): Boolean {
        if (focused || targets.any { it.displayId != displayId }) return false
        val region = verifiedTouchableRegion ?: return false
        return region.all { part ->
            targets.none { it.bounds.overlaps(part) } || targets.any { target ->
                target.zOrder > zOrder && target.verifiedTouchableRegion?.let { part.isCoveredBy(it) } == true
            }
        }
    }

    internal fun blocksSystemInput(targets: List<ObservedWindow>): Boolean {
        if (layer != WindowLayer.SYSTEM) return false
        if (focused || pictureInPicture || !bounds.isValid) return true
        return targets.any { pane ->
            val overlap = bounds.intersection(pane.bounds) ?: return@any false
            val limit = pane.bounds.width.toLong() * pane.bounds.height / 5
            // Keep the existing rule for thin system bars. Every actual tap must still
            // clear isTapUnobstructed, including pixels within small system windows.
            if (overlap.width.toLong() * overlap.height < limit) return@any false
            val parts = verifiedTouchableRegion ?: return@any true
            if (displayId != pane.displayId) return@any true
            val fragments = parts.mapNotNull { it.intersection(pane.bounds) }
            if (fragments.isEmpty()) return@any false
            val appRegion = pane.verifiedTouchableRegion ?: return@any true
            when {
                zOrder == pane.zOrder -> true
                zOrder < pane.zOrder -> fragments.any { !it.isCoveredBy(appRegion) }
                // Sum every piece together. Overlap, if ever reported, counts conservatively.
                else -> fragments.sumOf { it.width.toLong() * it.height } >= limit
            }
        }
    }

    // Only local, unfocused, unclassified Samsung chrome with complete geometry
    // can qualify. Ownership alone never authorizes a tap.
    internal fun samsungCandidateBlockReason(): SamsungWindowBlockReason? = when {
        layer != WindowLayer.OTHER || platformType != -1 -> SamsungWindowBlockReason.UNCLASSIFIED_TYPE_UNSUPPORTED
        displayId != 0 -> SamsungWindowBlockReason.DISPLAY_UNSUPPORTED
        windowId < 0 -> SamsungWindowBlockReason.WINDOW_ID_UNAVAILABLE
        focused -> SamsungWindowBlockReason.FOCUSED
        pictureInPicture -> SamsungWindowBlockReason.PICTURE_IN_PICTURE
        verifiedTouchableRegion == null -> SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED
        else -> null
    }

    internal fun isOuterGestureStrip(workArea: SplitWorkArea): Boolean {
        val display = workArea.display
        val tolerance = workArea.tolerancePx
        if (!display.isValid || tolerance <= 0 || !bounds.isValid) return false
        val maxWidth = min(2 * tolerance, display.width / 12)
        if (bounds.left < display.left || bounds.right > display.right ||
            bounds.top < display.top || bounds.bottom > display.bottom) return false
        if (bounds.width <= maxWidth && bounds.height >= bounds.width &&
            (bounds.left <= display.left + tolerance || bounds.right >= display.right - tolerance)) return true
        // Some Samsung snapshots group both outer strips into one display-wide window.
        // No inner fragment is permitted. The owner and every gesture pixel are still checked.
        val parts = verifiedTouchableRegion ?: return false
        return bounds.left <= display.left + tolerance && bounds.right >= display.right - tolerance &&
            parts.all { part ->
                part.height >= part.width &&
                    (part.right <= display.left + maxWidth || part.left >= display.right - maxWidth)
            }
    }

    // The service supplies only the ID and package from the root of this exact
    // window. A display label obtained after a failed search cannot authorize it.
    internal fun resolveSamsungChrome(
        targets: List<ObservedWindow>,
        workArea: SplitWorkArea,
        uniqueId: Boolean,
        expired: Boolean,
        describeBlockers: Boolean,
        readOwner: () -> Pair<Int, String?>?,
    ): ObservedWindow {
        fun rejected(reason: SamsungWindowBlockReason) =
            if (describeBlockers) copy(samsungCheckFailure = reason) else this

        samsungCandidateBlockReason()?.let { return rejected(it) }
        if (!uniqueId) return rejected(SamsungWindowBlockReason.WINDOW_ID_UNAVAILABLE)
        if (expired) return rejected(SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT)
        samsungOwnerLookupGeometryIssue(targets, workArea)?.let { return rejected(it) }

        val (id, owner) = readOwner() ?: return rejected(SamsungWindowBlockReason.OWNER_UNAVAILABLE)
        if (id != windowId) return rejected(SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH)
        if (owner.isNullOrBlank()) return rejected(SamsungWindowBlockReason.OWNER_UNAVAILABLE)
        if (owner != SAMSUNG_GESTURE_PACKAGE && owner != SAMSUNG_LAUNCHER_PACKAGE &&
            owner != SAMSUNG_GAME_BOOSTER_PACKAGE) {
            return rejected(SamsungWindowBlockReason.OWNER_NOT_RECOGNIZED)
        }
        return copy(packageName = owner, samsungChromeOwner = true)
    }

    internal fun samsungOwnerLookupGeometryIssue(
        targets: List<ObservedWindow>,
        workArea: SplitWorkArea,
    ): SamsungWindowBlockReason? = when {
        isOuterGestureStrip(workArea) -> null
        isOutsideOrBehind(targets) -> SamsungWindowBlockReason.OWNER_LOOKUP_SKIPPED_BEHIND_WINDOW
        targets.any { it.verifiedTouchableRegion == null } -> SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED
        !launcherLeavesSafeInput(targets, workArea) -> SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER
        else -> null
    }

    internal fun isBenignSamsungChrome(
        targets: List<ObservedWindow>, workArea: SplitWorkArea, windows: List<ObservedWindow>,
    ): Boolean = samsungChromeOwner && samsungChromeBlockReason(targets, workArea, windows) == null

    internal fun samsungChromeBlockReason(
        targets: List<ObservedWindow>,
        workArea: SplitWorkArea,
        windows: List<ObservedWindow>,
    ): SamsungWindowBlockReason? {
        samsungCandidateBlockReason()?.let { return it }
        samsungCheckFailure?.let { return it }
        if (!samsungChromeOwner) return SamsungWindowBlockReason.OWNER_UNAVAILABLE
        if (targets.size != 2 || targets.any { it.displayId != displayId }) {
            return SamsungWindowBlockReason.TARGET_CONFIGURATION_UNVERIFIED
        }
        if (targets.any { it.verifiedTouchableRegion == null }) {
            return SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED
        }
        return when (packageName) {
            SAMSUNG_GAME_BOOSTER_PACKAGE ->
                SamsungWindowBlockReason.NOT_GAME_BOOSTER_HANDLE.takeUnless {
                    // An expanded panel can be split across individually narrow windows.
                    windows.count { it.samsungChromeOwner && it.packageName == SAMSUNG_GAME_BOOSTER_PACKAGE } == 1 &&
                        isGameBoosterHandle(targets, workArea)
                }
            SAMSUNG_GESTURE_PACKAGE ->
                SamsungWindowBlockReason.NOT_OUTER_GESTURE_STRIP.takeUnless { isOuterGestureStrip(workArea) }
            SAMSUNG_LAUNCHER_PACKAGE ->
                SamsungWindowBlockReason.NOT_BEHIND_TARGETS.takeUnless { launcherLeavesSafeInput(targets, workArea) }
            else -> SamsungWindowBlockReason.OWNER_NOT_RECOGNIZED
        }
    }

    // A collapsed side shortcut may sit a few pixels away from the edge.
    // Its entire hit box must stay in the outer 48dp. Pin it even where it
    // extends beyond the normal 24dp tap inset.
    private fun isGameBoosterHandle(targets: List<ObservedWindow>, workArea: SplitWorkArea): Boolean {
        val inset = workArea.tolerancePx
        if (!isOuterGestureStrip(workArea) || verifiedTouchableRegion?.singleOrNull() != bounds ||
            workArea.display.intersection(workArea.usable) != workArea.usable) return false
        val (left, right) = targets.sortedBy { it.bounds.left }
        if (!workArea.supports(left.bounds, right.bounds, SplitOrientation.HORIZONTAL) ||
            left.packageName.isNullOrBlank() || left.packageName != right.packageName ||
            targets.count { it.focused } != 1) return false
        val pane = when {
            bounds.right <= workArea.display.left + 2 * inset -> left
            bounds.left >= workArea.display.right - 2 * inset -> right
            else -> return false
        }
        if (zOrder <= pane.zOrder || bounds.intersection(pane.bounds) != bounds ||
            bounds.height > min(6 * inset, pane.bounds.height / 4)) return false
        return targets.all { app ->
            val visible = app.bounds.intersection(workArea.usable) ?: return@all false
            val inner = visible.insetBy(2 * inset)
            app.windowId != windowId && inner.isValid && app.verifiedTouchableRegion?.any { it.overlaps(inner) } == true
        }
    }

    // A Fold taskbar can be above both panes. Owner lookup and acceptance must
    // use the same proof. This does not authorize the owner or any individual tap.
    private fun launcherLeavesSafeInput(targets: List<ObservedWindow>, workArea: SplitWorkArea): Boolean {
        val region = verifiedTouchableRegion ?: return false
        if (targets.size != 2 || targets.any { it.displayId != displayId || it.windowId == windowId }) return false
        val inset = workArea.tolerancePx
        val interior = workArea.launcherInterior()
        if (inset <= 0 || !interior.isValid || workArea.display.intersection(bounds) != bounds ||
            workArea.display.intersection(workArea.usable) != workArea.usable) return false

        // The window can have separate fragments on either side of the split.
        // Only the SAME screen edge touching both apps qualifies. Opposite
        // gesture strips or an unrelated fragment cannot exempt another edge.
        val sharedEdges = sharedLauncherEdges(targets, workArea.display, interior, inset, region)
        return targets.all { pane ->
            if (pane.zOrder > zOrder) return@all true
            val app = pane.verifiedTouchableRegion ?: return@all false
            val safe = pane.bounds.insetBy(inset)
            if (!safe.isValid || app.none { it.overlaps(safe) }) return@all false

            // A central popup may punch a hole in the app region. Reject even
            // one central pixel, independently of app hit testing or ownership.
            region.none { part ->
                val overlap = part.intersection(pane.bounds) ?: return@none false
                if (overlap.overlaps(interior)) return@none true
                val tappable = overlap.intersection(safe) ?: return@none false
                // Pair discovery may proceed, but clearAt still rejects all
                // covered input, including the exact pixel sent to Android.
                app.any { rect ->
                    val covered = rect.intersection(tappable)
                    covered != null && !covered.isCoveredBy(sharedEdges)
                }
            }
        }
    }

    private fun sharedLauncherEdges(
        targets: List<ObservedWindow>,
        display: ScreenRect,
        interior: ScreenRect,
        inset: Int,
        region: List<ScreenRect>,
    ): List<ScreenRect> {
        val apps = targets.map { pane ->
            if (zOrder <= pane.zOrder) return emptyList()
            val app = pane.verifiedTouchableRegion ?: return emptyList()
            val safe = pane.bounds.insetBy(inset)
            val inner = safe.intersection(interior) ?: return emptyList()
            if (app.none { it.overlaps(inner) }) return emptyList()
            safe to app
        }
        val edges = listOf(display.copy(bottom = interior.top), display.copy(top = interior.bottom),
            display.copy(right = interior.left), display.copy(left = interior.right))
        return edges.flatMap { edge ->
            val bands = apps.map { (safe, app) ->
                val span = if (edge.width == display.width) edge.copy(left = safe.left, right = safe.right)
                    else edge.copy(top = safe.top, bottom = safe.bottom)
                app.mapNotNull { it.intersection(span) }
            }
            if (bands.all { band -> band.any { hit -> region.any { it.overlaps(hit) } } }) {
                listOf(edge)
            } else {
                // A single continuous strip may end inside the second pane's
                // side margin. Only that strip qualifies, never an isolated dot.
                region.mapNotNull { it.intersection(edge) }.filter { strip ->
                    apps.all { (_, app) -> app.any { it.overlaps(strip) } } &&
                        bands.any { band -> band.any { it.overlaps(strip) } }
                }
            }
        }
    }

    internal fun windowControlBlock(
        targets: List<ObservedWindow>, workArea: SplitWorkArea, windows: List<ObservedWindow>,
        diagnosticPair: WindowPair? = null, pairedPlayStrips: Boolean = false,
    ): WindowControlBlock? {
        val region = verifiedTouchableRegion ?: return WindowControlBlock(WindowControlBlockReason.CONTROL_REGION)
        if (focused) return WindowControlBlock(WindowControlBlockReason.FOCUSED)
        if (pictureInPicture) return WindowControlBlock(WindowControlBlockReason.PICTURE_IN_PICTURE)
        for (target in targets) {
            val overlap = region.mapNotNull { it.intersection(target.bounds) }
            if (overlap.isEmpty()) continue
            if (zOrder == target.zOrder) return WindowControlBlock(WindowControlBlockReason.EQUAL_LAYER)
            val app = target.verifiedTouchableRegion ?: return WindowControlBlock(WindowControlBlockReason.APP_REGION)
            if (zOrder < target.zOrder) {
                if (overlap.any { !it.isCoveredBy(app) }) return WindowControlBlock(WindowControlBlockReason.EXPOSED_BEHIND)
                continue
            }
            if (windowId < 0 || windows.count { it.windowId == windowId } != 1) {
                return WindowControlBlock(WindowControlBlockReason.IDENTITY)
            }
            // Android may report the full app region underneath a system handle.
            // Bound all pieces together so a menu cannot qualify as several small handles.
            val visible = target.bounds.intersection(workArea.usable)
                ?: return WindowControlBlock(WindowControlBlockReason.NO_INTERIOR)
            val inset = workArea.tolerancePx
            val inner = visible.insetBy(2 * inset)
            if (inset <= 0 || !inner.isValid || app.none { it.overlaps(inner) }) {
                return WindowControlBlock(WindowControlBlockReason.NO_INTERIOR)
            }
            // System-bar pixels and disjoint strips outside the 24dp tap area
            // stay excluded at capture but cannot turn a handle into a menu.
            val tappable = target.bounds.insetBy(inset)
            val covered = overlap.mapNotNull { it.intersection(visible) }.filter { it.overlaps(tappable) }
            if (covered.isEmpty()) continue
            val box = covered.envelope()
            if (box.isCompactEdgeHandle(visible, inset)) continue
            if (box.top > visible.top && workArea.matchesSplitHandles(
                    targets, windows.filter { it.layer == WindowLayer.WINDOW_CONTROL }, windows, pairedPlayStrips,
                )) continue
            // A single continuous caption can occupy the top edge.
            if (box.top == visible.top && box.width == visible.width && box.height <= 2 * inset &&
                box.isCoveredBy(covered)) continue
            val limit = min(2 * inset + inset / 3, visible.height / 8)
            val mismatch = pairedCaptionMismatch(target, visible, box, targets, workArea, windows, limit) ?: continue
            val reason = if (covered.any { it.overlaps(inner) }) WindowControlBlockReason.INTERIOR
                else WindowControlBlockReason.NOT_EDGE_HANDLE
            return WindowControlBlock(reason, diagnosticPair?.let {
                CaptionDiagnostic(mismatch, it.areaOf(target), box.width, box.height, 2 * inset, limit)
            })
        }
        return null
    }

    private fun pairedCaptionMismatch(
        target: ObservedWindow, visible: ScreenRect, box: ScreenRect, targets: List<ObservedWindow>,
        workArea: SplitWorkArea, windows: List<ObservedWindow>, limit: Int,
    ): CaptionMismatch? {
        // Extra room up to 56dp only for matching, continuous captions at the
        // shared top of a side-by-side split. The full strips stay excluded.
        val inset = workArea.tolerancePx
        if (box.top != visible.top) return CaptionMismatch.NOT_AT_TOP
        if (box.left != visible.left || box.right != visible.right) return CaptionMismatch.PARTIAL_WIDTH
        if (box.height > limit) return CaptionMismatch.TOO_TALL
        if (bounds.left != visible.left || bounds.right != visible.right) return CaptionMismatch.SIDE_BOUNDS
        if (bounds.top < workArea.display.top) return CaptionMismatch.ABOVE_DISPLAY
        if (bounds.bottom != box.bottom) return CaptionMismatch.EXTENDS_BELOW
        if (verifiedTouchableRegion?.let { bounds.isCoveredBy(it) } != true) return CaptionMismatch.NOT_SOLID
        val peer = targets.singleOrNull { it !== target && it.displayId == displayId }
            ?: return CaptionMismatch.MISSING_PEER
        val (left, right) = if (target.bounds.left < peer.bounds.left) {
            target.bounds to peer.bounds
        } else {
            peer.bounds to target.bounds
        }
        if (!workArea.supports(left, right, SplitOrientation.HORIZONTAL)) return CaptionMismatch.NOT_SIDE_BY_SIDE
        val peerVisible = peer.bounds.intersection(workArea.usable) ?: return CaptionMismatch.MISSING_PEER
        if (peerVisible.top != visible.top) return CaptionMismatch.PANE_TOP
        if (box.height > peerVisible.height / 8) return CaptionMismatch.PEER_HEIGHT

        fun hasInteriorBelowCaption(pane: ObservedWindow, area: ScreenRect): Boolean {
            val inner = area.insetBy(2 * inset)
            val open = inner.copy(top = max(inner.top, box.bottom))
            return open.isValid && pane.verifiedTouchableRegion?.any { it.overlaps(open) } == true
        }
        if (!hasInteriorBelowCaption(target, visible)) return CaptionMismatch.NO_SPACE
        if (!hasInteriorBelowCaption(peer, peerVisible)) return CaptionMismatch.NO_PEER_SPACE

        val covering = windows.filter { it.layer == WindowLayer.WINDOW_CONTROL && it.displayId == displayId &&
            (it.bounds.overlaps(visible) || it.bounds.overlaps(peerVisible)) }
        if (covering.size != 2) return CaptionMismatch.CONTROL_COUNT
        val other = covering.singleOrNull { it !== this } ?: return CaptionMismatch.CONTROL_COUNT
        if (other.focused) return CaptionMismatch.PEER_FOCUSED
        if (other.pictureInPicture) return CaptionMismatch.PEER_PIP
        if (other.zOrder <= peer.zOrder) return CaptionMismatch.PEER_LAYER
        if (other.windowId < 0 || windows.count { it.windowId == other.windowId } != 1) return CaptionMismatch.PEER_ID
        if (other.bounds.left != peerVisible.left || other.bounds.right != peerVisible.right) return CaptionMismatch.PEER_WIDTH
        if (other.bounds.top != bounds.top) return CaptionMismatch.PEER_TOP
        if (other.bounds.bottom != bounds.bottom) return CaptionMismatch.PEER_BOTTOM
        val otherRegion = other.verifiedTouchableRegion ?: return CaptionMismatch.PEER_REGION
        if (!other.bounds.isCoveredBy(otherRegion)) return CaptionMismatch.PEER_NOT_SOLID
        return null
    }

    private fun ScreenRect.isCompactEdgeHandle(pane: ScreenRect, tolerancePx: Int): Boolean {
        // The display's split-layout tolerance represents 24 dp.
        val thickness = 2 * tolerancePx
        val length = 6 * tolerancePx
        val horizontal = width <= min(length, pane.width / 3) && height <= thickness &&
            (bottom <= pane.top + thickness || top >= pane.bottom - thickness)
        val vertical = height <= min(length, pane.height / 3) && width <= thickness &&
            (right <= pane.left + thickness || left >= pane.right - thickness)
        return horizontal || vertical
    }
}

enum class WindowControlBlockReason(val issue: SafetyIssue = SafetyIssue.BLOCKING_WINDOW_CONTROL) {
    CONTROL_REGION(SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE),
    APP_REGION(SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE),
    FOCUSED, PICTURE_IN_PICTURE, EQUAL_LAYER, EXPOSED_BEHIND, IDENTITY, NO_INTERIOR, INTERIOR, NOT_EDGE_HANDLE,
}

enum class SafetyIssue {
    NONE,
    MISSING_PAIR,
    EXTRA_APPLICATION_WINDOWS,
    NOT_SPLIT_LAYOUT,
    SPLIT_DIVIDER_MISMATCH,
    PICTURE_IN_PICTURE,
    OTHER_APPLICATION,
    DIFFERENT_DISPLAY,
    UNSUPPORTED_DISPLAY,
    NO_FOCUSED_TARGET,
    KEYBOARD,
    ACCESSIBILITY_OVERLAY,
    COVERED_BY_SYSTEM,
    TEMPORARY_INTERRUPTION,
    BLOCKING_WINDOW_CONTROL,
    WINDOW_CONTROL_AREA_UNAVAILABLE,
    UNKNOWN_WINDOW,
    UNAPPROVED_PAIR,
    PAIR_CHANGED,
    PROTECTED_APP,
    CONTROLLER_AS_TARGET,
    SENSITIVE_INPUT,
    APPROVAL_SCREEN_CHANGED,
    INPUT_INSPECTION_INCOMPLETE,
    TAP_OBSTRUCTED,
    TAP_DELIVERY_TIMEOUT,
    TAP_HELD,
    INPUT_FINISHING,
    INPUT_RECOVERY_REQUIRED,
    CAPTURE_UNAVAILABLE,
    TOUCH_EXPLORATION_ENABLED,
    INPUT_INSPECTION_TIMEOUT,
}

// Check the original location as well as the exact integer pixel submitted to Android.
internal fun TapPoint.gesturePixel() = TapPoint(Math.round(x).toFloat(), Math.round(y).toFloat())

data class WindowTap(val window: WindowSnapshot, val point: TapPoint)

/** Counts for the current error panel. No window or app identifiers are exposed. */
data class ExtraAppWindowDetails(
    val reportedWindowCount: Int,
    val knownAppCount: Int,
    val unidentifiedWindowCount: Int,
    val reason: ExtraAppWindowBlockReason? = null,
)

enum class ExtraAppWindowBlockReason {
    WINDOW_IDENTITY_UNVERIFIED,
    FOCUS_UNVERIFIED,
    NO_SPLIT_CANDIDATE,
    MULTIPLE_SPLIT_CANDIDATES,
    FOCUSED_WINDOW_OUTSIDE_PAIR,
    UNRELATED_APP_WINDOW,
    AUXILIARY_TOUCH_REGION_UNVERIFIED,
    AUXILIARY_NOT_BEHIND_PANES,
    AUXILIARY_TOUCH_AREA_EXPOSED,
}

enum class BlockedWindowArea { LEFT, RIGHT, TOP, BOTTOM, BOTH, OUTSIDE, UNDETERMINED }

enum class BlockedWindowLayerRelation { BEHIND, EQUAL, AHEAD }

data class SamsungPaneLayer(
    val area: BlockedWindowArea,
    val relation: BlockedWindowLayerRelation,
    val touchOverlap: Boolean? = null,
    val reachesInterior: Boolean? = null,
)

/** Local UI snapshot. No title, coordinates, window ID, or node content. */
data class BlockedWindowDetail(
    val platformType: Int?,
    val packageName: String?,
    val area: BlockedWindowArea,
    val samsungReason: SamsungWindowBlockReason? = null,
    val unrelatedAppWindow: Boolean = false,
    val atOrAboveSplitPane: Boolean = false,
    val samsungPaneLayers: List<SamsungPaneLayer> = emptyList(),
    val samsungOwnerVerified: Boolean = false,
    val controlReason: WindowControlBlockReason? = null,
    val caption: CaptionDiagnostic? = null,
    val overlaps: List<PaneOverlap> = emptyList(),
    val focusedOutsidePair: Boolean = false,
)

data class BlockedWindowsDetails(val totalCount: Int, val windows: List<BlockedWindowDetail>) {
    companion object {
        internal const val MAX_ROWS = 6
    }
}

data class SafetyAssessment(
    val pair: WindowPair?,
    val issue: SafetyIssue,
    val extraAppWindows: ExtraAppWindowDetails? = null,
    val blockedWindows: BlockedWindowsDetails? = null,
    val diagnostics: ConnectionDiagnostics? = null,
    // Transient window geometry only. Never retain touch samples or node content.
    val excludedEdges: List<ScreenRect> = emptyList(),
) {
    val allowed: Boolean get() = issue == SafetyIssue.NONE && pair != null
}

internal enum class CaptureTarget { THUMB, OBSTRUCTED, APP }

internal fun TapPoint.captureTarget(edges: List<ScreenRect>, thumbDown: Boolean): CaptureTarget = when {
    // Opening DualTouch's own visible control never forwards a tap to either app.
    thumbDown -> CaptureTarget.THUMB
    onExcludedEdge(edges) -> CaptureTarget.OBSTRUCTED
    else -> CaptureTarget.APP
}

internal fun TapPoint.onExcludedEdge(edges: List<ScreenRect>): Boolean {
    if (edges.isEmpty()) return false
    val pixel = gesturePixel()
    return edges.any { it.contains(x, y) || it.contains(pixel.x, pixel.y) }
}

object WindowSafetyPolicy {
    // Pin verified controls and auxiliary overlaps. A disappearing edge cannot
    // turn a covered DOWN into a new app tap when the finger is released.
    internal fun acceptedPair(
        pair: WindowPair, apps: List<ObservedWindow>, windows: List<ObservedWindow>,
        runningArea: SplitWorkArea? = null, tapArea: SplitWorkArea? = null,
    ): SafetyAssessment {
        // Only after approval. Keep the actual regions in the snapshot for hit testing,
        // and pin their intersections for the contact even if an overlay disappears.
        val masks = mutableListOf<ScreenRect>()
        if (runningArea != null) {
            val covers = windows.filter { it.layer == WindowLayer.OTHER }
            if (covers.any { it.focused }) return SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET)
            if (covers.any { it.pictureInPicture }) return SafetyAssessment(null, SafetyIssue.PICTURE_IN_PICTURE)
            if (covers.any { it.displayId != pair.left.displayId }) {
                return SafetyAssessment(null, SafetyIssue.DIFFERENT_DISPLAY)
            }
            if (covers.any { it.windowId == pair.left.windowId || it.windowId == pair.right.windowId }) {
                return SafetyAssessment(null, SafetyIssue.PAIR_CHANGED)
            }
            if (covers.isNotEmpty() && (covers.any { it.verifiedTouchableRegion == null } ||
                    apps.any { it.verifiedTouchableRegion == null })) {
                // Do not defer an unknown hit region like a slow focus read during handoff.
                return SafetyAssessment(null, SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE)
            }
            for (pane in apps) {
                // Apply the system popup limit to all exposed fragments together.
                val first = masks.size
                for (cover in covers) {
                    // A side gesture strip can intercept input even below the app layer.
                    val coveredBy = if (cover.zOrder < pane.zOrder && !cover.isOuterGestureStrip(runningArea)) {
                        requireNotNull(pane.verifiedTouchableRegion)
                    } else emptyList()
                    for (part in requireNotNull(cover.verifiedTouchableRegion)) {
                        val overlap = part.intersection(pane.bounds) ?: continue
                        overlap.forEachGap(coveredBy) { gap ->
                            masks.add(gap)
                            if (masks.size > MAX_CONTACT_EXCLUSIONS) {
                                return SafetyAssessment(null, SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE)
                            }
                        }
                    }
                }
                val area = masks.subList(first, masks.size).sumOf { it.width.toLong() * it.height }
                if (area >= pane.bounds.width.toLong() * pane.bounds.height / 5) {
                    return SafetyAssessment(null, SafetyIssue.TAP_OBSTRUCTED)
                }
            }
        }
        // START and subsequent reads must pin even transient bars and mandatory
        // gestures. An immersive transition must not expose the app under an old DOWN.
        val edgeTapArea = tapArea?.edgeTapArea
        if (tapArea != null) masks.addAll(tapArea.cutoutBounds)
        if (tapArea != null && edgeTapArea != null) {
            for (pane in apps) {
                pane.bounds.forEachGap(listOf(edgeTapArea)) { masks.add(it) }
                // A gap at DOWN stays unavailable even if a lower system window
                // disappears. Without region evidence keep the original 24dp inset.
                val region = pane.verifiedTouchableRegion
                    ?: listOfNotNull(pane.bounds.insetBy(tapArea.tolerancePx).takeIf { it.isValid })
                pane.bounds.forEachGap(region) { masks.add(it) }
            }
            // The running check above already pins outer strips at every layer.
            // The first DOWN uses the START snapshot, before any running check.
            if (runningArea == null) {
                for (cover in windows) {
                    if (cover.layer != WindowLayer.OTHER || !cover.isOuterGestureStrip(tapArea)) continue
                    val region = cover.verifiedTouchableRegion
                        ?: return SafetyAssessment(null, SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE)
                    for (pane in apps) {
                        if (pane.displayId == cover.displayId) {
                            region.mapNotNullTo(masks) { it.intersection(pane.bounds) }
                        }
                    }
                }
            }
        }
        val edges = windows.filter {
            it.layer == WindowLayer.WINDOW_CONTROL ||
                (edgeTapArea != null && (it.layer == WindowLayer.SYSTEM || it.layer == WindowLayer.SPLIT_DIVIDER)) ||
                (it.layer == WindowLayer.APPLICATION && it !in apps) ||
                (runningArea == null && it.samsungChromeOwner && (it.packageName == SAMSUNG_LAUNCHER_PACKAGE ||
                    it.packageName == SAMSUNG_GAME_BOOSTER_PACKAGE))
        }.flatMapTo(masks) { cover ->
            apps.filter { it.displayId == cover.displayId && it.zOrder <= cover.zOrder }.flatMap { pane ->
                val region = cover.verifiedTouchableRegion ?: when (cover.layer) {
                    WindowLayer.SYSTEM, WindowLayer.SPLIT_DIVIDER -> listOf(cover.bounds)
                    else -> emptyList()
                }
                region.mapNotNull { it.intersection(pane.bounds) }
            }
        }.distinct().sortedWith(compareBy({ it.top }, { it.left }, { it.bottom }, { it.right }))
        if (edges.size > MAX_CONTACT_EXCLUSIONS) {
            return SafetyAssessment(null, SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE)
        }
        return SafetyAssessment(pair, SafetyIssue.NONE, excludedEdges = edges)
    }

    // A completed tree traversal does not authorize input after the complete
    // window-read budget has elapsed. Preserve actual unsafe/incomplete
    // reasons rather than labeling them as retryable timeout failures.
    internal fun enforceReadDeadline(assessment: SafetyAssessment, expired: Boolean): SafetyAssessment =
        if (expired && assessment.allowed) SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_TIMEOUT)
        else assessment

    private val allowedPackages = setOf(TestPackages.LEFT, TestPackages.RIGHT)

    fun inspect(
        windows: List<ObservedWindow>,
        controllerPackage: String,
        workArea: SplitWorkArea,
    ): SafetyAssessment {
        val applications = windows.filter { it.layer == WindowLayer.APPLICATION }
        if (applications.size != 2 ||
            applications.any { it.packageName !in allowedPackages }
        ) {
            return SafetyAssessment(null, SafetyIssue.OTHER_APPLICATION)
        }

        if (applications.any { it.pictureInPicture }) {
            return SafetyAssessment(null, SafetyIssue.PICTURE_IN_PICTURE)
        }
        inputIssue(applications)?.let { return SafetyAssessment(null, it) }

        val candidates = applications.map {
            WindowSnapshot(
                packageName = it.packageName ?: return SafetyAssessment(
                    null, SafetyIssue.OTHER_APPLICATION
                ),
                bounds = it.bounds,
                displayId = it.displayId,
                windowId = it.windowId,
            )
        }
        val displays = applications.map { it.displayId }.toSet()
        if (displays.size != 1) return SafetyAssessment(null, SafetyIssue.DIFFERENT_DISPLAY)
        if (displays.single() != 0) {
            return SafetyAssessment(null, SafetyIssue.UNSUPPORTED_DISPLAY)
        }

        val dividers = windows.filter { it.layer == WindowLayer.SPLIT_DIVIDER && it.displayId == 0 }
        if (dividers.size > 1) return SafetyAssessment(null, SafetyIssue.SPLIT_DIVIDER_MISMATCH)
        val pair = WindowPairResolver.resolve(candidates, dividers.singleOrNull()?.bounds, workArea)
            ?: return SafetyAssessment(null, if (dividers.isEmpty()) {
                SafetyIssue.NOT_SPLIT_LAYOUT
            } else {
                SafetyIssue.SPLIT_DIVIDER_MISMATCH
            })

        if (applications.none { it.focused }) {
            return SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET)
        }
        if (windows.any { it.layer == WindowLayer.INPUT_METHOD }) {
            return SafetyAssessment(null, SafetyIssue.KEYBOARD)
        }
        if (windows.any {
                it.layer == WindowLayer.ACCESSIBILITY &&
                    it.packageName != controllerPackage
            }
        ) {
            return SafetyAssessment(null, SafetyIssue.ACCESSIBILITY_OVERLAY)
        }
        if (windows.any { it.layer == WindowLayer.OTHER && !it.isOutsideOrBehind(applications) &&
                !it.isBenignSamsungChrome(applications, workArea, windows) }) {
            return SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW)
        }
        if (windows.any { it.blocksSystemInput(applications) }) {
            return SafetyAssessment(null, SafetyIssue.COVERED_BY_SYSTEM)
        }
        for (window in windows) {
            if (window.layer != WindowLayer.WINDOW_CONTROL || window.displayId != pair.left.displayId) continue
            window.windowControlBlock(applications, workArea, windows)?.let { return SafetyAssessment(null, it.reason.issue) }
        }
        return acceptedPair(pair, applications, windows)
    }

    fun inputIssue(applications: List<ObservedWindow>): SafetyIssue? = when {
        applications.any { it.inputInspection == InputInspection.SENSITIVE } -> SafetyIssue.SENSITIVE_INPUT
        applications.any { it.inputInspection == InputInspection.TIME_BUDGET_EXCEEDED } -> SafetyIssue.INPUT_INSPECTION_TIMEOUT
        applications.any { it.inputInspection == InputInspection.UNAVAILABLE } -> SafetyIssue.INPUT_INSPECTION_INCOMPLETE
        else -> null
    }

    fun isTapUnobstructed(
        tap: WindowTap, windows: List<ObservedWindow>, inset: Float = 0f,
        excludedAtCapture: List<ScreenRect> = emptyList(),
    ): Boolean = prepareHitTest(tap.window, windows, inset, excludedAtCapture)?.invoke(tap.point) == true

    // The returned predicate belongs to this one inspection. Never retain it
    // across a window change, a recheck or a continued gesture.
    internal fun prepareHitTest(
        window: WindowSnapshot, windows: List<ObservedWindow>, inset: Float,
        excludedAtCapture: List<ScreenRect>,
    ): ((TapPoint) -> Boolean)? {
        val target = windows.singleOrNull {
            it.layer == WindowLayer.APPLICATION && it.windowId == window.windowId &&
                it.displayId == window.displayId && it.packageName == window.packageName &&
                it.bounds == window.bounds
        } ?: return null
        val region = target.verifiedTouchableRegion
        if (target.touchableRegion != null && region == null) return null
        val blocked = ArrayList<ScreenRect>(excludedAtCapture)
        for (other in windows) {
            if (other === target || other.displayId != target.displayId) continue
            // Samsung gesture strips remain excluded even behind the app.
            val gesture = other.samsungChromeOwner && other.packageName == SAMSUNG_GESTURE_PACKAGE
            if (!gesture && other.zOrder < target.zOrder) continue
            val parts = other.verifiedTouchableRegion
            if (parts != null) {
                blocked.addAll(parts)
            } else {
                if (gesture || other.layer == WindowLayer.WINDOW_CONTROL || other.layer == WindowLayer.OTHER ||
                    !other.bounds.isValid) return null
                blocked.add(other.bounds)
            }
        }
        fun clearAt(p: TapPoint) = target.bounds.contains(p.x, p.y, inset) &&
            (region == null || region.any { it.contains(p.x, p.y) }) &&
            blocked.none { it.contains(p.x, p.y) }
        return { point ->
            val pixel = point.gesturePixel()
            point.x.isFinite() && point.y.isFinite() && clearAt(point) && (pixel == point || clearAt(pixel))
        }
    }

    fun message(issue: SafetyIssue): String = when (issue) {
        SafetyIssue.NONE -> "두 테스트 창을 확인했습니다."
        SafetyIssue.MISSING_PAIR -> "앱 창 두 개를 확인할 수 없습니다. Android에서 좌우 또는 상하로 두 앱 창을 열어 주세요."
        SafetyIssue.EXTRA_APPLICATION_WINDOWS ->
            "사용할 분할 창 두 개를 확인하지 못했습니다. 분할 화면을 다시 연 뒤 검색해 주세요."
        SafetyIssue.NOT_SPLIT_LAYOUT -> "시스템 분할선이 없고 두 창이 화면을 채우지 않습니다. 팝업 대신 Android 분할 화면으로 열어 주세요."
        SafetyIssue.SPLIT_DIVIDER_MISMATCH -> "Android가 보고한 분할선이 두 앱 사이에 없거나 여러 개입니다. 분할 화면을 다시 설정해 주세요."
        SafetyIssue.PICTURE_IN_PICTURE -> "작은 동영상 창(PiP)을 닫고 다시 검색해 주세요."
        SafetyIssue.OTHER_APPLICATION -> "Test Left와 Test Right 두 창만 열어주세요."
        SafetyIssue.DIFFERENT_DISPLAY -> "두 앱이 같은 디스플레이에 있어야 합니다."
        SafetyIssue.UNSUPPORTED_DISPLAY -> "기본 화면에서 좌우 또는 상하로 분할한 앱 창만 지원합니다."
        SafetyIssue.NO_FOCUSED_TARGET ->
            "Android가 두 분할 앱 중 입력을 받을 창을 확인하지 못했습니다. 열린 팝업이 사라진 뒤 분할 앱 한쪽 화면을 직접 누르고 다시 연결해 주세요."
        SafetyIssue.KEYBOARD -> "키보드가 열려 있습니다. 닫은 뒤 다시 시도해 주세요."
        SafetyIssue.ACCESSIBILITY_OVERLAY -> "다른 접근성 오버레이가 있어 중지합니다."
        SafetyIssue.COVERED_BY_SYSTEM -> "시스템 팝업이 표시되어 입력을 중지합니다."
        SafetyIssue.TEMPORARY_INTERRUPTION ->
            "두 앱 연결 유지 중입니다. 화면을 확인한 뒤 ‘연결 후 실행’을 눌러 주세요."
        SafetyIssue.BLOCKING_WINDOW_CONTROL ->
            "시스템 창 조절 영역이 앱과 겹칩니다. 조절 메뉴가 열려 있으면 닫고 다시 검색해 주세요."
        SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE ->
            "분할 앱의 입력 영역을 확인하지 못했습니다. 화면이 안정되면 다시 검색해 주세요."
        SafetyIssue.UNKNOWN_WINDOW -> "알 수 없는 창이 감지되어 입력을 중지합니다."
        SafetyIssue.UNAPPROVED_PAIR -> "먼저 분할 화면의 앱 두 개를 직접 연결해 주세요."
        SafetyIssue.PAIR_CHANGED -> "연결한 앱이나 창 위치·크기가 바뀌었습니다. 현재 분할 화면에서 앱 두 개를 다시 연결해 주세요."
        SafetyIssue.PROTECTED_APP -> "시스템·보안·금융 앱은 연결할 수 없습니다."
        SafetyIssue.CONTROLLER_AS_TARGET ->
            "DualTouch 화면 대신 터치를 동기화할 다른 앱을 열어 주세요. DualTouch는 플로팅 버튼으로 조작합니다."
        SafetyIssue.SENSITIVE_INPUT -> "선택한 창에서 비밀번호나 활성 입력 칸이 감지되어 중지합니다."
        SafetyIssue.APPROVAL_SCREEN_CHANGED -> "승인 중 화면이 바뀌었습니다. 스크롤이나 영상 재생을 멈춘 뒤 다시 검색하고 방향을 선택해 주세요."
        SafetyIssue.INPUT_INSPECTION_INCOMPLETE -> "창이나 입력 포커스를 확인할 수 없습니다. 화면이 열린 뒤 다시 검색해 주세요."
        SafetyIssue.TAP_OBSTRUCTED -> "터치 위치가 다른 창에 가려졌거나 앱의 입력 영역을 벗어났습니다."
        SafetyIssue.TAP_DELIVERY_TIMEOUT -> "탭 전송 시간이 초과되어 입력을 중지했습니다. 두 앱의 상태를 확인해 주세요."
        SafetyIssue.TAP_HELD -> "길게 눌러 입력을 중지했습니다. 두 앱 모두 탭하지 않았습니다."
        SafetyIssue.INPUT_FINISHING -> "Android가 이전 터치를 처리 중입니다. 잠시 뒤 다시 실행해 주세요."
        SafetyIssue.INPUT_RECOVERY_REQUIRED -> "이전 터치의 종료를 확인하지 못했습니다. 시스템 접근성 서비스를 껐다 켜고 다시 연결해 주세요."
        SafetyIssue.TOUCH_EXPLORATION_ENABLED -> "화면 읽기 서비스의 터치 탐색이 켜져 있습니다. 필요하면 시스템 접근성 설정에서 터치 탐색 상태를 확인해 주세요."
        SafetyIssue.CAPTURE_UNAVAILABLE -> "접근성 입력을 준비할 수 없습니다. 서비스 권한·화면 잠금·다른 접근성 기능을 확인해 주세요."
        SafetyIssue.INPUT_INSPECTION_TIMEOUT -> "창과 입력 포커스 확인 시간이 초과되었습니다. 화면이 안정되면 다시 검색해 주세요."
    }
}

enum class InputInspection { CLEAR, SENSITIVE, UNAVAILABLE, TIME_BUDGET_EXCEEDED }

// Both panes share the caller's deadline. A complete read is required regardless of tree size.
internal fun <Node : Any> inspectInputTree(
    root: Node?,
    isSensitive: (Node) -> Boolean,
    shouldContinue: () -> Boolean,
    children: (Node) -> Iterator<Node?>,
): InputInspection {
    if (root == null) return InputInspection.UNAVAILABLE
    return try {
        // Keep only the current path. A cyclic provider must not grow the stack
        // indefinitely, and a shared child in another branch must still be scanned.
        val ancestors = HashSet<Node>()
        val stack = ArrayDeque<Pair<Node?, Iterator<Node?>>>()
        stack.addLast(null to listOf(root).iterator())
        var missingChild = false
        while (stack.isNotEmpty()) {
            if (!shouldContinue()) return InputInspection.TIME_BUDGET_EXCEEDED
            val (parent, branch) = stack.last()
            if (!branch.hasNext()) {
                stack.removeLast()
                if (parent != null) ancestors.remove(parent)
                continue
            }
            val node = branch.next()
            if (node == null) {
                missingChild = true
            } else {
                if (isSensitive(node)) return InputInspection.SENSITIVE
                val descendants = children(node)
                if (descendants.hasNext()) {
                    if (!ancestors.add(node)) return InputInspection.UNAVAILABLE
                    stack.addLast(node to descendants)
                }
            }
        }
        if (!shouldContinue()) InputInspection.TIME_BUDGET_EXCEEDED
        else if (missingChild) InputInspection.UNAVAILABLE else InputInspection.CLEAR
    } catch (_: RuntimeException) {
        InputInspection.UNAVAILABLE
    }
}

class DispatchGeneration {
    private var number = 0L
    // Only the main thread advances the revision. The read worker can abandon stale focus queries.
    @Volatile private var windowRevision = 0L
    private var lastWindowChangeAt = 0L

    fun current(): Long = number

    fun invalidate(): Long {
        number += 1
        return number
    }

    fun valid(token: Long): Boolean = token == number

    internal fun windowsChanged(now: Long, extendsReplicaQuiet: Boolean = true) {
        windowRevision += 1
        if (extendsReplicaQuiet) lastWindowChangeAt = now
    }

    internal fun nextWindowCheckAt(waitStartedAt: Long, quietMs: Long, maxWaitMs: Long): Long =
        minOf(maxOf(waitStartedAt, lastWindowChangeAt) + quietMs, waitStartedAt + maxWaitMs)

    internal fun snapshot(deadline: Long): DispatchSnapshot =
        DispatchSnapshot(number, windowRevision, deadline)

    internal fun sameWindowRevision(snapshot: DispatchSnapshot): Boolean = windowRevision == snapshot.windowRevision

    internal fun valid(snapshot: DispatchSnapshot, now: Long): Boolean =
        valid(snapshot.token) && sameWindowRevision(snapshot) && now < snapshot.deadline
}

internal data class DispatchSnapshot(val token: Long, val windowRevision: Long, val deadline: Long)

