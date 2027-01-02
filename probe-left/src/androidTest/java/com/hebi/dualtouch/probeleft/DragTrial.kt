package com.hebi.dualtouch.probeleft

import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.hebi.dualtouch.probe.ProbeTapClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val APP = "com.hebi.dualtouch"
private val PROBES = setOf("$APP.probeleft", "$APP.proberight")
private const val SLIDER = "DT_SLIDER"
private const val LIST = "DT_SCROLL"
private const val PAD = "DT_PAD"
private const val TAP = "DT_TAP"
private const val EDGE = "DT_EDGE"
private const val CENTER = "DT_CENTER"
private const val TOP = "DT_TOP"
private const val MORE = "DT_MORE"
private val TARGETS = setOf(SLIDER, LIST, PAD, TAP, EDGE, CENTER, TOP, MORE)

private data class Widget(val bounds: Rect, val counts: Map<String, Long>, val changes: List<Long>) {
    fun firstAfter(before: Widget, target: String): Long {
        if (target != SLIDER && target != LIST) return this["first"]
        val delta = (this["moves"] - before["moves"]).toInt()
        check(delta in 1..changes.size) { "Incomplete change history" }
        return changes[changes.size - delta]
    }
    operator fun get(key: String) = counts.getValue(key)
}

private data class ReceivedTouches(
    val downs: Long, val ups: Long, val invalid: Long, val downMs: Long, val upMs: Long,
    val priorDown: Long = 0L, val priorUp: Long = 0L,
)
private data class Pane(
    val owner: String, val id: Int, val bounds: Rect, val controls: Map<String, Widget>, val touches: ReceivedTouches,
)
private data class Change(val firstMs: Long, val downMs: Long = 0L, val upMs: Long = 0L)
private data class Snapshot(val panes: List<Pane>, val thumb: Rect, val running: Boolean)

private fun JSONArray.recordRouting(case: String, snapshot: Snapshot) {
    put(JSONObject().put("routing_step", case).put("probe_counts", JSONArray(snapshot.panes.map {
        listOf(it.touches.downs, it.touches.ups, it.touches.invalid)
    })))
}

/** Read only the two QA panes and the controller. DT_* descriptions are computed on demand. */
private fun UiAutomation.snapshot(): Snapshot {
    clearCache()
    val panes = mutableListOf<Pane>()
    var thumb: Rect? = null
    var running = false
    for (window in windows) {
        val application = window.type == AccessibilityWindowInfo.TYPE_APPLICATION
        if (!application && window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
        val root = window.root ?: if (application) error("Probe root unavailable") else continue
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (!application && pkg != APP) continue
            check(window.displayId == Display.DEFAULT_DISPLAY && window.id >= 0)
            if (application) check(pkg in PROBES) { "Unexpected application while measuring probes" }
            val controls = mutableMapOf<String, Widget>()
            var touches: ReceivedTouches? = null
            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                check(depth <= 32)
                if (!node.isVisibleToUser || node.packageName?.toString() != pkg) return
                if (application) node.extras.getLongArray("dualtouch.probe.contact")?.let {
                    check(touches == null && it.size == 7) { "Ambiguous pane contact counters" }
                    touches = ReceivedTouches(it[0], it[1], it[2], it[3], it[4], it[5], it[6])
                }
                val description = node.contentDescription?.toString().orEmpty()
                val key = description.substringBefore(' ')
                if (application && key in TARGETS) {
                    val counts = description.split(' ').drop(1).associate {
                        it.substringBefore('=') to it.substringAfter('=').toLong()
                    }
                    check(key !in controls)
                    val times = node.extras.getLongArray("dualtouch.probe.change_millis")?.toList().orEmpty()
                    controls[key] = Widget(Rect().also(node::getBoundsInScreen), counts, times)
                    return
                }
                if (!application && description.startsWith("DualTouch 플로팅 버튼.")) {
                    check(thumb == null)
                    thumb = Rect().also(node::getBoundsInScreen)
                    running = description.startsWith("DualTouch 플로팅 버튼. 실행 중 · 시간 제한 없음") &&
                        node.className?.toString() == "android.widget.ImageButton" &&
                        node.isClickable && node.isEnabled && node.text.isNullOrEmpty() &&
                        node.stateDescription?.toString() == "실행 중"
                    if (!running) {
                        // Record a fixed classification, never the node text or description.
                        val kind = when (node.stateDescription?.toString()) {
                            "일시 정지" -> "paused"
                            "처리 중" -> "processing"
                            "오류" -> "error"
                            "대기", "연결" -> "waiting"
                            "더 길게", "안쪽 터치" -> "hint"
                            "실행 중" -> if (!description.startsWith("DualTouch 플로팅 버튼. 실행 중 · 시간 제한 없음"))
                                "description" else "button"
                            null -> "state"
                            else -> "other"
                        }
                        android.util.Log.i("DualTouchProbeQA", "event=thumb_$kind uptime_ms=" + SystemClock.uptimeMillis())
                    }
                    return
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try { visit(child, depth + 1) } finally { child.recycle() }
                }
            }
            visit(root, 0)
            if (application) {
                check(controls.keys == TARGETS) { "Incomplete drag fixture" }
                panes.add(Pane(pkg, window.id, Rect().also(window::getBoundsInScreen), controls,
                    checkNotNull(touches) { "Missing pane contact counters" }))
            }
        } finally {
            root.recycle()
        }
    }
    panes.sortBy { it.bounds.left }
    check(panes.size == 2 && panes.map { it.owner }.toSet() == PROBES && panes[0].id != panes[1].id)
    val (left, right) = panes.map { it.bounds }
    check(!left.isEmpty && !right.isEmpty && left.right <= right.left &&
        maxOf(left.top, right.top) < minOf(left.bottom, right.bottom)) { "Expected a horizontal split" }
    // Synthetic pane counters only. Recoverable even if instrumentation exits before report.json.
    android.util.Log.i("DualTouchDragCounts", buildString {
        append(SystemClock.uptimeMillis())
        panes.forEach { append(" ").append(it.touches.downs).append(" ").append(it.touches.ups) }
    })
    return Snapshot(panes, checkNotNull(thumb) { "Controller disappeared" }, running)
}

