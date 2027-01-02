package com.hebi.dualtouch.probe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Local probe only. Publish aggregate results on node reads, never a stream of pointer events. */
internal class DragFixture(context: Context, side: String) : LinearLayout(context) {
    private val header = TrialHeader(context, side)
    private var downs = 0L
    private var ups = 0L
    private var invalid = 0L
    private var priorDown = 0L
    private var priorUp = 0L
    private var lastDown = 0L
    private var lastUp = 0L

    // Count at the receiving pane before any child can consume or intercept a touch.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount != 1) invalid++
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (downs != ups) invalid++
                downs++
                priorDown = lastDown
                priorUp = lastUp
                lastDown = event.eventTime
            }
            MotionEvent.ACTION_UP -> {
                if (downs != ups + 1) invalid++
                ups++
                lastUp = event.eventTime
            }
            MotionEvent.ACTION_MOVE -> if (downs != ups + 1) invalid++
            else -> invalid++ // CANCEL or a second pointer in this pane
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.extras.putLongArray("dualtouch.probe.contact", longArrayOf(downs, ups, invalid, lastDown, lastUp, priorDown, priorUp))
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        setOnApplyWindowInsetsListener { view, insets ->
            // Keep the probe controls inside usable pixels, including the rounded
            // screen corners when system bars temporarily disappear. Input points
            // are still exactly 4dp from the control edges. Never relocate a tap.
            val types = WindowInsets.Type.systemBars() or WindowInsets.Type.mandatorySystemGestures() or
                WindowInsets.Type.tappableElement() or WindowInsets.Type.displayCutout()
            val reserved = Insets.max(insets.getInsets(types), insets.getInsetsIgnoringVisibility(types))
            fun radius(position: Int) = insets.getRoundedCorner(position)?.radius ?: 0
            val top = maxOf(reserved.top, radius(RoundedCorner.POSITION_TOP_LEFT),
                radius(RoundedCorner.POSITION_TOP_RIGHT))
            val bottom = maxOf(reserved.bottom, radius(RoundedCorner.POSITION_BOTTOM_LEFT),
                radius(RoundedCorner.POSITION_BOTTOM_RIGHT))
            // A landscape camera cutout is local to part of the side. Padding
            // every row by its width moves even the bottom buttons away from
            // the 4dp and 20dp edge probes. Keep the visible system bars on
            // each side and leave cutout hit testing to the real input path.
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, top, bars.right, bottom)
            insets
        }
        fun menuButton(key: String) = TrialButton(context, header, key).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            isSaveEnabled = false
        }
        addView(LinearLayout(context).apply {
            layoutDirection = LAYOUT_DIRECTION_LTR
            addView(header, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            addView(menuButton("DT_TOP"), LayoutParams(context.dp(48), LayoutParams.MATCH_PARENT))
        }, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(36)))
        for (control in listOf(
            TrialSlider(context, header), TrialList(context, header),
            TrialPad(context, header), TrialButton(context, header),
        )) {
            control.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            control.isSaveEnabled = false
            // A narrow portrait pane can be taller than it is wide even at one quarter height.
            val slot = if (control is TrialSlider) FrameLayout(context).apply {
                addView(control, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dp(56), Gravity.CENTER))
            } else if (control is TrialButton) LinearLayout(context).apply {
                // Leave a different end of each row blank. A matching button exists elsewhere.
                val blank = object : View(context) {
                    override fun onTouchEvent(event: MotionEvent): Boolean = true
                }.apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
                layoutDirection = LAYOUT_DIRECTION_LTR
                if (side == "RIGHT") addView(blank, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                addView(control, LayoutParams(0, LayoutParams.MATCH_PARENT, 3f))
                if (side == "LEFT") addView(blank, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            } else control
            addView(slot, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
        // Separate hit targets in the same bottom row. Keep both corner buttons in place.
        addView(LinearLayout(context).apply {
            layoutDirection = LAYOUT_DIRECTION_LTR
            addView(menuButton("DT_EDGE"), LayoutParams(context.dp(48), LayoutParams.MATCH_PARENT))
            addView(View(context), LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            addView(menuButton("DT_CENTER"), LayoutParams(context.dp(48), LayoutParams.MATCH_PARENT))
            addView(View(context), LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            addView(menuButton("DT_MORE"), LayoutParams(context.dp(48), LayoutParams.MATCH_PARENT))
        }, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(48)))
    }
}

private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

/** Drawing a summary does not emit a text change for each motion sample. */
private class TrialHeader(context: Context, private val side: String) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = context.dp(14).toFloat()
    }
    private var status = "입력 대기"

    init {
        setBackgroundColor(Color.rgb(34, 53, 78))
    }

    fun show(value: String) {
        status = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawText("$side · $status", width / 2f, (height - ink.ascent() - ink.descent()) / 2f, ink)
    }
}

