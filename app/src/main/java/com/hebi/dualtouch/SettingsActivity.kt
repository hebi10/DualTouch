package com.hebi.dualtouch

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.hebi.dualtouch.core.ThumbStatus

class SettingsActivity : Activity() {
    private lateinit var palette: UiPalette
    private lateinit var store: AppearanceSettings
    private lateinit var root: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var previewRow: LinearLayout
    private lateinit var viewport: AdaptiveSpec
    private var savedScrollY = 0
    private var appearance = TouchAppearance()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = UiPalette(this)
        store = AppearanceSettings(this)
        appearance = store.get()
        savedScrollY = savedInstanceState?.getInt("scrollY") ?: 0
        render(savedScrollY)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::scroll.isInitialized) outState.putInt("scrollY", scroll.scrollY)
        super.onSaveInstanceState(outState)
    }

    private fun render(scrollTo: Int = 0) {
        viewport = AdaptiveLayout.specFor(this)
        scroll = ScrollView(this).apply {
            setBackgroundColor(palette.background)
            isFillViewport = true
            clipToPadding = false
        }
        root = UiKit.centeredScrollContent(
            this, scroll, viewport, maxReadingWidth = !viewport.useTwoPanes
        )
        UiKit.applyWindowInsets(scroll)
        setContentView(scroll)
        UiKit.applySystemBarAppearance(this)

        if (viewport.widthCategory == WidthCategory.COMPACT) root.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 6), UiKit.dp(this, 4), UiKit.dp(this, 20))
        UiKit.add(root, UiKit.toolbar(this, palette, "터치 표시 설정", back = { finish() }))
        UiKit.add(root, UiKit.text(this, palette,
            "변경 내용은 즉시 저장됩니다.", 14f, secondary = true), topDp = 8, bottomDp = 16)

        val pageRoot = root
        var controlsRoot: LinearLayout? = null
        if (viewport.useTwoPanes) {
            val panes = UiKit.panePair(this, viewport.paneGapDp, 0.40f)
            UiKit.add(pageRoot, panes.row, topDp = 10)
            root = panes.primary
            controlsRoot = panes.secondary
        }

        addRunSettings(root)
        val preview = UiKit.card(this, palette)
        UiKit.add(preview, UiKit.text(this, palette, "미리보기", 16f, true).apply {
            isAccessibilityHeading = true
        }, bottomDp = 12)
        previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(22), dp(8), dp(22))
            minimumHeight = dp(112)
        }
        redrawPreview()
        val previewScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            contentDescription = "플로팅 버튼과 기준점 미리보기. 크기가 크면 가로로 움직여 확인합니다."
            isFillViewport = true
            val light = 0xFFF3F4F6.toInt()
            val dark = 0xFF292C33.toInt()
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                setColors(intArrayOf(light, light, dark, dark), floatArrayOf(0f, 0.5f, 0.5f, 1f))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1).coerceAtLeast(1), palette.line)
            }
            clipToOutline = true
            addView(previewRow)
        }
        UiKit.add(preview, previewScroll)
        UiKit.add(root, preview, bottomDp = 16)
        val controls = controlsRoot ?: pageRoot

        root = settingsGroup(controls)
        addSlider("버튼 크기", null,
            AppearanceRules.MIN_SIZE_DP, AppearanceRules.MAX_SIZE_DP,
            appearance.thumbSizeDp, "dp") { appearance.copy(thumbSizeDp = it) }
        addDivider()
        addSlider("불투명도", "값이 높을수록 뒤 화면이 덜 비칩니다.",
            AppearanceRules.MIN_OPACITY, AppearanceRules.MAX_OPACITY,
            appearance.thumbOpacityPercent, "%") { appearance.copy(thumbOpacityPercent = it) }
        addDivider()
        addColors("버튼 색상", appearance.thumbColor, isThumb = true) {
            appearance.copy(thumbColor = it)
        }

        root = settingsGroup(controls)
        UiKit.add(root, UiKit.sectionHeader(this, palette, "영점 기준점"), bottomDp = 6)
        UiKit.add(root, UiKit.text(this, palette,
            "크기와 불투명도는 직접·자동 기준점에 함께 적용됩니다.",
            14f, secondary = true), bottomDp = 16)
        addSlider("기준점 크기", null,
            AppearanceRules.MIN_SIZE_DP, AppearanceRules.MAX_SIZE_DP,
            appearance.markerSizeDp, "dp") { appearance.copy(markerSizeDp = it) }
        addDivider()
        addSlider("기준점 불투명도", null,
            AppearanceRules.MIN_OPACITY, AppearanceRules.MAX_OPACITY,
            appearance.markerOpacityPercent, "%") { appearance.copy(markerOpacityPercent = it) }
        addDivider()
        addColors("직접 기준점 색상", appearance.directColor) {
            appearance.copy(directColor = it)
        }
        addDivider()
        addColors("자동 기준점 색상", appearance.automaticColor) {
            appearance.copy(automaticColor = it)
        }

        root = settingsGroup(controls)
        UiKit.add(root, UiKit.sectionHeader(this, palette, "초기화"))
        UiKit.add(root, UiKit.text(this, palette,
            "버튼과 영점 기준점의 크기·색상·불투명도만 복원합니다. 실행 시간, 터치 위치 표시, 방향과 영점 보정값은 유지됩니다.",
            13f, secondary = true), topDp = 8)
        val reset = UiKit.action(this, palette, "표시 설정 기본값 복원", false)
        reset.setOnClickListener {
            store.reset()
            appearance = store.get()
            TouchMirrorService.current?.refreshFloatingAppearance()
            render()
        }
        UiKit.add(root, reset, topDp = 12)
        root = settingsGroup(pageRoot)
        UiKit.add(root, UiKit.sectionHeader(this, palette, "권한 및 개인정보"))
        UiKit.add(root, UiKit.text(this, palette,
            "동의를 철회해도 Android 시스템에 허용한 접근성 권한은 자동으로 해제되지 않습니다. " +
                "여기에서 즉시 입력과 플로팅을 중단하고, 필요하면 시스템 접근성 설정에서도 서비스를 끄세요.",
            13f, secondary = true), topDp = 8)
        val revoke = UiKit.action(this, palette, "접근성 사용 동의 철회", false)
        revoke.setOnClickListener {
            store.accessibilityDisclosureAccepted = false
            TouchMirrorService.current?.hideFloatingControl()
            finish()
        }
        UiKit.add(root, revoke, topDp = 12)
        root = pageRoot
        scroll.post { scroll.scrollTo(0, scrollTo) }
    }

    private fun dp(value: Int) = UiKit.dp(this, value)

    private fun settingsGroup(parent: LinearLayout) =
        UiKit.card(this, palette).also { UiKit.add(parent, it, bottomDp = 16) }

    private fun addRunSettings(parent: LinearLayout) {
        val card = settingsGroup(parent)
        UiKit.add(card, UiKit.sectionHeader(this, palette, "실행 시간"))
        UiKit.add(card, UiKit.text(this, palette,
            "다음 실행부터 적용됩니다. 무제한으로 실행하면 플로팅 메뉴의 ‘중지’나 볼륨 아래 키로 멈출 수 있습니다.",
            14f, secondary = true), topDp = 6)
        val selected = store.runDurationSeconds
        val choices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        RunDurations.choices.forEach { (seconds, label) ->
            val option = RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 15f
                minHeight = dp(48)
                setTextColor(palette.text)
                buttonTintList = ColorStateList.valueOf(palette.button)
                isChecked = selected == seconds
                setOnCheckedChangeListener { _, checked ->
                    if (checked) store.runDurationSeconds = seconds
                }
            }
            choices.addView(option, RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        UiKit.add(card, choices, topDp = 6)
        addDivider(card)
        UiKit.add(card, optionSwitch("반대편 터치 위치 표시", store.showTouchIndicator) {
            store.showTouchIndicator = it
            TouchMirrorService.current?.refreshFloatingAppearance()
        })
        UiKit.add(card, UiKit.text(this, palette,
            "점선은 예상 위치, 실선은 전송 완료를 뜻합니다. 표시를 꺼도 터치는 전달됩니다.",
            14f, secondary = true), topDp = 4)
    }

    private fun optionSwitch(label: String, selected: Boolean, change: (Boolean) -> Unit) =
        Switch(this).apply {
            text = label
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(48)
            switchPadding = dp(12)
            setTextColor(palette.text)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(palette.text, palette.secondary),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(palette.text, palette.actionLine),
            )
            isChecked = selected
            setOnCheckedChangeListener { _, checked -> change(checked) }
        }

    private fun addDivider(parent: LinearLayout = root) {
        parent.addView(View(this).apply { setBackgroundColor(palette.line) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            })
    }

    private fun addSlider(
        title: String,
        description: String?,
        min: Int,
        max: Int,
        current: Int,
        suffix: String,
        modify: (Int) -> TouchAppearance,
    ) {
        UiKit.add(root, UiKit.text(this, palette, title, 16f, true))
        UiKit.add(root, UiKit.text(this, palette, "$min–$max$suffix", 14f, secondary = true), topDp = 2)
        val number = UiKit.text(this, palette, getString(R.string.setting_value, current, suffix), 16f, true).apply {
            gravity = Gravity.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val track = LayerDrawable(arrayOf(
            UiKit.rounded(this, palette.line, 3),
            ClipDrawable(UiKit.rounded(this, palette.button, 3), Gravity.START, ClipDrawable.HORIZONTAL),
        )).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            repeat(2) {
                setLayerHeight(it, dp(5))
                setLayerGravity(it, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
            }
        }
        val seek = SeekBar(this).apply {
            progressDrawable = track
            this.max = max - min
            progress = current - min
            contentDescription = title
            stateDescription = number.text
            minimumHeight = dp(48)
            splitTrack = false
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setSize(dp(18), dp(18))
                setColor(palette.button)
            }
            progressTintList = ColorStateList.valueOf(palette.button)
            thumbTintList = ColorStateList.valueOf(palette.button)
            progressBackgroundTintList = ColorStateList.valueOf(palette.line)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val value = min + progress
                    number.text = getString(R.string.setting_value, value, suffix)
                    seek.stateDescription = number.text
                    appearance = modify(value)
                    persist()
                    redrawPreview()
                }
            }
        })
        val row = LinearLayout(this).apply {
            orientation = if (viewport.stackSettingValues) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (viewport.stackSettingValues) {
            UiKit.add(row, number)
            row.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        } else {
            row.addView(seek, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(number, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) })
        }
        UiKit.add(root, row)
        if (description != null) UiKit.add(root, UiKit.text(this, palette, description, 13f, secondary = true))
    }

    private fun addColors(
        title: String,
        active: Int,
        isThumb: Boolean = false,
        modify: (Int) -> TouchAppearance,
    ) {
        UiKit.add(root, UiKit.text(this, palette, title, 16f, true))
        val choices = UiKit.column(this)
        var selectedColor = active
        val chips = mutableListOf<Triple<ColorChoice, TextView, TextView>>()
        var row: LinearLayout? = null
        TouchColors.choices.forEachIndexed { index, choice ->
            if (index % viewport.paletteColumns == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                UiKit.add(choices, requireNotNull(row), topDp = if (index == 0) 0 else 6)
            }
            val group = UiKit.column(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
            val shown = TouchColors.displayChoice(choice, selectedColor, isThumb)
            val marker = UiKit.centeredLabel(this, "", palette.text, 22f).apply {
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                typeface = Typeface.DEFAULT_BOLD
                isFocusable = true
                includeFontPadding = false
            }
            val name = UiKit.centeredLabel(this, shown.title, palette.text, 12f).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            setChipState(marker, title, shown, shown.argb == selectedColor)
            marker.setOnClickListener {
                selectedColor = TouchColors.displayChoice(choice, selectedColor, isThumb).argb
                appearance = modify(selectedColor)
                persist()
                redrawPreview()
                chips.forEach { (option, chip, label) ->
                    val displayed = TouchColors.displayChoice(option, selectedColor, isThumb)
                    label.text = displayed.title
                    setChipState(chip, title, displayed, displayed.argb == selectedColor)
                }
            }
            UiKit.add(group, marker)
            UiKit.add(group, name, topDp = 4)
            requireNotNull(row).addView(group, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { if (index % viewport.paletteColumns != 0) marginStart = dp(10) })
            chips.add(Triple(choice, marker, name))
        }
        if (viewport.availableWidthDp >= 180) {
            UiKit.add(root, choices, topDp = 12)
        } else {
            choices.minimumWidth = dp(106)
            val horizontal = HorizontalScrollView(this).apply {
                isFillViewport = true
                isHorizontalScrollBarEnabled = true
                contentDescription = "$title 선택 목록"
                addView(choices)
            }
            UiKit.add(root, horizontal, topDp = 8)
        }
    }

    private fun setChipState(
        marker: TextView,
        title: String,
        choice: ColorChoice,
        selected: Boolean,
    ) {
        marker.text = if (selected) "✓" else ""
        marker.setTextColor(AppearanceRules.readableTextColor(choice.argb))
        marker.isSelected = selected
        marker.contentDescription = "$title: ${choice.title}" +
            if (selected) ", 선택됨" else ", 선택 가능"
        marker.background = UiKit.rounded(this, choice.argb, 10, palette.line).apply {
            if (selected) setStroke(dp(2), palette.text)
        }
    }

    private fun redrawPreview() {
        previewRow.removeAllViews()
        fun addPreview(label: String, dot: View, size: Int, description: String = "$label 기준 미리보기") {
            dot.contentDescription = description
            val params = LinearLayout.LayoutParams(UiKit.dp(this, size), UiKit.dp(this, size))
            if (viewport.stackSettingValues) {
                val group = UiKit.column(this, 4).apply { gravity = Gravity.CENTER_HORIZONTAL }
                group.addView(dot, params)
                val caption = UiKit.centeredLabel(this, label, palette.text, 13f).apply {
                    background = UiKit.rounded(context, palette.surface, 8, palette.line)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                group.addView(caption, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) })
                previewRow.addView(group, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            } else previewRow.addView(dot, params)
        }
        val button = ThumbButton(this, appearance, ThumbStatus.RUNNING).apply {
            isClickable = false
            isFocusable = false
        }
        addPreview("버튼", button, appearance.thumbSizeDp, "플로팅 버튼 실행 중 미리보기")
        fun addPoint(label: String, fill: Int) {
            previewRow.addView(space(14))
            val dot = previewDot(if (viewport.stackSettingValues) "" else label, fill,
                appearance.markerSizeDp, appearance.markerOpacityPercent)
            addPreview(label, dot, appearance.markerSizeDp)
        }
        addPoint("직접", appearance.directColor)
        addPoint("자동", appearance.automaticColor)
    }

    private fun persist() {
        store.save(appearance)
        TouchMirrorService.current?.refreshFloatingAppearance()
    }

    private fun previewDot(
        label: String,
        color: Int,
        sizeDp: Int,
        percent: Int,
    ): TextView {
        return UiKit.centeredLabel(this, label, AppearanceRules.readableTextColor(color), 15f).apply {
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(dp(1).coerceAtLeast(1), Color.argb(36, 0, 0, 0))
            }
            elevation = dp(4).toFloat()
            alpha = percent / 100f
            minimumWidth = UiKit.dp(this@SettingsActivity, sizeDp)
            minimumHeight = UiKit.dp(this@SettingsActivity, sizeDp)
        }
    }

    private fun space(dp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(UiKit.dp(this@SettingsActivity, dp), 1)
    }
}
