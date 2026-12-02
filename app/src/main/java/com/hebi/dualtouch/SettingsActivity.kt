package com.hebi.dualtouch

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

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
            "변경 내용은 즉시 저장됩니다.", 13f, secondary = true), topDp = 4, bottomDp = 10)

        val pageRoot = root
        var controlsRoot: LinearLayout? = null
        if (viewport.useTwoPanes) {
            val panes = UiKit.panePair(this, viewport.paneGapDp, 0.40f)
            UiKit.add(pageRoot, panes.row, topDp = 10)
            root = panes.primary
            controlsRoot = panes.secondary
        }

        val preview = UiKit.card(this, palette, 12)
        UiKit.add(preview, UiKit.sectionHeader(this, palette, "미리보기"), bottomDp = 8)
        previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        redrawPreview()
        val previewScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            contentDescription = "플로팅 버튼과 기준점 미리보기. 크기가 크면 가로로 움직여 확인합니다."
            isFillViewport = true
            addView(previewRow)
        }
        UiKit.add(preview, previewScroll)
        UiKit.add(root, preview, bottomDp = 16)
        if (controlsRoot != null) root = controlsRoot

        UiKit.add(root, UiKit.sectionHeader(this, palette, "플로팅 Thumb"), bottomDp = 8)
        addSlider("Thumb 크기", "터치 영역은 최소 48dp입니다.",
            AppearanceRules.MIN_SIZE_DP, AppearanceRules.MAX_SIZE_DP,
            appearance.thumbSizeDp, "dp") { appearance.copy(thumbSizeDp = it) }
        addSlider("Thumb 불투명도", "값이 높을수록 뒤 화면이 덜 비칩니다.",
            AppearanceRules.MIN_OPACITY, AppearanceRules.MAX_OPACITY,
            appearance.thumbOpacityPercent, "%") { appearance.copy(thumbOpacityPercent = it) }
        addColors("Thumb 색상", appearance.thumbColor, isThumb = true) {
            appearance.copy(thumbColor = it)
        }

        UiKit.add(root, UiKit.sectionHeader(this, palette, "영점 기준점"), topDp = 18, bottomDp = 6)
        UiKit.add(root, UiKit.text(this, palette,
            "기본 직접점은 빨강, 자동점은 흰색입니다. 색상 변경 시에도 역할은 유지됩니다.",
            13f, secondary = true), bottomDp = 6)
        addSlider("터치 점 크기", "빨강과 흰색 기준점에 공통 적용됩니다.",
            AppearanceRules.MIN_SIZE_DP, AppearanceRules.MAX_SIZE_DP,
            appearance.markerSizeDp, "dp") { appearance.copy(markerSizeDp = it) }
        addSlider("터치 점 불투명도", "직접점과 자동점에 공통 적용됩니다.",
            AppearanceRules.MIN_OPACITY, AppearanceRules.MAX_OPACITY,
            appearance.markerOpacityPercent, "%") { appearance.copy(markerOpacityPercent = it) }
        addColors("직접 터치점 색상", appearance.directColor) {
            appearance.copy(directColor = it)
        }
        addColors("자동 터치점 색상", appearance.automaticColor) {
            appearance.copy(automaticColor = it)
        }

        UiKit.add(root, UiKit.sectionHeader(this, palette, "초기화"), topDp = 24)
        UiKit.add(root, UiKit.text(this, palette,
            "표시 크기·색상·불투명도만 초기화합니다. 터치 방향과 영점 보정값은 유지됩니다.",
            13f, secondary = true), topDp = 8)
        val reset = UiKit.action(this, palette, "표시 설정 기본값 복원", false)
        reset.setOnClickListener {
            store.reset()
            appearance = store.get()
            TouchMirrorService.current?.refreshFloatingAppearance()
            render()
        }
        UiKit.add(root, reset, topDp = 12, bottomDp = 28)
        root = pageRoot
        UiKit.add(root, UiKit.sectionHeader(this, palette, "권한 및 개인정보"), topDp = 24)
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
        UiKit.add(root, revoke, topDp = 12, bottomDp = 24)
        root = pageRoot
        scroll.post { scroll.scrollTo(0, scrollTo) }
    }

    private fun addSlider(
        title: String,
        description: String,
        min: Int,
        max: Int,
        current: Int,
        suffix: String,
        modify: (Int) -> TouchAppearance,
    ) {
        val stacked = viewport.stackSettingValues
        val headingRow = LinearLayout(this).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        val heading = UiKit.text(this, palette, "$title ($min–$max$suffix)", 14f, true)
        if (stacked) UiKit.add(headingRow, heading)
        else headingRow.addView(heading,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val number = UiKit.text(this, palette, "$current$suffix", 14f, true)
        if (stacked) UiKit.add(headingRow, number, topDp = 4)
        else headingRow.addView(number)
        UiKit.add(root, headingRow, topDp = 8)
        val seek = SeekBar(this).apply {
            this.max = max - min
            progress = current - min
            contentDescription = title
            minHeight = UiKit.dp(this@SettingsActivity, 48)
            progressTintList = ColorStateList.valueOf(palette.text)
            thumbTintList = ColorStateList.valueOf(palette.text)
            progressBackgroundTintList = ColorStateList.valueOf(palette.line)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val value = min + progress
                    number.text = "$value$suffix"
                    appearance = modify(value)
                    persist()
                    redrawPreview()
                }
            }
        })
        UiKit.add(root, seek)
        UiKit.add(root, UiKit.text(this, palette, description, 12f, secondary = true))
    }

    private fun addColors(
        title: String,
        active: Int,
        isThumb: Boolean = false,
        modify: (Int) -> TouchAppearance,
    ) {
        UiKit.add(root, UiKit.text(this, palette, title, 15f, true), topDp = 16)
        val choices = UiKit.column(this)
        var selectedColor = active
        val chips = mutableListOf<Triple<ColorChoice, TextView, TextView>>()
        var row: LinearLayout? = null
        TouchColors.choices.forEachIndexed { index, choice ->
            if (index % viewport.paletteColumns == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                UiKit.add(choices, requireNotNull(row), topDp = if (index == 0) 0 else 6)
            }
            val group = UiKit.column(this, 2).apply { gravity = Gravity.CENTER_HORIZONTAL; minimumWidth = UiKit.dp(this@SettingsActivity, 52) }
            val shown = TouchColors.displayChoice(choice, selectedColor, isThumb)
            val marker = previewDot("", shown.argb, 48, 100)
            marker.isClickable = true
            marker.isFocusable = true
            val name = UiKit.centeredLabel(this, shown.title, palette.secondary, 11f)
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
            group.addView(marker, LinearLayout.LayoutParams(UiKit.dp(this, 48), UiKit.dp(this, 48)))
            group.addView(name)
            val compactPalette = viewport.paletteColumns == 2
            requireNotNull(row).addView(group, LinearLayout.LayoutParams(
                if (compactPalette) 0 else UiKit.dp(this, 56), ViewGroup.LayoutParams.WRAP_CONTENT,
                if (compactPalette) 1f else 0f))
            chips.add(Triple(choice, marker, name))
        }
        if (viewport.paletteColumns == 2) {
            UiKit.add(root, choices, topDp = 8)
        } else {
            val horizontal = HorizontalScrollView(this).apply {
                isFillViewport = true
                isHorizontalScrollBarEnabled = true
                contentDescription = "$title 색상 선택 목록"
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
        marker.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = UiKit.dp(this@SettingsActivity, 2).toFloat()
            setColor(choice.argb)
            setStroke(UiKit.dp(this@SettingsActivity, if (selected) 3 else 1),
                if (selected) palette.text else palette.line)
        }
    }

    private fun redrawPreview() {
        previewRow.removeAllViews()
        fun addPreview(label: String, color: Int, size: Int, opacity: Int) {
            val dot = previewDot(if (viewport.stackSettingValues) "" else label, color, size, opacity)
            dot.contentDescription = "$label 기준 미리보기"
            val params = LinearLayout.LayoutParams(UiKit.dp(this, size), UiKit.dp(this, size))
            if (viewport.stackSettingValues) {
                val group = UiKit.column(this, 4).apply { gravity = Gravity.CENTER_HORIZONTAL }
                group.addView(dot, params)
                UiKit.add(group, UiKit.centeredLabel(this, label, palette.text, 12f), topDp = 4)
                previewRow.addView(group, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            } else previewRow.addView(dot, params)
        }
        addPreview("대기", appearance.thumbColor, appearance.thumbSizeDp, appearance.thumbOpacityPercent)
        previewRow.addView(space(18))
        addPreview("직접", appearance.directColor, appearance.markerSizeDp, appearance.markerOpacityPercent)
        previewRow.addView(space(12))
        addPreview("자동", appearance.automaticColor, appearance.markerSizeDp, appearance.markerOpacityPercent)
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
        selected: Boolean = false,
    ): TextView {
        return UiKit.centeredLabel(this, label,
            AppearanceRules.readableTextColor(color),
            if (sizeDp <= 44) 16f else 11f).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(UiKit.dp(this@SettingsActivity, if (selected) 3 else 1),
                    if (color == 0xFFFFFFFF.toInt()) 0xFF292929.toInt() else if (selected) palette.text else palette.line)
            }
            alpha = percent / 100f
            minimumWidth = UiKit.dp(this@SettingsActivity, sizeDp)
            minimumHeight = UiKit.dp(this@SettingsActivity, sizeDp)
        }
    }

    private fun space(dp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(UiKit.dp(this@SettingsActivity, dp), 1)
    }
}