// Per-change timestamps avoid mistaking a long gap within a single physical
// contact for a second drag. No input coordinates or control values are retained.
private class ChangeTimes {
    private val recent = ArrayDeque<Long>()
    fun record(): Long {
        val now = SystemClock.uptimeMillis()
        // A 1.2 s coordinate gesture can generate over 64 changes at 60 Hz.
        if (recent.size == 512) recent.removeFirst()
        recent.addLast(now)
        return now
    }
    fun describe(node: AccessibilityNodeInfo) {
        node.extras.putLongArray("dualtouch.probe.change_millis", recent.toLongArray())
    }
}

private class TrialSlider(context: Context, header: TrialHeader) : SeekBar(context) {
    private var downs = 0
    private var moves = 0
    private var first = 0L
    private val changes = ChangeTimes()

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        min = 0
        max = 1000
        progress = 500
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                first = changes.record()
                moves++
                header.show("슬라이더 $progress")
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downs++
        return super.dispatchTouchEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        changes.describe(info)
        info.contentDescription = "DT_SLIDER moves=$moves first=$first value=$progress downs=$downs"
    }
}

private class TrialList(context: Context, private val header: TrialHeader) : ScrollView(context) {
    private var initialized = false
    private var downs = 0
    private var moves = 0
    private var first = 0L
    private val changes = ChangeTimes()

    init {
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (index in 1..32) {
            rows.addView(TextView(context).apply {
                text = "목록 $index"
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(Color.rgb(28, 56, 89))
                setBackgroundColor(if (index % 2 == 0) Color.rgb(224, 237, 252) else Color.rgb(241, 247, 254))
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dp(44)))
        }
        addView(rows)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val range = getChildAt(0).height - height
        if (!initialized && range > 0) {
            scrollTo(0, range / 2)
            initialized = true
        }
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        if (initialized && y != oldY) {
            first = changes.record()
            moves++
            header.show("목록 ${moves}회")
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downs++
        return super.dispatchTouchEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (Build.VERSION.SDK_INT >= 35) info.isGranularScrollingSupported = true
        changes.describe(info)
        info.contentDescription = "DT_SCROLL moves=$moves first=$first value=$scrollY downs=$downs"
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (Build.VERSION.SDK_INT < 35 || !isEnabled) return super.performAccessibilityAction(action, arguments)
        val direction = when (action) {
            AccessibilityAction.ACTION_SCROLL_DOWN.id, AccessibilityAction.ACTION_SCROLL_FORWARD.id -> 1
            AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        val amount = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, 1f) ?: 1f
        if (!(amount > 0f) || !initialized) return false
        val before = scrollY
        val delta = (amount * height).roundToInt().coerceIn(1, getChildAt(0).height)
        scrollBy(0, direction * delta)
        return scrollY != before
    }
}

private class TrialPad(context: Context, private val header: TrialHeader) : TextView(context) {
    private var lastMotion = 0L
    private val counts = DragPadCounts(ViewConfiguration.get(context).scaledTouchSlop)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(17, 107, 79) }
    private val radius = context.dp(7).toFloat()

