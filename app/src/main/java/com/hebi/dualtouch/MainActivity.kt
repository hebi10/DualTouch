package com.hebi.dualtouch

import com.hebi.dualtouch.update.PlayUpdates
import com.hebi.dualtouch.update.UpdatePrompt
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import com.hebi.dualtouch.core.SplitOrientation
import com.hebi.dualtouch.core.TouchSide
import com.hebi.dualtouch.core.directionLabel
import com.hebi.dualtouch.core.InputRecovery
import com.hebi.dualtouch.core.InteractionPhase
import com.hebi.dualtouch.core.homeNextStep
import com.hebi.dualtouch.core.WindowPair
import android.view.View
import android.os.Bundle
import android.net.Uri
import android.content.ActivityNotFoundException
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private enum class Page { INTRO, HOME, GUIDE, CONFIRM, ADVANCED, HELP }

    private val emergencyStopHelp = "플로팅 버튼이 보일 때 볼륨 아래 키를 누르면 대기 중에도 버튼이 사라지고 두 앱의 연결과 영점 보정값이 해제됩니다."

    private val uiHandler = Handler(Looper.getMainLooper())
    private val updateStatus = object : Runnable {
        override fun run() {
            if (page == Page.HOME && !isFinishing) {
                refreshHomeStatus()
                refreshUpdateDialog()
                uiHandler.postDelayed(this, 900L)
            }
        }
    }
    private lateinit var playUpdates: PlayUpdates
    private var updateDialog: AlertDialog? = null
    private var updateConfirm: Button? = null
    private var displayedUpdate: Pair<UpdatePrompt, Boolean>? = null
    private var accessibilityDisclosureOpen = false
    private var openingSystemSettings = false
    private lateinit var palette: UiPalette
    private lateinit var settings: AppearanceSettings
    private lateinit var root: LinearLayout
    private lateinit var viewport: AdaptiveSpec
    private lateinit var scrollContainer: ScrollView
    private var restoreScrollY = 0
    private var page = Page.HOME
    private var statusCard: LinearLayout? = null
    private var statusBadge: ImageView? = null
    private var statusLabel: TextView? = null
    private var permissionStatus: TextView? = null
    private var floatingStatus: TextView? = null
    private var pairStatus: TextView? = null
    private var nextStepStatus: TextView? = null
    private var homeActionButton: Button? = null
    private var recoveryFloatingButton: Button? = null
    private var stateDetail: TextView? = null
    private var pairDetails: LinearLayout? = null
    private var displayedPairKey: Pair<WindowPair, TouchSide>? = null
    private var lastStatusIcon: Pair<LineIcon, Int>? = null
    private var chosenMode: MirrorMode = MirrorMode.DUAL_STROKE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playUpdates = PlayUpdates(this, savedInstanceState)
        playUpdates.onChanged = ::refreshUpdateDialog
        palette = UiPalette(this)
        settings = AppearanceSettings(this)
        restoreScrollY = savedInstanceState?.getInt("scrollY") ?: 0
        chosenMode = savedInstanceState?.getString("experimentMode")?.let { name ->
            runCatching { MirrorMode.valueOf(name) }.getOrNull()
                ?.takeIf { it != MirrorMode.THUMB }
        } ?: MirrorMode.DUAL_STROKE
        page = savedInstanceState?.getString("page")?.let {
            runCatching { Page.valueOf(it) }.getOrNull()
        } ?: if (settings.onboardingRead) Page.HOME else Page.INTRO
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        playUpdates.save(outState)
        outState.putString("page", page.name)
        if (page == Page.ADVANCED || page == Page.CONFIRM) {
            outState.putString("experimentMode", chosenMode.name)
        }
        if (::scrollContainer.isInitialized) outState.putInt("scrollY", scrollContainer.scrollY)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        openingSystemSettings = false
        uiHandler.removeCallbacks(updateStatus)
        if (::root.isInitialized) {
            refreshHomeStatus()
        }
        if (page == Page.HOME) uiHandler.post(updateStatus)
        playUpdates.resume()
    }

    override fun onPause() {
        uiHandler.removeCallbacks(updateStatus)
        if (updateDialog != null) playUpdates.hideShownOffer()
        playUpdates.pause()
        super.onPause()
    }


    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        playUpdates.result(requestCode, resultCode)
    }

    override fun onDestroy() {
        playUpdates.close()
        updateDialog?.dismiss()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::playUpdates.isInitialized) refreshUpdateDialog()
    }

    private fun canShowUpdate(): Boolean {
        val service = TouchMirrorService.current
        return page == Page.HOME && !accessibilityDisclosureOpen && !openingSystemSettings && !isFinishing &&
            service?.isFloatingVisible != true && (service == null || service.phase == InteractionPhase.OFF) &&
            (hasWindowFocus() || updateDialog?.isShowing == true)
    }

    private fun refreshUpdateDialog() {
        val safe = canShowUpdate()
        if (!safe && updateDialog != null) playUpdates.hideShownOffer()
        val prompt = playUpdates.prompt(safe)
        if (prompt == null) {
            val previous = updateDialog
            updateDialog = null
            displayedUpdate = null
            previous?.dismiss()
            return
        }
        val display = prompt to playUpdates.installationFailed
        if (displayedUpdate == display && updateDialog?.isShowing == true) {
            updateConfirm?.isEnabled = !playUpdates.busy
            return
        }
        updateDialog?.dismiss()
        val title: String
        val message: String
        val label: String
        when (prompt) {
            UpdatePrompt.INSTALL -> {
                title = "업데이트 준비 완료"
                message = if (playUpdates.installationFailed) "설치를 완료하지 못했어요. 다시 시도해 주세요."
                    else "재시작하면 새 버전이 설치돼요."
                label = if (playUpdates.installationFailed) "다시 시도" else "재시작 후 설치"
            }
            UpdatePrompt.RETRY -> {
                title = "업데이트를 시작하지 못했어요"
                message = "연결을 확인한 후 다시 시도해 주세요."
                label = "다시 시도"
            }
            UpdatePrompt.DOWNLOAD, UpdatePrompt.STORE -> {
                title = "업데이트가 있어요"
                message = "Google Play에서 새 버전을 받을 수 있어요."
                label = if (prompt == UpdatePrompt.STORE) "Google Play에서 열기" else "업데이트"
            }
        }

        val body = UiKit.column(this, 24).apply {
            background = UiKit.shape(palette.background, palette.line, UiKit.dp(context, 2).toFloat())
            accessibilityPaneTitle = title
        }
        UiKit.add(body, UiKit.text(this, palette, title, sp = 20f, bold = true).apply {
            isAccessibilityHeading = true
        })
        UiKit.add(body, UiKit.text(this, palette, message, sp = 16f, secondary = true), topDp = 8)
        val later = UiKit.action(this, palette, "나중에", primary = false).apply {
            setOnClickListener { playUpdates.dismiss(prompt) }
        }
        val confirm = UiKit.action(this, palette, label).apply {
            isEnabled = !playUpdates.busy
            setOnClickListener { playUpdates.perform(prompt, ::canShowUpdate) }
        }
        updateConfirm = confirm
        val actions = UiKit.column(this)
        if (viewport.stackToolbarActions || label.length > 12) {
            UiKit.add(actions, later)
            UiKit.add(actions, confirm, topDp = 8)
        } else {
            val row = UiKit.panePair(this, gapDp = 8, primaryWeight = 0.5f)
            UiKit.add(row.primary, later)
            UiKit.add(row.secondary, confirm)
            UiKit.add(actions, row.row)
        }
        UiKit.add(body, actions, topDp = 20)
        val content = ScrollView(this).apply { addView(body) }
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val theme = if (dark) android.R.style.Theme_Material_Dialog_Alert
            else android.R.style.Theme_Material_Light_Dialog_Alert
        val dialog = AlertDialog.Builder(this, theme).create()
        dialog.setView(content, 0, 0, 0, 0)
        dialog.setOnCancelListener { playUpdates.dismiss(prompt) }
        updateDialog = dialog
        displayedUpdate = display
        dialog.show()
        val width = UiKit.dp(this, minOf(380, (viewport.availableWidthDp - 24).coerceAtLeast(1)))
        dialog.window?.setDimAmount(0.48f)
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        playUpdates.noteOfferVisible(prompt)
    }

    private fun render() {
        viewport = AdaptiveLayout.specFor(this)
        scrollContainer = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.background)
            clipToPadding = false
        }
        root = UiKit.centeredScrollContent(
            this, scrollContainer, viewport, maxReadingWidth = page != Page.HOME
        )
        UiKit.applyWindowInsets(scrollContainer)
        setContentView(scrollContainer)
        UiKit.applySystemBarAppearance(this)
        statusCard = null
        statusBadge = null
        statusLabel = null
        permissionStatus = null
        floatingStatus = null
        pairStatus = null
        nextStepStatus = null
        homeActionButton = null
        recoveryFloatingButton = null
        stateDetail = null
        pairDetails = null
        displayedPairKey = null
        lastStatusIcon = null

        when (page) {
            Page.INTRO -> intro()
            Page.HOME -> home()
            Page.GUIDE -> guide()
            Page.CONFIRM -> confirm()
            Page.ADVANCED -> advanced()
            Page.HELP -> help()
        }
        if (restoreScrollY > 0) {
            val previousPosition = restoreScrollY
            restoreScrollY = 0
            scrollContainer.post { scrollContainer.scrollTo(0, previousPosition) }
        }
    }

    private fun go(destination: Page) {
        restoreScrollY = 0
        page = destination
        refreshUpdateDialog()
        uiHandler.removeCallbacks(updateStatus)
        render()
        if (page == Page.HOME) uiHandler.post(updateStatus)
    }

    private fun header(title: String, subtitle: String? = null, back: Boolean = true) {
        if (back) UiKit.add(root, UiKit.toolbar(this, palette, title, back = { go(Page.HOME) }))
        else addTitle(title)
        if (subtitle != null) addBody(subtitle, secondary = true, top = 7)
    }

    private fun addTitle(text: String) {
        UiKit.add(root, UiKit.text(this, palette, text, 26f, true), topDp = 12)
    }

    private fun addBody(text: String, secondary: Boolean = false, top: Int = 10) {
        UiKit.add(root,
            UiKit.text(this, palette, text, 14f, secondary = secondary),
            topDp = top)
    }

    private fun section(text: String, top: Int = 22) {
        UiKit.add(root, UiKit.sectionHeader(this, palette, text), topDp = top)
    }

    private fun card(title: String, body: String, top: Int = 12) {
        val container = UiKit.card(this, palette, 16)
        UiKit.add(container, UiKit.text(this, palette, title, 15f, true))
        UiKit.add(container, UiKit.text(this, palette, body, 13f, secondary = true), topDp = 7)
        UiKit.add(root, container, topDp = top)
    }

    private fun addAction(
        text: String,
        primary: Boolean = true,
        top: Int = 12,
        action: () -> Unit,
    ): Button {
        val view = UiKit.action(this, palette, text, primary)
        view.setOnClickListener { action() }
        UiKit.add(root, view, topDp = top)
        return view
    }

    private fun homeAccess(service: TouchMirrorService? = TouchMirrorService.current): HomeAccess {
        val enabled = if (service != null) true else try {
            val component = ComponentName(this, TouchMirrorService::class.java)
            Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.splitToSequence(':')?.any { ComponentName.unflattenFromString(it) == component } == true
        } catch (_: SecurityException) {
            null
        }
        return HomeAccess(settings.accessibilityDisclosureAccepted, service != null, enabled)
    }

    private fun updateText(view: TextView?, value: String) {
        if (view != null && view.text.toString() != value) view.text = value
    }

    private fun updateStatusRow(view: TextView?, label: String, color: Int) {
        if (view == null) return
        updateText(view, label)
        if (view.tag == color) return
        view.tag = color
        val neutral = color == palette.secondary
        view.background = UiKit.rounded(this, if (neutral) palette.inset else color, 40)
        view.setTextColor(if (neutral) palette.text else AppearanceRules.readableTextColor(color))
    }

    private fun refreshHomeStatus() {
        if (page != Page.HOME) return
        val service = TouchMirrorService.current
        val access = homeAccess(service)
        val permission = access.ready
        val floating = permission && service?.isFloatingVisible == true
        val pair = if (floating) service?.connectedPair else null
        val side = service?.connectedSourceSide ?: TouchSide.LEFT
        val phase = service?.phase
        val display = service?.displayedThumbState
        val recovery = display?.recovery
        val stoppedWithRetry = recovery == InputRecovery.RETRY_SAME_PAIR
        val status = when {
            access.needsConsentOnly -> "앱 내 동의 필요"
            !access.disclosed -> "접근성 권한 필요"
            access.serviceState == HomeServiceState.CONNECTING -> "접근성 서비스 연결 대기"
            access.serviceState == HomeServiceState.UNKNOWN -> "접근성 상태 확인 필요"
            !permission -> "접근성 서비스 꺼짐"
            recovery == InputRecovery.ACCESSIBILITY_SETTINGS -> "접근성 상태 확인 필요"
            recovery == InputRecovery.WAIT_FOR_ANDROID -> "이전 터치 처리 중"
            recovery == InputRecovery.RECONNECT_PAIR -> "분할 앱 다시 연결 필요"
            !floating -> "플로팅 표시 대기"
            display?.label == "오류" || stoppedWithRetry -> "입력 중지"
            display?.label == "보정" -> "영점 조절 중"
            pair == null -> "분할 앱 연결 필요"
            phase == InteractionPhase.ACTIVE -> "실행 중"
            phase == InteractionPhase.PAUSED -> "일시 중지"
            else -> "연결됨 · 실행 대기"
        }
        val statusColor = when {
            !permission -> palette.warning
            display?.label == "오류" -> palette.danger
            stoppedWithRetry -> palette.warning
            pair == null && floating -> palette.warning
            pair != null -> palette.success
            else -> palette.text
        }
        updateText(statusLabel, status)
        val statusIcon = when {
            !permission || display?.label == "오류" || stoppedWithRetry || pair == null && floating ->
                LineIcon.WARNING_BADGE
            pair != null && display?.label != "보정" && phase != InteractionPhase.PAUSED -> LineIcon.CHECK_BADGE
            else -> LineIcon.INFO
        }
        val iconKey = statusIcon to statusColor
        if (lastStatusIcon != iconKey) {
            lastStatusIcon = iconKey
            val outline = (statusColor and 0x00FFFFFF) or 0x66000000
            statusCard?.background = UiKit.rounded(this, palette.tint(statusColor), 16, outline)
            statusBadge?.setImageDrawable(UiKit.icon(this, statusIcon, statusColor, 30))
            statusLabel?.setTextColor(statusColor)
            stateDetail?.setTextColor(statusColor)
        }
        val serviceStatus = service?.statusText ?: "터치 실행 중지"
        val interruption = service?.interruptedTapNotice
        updateText(stateDetail, when {
            access.needsConsentOnly -> "서비스가 켜져 있습니다. 앱에서 다시 동의해 주세요."
            !access.disclosed -> "동의 후 설정에서 DualTouch를 켜세요."
            access.serviceState == HomeServiceState.CONNECTING ->
                "연결이 늦어지면 Android 설정을 확인하세요."
            access.serviceState == HomeServiceState.OFF -> "접근성 설정에서 DualTouch를 켜세요."
            !permission -> "접근성 설정에서 DualTouch를 확인하세요."
            floating || recovery != null -> display?.description ?: serviceStatus
            interruption.isNullOrBlank() || serviceStatus.contains(interruption) -> serviceStatus
            else -> "$serviceStatus\n$interruption"
        })
        val permissionLabel = when (access.serviceState) {
            HomeServiceState.CONNECTED -> if (permission) "연결됨" else "켜짐 · 동의 필요"
            HomeServiceState.CONNECTING -> "연결 대기"
            HomeServiceState.OFF -> if (access.disclosed) "꺼짐" else "설정 필요"
            HomeServiceState.UNKNOWN -> "확인 필요"
        }
        updateStatusRow(permissionStatus, permissionLabel, if (permission) palette.success else palette.warning)
        updateStatusRow(floatingStatus, if (floating) "표시 중" else "대기", if (floating) palette.success else palette.secondary)
        updateStatusRow(pairStatus, if (pair != null) "연결됨" else "연결 필요", if (pair != null) palette.success else palette.warning)
        val key = pair?.let { it to side }
        if (displayedPairKey != key) {
            displayedPairKey = key
            pairDetails?.let { container ->
                container.removeAllViews()
                container.visibility = if (pair != null) View.VISIBLE else View.GONE
                if (pair != null) {
                    val horizontal = pair.orientation == SplitOrientation.HORIZONTAL
                    val first = if (horizontal) "왼쪽" else "위쪽"
                    val second = if (horizontal) "오른쪽" else "아래쪽"
                    val firstTile = appIdentityTile(this, palette, pair.left.packageName,
                        if (side == TouchSide.LEFT) "$first · 조작" else "$first · 전달", pair.orientation)
                    val secondTile = appIdentityTile(this, palette, pair.right.packageName,
                        if (side == TouchSide.RIGHT) "$second · 조작" else "$second · 전달", pair.orientation)
                    if (viewport.stackToolbarActions || !horizontal) {
                        UiKit.add(container, firstTile)
                        UiKit.add(container, secondTile, topDp = 8)
                    } else {
                        val row = UiKit.panePair(this, 8, 0.5f)
                        UiKit.add(row.primary, firstTile)
                        UiKit.add(row.secondary, secondTile)
                        UiKit.add(container, row.row)
                    }
                    UiKit.add(container, UiKit.centeredLabel(this, pair.orientation.directionLabel(side), palette.text, 13f), topDp = 8)
                }
            }
        }
        updateText(nextStepStatus, homeNextStep(permission, floating, pair != null, phase, display))
        nextStepStatus?.visibility =
            if (permission && recovery != InputRecovery.ACCESSIBILITY_SETTINGS) View.VISIBLE else View.GONE
        val action = access.primaryAction(floating, recovery)
        updateText(homeActionButton, action.title)
        homeActionButton?.tag = action
        homeActionButton?.isEnabled = action != HomeAction.WAIT
        val secondary = access.secondaryAction(floating, recovery)
        if (secondary != null) updateText(recoveryFloatingButton, secondary.title)
        recoveryFloatingButton?.tag = secondary
        recoveryFloatingButton?.visibility = if (secondary != null) View.VISIBLE else View.GONE
    }

    private fun performHomeAction(secondary: Boolean) {
        val service = TouchMirrorService.current
        val access = homeAccess(service)
        val floating = service?.isFloatingVisible == true
        val recovery = service?.displayedThumbState?.recovery
        val action = if (secondary) access.secondaryAction(floating, recovery) else access.primaryAction(floating, recovery)
        // A service can bind between status ticks. Never treat a tap on Settings as Show.
        if (action != (if (secondary) recoveryFloatingButton else homeActionButton)?.tag) {
            refreshHomeStatus()
            return
        }
        when (action) {
            HomeAction.PERMISSION -> requestAccessibilitySettings()
            HomeAction.CONSENT -> showAccessibilityConsent()
            HomeAction.SETTINGS -> openAccessibilitySettings()
            HomeAction.WAIT, null -> Unit
            HomeAction.GUIDE -> go(Page.GUIDE)
            HomeAction.HIDE -> service?.hideFloatingControl()
            HomeAction.SHOW -> service?.showFloatingControl()
        }
        refreshHomeStatus()
    }

    private fun intro() {
        if (viewport.widthCategory == WidthCategory.COMPACT) {
            val padding = UiKit.dp(this, 4)
            root.setPadding(padding, 0, padding, padding)
        }
        header("DualTouch", "분할 화면 터치 제어", false)
        addSplitExample()
        addBody(
            "탭하거나 한 손가락으로 끈 뒤 손을 떼면, 두 창의 같은 상대 위치에 동작을 보냅니다.",
            secondary = true,
            top = 6,
        )
        section("사용 순서", 8)
        addSteps(
            listOf(
                "접근성 권한 설정" to "고지 확인 후 Android 설정에서 직접 허용",
                "플로팅 표시" to "홈에서 플로팅 버튼 표시",
                "두 앱 분할 및 연결" to "플로팅 메뉴에서 두 앱과 직접 터치할 방향 승인",
                "플로팅 버튼에서 실행" to "‘연결 후 실행’을 누르세요. 기본 실행 시간은 무제한입니다.",
            ),
            compact = true,
        )
        val safety = UiKit.card(this, palette, 10)
        UiKit.add(safety, UiKit.text(this, palette, "안전한 사용", 15f, true))
        UiKit.add(safety, UiKit.text(this, palette,
            "플로팅 메뉴의 ‘중지’나 볼륨 아래 키로 멈추세요. 접근성 서비스가 터치를 받으면 원래 터치가 취소되거나 전달에 실패할 수 있습니다. " +
                "화면과 터치 경로는 저장하거나 외부로 보내지 않습니다. 금융·결제·비밀번호 화면에서는 사용하지 마세요.",
            13f, secondary = true), topDp = 3)
        UiKit.add(root, safety, topDp = 8)
        addAction("내용을 이해하고 계속", top = 8) {
            settings.onboardingRead = true
            go(Page.HOME)
        }
        addAction("나중에", false, top = 6) { finish() }
    }

    private fun homeRow(parent: LinearLayout): LinearLayout {
        if (parent.childCount > 0) {
            val divider = View(this).apply { setBackgroundColor(palette.line) }
            parent.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        val horizontal = UiKit.dp(this, 16)
        val vertical = UiKit.dp(this, 8)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = UiKit.dp(context, 54)
            setPadding(horizontal, vertical, horizontal, vertical)
        }.also { UiKit.add(parent, it) }
    }

    private fun statusRow(parent: LinearLayout, label: String, kind: LineIcon): TextView {
        val row = homeRow(parent)
        val icon = UiKit.iconView(this, kind, palette.text, 22)
        row.addView(icon, LinearLayout.LayoutParams(UiKit.dp(this, 24), UiKit.dp(this, 24)))
        val title = UiKit.text(this, palette, label, 15f, true)
        val value = UiKit.text(this, palette, "", 13f, true).apply {
            val horizontal = UiKit.dp(context, 10)
            val vertical = UiKit.dp(context, 4)
            gravity = Gravity.CENTER
            setPadding(horizontal, vertical, horizontal, vertical)
        }
        val badgeParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (viewport.stackSettingValues) {
            val labels = UiKit.column(this)
            UiKit.add(labels, title)
            badgeParams.topMargin = UiKit.dp(this, 4)
            labels.addView(value, badgeParams)
            row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(this@MainActivity, 10)
            })
        } else {
            row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(this@MainActivity, 10)
                marginEnd = UiKit.dp(this@MainActivity, 8)
            })
            row.addView(value, badgeParams)
        }
        return value
    }

    private fun helpLink(parent: LinearLayout, label: String, action: () -> Unit) {
        val row = homeRow(parent).apply {
            background = UiKit.rowFeedback(context, palette)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
        row.addView(UiKit.text(this, palette, label, 15f, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(UiKit.iconView(this, LineIcon.CHEVRON, palette.secondary, 20),
            LinearLayout.LayoutParams(UiKit.dp(this, 20), UiKit.dp(this, 24)))
    }

    private fun openDisplaySettings() = startActivity(Intent(this, SettingsActivity::class.java))

    private fun home() {
        if (viewport.widthCategory == WidthCategory.COMPACT) {
            val padding = UiKit.dp(this, 4)
            root.setPadding(padding, UiKit.dp(this, 6), padding, UiKit.dp(this, 20))
        }
        UiKit.add(root, UiKit.toolbar(this, palette, "DualTouch", trailing = "표시 설정", onTrailing = { openDisplaySettings() }, trailingIcon = LineIcon.GEAR, stackTrailing = viewport.stackToolbarActions))
        val pageRoot = root
        val primary: LinearLayout
        val secondary: LinearLayout
        if (viewport.useTwoPanes) {
            val panes = UiKit.panePair(this, viewport.paneGapDp, 0.46f)
            UiKit.add(pageRoot, panes.row, topDp = 16)
            primary = panes.primary
            secondary = panes.secondary
        } else {
            primary = pageRoot
            secondary = pageRoot
        }

        root = primary
        UiKit.add(root, UiKit.text(this, palette, "현재 상태", 14f, true, secondary = true).apply {
            isAccessibilityHeading = true
        }, topDp = if (viewport.useTwoPanes) 0 else 16)
        val stateCard = UiKit.column(this, 14)
        statusCard = stateCard
        val summary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = UiKit.iconView(this, LineIcon.INFO, palette.text, 30)
        statusBadge = badge
        summary.addView(badge, LinearLayout.LayoutParams(UiKit.dp(this, 30), UiKit.dp(this, 30)))
        val message = UiKit.column(this)
        statusLabel = UiKit.text(this, palette, "", 17f, true)
        stateDetail = UiKit.text(this, palette, "", 14f)
        UiKit.add(message, requireNotNull(statusLabel))
        UiKit.add(message, requireNotNull(stateDetail), topDp = 2)
        summary.addView(message, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = UiKit.dp(this@MainActivity, 12)
        })
        UiKit.add(stateCard, summary)
        pairDetails = UiKit.column(this).apply { visibility = View.GONE }
        UiKit.add(stateCard, requireNotNull(pairDetails), topDp = 12)
        UiKit.add(root, stateCard, topDp = 8)
        val actionFirst = viewport.stackToolbarActions || viewport.availableHeightDp < 480
        if (actionFirst) homeActionButton = addAction("", top = 12) { performHomeAction(secondary = false) }
        val readiness = UiKit.card(this, palette, 0)
        permissionStatus = statusRow(readiness, "접근성 권한", LineIcon.ACCESSIBILITY)
        floatingStatus = statusRow(readiness, "플로팅 버튼", LineIcon.FLOATING)
        pairStatus = statusRow(readiness, "분할 앱 연결", LineIcon.SPLIT)
        UiKit.add(root, readiness, topDp = 16)

        if (!actionFirst) homeActionButton = addAction("", top = 16) { performHomeAction(secondary = false) }
        nextStepStatus = UiKit.text(this, palette, "", 13f, secondary = true)
        UiKit.add(root, requireNotNull(nextStepStatus), topDp = 12)
        recoveryFloatingButton = addAction("", primary = false) { performHomeAction(secondary = true) }

        root = secondary
        val links = UiKit.card(this, palette, 0).apply { clipToOutline = true }
        helpLink(links, "분할 화면 안내") { go(Page.GUIDE) }
        helpLink(links, "접근성 권한 안내") { showAccessibilityConsent() }
        helpLink(links, "오류·중지 안내") { go(Page.HELP) }
        helpLink(links, "개인정보처리방침") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.privacy_policy_url))))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "웹 브라우저를 사용할 수 없습니다.", Toast.LENGTH_LONG).show()
            }
        }
        UiKit.add(root, links, topDp = if (viewport.useTwoPanes) 0 else 16)
        if (viewport.useTwoPanes) {
            card("사용 준비", "두 앱을 분할 화면으로 열고 플로팅 메뉴에서 앱과 방향을 승인하세요. 메뉴가 다시 열리면 ‘연결 후 실행’을 누르세요.")
        }
        card("안전한 사용", "탭과 드래그는 손을 뗀 뒤 전달합니다. 기본 실행 시간은 무제한입니다. ‘표시 설정’에서 실행 시간을 정하거나 반대편 터치 위치 표시를 끌 수 있습니다. " +
            "입력만 멈추려면 플로팅 메뉴에서 ‘중지’를 누르세요. $emergencyStopHelp " +
            "입력이 누락되거나 원래 터치가 취소될 수 있으니 결제·송금·삭제 등 민감한 작업에는 사용하지 마세요.", top = 16)
        root = pageRoot
        refreshHomeStatus()
    }

    private fun requestAccessibilitySettings() {
        if (settings.accessibilityDisclosureAccepted) {
            openAccessibilitySettings()
        } else {
            showAccessibilityConsent()
        }
    }

    private fun showAccessibilityConsent() {
        val needsSettings = homeAccess().openSettingsAfterConsent
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val theme = if (dark) android.R.style.Theme_Material_Dialog_Alert
            else android.R.style.Theme_Material_Light_Dialog_Alert
        val disclosure = listOf(
            "사용 목적" to
                "DualTouch는 승인한 두 분할 창에 짧은 탭과 한 손가락 드래그를 전달하고 플로팅 버튼과 반대편 터치 위치를 표시하기 위해 접근성 서비스를 사용합니다.",
            "일시적으로 확인하는 정보" to
                ("연결 후보와 승인된 창의 패키지명·식별자·위치·가림을 확인합니다. 안전을 위해 입력 포커스도 확인합니다. 터치 위치를 계산할 때 화면의 글자나 조작 항목은 조회하지 않습니다. " +
                    "비밀번호나 활성 입력란을 감지하면 멈춥니다. 선택하지 않은 비밀번호 칸은 놓칠 수 있습니다. 긴급 중지용 볼륨 아래 키를 구분합니다. " +
                    "실행 중에는 터치 좌표·이동 경로·시간·손가락 수를 확인합니다. 이 정보는 기기 안에서만 일시 처리하며 저장하거나 외부로 보내지 않습니다."),
            "자동 입력의 제한과 위험" to
                ("두 창과 방향을 승인한 뒤 ‘연결 후 실행’을 누르면 선택한 창에서 시작한 동작을 반대편에도 전달합니다. 탭과 드래그는 손을 떼면 좌표를 기준으로 양쪽 창에 함께 보냅니다. " +
                    "기본 실행 시간은 무제한이며 ‘표시 설정’에서 제한할 수 있습니다. 플로팅 메뉴의 ‘중지’나 볼륨 아래 키로 멈추세요. " +
                    "앱에 따라 한쪽만 반응하거나 두 손가락 입력으로 인식할 수 있습니다. 모든 민감한 화면을 구분할 수 없으니 결제나 송금에는 사용하지 마세요."),
            "Android 설정" to if (needsSettings) {
                "동의하면 Android 접근성 설정이 열립니다. 설치된 앱에서 DualTouch를 직접 켜세요."
            } else {
                "Android 서비스는 이미 켜져 있습니다. 동의 후 홈에서 연결 상태를 확인하세요."
            },
        )
        val dialog = AlertDialog.Builder(this, theme).create()
        val padding = if (viewport.stackToolbarActions) 12 else 16
        val body = UiKit.column(this, padding).apply {
            setBackgroundColor(palette.background)
            accessibilityPaneTitle = "접근성 권한"
        }
        val message = UiKit.column(this)
        UiKit.add(message, UiKit.text(this, palette, "접근성 권한", 19f, true).apply {
            isAccessibilityHeading = true
        }, bottomDp = 8)
        val summary = listOf(
            "두 앱에 탭과 드래그 전달",
            "화면 저장·전송 없음",
            "원래 터치 취소 가능",
            if (needsSettings) "설정에서 직접 켜기" else "접근성 서비스 켜짐",
        )
        summary.forEach { item ->
            UiKit.add(message, UiKit.text(this, palette, item, 13f).apply {
                includeFontPadding = false
                setLineSpacing(0f, 1f)
            }, topDp = 4)
        }
        UiKit.add(message, UiKit.text(this, palette, "스크롤해 자세히 보기", 13f, true).apply {
            isAccessibilityHeading = true
        }, topDp = 12)
        disclosure.forEach { (title, detail) ->
            UiKit.add(message, UiKit.text(this, palette, title, 14f, true).apply {
                isAccessibilityHeading = true
            }, topDp = 10)
            UiKit.add(message, UiKit.text(this, palette, detail, 14f), topDp = 4)
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            addView(message)
        }
        val actions = UiKit.column(this)
        val agreement = CheckBox(this).apply {
            text = "내용을 확인했으며 동의합니다"
            textSize = 13f
            minHeight = UiKit.dp(this@MainActivity, 48)
            setTextColor(palette.text)
            buttonTintList = ColorStateList.valueOf(palette.text)
        }
        UiKit.add(actions, agreement, topDp = 6)
        val confirm = UiKit.action(this, palette, if (needsSettings) "동의하고 설정 열기" else "동의하고 계속").apply {
            isEnabled = false
            if (viewport.stackToolbarActions) {
                val inset = UiKit.dp(this@MainActivity, 8)
                setPadding(inset, inset, inset, inset)
            }
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(palette.secondary, palette.buttonText),
            ))
            setOnClickListener {
                if (agreement.isChecked) {
                    settings.accessibilityDisclosureAccepted = true
                    dialog.dismiss()
                    if (homeAccess().openSettingsAfterConsent) openAccessibilitySettings() else go(Page.HOME)
                }
            }
        }
        agreement.setOnCheckedChangeListener { _, checked -> confirm.isEnabled = checked }
        UiKit.add(actions, confirm, topDp = 4)
        UiKit.add(actions, UiKit.action(this, palette, "나중에", primary = false).apply {
            setOnClickListener { dialog.dismiss() }
        }, topDp = 6)
        val width = UiKit.dp(this, minOf((viewport.availableWidthDp - 24).coerceAtLeast(1), 560))
        val height = UiKit.dp(this, minOf((viewport.availableHeightDp - 24).coerceAtLeast(1), 720))
        val contentWidth = (width - UiKit.dp(this, 32 + padding * 2)).coerceAtLeast(1)
        actions.measure(View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val readableHeight = UiKit.dp(this, if (viewport.fontScale >= 1.5f) 240 else 144)
        if (viewport.fontScale < 1.5f && height - UiKit.dp(this, padding * 2) - actions.measuredHeight >= readableHeight) {
            body.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            UiKit.add(body, actions)
        } else {
            UiKit.add(message, actions, topDp = 12)
            body.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        dialog.setView(body, 0, 0, 0, 0)
        accessibilityDisclosureOpen = true
        dialog.setOnDismissListener {
            accessibilityDisclosureOpen = false
            refreshUpdateDialog()
        }
        dialog.show()
        dialog.window?.setLayout(width, height)
    }

    private fun openAccessibilitySettings() {
        if (launchSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)) return
        val opened = launchSystemSettings(Settings.ACTION_SETTINGS)
        val path = "설정 → 접근성 → 설치된 앱 → DualTouch"
        val message = if (opened) "$path 순서로 이동하세요." else "설정을 열 수 없습니다. ${path}에서 직접 설정하세요."
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun launchSystemSettings(action: String): Boolean {
        return try {
            startActivity(Intent(action))
            openingSystemSettings = true
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun addSteps(steps: List<Pair<String, String>>, compact: Boolean = false) {
        val container = UiKit.card(this, palette, if (compact) 10 else 12)
        val dividerGap = if (compact) 2 else 8
        steps.forEachIndexed { index, (title, detail) ->
            if (index > 0) {
                val divider = View(this).apply {
                    setBackgroundColor(palette.line)
                }
                container.addView(divider, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiKit.dp(this, 1),
                ).apply {
                    topMargin = UiKit.dp(this@MainActivity, dividerGap)
                    bottomMargin = topMargin
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            val number = UiKit.centeredLabel(this, (index + 1).toString(), palette.buttonText, 14f).apply {
                background = UiKit.rounded(context, palette.button, 10)
                setPadding(UiKit.dp(this@MainActivity, 4), UiKit.dp(this@MainActivity, 5),
                    UiKit.dp(this@MainActivity, 4), UiKit.dp(this@MainActivity, 5))
            }
            row.addView(number, LinearLayout.LayoutParams(UiKit.dp(this, 32), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@MainActivity, 10)
            })
            val body = UiKit.column(this)
            UiKit.add(body, UiKit.text(this, palette, title, 15f, true))
            UiKit.add(body, UiKit.text(this, palette, detail, if (compact) 13f else 14f, secondary = true),
                topDp = if (compact) 2 else 4)
            row.addView(body, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            UiKit.add(container, row)
        }
        UiKit.add(root, container, topDp = if (compact) 6 else 10)
    }

    private fun addSplitExample() {
        val sample = UiKit.card(this, palette, 9)
        UiKit.add(sample, UiKit.text(this, palette, "동작 원리 예시", 15f, true))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun examplePane(label: String, color: Int): LinearLayout {
            return UiKit.column(this, 6).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                background = UiKit.rounded(context, palette.inset, 10, palette.line)
                UiKit.add(this, UiKit.centeredLabel(this@MainActivity, label, palette.text, 14f))
                val marker = View(this@MainActivity).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(color)
                        setStroke(UiKit.dp(this@MainActivity, 1).coerceAtLeast(1), 0xFF191919.toInt())
                    }
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(marker, LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 24),
                    UiKit.dp(this@MainActivity, 24)).apply { topMargin = UiKit.dp(this@MainActivity, 6) })
            }
        }
        row.addView(examplePane("앱 A · 조작", 0xFFC62828.toInt()),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(UiKit.centeredLabel(this, "→", palette.text, 20f),
            LinearLayout.LayoutParams(UiKit.dp(this, 36), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(examplePane("앱 B · 전달", 0xFFFFFFFF.toInt()),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        UiKit.add(sample, row, topDp = 6)
        UiKit.add(root, sample, topDp = 9)
    }

    private fun addLayoutExamples() {
        section("분할 배치 예시", 20)
        val container = UiKit.card(this, palette, 12)
        val examples = listOf("5:5" to 0.5f, "6:4" to 0.6f, "7:3" to 0.7f, "상하" to null)
        val columns = if (viewport.contentWidthForReadingDp >= 370 &&
            resources.configuration.fontScale < 1.3f) 4 else 2
        examples.chunked(columns).forEachIndexed { index, items ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBaselineAligned(false)
            }
            items.forEachIndexed { column, (label, fraction) ->
                val tile = UiKit.column(this)
                val diagram = LinearLayout(this).apply {
                    orientation = if (fraction == null) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                    background = UiKit.rounded(context, palette.inset, 8, palette.line)
                    clipToOutline = true
                    contentDescription = if (fraction == null) "상하 분할 예시" else "$label 좌우 분할 예시"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                val diagramHeight = UiKit.dp(this, maxOf(52, (52 * resources.configuration.fontScale).toInt()))
                listOf("A", "B").forEachIndexed { side, name ->
                    val pane = UiKit.centeredLabel(this, name, palette.text, 12f).apply {
                        background = UiKit.rounded(context, palette.inset, 6, palette.actionLine)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    val share = if (side == 0) fraction ?: 0.5f else 1f - (fraction ?: 0.5f)
                    val params = if (fraction == null)
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, share)
                    else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, share)
                    diagram.addView(pane, params)
                }
                tile.addView(diagram, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, diagramHeight))
                UiKit.add(tile, UiKit.centeredLabel(this, label, palette.text, 12f), topDp = 4)
                row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (column < items.lastIndex) marginEnd = UiKit.dp(this@MainActivity, 8)
                })
            }
            UiKit.add(container, row, topDp = if (index == 0) 0 else 10)
        }
        UiKit.add(root, container, topDp = 10)
    }

    private fun guide() {
        header("실제 분할 앱 연결", "Android에서 두 앱을 분할한 뒤 연결하세요.")
        addBody("먼저 접근성 서비스 목적에 동의하고 Android 설정에서 활성화한 뒤 홈에서 플로팅 버튼을 표시하세요.", secondary = true)
        section("연결 순서", 20)
        addSteps(listOf(
            "최근 앱에서 분할 화면 열기" to "최근 앱에서 첫 번째 앱 아이콘을 눌러 분할 화면 열기를 선택합니다.",
            "두 번째 앱 선택" to "두 칸에는 동기화할 앱을 하나씩 엽니다. DualTouch는 플로팅 버튼으로 조작합니다. 삼성 기기의 Edge 패널도 이용할 수 있으며, 메뉴 이름은 기기마다 다릅니다.",
            "앱 연결 및 방향 승인" to "플로팅 메뉴에서 ‘좌우 선택과 앱 연결’ 또는 ‘상하 선택과 앱 연결’을 누르세요. 앱 이름과 패키지를 확인하고 직접 터치할 방향을 승인하세요. 앱을 찾지 못하면 안내에 따라 다시 검색하세요.",
            "연결 후 실행" to "승인하면 메뉴가 다시 열립니다. 같은 자리의 ‘연결 후 실행’을 눌러 시작하세요. 앱이나 방향을 바꾸려면 방향 옆 ‘변경’을 누르세요."
        ))
        addLayoutExamples()
        addBody("좌우·상하 분할에서 실제 창을 확인합니다. 서로 크기가 다른 두 창도 Android 분할 조건에 맞으면 연결할 수 있습니다. 같은 앱 두 창은 앱과 OS가 허용할 때만 가능합니다.", secondary = true)
        card("탭과 드래그",
            "‘조작’으로 선택한 창을 짧게 누르거나 한 손가락으로 목록이나 슬라이더를 끌어 보세요. 반대편에서 시작하면 그 창만 조작합니다. " +
                "빠른 탭은 두 번 누르기를 구분하려고 첫 누름부터 최대 0.3초 기다립니다. 가만히 길게 누르기와 여러 손가락 입력은 지원하지 않습니다.")
        card("드래그 전달 방식",
            "탭과 드래그는 손을 떼면 두 창의 크기에 맞춘 좌표로 함께 보냅니다. 반대편에서 같은 버튼을 찾지 않습니다. 배치가 다르면 다른 항목이 눌리거나 스크롤 거리가 달라질 수 있습니다.")
        card("반대편 터치 위치와 영점 조절",
            "점선 원은 예상 위치, 실선 원은 전송을 마친 위치입니다. 실선이 보여도 앱에서 동작이 실행되지 않을 수 있습니다. " +
                "위치가 어긋나면 ‘영점 조절’에서 자동점을 옮기고 저장하세요. 보정은 현재 연결과 방향에 적용됩니다.")
        card("긴급 중지",
            "기본 실행 시간은 무제한입니다. ‘표시 설정’에서 시간을 정하면 다음 실행부터 적용됩니다. 플로팅 메뉴에서 ‘중지’를 누르거나 설정한 시간이 지나면 입력만 멈춥니다. " +
                "$emergencyStopHelp 화면 구성이 바뀌면 다시 연결하세요.")
        addAction("홈으로 돌아가기", top = 20) { go(Page.HOME) }
    }

    private fun experimentLabel(mode: MirrorMode): String = when (mode) {
        MirrorMode.DUAL_STROKE -> "동시 두 스트로크"
        MirrorMode.SEQUENTIAL -> "순차 두 탭"
        MirrorMode.NODE_CLICK -> "접근성 노드 클릭"
        else -> "지원하지 않는 실험"
    }

    private fun confirm() {
        header("입력 실험 확인", "직접 터치 재생과 자동 입력이 정상 작동하는지는 아직 미검증입니다.")
        card("미검증 개발 실험", "일반 사용자용 기능이 아니며 실제 작동을 보장하지 않습니다.")
        card("선택한 실험", experimentLabel(chosenMode))
        card("실험 대상",
            "전용 Test Left와 Test Right 두 개의 분할 창에서만 동작합니다. " +
                "실제 개인 앱에서는 사용할 수 없습니다.")
        card("중지 방법",
            "실행 후 20초 또는 볼륨 아래 키로 중단됩니다. " +
                "실험 중 스크롤·멀티터치 사용 시 입력이 취소될 수 있습니다. 원래 터치가 재현되지 않을 수 있습니다.")
        addBody("권한이 없으면 고지 및 설정을 먼저 확인합니다. 실제 테스트 창의 안전 조건을 충족해야 입력이 시작됩니다.", secondary = true)
        addAction("선택 실험 시작", top = 20) {
            val service = TouchMirrorService.current
            when {
                !settings.accessibilityDisclosureAccepted || service == null -> requestAccessibilitySettings()
                service.startExperiment(chosenMode) -> go(Page.HOME)
                else -> go(Page.HELP)
            }
        }
        addAction("취소", false) { go(Page.HOME) }
    }

    private fun advanced() {
        header("추가 입력 방식", "플로팅 버튼 외 Android 접근성 입력 경로를 비교하는 기술 실험입니다.")
        card("개발 실험 · 미검증",
            "일반 사용자 화면에는 진입점이 없습니다. 전용 Test Left / Test Right 두 창에만 한정하며 실제 작동을 보장하지 않습니다.")
        section("입력 방식 선택", 18)
        val choices = listOf(MirrorMode.DUAL_STROKE, MirrorMode.SEQUENTIAL, MirrorMode.NODE_CLICK)
            .map { it to experimentLabel(it) }
        val group = RadioGroup(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val radioButtons = choices.map { (mode, label) ->
            RadioButton(this).apply {
                id = android.view.View.generateViewId()
                text = label
                setTextColor(palette.text)
                textSize = 15f
                minHeight = UiKit.dp(this@MainActivity, 48)
                isChecked = mode == chosenMode
                group.addView(this)
            }
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            val found = radioButtons.indexOfFirst { it.id == checkedId }
            if (found >= 0) chosenMode = choices[found].first
        }
        group.background = UiKit.shape(palette.background, palette.line)
        UiKit.add(root, group, topDp = 14)
        card("기본 플로팅 버튼과 구분",
            "다음 방식은 실제 터치 이벤트를 가로챌 수 있습니다. 사용자가 명시적으로 선택한 경우에만 실행합니다.")
        addAction("실험 진행", top = 20) { go(Page.CONFIRM) }
    }

    private fun help() {
        header("오류·중지 안내", "화면이 잠기거나 승인한 창이 바뀌면 터치 전달을 멈춥니다.")
        val service = TouchMirrorService.current
        val status = service?.statusText ?: "접근성 서비스 OFF"
        card("마지막 서비스 상태", status, top = 12)
        section("문제 해결", 20)
        card("플로팅이 보이지 않을 때",
            "접근성 서비스가 활성인지 확인하고, 홈에서 '플로팅 표시'를 선택하세요.")
        card("두 창을 인식하지 못할 때",
            "두 앱을 분할 화면으로 열고 플로팅 메뉴에서 두 창과 방향을 승인하세요. 키보드나 시스템 창을 닫고 다시 검색한 뒤 ‘연결 후 실행’을 누르세요.")
        card("터치를 건너뛸 때",
            "‘안쪽 터치’가 보이면 창 가장자리에서 조금 떨어진 곳을 누르세요. ‘더 길게’가 보이면 두 창에서 모두 움직일 만큼 끌어 주세요.")
        card("드래그가 늦거나 한쪽만 움직일 때",
            "손을 뗀 뒤 양쪽 창에 전달합니다. 점선은 예상 위치, 실선은 전송 완료를 뜻합니다. 한쪽만 움직였다면 두 앱의 상태를 먼저 확인하세요.")
        card("반대편에 원이 보이지 않을 때",
            "‘표시 설정’에서 ‘반대편 터치 위치 표시’를 켜고 직접 터치할 창에서 시작하세요. 이 옵션을 끄면 원만 사라집니다.")
        card("이전 터치 처리 종료를 확인할 수 없을 때",
            "새 입력을 실행하지 마세요. Android 접근성 설정에서 서비스를 끈 뒤 필요한 경우 다시 허용하고 두 창을 다시 승인하세요.")
        card("긴급 중지",
            "$emergencyStopHelp 원래 터치가 작동하지 않거나 " +
                "두 앱 외에 입력이 발생하면 Android 접근성 설정에서 서비스를 비활성화하세요.")
        addAction("플로팅 숨기기", false) {
            TouchMirrorService.current?.hideFloatingControl()
            go(Page.HOME)
        }
        addAction("Android 접근성 설정 열기", false) { requestAccessibilitySettings() }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (page != Page.HOME && page != Page.INTRO) {
            go(Page.HOME)
        } else {
            super.onBackPressed()
        }
    }
}