/** Locate the fixture endpoints. The coordinates only travel in the host's private pipe. */
private fun Snapshot.request(id: Int, target: String, source: String): String {
    check(running)
    val (direct, replica) = panes
    val area = direct.controls.getValue(target).bounds
    val x = if (target == PAD) area.left + area.width() / 4 else area.centerX()
    val y = if (target == LIST) area.top + 3 * area.height() / 4 else area.centerY()
    val dx = when (target) {
        SLIDER -> area.width() / 4
        PAD -> area.width() / 2
        else -> 0
    }
    val dy = if (target == LIST) -area.height() / 2 else 0
    val a = direct.bounds
    val b = replica.bounds
    fun projectX(value: Int) = b.left + (value - a.left) * b.width() / a.width()
    fun projectY(value: Int) = b.top + (value - a.top) * b.height() / a.height()
    val path = Rect(minOf(x, x + dx), minOf(y, y + dy), maxOf(x, x + dx) + 1, maxOf(y, y + dy) + 1)
    val projected = Rect(projectX(path.left), projectY(path.top),
        projectX(path.right - 1) + 1, projectY(path.bottom - 1) + 1)
    check(a.contains(path) && area.contains(path) && b.contains(projected) &&
        replica.controls.getValue(target).bounds.contains(projected) &&
        !Rect.intersects(thumb, path) && !Rect.intersects(thumb, projected)) {
        "Probe path is outside its control or intersects the floating button"
    }
    return JSONObject().put("source_sha", source).put("scenario", "left-to-right")
        .put("id", id).put("x", x).put("y", y).put("dx", dx).put("dy", dy).toString()
}