    init {
        text = "드래그 영역"
        gravity = Gravity.CENTER
        setTextColor(ink.color)
        setBackgroundColor(Color.rgb(222, 244, 233))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastMotion = 0L
                counts.down(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val before = counts.moves
                counts.move(event.x, event.y, SystemClock.uptimeMillis())
                if (counts.moves > before) lastMotion = event.eventTime
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> counts.cancel()
            MotionEvent.ACTION_UP -> if (counts.up(event.x, event.y)) performClick()
        }
        header.show("드래그 이동 ${counts.moves}회")
        invalidate()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        counts.contact?.let { canvas.drawCircle(it.x, it.y, radius, ink) }
    }

    override fun onDetachedFromWindow() {
        counts.cancel()
        super.onDetachedFromWindow()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.contentDescription = counts.description() + " lastMotion=" + lastMotion
    }
}

/** Keep one current contact while pressed. Only counters and the first change time survive release. */
internal class DragPadCounts(private val slop: Int) {
    class Contact(var x: Float, var y: Float) {
        var direction = 0
        var horizontal = false
        var peak = 0f
    }

    var contact: Contact? = null
        private set
    var moves = 0
        private set
    private var first = 0L
    private var started = 0
    private var ended = 0
    private var cancelled = 0
    private var taps = 0
    private var reversed = 0

    fun down(x: Float, y: Float) {
        cancel()
        started++
        first = 0L
        contact = Contact(x, y)
    }

    fun move(x: Float, y: Float, now: Long) {
        val point = contact ?: return
        val dx = x - point.x
        val dy = y - point.y
        if (dx == 0f && dy == 0f) return
        if (point.direction == 0) {
            if (maxOf(abs(dx), abs(dy)) <= slop) return
            point.horizontal = abs(dx) >= abs(dy)
            point.direction = if ((if (point.horizontal) dx else dy) > 0f) 1 else -1
            point.peak = if (point.horizontal) x else y
        } else {
            val value = if (point.horizontal) x else y
            val advance = (value - point.peak) * point.direction
            if (advance < -slop) {
                reversed++
                point.direction *= -1
                point.peak = value
            } else if (advance > 0f) point.peak = value
        }
        point.x = x
        point.y = y
        moves++
        if (first == 0L) first = now
    }

    fun up(x: Float, y: Float): Boolean {
        val point = contact ?: return false
        contact = null
        ended++
        val tapped = point.direction == 0 && maxOf(abs(x - point.x), abs(y - point.y)) <= slop
        if (tapped) taps++
        return tapped
    }

    fun cancel() {
        if (contact != null) cancelled++
        contact = null
    }

    fun description() = "DT_PAD moves=$moves first=$first started=$started ended=$ended " +
        "cancelled=$cancelled taps=$taps reversed=$reversed"
}

/** Process-local test signal. No target, coordinates or accessibility behavior. */
object ProbeTapClock {
    @Volatile var lastDown: Long = 0L
        internal set
}

private class TrialButton(
    context: Context, header: TrialHeader, private val key: String = "DT_TAP",
) : Button(context) {
    private var taps = 0
    private var first = 0L
    private var downs = 0
    // In the synthetic QA button only, draw a tiny witness at the received DOWN.
    // No coordinate leaves this view or appears in the accessibility description.
    private val witness = Paint().apply { color = Color.rgb(243, 19, 136) }
    private var pressedX = 0f
    private var pressedY = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (downs > 0) canvas.drawCircle(pressedX, pressedY, 3f, witness)
    }

    init {
        // Keep the normal Android Button click path. The fixture needs no ripple or elevation.
        stateListAnimator = null
        elevation = 0f
        setBackgroundColor(Color.rgb(222, 224, 228))
        setTextColor(Color.BLACK)
        text = "탭 0회"
        setOnClickListener {
            if (taps == 0) first = SystemClock.uptimeMillis()
            taps++
            text = "탭 ${taps}회"
            header.show("탭 ${taps}회")
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downs++
            pressedX = event.x
            pressedY = event.y
            ProbeTapClock.lastDown = event.eventTime
            invalidate()
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.contentDescription = "$key taps=$taps first=$first downs=$downs"
    }
}