private fun Pane.verifyChange(previous: Pane, target: String, step: Int, requested: Long): Change {
    check(id == previous.id && owner == previous.owner && bounds == previous.bounds) { "Probe identity changed" }
    check(controls - target == previous.controls - target) { "A different probe control changed" }
    val before = previous.controls.getValue(target)
    val after = controls.getValue(target)
    val firstChange = after.firstAfter(before, target)
    check(after.bounds == before.bounds && firstChange in requested..SystemClock.uptimeMillis()) {
        "No fresh change from the requested control"
    }
    val valid = when (target) {
        SLIDER, LIST -> after["moves"] >= before["moves"] + 2 &&
            after["value"] > before["value"] &&
            after["downs"] == before["downs"] + 1
        PAD -> after["moves"] > before["moves"] &&
            after["started"] == before["started"] + 1 && after["ended"] == before["ended"] + 1 &&
            after["cancelled"] == before["cancelled"] && after["taps"] == before["taps"] &&
            after["reversed"] - before["reversed"] == (if (step == 4) 1L else 0L)
        TAP -> after["downs"] == before["downs"] + 1 && after["taps"] == before["taps"] + 1
        else -> false
    }
    check(valid) { "Missing, repeated or cancelled probe input for $target" }
    check(touches.downs == previous.touches.downs + 1 && touches.ups == previous.touches.ups + 1 &&
        touches.invalid == 0L && touches.downMs in requested..firstChange &&
        touches.upMs > touches.downMs && touches.upMs <= SystemClock.uptimeMillis()) {
        "Expected exactly one uninterrupted contact in each pane"
    }
    return Change(firstChange, touches.downMs, touches.upMs)
}

/** Test-only pixels on the two synthetic panes at 320 dpi. Do not store screen coordinates. */
private fun UiAutomation.checkRing(snapshot: Snapshot, output: File, observations: JSONArray, requested: Long) {
    val (direct, replica) = snapshot.panes
    val area = direct.controls.getValue(TAP).bounds
    val a = direct.bounds
    val b = replica.bounds
    val cx = b.left + (area.centerX() - a.left) * b.width() / a.width()
    val cy = b.top + (area.centerY() - a.top) * b.height() / a.height()
    val until = SystemClock.uptimeMillis() + 6_000
    // The host must first locate the native panel, start getevent, press and release.
    // Taking full screenshots throughout that interval can stall either receiver.
    while (ProbeTapClock.lastDown < requested && SystemClock.uptimeMillis() < until) SystemClock.sleep(8)
    var best = 0
    var centerError = Int.MAX_VALUE
    while (SystemClock.uptimeMillis() < until) {
        // Limit screenshot work while the probes render the same tap frame.
        SystemClock.sleep(32)
        val screen = takeScreenshot() ?: continue
        val sample = android.graphics.Bitmap.createBitmap(screen, cx - 72, cy - 72, 144, 144)
        val bitmap = sample.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        sample.recycle()
        screen.recycle()
        try {
            fun white(x: Int, y: Int): Boolean {
                val pixel = bitmap.getPixel(x, y)
                return android.graphics.Color.red(pixel) >= 248 && android.graphics.Color.green(pixel) >= 248 &&
                    android.graphics.Color.blue(pixel) >= 248
            }
            // Compare the receiver's actual DOWN with the solid display layer.
            // Both full clicks and their event times are independently required below.
            var witnesses = 0
            var sumX = 0
            var sumY = 0
            for (x in 48..96) for (y in 48..96) {
                if (bitmap.getPixel(x, y) == android.graphics.Color.rgb(243, 19, 136)) {
                    witnesses++
                    sumX += x
                    sumY += y
                }
            }
            if (witnesses < 4) continue
            val rx = Math.round(sumX.toFloat() / witnesses)
            val ry = Math.round(sumY.toFloat() / witnesses)
            var hit = 0
            for (i in 0 until 48) {
                val a = Math.PI * i / 24
                if ((21..31).any { r ->
                        white(rx + Math.round(r * kotlin.math.cos(a)).toInt(),
                            ry + Math.round(r * kotlin.math.sin(a)).toInt())
                    }) hit++
            }
            val xs = (rx - 33..rx + 33).filter { white(it, ry) }
            val ys = (ry - 33..ry + 33).filter { white(rx, it) }
            val error = if (xs.isEmpty() || ys.isEmpty()) Int.MAX_VALUE else maxOf(
                kotlin.math.abs((xs.first() + xs.last()) - rx * 2),
                kotlin.math.abs((ys.first() + ys.last()) - ry * 2),
            )
            if (hit > best || (hit == best && error < centerError)) {
                best = hit
                centerError = error
                File(output, "tap-position.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            if (hit == 48 && centerError <= 2) break
        } finally { bitmap.recycle() }
    }
    observations.put(JSONObject().put("solid_ring_verified", best == 48 && centerError <= 2)
        .put("ring_samples", best).put("marker_error_half_px", centerError))
    if (best != 48 || centerError > 2) {
        val buttons = snapshot().panes.map { pane ->
            val button = pane.controls.getValue(TAP)
            "downs=" + button["downs"] + " clicks=" + button["taps"]
        }
        error("Incomplete marker over the replica test button ($best/48). Receivers $buttons")
    }
}

internal fun verifyDragTrial(
    automation: UiAutomation,
    output: File,
    observations: JSONArray,
    source: String,
    sendDragRequest: (String) -> Unit,
): () -> Unit {
    check(output.isDirectory && Build.VERSION.SDK_INT == 36)
    val initial = automation.snapshot()
    val start = SystemClock.uptimeMillis()
    check(initial.running && initial.panes.all { pane ->
        pane.touches == ReceivedTouches(0, 0, 0, 0, 0) &&
            pane.controls.values.all { widget -> widget.counts.all { (key, value) -> key == "value" || value == 0L } }
    }) { "Unlimited mode requires untouched probes" }
    SystemClock.sleep(21_100)
    var previous = automation.snapshot()
    check(previous == initial) { "Unlimited session or probe changed after 21 seconds" }
    observations.put(JSONObject().put("unlimited_verified", true)
        .put("unlimited_elapsed_ms", SystemClock.uptimeMillis() - start))

    val steps = listOf(SLIDER, LIST, PAD, PAD, TAP)
    for ((index, target) in steps.withIndex()) {
        val id = index + 1
        val request = previous.request(id, target, source)
        val requested = SystemClock.uptimeMillis()
        sendDragRequest(request)
        if (target == TAP) automation.checkRing(previous, output, observations, requested)
        // Avoid competing reads during paired gesture delivery.
        SystemClock.sleep(if (target != TAP) 5_000 else 3_000)
        var current = automation.snapshot()
        while ((!current.running || current.panes.any { it.controls.getValue(target)["first"] < requested }) &&
            SystemClock.uptimeMillis() - requested < 15_000) {
            SystemClock.sleep(400)
            current = automation.snapshot()
        }
        observations.put(JSONObject().put("trial_step", id).put("resumed", current.running)
            .put("probe_counts", JSONArray(current.panes.map {
                listOf(it.touches.downs, it.touches.ups, it.touches.invalid, it.controls.getValue(target)["first"])
            })))
        check(current.running) { "Session did not resume after step $id" }
        val (direct, replica) = current.panes.zip(previous.panes).map { (now, before) ->
            now.verifyChange(before, target, id, requested)
        }
        SystemClock.sleep(1_500)
        check(automation.snapshot() == current) { "Extra input or changed split after step $id" }
        // UI callbacks can run in either order. Compare the two actual event clocks separately.
        observations.put(JSONObject().put("drag_id", id).put("both_verified", true)
            .put("duplicate_free", true).put("direct_first_ms", direct.firstMs).put("replica_first_ms", replica.firstMs)
            .put("direct_down_ms", direct.downMs).put("replica_down_ms", replica.downMs)
            .put("direct_up_ms", direct.upMs).put("replica_up_ms", replica.upMs))
        check(direct.downMs == replica.downMs && direct.upMs == replica.upMs) {
            "The two panes received different gesture times at step $id"
        }
        if (id == 3) {
            val dwell = current.panes.map {
                val move = it.controls.getValue(PAD)["lastMotion"]
                check(move in it.touches.downMs..it.touches.upMs)
                it.touches.upMs - move
            }
            observations.put(JSONObject().put("terminal_dwell_ms", JSONArray(dwell)))
            check(dwell.all { it >= 480 }) { "Missing 500ms end hold" }
        }
        previous = current
    }
    for (gap in listOf(250, 150, 100)) {
        val req = JSONObject(previous.request(5, TAP, source)).put("gap_ms", gap)
        val requested = SystemClock.uptimeMillis()
        sendDragRequest(req.toString())
        SystemClock.sleep(3000)
        val now = automation.snapshot()
        observations.put(JSONObject().put("burst_gap_ms", gap)
            .put("direct_taps", now.panes[0].touches.ups - previous.panes[0].touches.ups)
            .put("replica_taps", now.panes[1].touches.ups - previous.panes[1].touches.ups))
        check(now.running) { "Session stopped during the paired tap trial" }
        now.panes.zip(previous.panes).forEach { (pane, prior) -> pane.verifyTapCount(prior, 2, requested) }
        val times = now.panes.first().touches
        check(times == now.panes.last().touches)
        check(requested <= times.priorDown && times.priorDown < times.priorUp && times.priorUp < times.downMs &&
            times.downMs < times.upMs)
        observations.put(JSONObject().put("paired_tap_times_ms",
            JSONArray(listOf(times.priorDown, times.priorUp, times.downMs, times.upMs))))
        SystemClock.sleep(1500)
        check(automation.snapshot() == now) { "Late or duplicate gesture after rapid contacts" }
        previous = now
    }
    val last = verifyRouting(automation, observations, source, previous, sendDragRequest)
    // Retain the last probe counters across opening, stopping and closing the menu.
    return { verifyStoppedTouch(automation, observations, source, last, sendDragRequest) }
}

/** The receiving pane's button is deliberately shifted away from the first test contact. */
private fun verifyRouting(
    automation: UiAutomation, observations: JSONArray, source: String, initial: Snapshot, send: (String) -> Unit,
): Snapshot {
    val (direct, replica) = initial.panes
    val area = direct.controls.getValue(TAP).bounds
    val shifted = replica.controls.getValue(TAP).bounds
    val a = direct.bounds
    val b = replica.bounds
    val x = if (direct.owner.endsWith("probeleft")) area.left + area.width() / 7 else area.right - area.width() / 7
    val y = area.centerY()
    val projectedX = b.left + (x - a.left) * b.width() / a.width()
    val projectedY = b.top + (y - a.top) * b.height() / a.height()
    check(area.contains(x, y) && b.contains(projectedX, projectedY) && !shifted.contains(projectedX, projectedY))
    check(projectedY in shifted.top until shifted.bottom && !initial.thumb.contains(projectedX, projectedY))

    fun tap(case: String, cx: Int, cy: Int, secondX: Int? = null): Pair<Long, Snapshot> {
        check(!initial.thumb.contains(cx, cy))
        val req = JSONObject(initial.request(5, TAP, source)).put("x", cx).put("y", cy).put("routing", case)
        if (secondX != null) {
            check(!initial.thumb.contains(secondX, cy))
            req.put("second_x", secondX)
        }
        val at = SystemClock.uptimeMillis()
        send(req.toString())
        SystemClock.sleep(3000)
        val recorded = automation.snapshot()
        observations.recordRouting(case, recorded)
        check(recorded.running && recorded.panes.map { it.id } == initial.panes.map { it.id }) {
            "Session or pair changed during $case"
        }
        SystemClock.sleep(1500)
        check(automation.snapshot() == recorded)
        return at to recorded
    }

    val (at, blank) = tap("blank", x, y)
    blank.panes.first().verifyTapCount(direct, 1, at)
    check(blank.panes.last().copy(touches = replica.touches) == replica)
    check(blank.panes.first().touches == blank.panes.last().touches)
    observations.put(JSONObject().put("routing_verified", "blank"))

    val (reverseAt, reverse) = tap("reverse", shifted.centerX(), shifted.centerY())
    check(reverse.panes.first() == blank.panes.first())
    reverse.panes.last().verifyTapCount(blank.panes.last(), 1, reverseAt)
    observations.put(JSONObject().put("routing_verified", "reverse"))

    // The CI test display is fixed at 320 dpi. Stay inside the window, 20dp from the divider.
    val (_, margin) = tap("margin", a.right - 40, y)
    check(margin.panes == reverse.panes)
    observations.put(JSONObject().put("routing_verified", "margin"))

    val (lastAt, inner) = tap("inner", area.centerX(), area.centerY())
    inner.panes.zip(margin.panes).forEach { (pane, prior) -> pane.verifyTapCount(prior, 1, lastAt) }
    observations.put(JSONObject().put("routing_verified", "inner"))

    // A second contact can start while the first tap is waiting for a matching UP.
    check(shifted.contains(shifted.centerX(), y))
    val (pairAt, mixed) = tap("quick-reverse", area.centerX(), y, shifted.centerX())
    mixed.panes.first().verifyTapCount(inner.panes.first(), 1, pairAt)
    mixed.panes.last().verifyTapCount(inner.panes.last(), 2, pairAt)
    val first = mixed.panes.first().touches
    val second = mixed.panes.last().touches
    check(second.priorDown == first.downMs && second.priorUp == first.upMs && second.downMs > first.upMs)
    observations.put(JSONObject().put("routing_verified", "quick-reverse"))

    val (edgeAt, edge) = tap("quick-margin", area.centerX(), y, a.right - 40)
    edge.panes.zip(mixed.panes).forEach { (pane, prior) -> pane.verifyTapCount(prior, 1, edgeAt) }
    check(edge.panes.first().touches.downMs == edge.panes.last().touches.downMs &&
        edge.panes.first().touches.upMs == edge.panes.last().touches.upMs)
    observations.put(JSONObject().put("routing_verified", "quick-margin"))

    // A tap just beside the floating control drifts 6dp underneath it before UP.
    // Neither app may receive it. The next clear edge tap must work without a restart.
    val adjacent = initial.thumb.right + 6
    val midY = initial.thumb.centerY()
    check(a.contains(adjacent, midY) && initial.thumb.contains(adjacent - 12, midY))
    val (_, covered) = tap("covered", adjacent, midY)
    check(covered.panes == edge.panes)
    observations.put(JSONObject().put("routing_verified", "covered"))

    // Same 20dp distance as the skipped divider tap, this time on the outer edge.
    // Only one pane has a button there. Both must receive one simultaneous contact.
    val outerX = a.left + 40
    val peerX = b.left + (outerX - a.left) * b.width() / a.width()
    check(area.contains(outerX, y) != shifted.contains(peerX, projectedY))
    check(b.contains(peerX, projectedY) && !initial.thumb.contains(peerX, projectedY))
    val (outerAt, outer) = tap("outer", outerX, y)
    val button = if (area.contains(outerX, y)) 0 else 1
    outer.panes[button].verifyTapCount(edge.panes[button], 1, outerAt)
    val other = outer.panes[1 - button]
    val prior = edge.panes[1 - button]
    check(other.copy(touches = prior.touches) == prior)
    check(other.touches.downs == prior.touches.downs + 1 && other.touches.ups == prior.touches.ups + 1 &&
        other.touches.invalid == 0L)
    val tapped = outer.panes[button].touches
    check(tapped.downMs == other.touches.downMs && tapped.upMs == other.touches.upMs)
    observations.put(JSONObject().put("routing_verified", "outer"))
    // Stay 20dp inside both edges of the app content, away from the navigation bar.
    val cornerY = minOf(area.bottom, shifted.bottom) - 40
    val otherY = b.top + (cornerY - a.top) * b.height() / a.height()
    check(area.contains(outerX, cornerY) != shifted.contains(peerX, otherY))
    check(b.contains(peerX, otherY) && !initial.thumb.contains(peerX, otherY))
    val (cornerAt, corner) = tap("corner", outerX, cornerY)
    corner.panes[button].verifyTapCount(outer.panes[button], 1, cornerAt)
    val empty = corner.panes[1 - button]
    check(empty.copy(touches = other.touches) == other)
    check(empty.touches.downs == other.touches.downs + 1 && empty.touches.ups == other.touches.ups + 1 &&
        empty.touches.invalid == 0L && empty.touches.downMs == corner.panes[button].touches.downMs &&
        empty.touches.upMs == corner.panes[button].touches.upMs)
    observations.put(JSONObject().put("routing_verified", "corner"))
    return verifyMenuTaps(automation, observations, source, corner, send, fromRight = false)
}

/** Check the original edge contacts and all three bottom buttons in each approved direction. */
private fun verifyMenuTaps(
    automation: UiAutomation, observations: JSONArray, source: String, initial: Snapshot, send: (String) -> Unit,
    fromRight: Boolean,
): Snapshot {
    val (direct, replica) = if (fromRight) initial.panes.asReversed() else initial.panes
    val a = direct.bounds
    val b = replica.bounds
    val edges = if (fromRight) mapOf("right-top" to TOP, "right-bottom" to MORE)
        else mapOf("menu-edge" to EDGE, "menu-corner" to EDGE)
    val origin = if (fromRight) "right" else "left"
    val bottom = mapOf("$origin-bottom-left" to EDGE, "$origin-bottom-center" to CENTER, "$origin-bottom-right" to MORE)
    var previous = initial
    for ((case, key) in edges + bottom) {
        val button = direct.controls.getValue(key).bounds
        // At 320 dpi, the centers of the 48dp end buttons fall exactly on the
        // 24dp divider margin. Sample 32dp in from each end, 4dp above the safe bottom.
        val x = when {
            case in edges -> if (fromRight) button.right - 8 else a.left + 8
            key == EDGE -> button.left + 64
            key == MORE -> button.right - 64
            else -> button.centerX()
        }
        val y = when (case) {
            "menu-edge" -> button.centerY()
            "right-top" -> button.top + 8
            else -> button.bottom - 8
        }
        val mappedX = b.left + (x - a.left) * b.width() / a.width()
        val mappedY = b.top + (y - a.top) * b.height() / a.height()
        if (case in bottom) {
            check(x in (a.left + 48) until (a.right - 48) && mappedX in (b.left + 48) until (b.right - 48))
        }
        check(a.contains(x, y) && b.contains(mappedX, mappedY) && button.contains(x, y))
        check(replica.controls.getValue(key).bounds.contains(mappedX, mappedY))
        check(!previous.thumb.contains(x, y) && !previous.thumb.contains(mappedX, mappedY))
        val request = JSONObject(previous.request(5, TAP, source)).put("x", x).put("y", y).put("routing", case)
        val requested = SystemClock.uptimeMillis()
        send(request.toString())
        SystemClock.sleep(3000)
        val after = automation.snapshot()
        // Persist only fixed case IDs and counter deltas before checking the
        // controller, so a failed observation still distinguishes both panes.
        val counts = after.panes.zip(previous.panes).map { (pane, old) ->
            JSONArray(listOf(pane.touches.downs - old.touches.downs, pane.touches.ups - old.touches.ups,
                pane.controls.getValue(key)["downs"] - old.controls.getValue(key)["downs"],
                pane.controls.getValue(key)["taps"] - old.controls.getValue(key)["taps"]))
        }
        observations.put(JSONObject().put("menu_case", case).put("resumed", after.running)
            .put("menu_counts", JSONArray(counts)))
        check(after.running) { "Session stopped during $case" }
        after.panes.zip(previous.panes).forEach { (pane, old) -> pane.verifyTapCount(old, 1, requested, key) }
        val (first, second) = after.panes
        check(first.touches.downMs == second.touches.downMs && first.touches.upMs == second.touches.upMs)
        SystemClock.sleep(1500)
        check(automation.snapshot() == after) { "Late input during $case" }
        observations.put(JSONObject().put("routing_verified", case))
        previous = after
    }
    return previous
}

internal fun verifyRightMenuTaps(
    automation: UiAutomation, observations: JSONArray, source: String, send: (String) -> Unit,
) {
    val initial = automation.snapshot()
    check(initial.running)
    verifyMenuTaps(automation, observations, source, initial, send, fromRight = true)
}

private fun Pane.verifyTapCount(before: Pane, count: Int, requested: Long, key: String = TAP) {
    check(id == before.id && owner == before.owner && bounds == before.bounds)
    check(controls - key == before.controls - key)
    val target = controls.getValue(key)
    val prior = before.controls.getValue(key)
    check(target.bounds == prior.bounds && target["taps"] == prior["taps"] + count &&
        target["downs"] == prior["downs"] + count && touches.downs == before.touches.downs + count &&
        touches.ups == before.touches.ups + count && touches.invalid == 0L &&
        touches.downMs >= requested && touches.upMs >= touches.downMs)
}

/** After an explicit stop, a fresh tap must reach only the touched test pane. */
private fun verifyStoppedTouch(
    automation: UiAutomation, observations: JSONArray, source: String, last: Snapshot, send: (String) -> Unit,
) {
    val before = automation.snapshot()
    check(!before.running && before.panes == last.panes) { "Probe input changed during manual stop" }
    val (direct, replica) = before.panes
    val area = direct.controls.getValue(TAP).bounds
    check(direct.bounds.contains(area) && !Rect.intersects(area, before.thumb))
    val requested = SystemClock.uptimeMillis()
    // Use the same virtual touchscreen and guest contact counter as when capture was on.
    send(JSONObject(last.request(5, TAP, source)).put("routing", "stopped").toString())
    SystemClock.sleep(3000)
    val after = automation.snapshot()
    observations.recordRouting("stopped", after)
    check(!after.running && after.panes.last() == replica)
    after.panes.first().verifyTapCount(direct, 1, requested)
    SystemClock.sleep(1500)
    check(automation.snapshot() == after) { "Late input or capture resumed after manual stop" }
    observations.put(JSONObject().put("routing_verified", "stopped"))
    observations.put(JSONObject().put("single_after_stop_verified", true))
}
