package com.hebi.dualtouch.probeleft

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Dialog
import android.app.Instrumentation
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Debug instrumentation installed with the optional counter APK only. */
class OverlayCaptureRunner : Instrumentation() {
    companion object {
        private const val APP = "com.hebi.dualtouch"
        private const val LEFT = "com.hebi.dualtouch.probeleft"
        private const val RIGHT = "com.hebi.dualtouch.proberight"
        private const val SERVICE = "$APP/.TouchMirrorService"
        private const val SETTINGS = "com.android.settings"
        private val LAUNCHER_ANR_FOCUS = Regex(
            """(?m)^\s*mCurrentFocus=Window\{[^\n]*Application Not Responding: com\.google\.android\.apps\.nexuslauncher\}"""
        )
        private const val PROBE_ACTIVITY = "com.hebi.dualtouch.probe.ProbeActivity"
        private const val WMSHELL = "dumpsys activity service SystemUIService WMShell"
        private const val VERTICAL_TOUCH = "vertical-touch"
        private const val UPPER_TO_LOWER = "위쪽 조작 → 아래쪽 전달"
        private const val CENTER = "중앙"
        private const val DUPLICATE_OBSERVATION_MS = 1500L
        private const val PROBE_CYCLES = 2
        private val LOCAL_DIRECTIONS = mapOf(
            "left-to-right" to "왼쪽 조작 → 오른쪽 전달",
            "right-to-left" to "오른쪽 조작 → 왼쪽 전달",
            "top-to-bottom" to UPPER_TO_LOWER,
            "bottom-to-top" to "아래쪽 조작 → 위쪽 전달",
        )
        private const val START = "연결 후 실행"
        private val CONNECTION_LABELS = setOf("좌우 선택과 앱 연결", "상하 선택과 앱 연결")
    }

    private lateinit var automation: UiAutomation
    private lateinit var output: File
    private var source = ""
    private var scenario = ""
    private var stage = "setup"
    private var trial = ""
    private val captures = JSONArray()
    private val observations = JSONArray()
    private var dragTrial = false
    private var selectedRunDurationSeconds: Int? = null
    private val localTrial get() = scenario in LOCAL_DIRECTIONS
    private val touchTrial get() = localTrial || scenario == VERTICAL_TOUCH
    private val usesVerticalSplit get() = scenario in setOf("vertical-idle", VERTICAL_TOUCH, "top-to-bottom", "bottom-to-top")

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        source = arguments?.getString("source_sha").orEmpty()
        scenario = arguments?.getString("scenario").orEmpty()
        trial = arguments?.getString("trial").orEmpty()
        dragTrial = arguments?.getString("dragTrial") == "true"
        start()
    }

    override fun onStart() {
        output = if (localTrial) {
            require(Regex("[a-zA-Z0-9-]{1,80}").matches(trial))
            File(targetContext.filesDir, "local-touch/$trial").apply { check(mkdirs()) }
        } else File(targetContext.filesDir, "overlay-capture").apply {
            deleteRecursively()
            mkdirs()
        }
        var error: String? = null
        try {
            check(Regex("[a-f0-9]{40}").matches(source)) { "Missing exact source SHA" }
            check(targetContext.packageName == LEFT)
            check(localTrial || scenario in setOf("countdown", "calibration", "home-return", "vertical-idle", VERTICAL_TOUCH)) {
                "Unknown scenario"
            }
            check(!dragTrial || scenario == "left-to-right") { "Drag trial requires the local left-to-right fixture" }
            if (scenario == VERTICAL_TOUCH) {
                val display = targetContext.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                check(Build.VERSION.SDK_INT == 36 && display?.rotation == Surface.ROTATION_0) {
                    "API 36 with an unrotated primary display is required"
                }
            }
            automation = checkNotNull(getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
            val info = checkNotNull(automation.serviceInfo)
            val observerOriginallyRequestedKeys =
                (info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0
            info.flags = (info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) and
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
            automation.serviceInfo = info
            val observerFlags = checkNotNull(automation.serviceInfo).flags
            check((observerFlags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) == 0) {
                "Fixture observer must not request key filtering"
            }
            observations.put(JSONObject().put("observer_requested_key_filter_before", observerOriginallyRequestedKeys)
                .put("observer_requests_key_filter_after", false))
            runCapture()
        } catch (failure: Exception) {
            error = "$stage: ${failure.message ?: failure.javaClass.simpleName}"
            if (dragTrial) {
                val frame = failure.stackTrace.firstOrNull {
                    it.fileName == "OverlayCaptureRunner.kt" || it.fileName == "DragTrial.kt"
                }
                observations.put(JSONObject().put("failed_stage", stage)
                    .put("failure_source", frame?.fileName).put("failure_line", frame?.lineNumber))
                runCatching { captureCoordinateFailure() }
            }
            if (::automation.isInitialized && !dragTrial) {
                runCatching {
                    observations.put(JSONObject().put("failed_stage", stage)
                        .put("fixture_foreground", activeApplicationPackage()?.takeIf { it in setOf(APP, SETTINGS, LEFT, RIGHT) } ?: "other_or_unknown")
                        .put("service_enabled_in_settings", serviceEnabledInSettings())
                        .put("controller_thumb_state", visibleNodes().firstOrNull {
                            it.pkg == APP && it.description.startsWith("DualTouch 플로팅 버튼.")
                        }?.description ?: JSONObject.NULL)
                        .put("fixture_visible_labels", JSONArray(visibleNodes()
                            .filter { it.pkg in setOf(APP, SETTINGS, LEFT, RIGHT) }
                            .map { it.text }.filter { it.isNotBlank() }.distinct().take(60))))
                }
                runCatching { screenshot("diagnostic-failure", "diagnostic only; not a design match", false) }
            }
        } finally {
            if (::automation.isInitialized) {
                // Cleanup only, never evidence of emergency-stop success.
                runCatching { shell("am force-stop $APP") }
            }
            if (scenario == VERTICAL_TOUCH) File(output, "touch-request.json").delete()
            writeCaptureReport("report.json", error == null, error)
            finish(if (error == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("stream", "\nOverlay capture: ${error ?: "completed"}\n") })
        }
    }

    private fun writeCaptureReport(filename: String, completed: Boolean, error: String?) {
        val report = JSONObject()
            .put(if (localTrial) "base_commit" else "source_commit", source)
            .put("scenario", scenario)
            .put("android_api", Build.VERSION.SDK_INT)
            .put("environment", "disposable Android emulator; real probe app windows")
            .put("physical_foldable_verified", false)
            .put("touch_mirroring_verified", false)
            .put("captures", captures)
            .put("observations", observations)
            .put("completed", completed)
            .put("error", error ?: JSONObject.NULL)
        writeJson(filename, report)
    }

    private fun writeJson(filename: String, value: JSONObject) {
        val atomic = android.util.AtomicFile(File(output, filename))
        val stream = atomic.startWrite()
        try {
            stream.write(value.toString(2).toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private fun checkpoint() =
        writeCaptureReport("checkpoint.json", false, "Scenario has not completed")

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun waitFor(description: String, timeoutMs: Long = 15000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            if (condition()) return
            SystemClock.sleep(250)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timeout: $description")
    }

    private data class VisibleNode(
        val pkg: String,
        val text: String,
        val description: String,
        val state: String,
        val bounds: Rect,
        val className: String,
        val enabled: Boolean,
        val clickable: Boolean,
        val checked: Boolean,
        val tapEvidence: List<Long>?,
    )

    private fun VisibleNode.isThumb() = pkg == APP && className == "android.widget.ImageButton" &&
        enabled && clickable && text.isEmpty() && description.startsWith("DualTouch 플로팅 버튼.")

    private fun VisibleNode.isReadyThumb() = isThumb() && state == "대기" &&
        description.startsWith("DualTouch 플로팅 버튼. 연결됨 · 실행 대기")

    private fun VisibleNode.isBlockedThumb() = isThumb() &&
        (state == "오류" || (state == "대기" && description.startsWith("DualTouch 플로팅 버튼. 입력 일시 중지")))

    private fun VisibleNode.isNativeAction(label: String): Boolean {
        val minimum = (48 * targetContext.resources.displayMetrics.density).toInt()
        return pkg == APP && text == label && className == "android.widget.Button" &&
            enabled && clickable && bounds.width() >= minimum && bounds.height() >= minimum
    }

    private fun visibleNodes(focusedWindowId: Int? = null): List<VisibleNode> {
        val result = mutableListOf<VisibleNode>()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || result.size >= 3000) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (node.isVisibleToUser && !rect.isEmpty) {
                result.add(VisibleNode(node.packageName?.toString().orEmpty(),
                    node.text?.toString().orEmpty(), node.contentDescription?.toString().orEmpty(),
                    node.stateDescription?.toString().orEmpty(), rect,
                    node.className?.toString().orEmpty(), node.isEnabled, node.isClickable, node.isChecked,
                    if (node.packageName?.toString() in setOf(LEFT, RIGHT))
                        node.extras.getLongArray("dualtouch.probe.tap")?.toList() else null))
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        for (window in automation.windows) {
            if (focusedWindowId != null && (window.id != focusedWindowId || !window.isFocused ||
                    window.displayId != Display.DEFAULT_DISPLAY)) continue
            val root = window.root ?: continue
            try { visit(root, 0) } finally { root.recycle() }
        }
        return result
    }

    private fun awaitNode(description: String, timeoutMs: Long = 15000, predicate: (VisibleNode) -> Boolean): VisibleNode {
        var found: VisibleNode? = null
        waitFor(description, timeoutMs) {
            found = visibleNodes().firstOrNull(predicate)
            found != null
        }
        return requireNotNull(found)
    }

    private fun tap(node: VisibleNode) {
        shell("input tap ${node.bounds.centerX()} ${node.bounds.centerY()}")
        SystemClock.sleep(450)
    }

    private fun tapText(pkg: String, value: String) = tap(awaitNode(value) { it.pkg == pkg && it.text == value })

    // Use only an actual scrollable widget in the expected package, before enabling
    // touch mirroring. This avoids blind swipes or injected app preference changes.
    private fun scrollContent(pkg: String, allowOverlay: Boolean = false, forward: Boolean = true): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        fun scroll(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 40) return false
            if (node.packageName?.toString() == pkg && node.isVisibleToUser &&
                node.isScrollable && node.performAction(action)) {
                return true
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (scroll(child, depth + 1)) return true } finally { child.recycle() }
            }
            return false
        }
        for (window in automation.windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                !(allowOverlay && window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) continue
            val root = window.root ?: continue
            try {
                if (root.packageName?.toString() == pkg && scroll(root, 0)) return true
            } finally { root.recycle() }
        }
        return false
    }

    private fun awaitWithScroll(
        pkg: String,
        description: String,
        allowOverlay: Boolean = false,
        predicate: (VisibleNode) -> Boolean,
    ): VisibleNode {
        repeat(8) { attempt ->
            val found = runCatching {
                awaitNode(description, 1800) { it.pkg == pkg && predicate(it) }
            }.getOrNull()
            if (found != null) return found
            if (attempt < 7) {
                val moved = scrollContent(pkg, allowOverlay, forward = !allowOverlay || attempt < 4)
                observations.put(JSONObject().put("scroll_stage", stage)
                    .put("attempt", attempt + 1).put("scroll_action_accepted", moved))
                SystemClock.sleep(500)
            }
        }
        error("Control not visible after bounded scroll: $description")
    }

    private fun tapWithScroll(pkg: String, value: String, allowOverlay: Boolean = false) =
        tap(awaitWithScroll(pkg, value, allowOverlay) { it.text == value })

    // On the pre-permission controller pages a scroll may move the button after
    // a bounds snapshot. Resolve the exact enabled native button in the focused
    // application window and invoke its own click action, not a stale coordinate.
    // This never writes consent or system settings; the real consent UI follows.
    private fun clickControllerButton(label: String) {
        check(!serviceEnabledInSettings()) { "Controller onboarding must precede service enablement" }
        awaitWithScroll(APP, label) { it.text == label }
        waitFor("actual controller button action: $label", 10000) {
            if (activeApplicationPackage() != APP || serviceEnabledInSettings()) return@waitFor false
            for (window in automation.windows) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                    !(window.isActive || window.isFocused)) continue
                if (clickVisibleButton(window, label)) {
                    observations.put(JSONObject().put("controller_button_action_accepted", label))
                    return@waitFor true
                }
            }
            false
        }
    }

    private fun clickVisibleButton(window: AccessibilityWindowInfo, label: String): Boolean {
        val root = window.root ?: return false
        try {
            if (root.packageName?.toString() != APP) return false
            val matches = root.findAccessibilityNodeInfosByText(label)
            try {
                val button = matches.filter {
                    it.packageName?.toString() == APP && it.text?.toString() == label &&
                        it.isVisibleToUser && it.isEnabled && it.isClickable &&
                        it.className?.toString() == "android.widget.Button" &&
                        it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
                }.singleOrNull()
                return button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            } finally {
                matches.forEach { it.recycle() }
            }
        } finally {
            root.recycle()
        }
    }

    private data class ProbeWindowIdentity(val pkg: String, val id: Int, val display: Int, val bounds: Rect)

    private fun exactProbeWindows(): Set<ProbeWindowIdentity> {
        val applications = automation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        check(applications.size == 2) { "Expected exactly two existing application windows" }
        val identities = applications.map { window ->
            val root = checkNotNull(window.root) { "Existing split window has no visible root" }
            val pkg = try { root.packageName?.toString() } finally { root.recycle() }
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            check(!bounds.isEmpty && window.id >= 0 && window.displayId == Display.DEFAULT_DISPLAY)
            ProbeWindowIdentity(checkNotNull(pkg), window.id, window.displayId, bounds)
        }
        check(identities.map { it.pkg }.toSet() == setOf(LEFT, RIGHT) &&
            identities.map { it.id }.toSet().size == 2) { "Approved probe identities differ" }
        return identities.toSet()
    }

    private fun thumb(label: String) = awaitNode("Thumb $label") {
        it.isThumb() && it.state == label
    }

    private fun startApp(pkg: String, activity: String, extraFlags: String = "") {
        val probeOptions = if (dragTrial && activity == PROBE_ACTIVITY) "--ez dragTrial true" else ""
        val result = shell("am start -W $extraFlags $probeOptions -n $pkg/$activity")
        check(!result.contains("Error:", ignoreCase = true)) { "Activity could not be launched: $pkg" }
        SystemClock.sleep(900)
    }

    private fun probeWindows(): Map<String, Rect> {
        val pairs = mutableMapOf<String, Rect>()
        for (window in automation.windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            val pkg = try { root.packageName?.toString() } finally { root.recycle() }
            if (pkg != LEFT && pkg != RIGHT) continue
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) pairs[pkg!!] = bounds
        }
        return pairs
    }

    private fun splitVisible(): Boolean {
        val windows = probeWindows()
        val left = windows[LEFT] ?: return false
        val right = windows[RIGHT] ?: return false
        if (Rect.intersects(left, right)) return false
        return left.width() >= 200 && left.height() >= 200 && right.width() >= 200 && right.height() >= 200
    }

    private fun requireSplit() = check(splitVisible()) { "Two disjoint, visible probe windows required" }

    private fun requireVerticalSplit() {
        requireSplit()
        val windows = probeWindows()
        val first = checkNotNull(windows[LEFT])
        val second = checkNotNull(windows[RIGHT])
        val upper = if (first.top <= second.top) first else second
        val lower = if (first.top <= second.top) second else first
        check(upper.bottom <= lower.top &&
            maxOf(upper.left, lower.left) < minOf(upper.right, lower.right)) {
            "Actual probe bounds are not an upper/lower Android split"
        }
    }

    private fun taskId(pkg: String): Int {
        val dump = shell("dumpsys activity activities")
        val candidates = dump.lineSequence()
            .filter { it.contains("Task{") && Regex("[:=]" + Regex.escape(pkg) + "(?:[ /}])").containsMatchIn(it) }
            .mapNotNull { Regex("#(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            .distinct().toList()
        check(candidates.size == 1) { "Unable to identify a unique probe task for $pkg" }
        return candidates.single()
    }

    private fun openSplit() {
        startApp(RIGHT, PROBE_ACTIVITY)
        startApp(LEFT, PROBE_ACTIVITY)
        // Try the OS's supported launch-adjacent path first.
        startApp(RIGHT, PROBE_ACTIVITY, "-f 0x10001000")
        SystemClock.sleep(1200)
        if (!splitVisible()) {
            // Some emulator builds expose a test-only WMShell command.
            // Discover its availability before using it; never alter app safety state.
            startApp(LEFT, PROBE_ACTIVITY)
            val help = shell("$WMSHELL help") + "\n" + shell("$WMSHELL splitscreen help")
            observations.put(JSONObject().put("wmshell_move_to_side_stage_available", help.contains("moveToSideStage")))
            if (help.contains("moveToSideStage")) {
                val id = taskId(RIGHT)
                shell("$WMSHELL splitscreen moveToSideStage $id 1")
                SystemClock.sleep(1800)
            }
        }
        waitFor("actual Android split with both probe apps", 8000) { splitVisible() }
        if (usesVerticalSplit) {
            requireVerticalSplit()
            observations.put(JSONObject().put("split_orientation", "vertical")
                .put("actual_vertical_bounds_verified", true))
        }
        if (!dragTrial) {
            observations.put(JSONObject().put("split_window_bounds",
                JSONObject().apply { for ((pkg, bounds) in probeWindows()) put(pkg, bounds.flattenToString()) }))
        }
    }

    private fun captureCoordinateFailure() {
        // The host starts this trial only in the provisioned, disposable API 36 CI guest.
        if (trial != "ci-$source" || !Regex("[a-f0-9]{40}").matches(source) ||
            !::automation.isInitialized || Build.VERSION.SDK_INT != 36 ||
            shell("getprop ro.kernel.qemu").trim() != "1") return
        val at = SystemClock.uptimeMillis()
        runCatching { screenshot("diagnostic-coordinate", "coordinate fixture failure", false) }

        fun owner(packageName: String?) = when (packageName) {
            LEFT -> "left_probe"
            RIGHT -> "right_probe"
            APP -> "controller"
            SETTINGS -> "settings"
            "com.android.systemui" -> "system_ui"
            "com.google.android.apps.nexuslauncher" -> "pixel_launcher"
            "com.google.android.gms" -> "play_services"
            "com.google.android.googlesdksetup" -> "sdk_setup"
            null -> "unavailable"
            else -> "other"
        }
        automation.clearCache()
        val apps = automation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val observed = JSONArray()
        for (window in apps.take(12)) {
            val root = window.getRoot(0)
            val packageName = try {
                root?.takeIf { it.windowId == window.id }?.packageName?.toString()
            } finally { root?.recycle() }
            observed.put(JSONObject().put("owner", owner(packageName)).put("focused", window.isFocused))
        }
        val focusedLauncherAnr = LAUNCHER_ANR_FOCUS.containsMatchIn(shell("dumpsys window windows"))
        writeJson("coordinate-failure.json", JSONObject()
            .put("source_commit", source).put("at_ms", at)
            .put("application_count", apps.size).put("applications", observed)
            .put("foreground", owner(activeApplicationPackage()))
            .put("focused_launcher_anr", focusedLauncherAnr))
    }

    private fun activeApplicationPackage(): String? {
        val windows = automation.windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused)
        }.sortedByDescending { it.isActive }
        for (window in windows) {
            val root = window.root ?: continue
            val pkg = try { root.packageName?.toString() } finally { root.recycle() }
            if (!pkg.isNullOrBlank()) return pkg
        }
        val root = automation.rootInActiveWindow ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private fun serviceEnabledInSettings(): Boolean {
        val enabled = shell("settings get secure enabled_accessibility_services")
        return enabled.split(':').any {
            it.trim() == SERVICE || it.trim() == "$APP/$APP.TouchMirrorService"
        }
    }

    // Android Settings can be in the same task as MainActivity. A plain am start
    // may only bring that task forward, leaving Settings at the top.
    private fun returnToControllerHome() {
        check(serviceEnabledInSettings()) { "Service was not explicitly enabled" }
        repeat(6) { attempt ->
            val foreground = activeApplicationPackage()
            if (foreground == APP) return
            if (foreground != SETTINGS) return@repeat
            shell("input keyevent KEYCODE_BACK")
            SystemClock.sleep(700)
            observations.put(JSONObject().put("return_back_attempt", attempt + 1)
                .put("settings_still_foreground", activeApplicationPackage() == SETTINGS))
        }
        if (activeApplicationPackage() != APP) {
            // Leave the existing Settings task without force-stopping DualTouch;
            // the accepted system service and app disclosure must remain intact.
            shell("input keyevent KEYCODE_HOME")
            SystemClock.sleep(700)
            startApp(APP, ".MainActivity", "-f 0x14000000")
        }
        waitFor("DualTouch foreground after permission grant", 12000) {
            activeApplicationPackage() == APP
        }
    }

    // The Settings list may move after a scroll. Resolve the current native
    // row by exact label and invoke its real click action, rather than tap a
    // previously observed coordinate that may now belong to another row.
    private fun clickSettingsControl(labels: Set<String>): Boolean {
        if (activeApplicationPackage() != SETTINGS) return false

        fun clickRow(node: AccessibilityNodeInfo): Boolean {
            var current: AccessibilityNodeInfo? = node
            var ownsCurrent = false
            try {
                repeat(6) {
                    val item = current ?: return false
                    if (item.packageName?.toString() != SETTINGS ||
                        !item.isVisibleToUser || !item.isEnabled) return false
                    if (item.isClickable && item.actionList.any {
                        it.id == AccessibilityNodeInfo.ACTION_CLICK
                    }) {
                        return item.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    val parent = item.parent
                    if (ownsCurrent) item.recycle()
                    current = parent
                    ownsCurrent = parent != null
                }
                return false
            } finally {
                if (ownsCurrent) current?.recycle()
            }
        }

        fun visit(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 40) return false
            if (node.packageName?.toString() == SETTINGS && node.isVisibleToUser &&
                node.text?.toString() in labels && clickRow(node)) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (visit(child, depth + 1)) return true } finally { child.recycle() }
            }
            return false
        }
        for (window in automation.windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            try {
                if (root.packageName?.toString() == SETTINGS && visit(root, 0)) return true
            } finally { root.recycle() }
        }
        return false
    }

    private fun openActualServiceDetails() {
        val services = setOf("DualTouch")
        val categories = setOf("Downloaded apps", "Installed apps", "Installed services",
            "설치된 앱", "설치된 서비스", "다운로드한 앱")
        var categoryOpened = false
        repeat(8) { attempt ->
            check(activeApplicationPackage() == SETTINGS) { "Android Settings is not foreground" }
            if (clickSettingsControl(services)) {
                observations.put(JSONObject().put("system_service_row_action_accepted", true))
                return
            }
            if (!categoryOpened && clickSettingsControl(categories)) {
                categoryOpened = true
                observations.put(JSONObject().put("system_service_category_action_accepted", true))
                SystemClock.sleep(900)
            } else if (attempt < 7) {
                observations.put(JSONObject().put("system_service_search_attempt", attempt + 1)
                    .put("scroll_action_accepted", scrollContent(SETTINGS)))
                SystemClock.sleep(600)
            }
        }
        error("Exact DualTouch service row could not be opened through Android Settings")
    }

    private fun recoverOnboardingLauncherAnr(): Boolean {
        // Isolated emulator, before any accessibility permission is granted.
        // Do not dismiss arbitrary dialogs or alter actual permission settings.
        if (shell("getprop ro.kernel.qemu").trim() != "1" || serviceEnabledInSettings()) return false
        val focusedInputLauncherAnr = Regex(
            """(?m)^\s*FocusedWindow:\s+name='Window\{[^\n]*Application Not Responding: com\.google\.android\.apps\.nexuslauncher\}'""",
        )
        val hasFocusedLauncherAnr = LAUNCHER_ANR_FOCUS.containsMatchIn(shell("dumpsys window windows")) ||
            LAUNCHER_ANR_FOCUS.containsMatchIn(shell("dumpsys activity activities")) ||
            focusedInputLauncherAnr.containsMatchIn(shell("dumpsys input"))
        if (!hasFocusedLauncherAnr) return false
        screenshot("diagnostic-launcher-anr", "confirmed launcher ANR before permission; not a design match", false)
        shell("am force-stop com.google.android.apps.nexuslauncher")
        SystemClock.sleep(1800)
        startApp(APP, ".MainActivity", "-f 0x14000000")
        observations.put(JSONObject().put("onboarding_launcher_anr_recovered", true))
        return true
    }

    private fun confirmActualDualTouchConsent() {
        check(shell("getprop ro.kernel.qemu").trim() == "1") { "Consent fixture requires an emulator" }
        check(!serviceEnabledInSettings()) { "Unexpected permission state before explicit consent" }
        // The confirmation may be a system dialog rather than TYPE_APPLICATION.
        // Identify the actual dialog and its live Allow button in the same
        // focused window. Use one explicit native touch, never a setting write.
        val title = awaitNode("DualTouch-specific system consent") {
            it.pkg == SETTINGS && it.text.contains("DualTouch") &&
                (it.text.contains("full control", ignoreCase = true) ||
                    it.text.contains("전체 제어") || it.text.contains("완전한 제어"))
        }
        // The live dialog can already be in the accessibility tree while Android
        // is animating its position. Require one focused window and stable controls.
        automation.waitForIdle(500L, 5_000L)
        automation.clearCache()
        val focused = checkNotNull(automation.windows.singleOrNull {
            it.isFocused && it.displayId == Display.DEFAULT_DISPLAY && it.id >= 0
        }) { "Consent does not have a unique focused window" }.id
        fun dialog() = visibleNodes(focused).filter { it.pkg == SETTINGS }
        fun confirmButton(node: VisibleNode) = node.enabled && node.clickable &&
            node.text in setOf("Allow", "OK", "허용", "확인")
        val initial = dialog()
        val heading = checkNotNull(initial.singleOrNull { it.text == title.text }) {
            "DualTouch-specific confirmation is not focused"
        }
        val consent = checkNotNull(initial.singleOrNull(::confirmButton)) {
            "Expected one enabled confirmation button"
        }
        SystemClock.sleep(350L)
        automation.clearCache()
        val current = dialog()
        check(current.singleOrNull { it.text == title.text } == heading &&
            current.singleOrNull(::confirmButton) == consent) {
            "Actual DualTouch permission dialog changed before confirmation"
        }
        check(activeApplicationPackage() == SETTINGS && !serviceEnabledInSettings()) {
            "System confirmation is no longer available"
        }
        tap(consent)
        observations.put(JSONObject().put("actual_consent_dialog_tapped", true))
    }

    private fun selectRunDuration(freshInstall: Boolean) {
        stage = "execution time / visible settings"
        check(activeApplicationPackage() == APP)
        tap(awaitWithScroll(APP, "open display settings") { it.isNativeAction("표시 설정") })
        // Run settings are the first card. On a cold launch, scrolling while the
        // new activity is still populating its tree can move past that card.
        awaitNode("execution time section") { it.pkg == APP && it.text == "실행 시간" }
        fun VisibleNode.isDuration(label: String) = pkg == APP && className == "android.widget.RadioButton" &&
            text == label && enabled && clickable
        if (freshInstall) {
            awaitWithScroll(APP, "unlimited by default") { it.isDuration("무제한") && it.checked }
            observations.put(JSONObject().put("unlimited_default_verified", true))
        }
        // Touch the real option on every trial, even on a reused AVD. Never set preferences.
        val label = if (dragTrial) "무제한" else "20초"
        tap(awaitWithScroll(APP, "choose $label") { it.isDuration(label) })
        // RadioGroup emits separate accessibility events for clearing the old option
        // and checking the new one. Require two fresh, exclusive readings after the single tap.
        var stable = 0
        waitFor("exactly one checked duration, $label") {
            automation.clearCache()
            val checked = visibleNodes().filter {
                it.pkg == APP && it.className == "android.widget.RadioButton" && it.checked
            }
            stable = if (checked.singleOrNull()?.isDuration(label) == true) stable + 1 else 0
            stable >= 2
        }
        if (localTrial && scenario == "top-to-bottom") {
            SystemClock.sleep(300)
            screenshot("duration", "duration selection in native appearance settings", false)
        }
        selectedRunDurationSeconds = if (label == "20초") 20 else 0
        observations.put(JSONObject().put("selected_run_duration_seconds", selectedRunDurationSeconds))
        shell("input keyevent KEYCODE_BACK")
        awaitNode("home after duration selection") { it.pkg == APP && it.text == "현재 상태" }
    }

    private fun awaitDisclosure(acceptLabel: String) {
        awaitNode("actual disclosure title") { it.pkg == APP && it.text == "접근성 권한" }
        awaitNode("disclosure covering taps and drags") { it.pkg == APP && it.text == "두 앱에 탭과 드래그 전달" }
        awaitNode("actual disclosure decline option") { it.pkg == APP && it.text == "나중에" }
        awaitNode("actual disabled disclosure accept option") {
            it.pkg == APP && it.text == acceptLabel && !it.enabled
        }
    }

    private fun acknowledgeDisclosure() {
        val acknowledgement = awaitNode("actual unchecked disclosure acknowledgment") {
            it.pkg == APP && it.className == "android.widget.CheckBox" &&
                it.text == "내용을 확인했으며 동의합니다" && it.enabled && !it.checked
        }
        tap(acknowledgement)
        awaitNode("actual checked disclosure acknowledgment") {
            it.pkg == APP && it.className == "android.widget.CheckBox" &&
                it.text == "내용을 확인했으며 동의합니다" && it.checked
        }
    }

    private fun configureService() {
        stage = "permission flow / onboarding"
        startApp(APP, ".MainActivity")
        try {
            waitFor("DualTouch foreground before onboarding", 15000) {
                activeApplicationPackage() == APP && visibleNodes().any { it.pkg == APP }
            }
        } catch (failure: Exception) {
            if (!recoverOnboardingLauncherAnr()) throw failure
            waitFor("DualTouch foreground after exact launcher recovery", 15000) {
                activeApplicationPackage() == APP && visibleNodes().any { it.pkg == APP }
            }
        }
        observations.put(JSONObject().put("onboarding_foreground_verified", true))
        val freshInstall = !localTrial || visibleNodes().none { it.pkg == APP && it.text == "현재 상태" }
        if (freshInstall) {
            if (localTrial) SystemClock.sleep(1500)
            clickControllerButton("내용을 이해하고 계속")
        }
        awaitNode("actual controller home after onboarding") { it.pkg == APP && it.text == "현재 상태" }
        if (touchTrial || scenario == "countdown") selectRunDuration(freshInstall)
        if (localTrial && serviceEnabledInSettings()) {
            // On upgrade Android may retain its service grant, but the new
            // disclosure still needs an independent affirmative choice in the app.
            val status = awaitNode("current disclosure state on the previously authorized AVD") {
                it.pkg == APP && it.text in setOf("연결됨", "앱 내 동의 필요")
            }
            if (status.text == "앱 내 동의 필요") {
                stage = "permission flow / renewed in-app disclosure"
                tap(awaitWithScroll(APP, "renew actual disclosure") { it.isNativeAction("접근성 사용 동의") })
                awaitDisclosure("동의하고 계속")
                acknowledgeDisclosure()
                check(activeApplicationPackage() == APP && serviceEnabledInSettings())
                tap(awaitNode("explicitly accept renewed disclosure") { it.isNativeAction("동의하고 계속") })
                observations.put(JSONObject().put("renewed_disclosure_acknowledged", true))
            }
            awaitNode("previously approved service bound to the controller home") { it.pkg == APP && it.text == "연결됨" }
            observations.put(JSONObject().put("existing_system_permission_bound", true))
            tapWithScroll(APP, "플로팅 표시")
            thumb("연결")
            return
        }
        stage = "permission flow / disclosure"
        clickControllerButton("접근성 권한 설정")
        // Require the actual disclosure and both decisions before confirming.
        // The ordinary screen capture independently checks the disclosure text.
        awaitDisclosure("동의하고 설정 열기")
        if (localTrial) {
            // Exercise both choices on a clean local AVD, using only visible UI controls.
            SystemClock.sleep(1800)
            clickControllerButton("나중에")
            awaitNode("controller home after declining") { it.pkg == APP && it.text == "현재 상태" }
            check(!serviceEnabledInSettings())
            observations.put(JSONObject().put("declined_without_permission", true))
            SystemClock.sleep(1500)
            clickControllerButton("접근성 권한 설정")
            awaitNode("disclosure reopened without consent") {
                it.pkg == APP && it.text == "동의하고 설정 열기" && !it.enabled
            }
            SystemClock.sleep(3000)
            if (dragTrial) {
                // Page through the actual disclosure, leaving time to read every section.
                repeat(6) {
                    if (scrollContent(APP)) SystemClock.sleep(2200)
                }
            }
            awaitWithScroll(APP, "end of actual disclosure") {
                it.text.contains("설치된 앱에서 DualTouch를 직접 켜세요.")
            }
            SystemClock.sleep(3000)
            observations.put(JSONObject().put("disclosure_reopened_and_end_visible", true))
        }
        acknowledgeDisclosure()
        if (localTrial) SystemClock.sleep(1200)
        clickControllerButton("동의하고 설정 열기")
        // Traverse the real system Settings UI, including its confirmation.
        // No settings-put, run-as preference writes, or direct service activation.
        stage = "permission flow / system service list"
        waitFor("Android accessibility Settings foreground") { activeApplicationPackage() == SETTINGS }
        openActualServiceDetails()
        stage = "permission flow / system toggle"
        // Confirm that the service-specific screen opened before scrolling;
        // a category header or a failed navigation is not an enabled service.
        val toggle = awaitNode("DualTouch service-specific switch", 12000) {
            it.pkg == SETTINGS && (
                it.text.startsWith("Use DualTouch") ||
                it.text.startsWith("DualTouch 사용")
            )
        }
        check(clickSettingsControl(setOf(toggle.text))) { "Actual service switch action was rejected" }
        stage = "permission flow / system confirmation"
        confirmActualDualTouchConsent()
        waitFor("system accessibility service enabled") { serviceEnabledInSettings() }
        observations.put(JSONObject().put("system_service_enabled_after_confirmation", true))
        stage = "permission flow / return from Settings"
        returnToControllerHome()
        stage = "permission flow / bound service on home"
        waitFor("connected permission on actual home", 20000) {
            activeApplicationPackage() == APP && visibleNodes().any {
                it.pkg == APP && it.text == "연결됨"
            }
        }
        check(serviceEnabledInSettings()) { "Service permission changed before Thumb setup" }
        observations.put(JSONObject().put("controller_home_permission_connected", true))
        stage = "permission flow / show Thumb"
        tapWithScroll(APP, "플로팅 표시")
        thumb("연결")
    }

    private fun List<VisibleNode>.hasReadyMenu(): Boolean {
        val controls = filter { it.pkg == APP }
        return controls.any { it.isReadyThumb() } &&
            controls.count { it.text == START } == 1 && controls.any { it.isNativeAction(START) } &&
            controls.any { it.isNativeAction("변경") } && controls.any { it.isNativeAction("영점 조절") } &&
            controls.any { it.text.startsWith("연결됨 · 실행 대기") } &&
            controls.any { it.text == if (selectedRunDurationSeconds == 20) "20초 후 자동 중지" else "시간 제한 없음" } &&
            controls.any { it.text == "탭과 드래그는 손을 떼면 두 창에 함께 보냅니다." } &&
            controls.none { it.text in CONNECTION_LABELS || it.text in setOf("실행", "중지", "현재 분할 앱 연결") }
    }

    private fun awaitReadyMenu(direction: String) {
        waitFor("approved idle menu with a new explicit start action") {
            val nodes = visibleNodes()
            nodes.hasReadyMenu() && nodes.any { it.pkg == APP && it.text == direction }
        }
    }

    private fun List<VisibleNode>.menuClosed() = none { it.pkg == APP &&
        (it.text in CONNECTION_LABELS || it.text in setOf(START, "실행", "영점 조절", "변경", "중지", "현재 분할 앱 연결"))
    }

    private fun closeReadyMenu() {
        tap(awaitNode("ready floating button") { it.isReadyThumb() })
        waitFor("closed ready menu") {
            val nodes = visibleNodes()
            nodes.any { it.isReadyThumb() } && nodes.menuClosed()
        }
    }

    private fun verifyDesignState(name: String) {
        requireSplit()
        if (scenario == "vertical-idle") requireVerticalSplit()
        val nodes = visibleNodes().filter { it.pkg == APP }
        val thumb = nodes.firstOrNull { it.description.startsWith("DualTouch 플로팅 버튼.") }
        fun text(value: String) = nodes.any { it.text == value }
        val valid = when (name) {
            "DES-06-thumb-ready" -> thumb?.isReadyThumb() == true && nodes.menuClosed()
            "DES-07-thumb-menu" -> nodes.hasReadyMenu()
            "DES-08-pair-selection" -> text("현재 분할 앱 연결") && nodes.any { it.text.contains(LEFT) } && nodes.any { it.text.contains(RIGHT) } && nodes.any { it.text in LOCAL_DIRECTIONS.values }
            "DES-09-thumb-running" -> thumb?.isRunningThumb() == true
            "DES-10-calibration" -> text("영점 조절") &&
                nodes.any { it.text == "직접" && it.description.startsWith("직접 터치 보정점") } &&
                nodes.any { it.text == "자동" && it.description.startsWith("자동 터치 보정점") } &&
                nodes.any { it.text.startsWith("중앙 기준선 위치:") } &&
                nodes.none { it.isBlockedThumb() }
            else -> false
        }
        check(valid) { "Actual UI no longer matches $name" }
    }

    private fun screenshot(name: String, state: String, designMatch: Boolean = true) {
        if (designMatch) {
            verifyDesignState(name)
            // Accessibility state can be published before the corresponding
            // Surface frame is drawn. Require a second valid sample after a
            // render interval; visual review is still needed for pixel state.
            if (name != "DES-09-thumb-running") SystemClock.sleep(500L)
            verifyDesignState(name)
        }
        val image = checkNotNull(automation.takeScreenshot()) { "Screenshot unavailable" }
        val file = File(output, "$name.png")
        val width = image.width
        val height = image.height
        try {
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        if (designMatch) {
            try { verifyDesignState(name) } catch (failure: Exception) {
                file.delete()
                throw failure
            }
        }
        captures.put(JSONObject().put("file", file.name).put("state", state)
            .put("sha256", sha).put("width", width).put("height", height)
            .put("design_state_verified", designMatch))
        // Persist the verified state and digest before requesting any further
        // interaction; the host can recover partial evidence after failure.
        checkpoint()
    }

    // Fixture-only window evidence from the observer, not a substitute for the
    // application's independent ownership check. Never record arbitrary app names.
    private fun recordOverlayInventory(point: String) {
        if (dragTrial) return
        runCatching {
            val result = JSONArray()
            for (window in automation.windows) {
                if (window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    window.type != AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY) continue
                val root = window.getRoot(0)
                val owner = try { root?.packageName?.toString() } finally { root?.recycle() }
                val bounds = Rect()
                window.getBoundsInScreen(bounds)
                result.put(JSONObject()
                    .put("type", window.type)
                    .put("window_id", window.id)
                    .put("layer", window.layer)
                    .put("bounds", bounds.flattenToString())
                    .put("owner_class", when (owner) {
                        APP -> "controller"
                        LEFT, RIGHT -> "probe"
                        null, "" -> "unavailable"
                        else -> "other"
                    }))
            }
            observations.put(JSONObject().put("overlay_inventory_stage", point)
                .put("observer_windows", result))
        }.onFailure {
            observations.put(JSONObject().put("overlay_inventory_stage", point)
                .put("observer_inventory_unavailable", true))
        }
    }

    private fun awaitPairApprovalAfterSearch(): VisibleNode {
        val unverifiedOverlay = "플로팅 창이 어느 앱에 속하는지"
        val inspectionTimeout = "화면 검사 시간이 초과되었습니다."
        val directions = if (localTrial) {
            setOf(LOCAL_DIRECTIONS.getValue(scenario))
        } else if (usesVerticalSplit) {
            setOf(UPPER_TO_LOWER)
        } else setOf("왼쪽 조작 → 오른쪽 전달", UPPER_TO_LOWER)
        val attempts = if (scenario == VERTICAL_TOUCH || scenario == "home-return") 1 else 3
        repeat(attempts) { attempt ->
            requireSplit()
            val result = awaitNode("pair selection outcome", 12000) {
                it.pkg == APP && (
                    it.text in directions ||
                    it.text.contains(inspectionTimeout) ||
                    it.text.contains("화면 일부를 읽지 못했습니다.") ||
                    it.text.contains("다른 접근성 오버레이가 있어") ||
                    it.text.contains(unverifiedOverlay) ||
                    it.text.contains("Android가 두 분할 앱 중 입력을 받을 창을 확인하지 못했습니다.") ||
                    it.text.contains("Android가 앱 창")
                )
            }
            if (result.text in directions) {
                observations.put(JSONObject().put("candidate_search_attempt", attempt + 1)
                    .put("candidate_outcome", "direction_visible"))
                return result
            }
            val timeout = result.text.contains(inspectionTimeout)
            val overlayBlocked = result.text.contains("다른 접근성 오버레이가 있어")
            val ownerUnknown = result.text.contains(unverifiedOverlay)
            val focusMissing = result.text.contains("입력을 받을 창을 확인하지 못했습니다.")
            val extraWindows = result.text.contains("Android가 앱 창")
            observations.put(JSONObject().put("candidate_search_attempt", attempt + 1)
                .put("candidate_outcome", when {
                    timeout -> "inspection_timeout"
                    ownerUnknown -> "overlay_owner_unknown"
                    overlayBlocked -> "overlay_ownership_blocked"
                    focusMissing -> "focus_missing"
                    extraWindows -> "extra_application_windows"
                    else -> "inspection_incomplete"
                }))
            if (overlayBlocked || ownerUnknown) recordOverlayInventory("pair_selection_rejected")
            // Retry only an explicit pre-approval timeout through the existing UI.
            // Never re-arm input or accept incomplete/sensitive/unknown windows.
            if (!timeout || attempt + 1 == attempts) error("Candidate inspection blocked: " + result.text)
            SystemClock.sleep(1500)
            requireSplit()
            tapText(APP, "다시 검색")
        }
        error("No actual pair approval available")
    }

    private fun verifyBlockerDetailsWithProbeDialog(probeActivity: Activity) {
        stage = "home-return / three application windows"
        val original = exactProbeWindows()
        val originalIds = original.map { it.id }.toSet()
        val dialogLabel = "Test extra application window"
        var shown: Result<Dialog>? = null
        runOnMainSync {
            shown = runCatching {
                check(probeActivity.isInMultiWindowMode && !probeActivity.isFinishing && !probeActivity.isDestroyed)
                Dialog(probeActivity).apply {
                    setContentView(Button(probeActivity).apply {
                        text = dialogLabel
                        setOnClickListener { dismiss() }
                    })
                    val fixtureWindow = checkNotNull(window)
                    fixtureWindow.apply {
                        // Leave the two split apps visible and preserve their focus.
                        addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
                        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                        setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                        attributes = attributes.apply {
                            y = (66 * probeActivity.resources.displayMetrics.density).toInt()
                        }
                    }
                    show()
                    val density = probeActivity.resources.displayMetrics.density
                    fixtureWindow.setLayout((180 * density).toInt(), (88 * density).toInt())
                }
            }
        }
        val dialog = checkNotNull(shown).getOrThrow()
        try {
            var blockerId: Int? = null
            waitFor("exactly three distinct application windows with both original panes", 5000) {
                val applications = automation.windows.filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY
                }
                val ids = applications.map { it.id }.toSet()
                val added = (ids - originalIds).singleOrNull()
                if (applications.size != 3 || ids.size != 3 || !ids.containsAll(originalIds) ||
                    added == null || added < 0
                ) return@waitFor false
                val root = applications.single { it.id == added }.root ?: return@waitFor false
                val owner = try { root.packageName?.toString() } finally { root.recycle() }
                if (owner != LEFT) return@waitFor false
                blockerId = added
                true
            }
            stage = "home-return / inspect actual blocked connection"
            tap(awaitNode("connection menu with extra window") { it.text in CONNECTION_LABELS && it.isNativeAction(it.text) })
            val problem = awaitNode("extra application error with the measured count") {
                it.pkg == APP && it.text.contains("Android가 앱 창 3개를 보고했습니다.")
            }
            val blockerReason = "창 순서가 같거나 더 앞에 있습니다."
            check(problem.text.contains(blockerReason)) { "Missing reason for the frontmost application window" }
            check(problem.text.contains("팝업이 보이면 닫고 다시 검색해 주세요.")) {
                "Missing actionable recovery instruction"
            }
            val summary = awaitNode("actual per-app window counts on the initial error panel") {
                val lines = it.text.lines()
                it.pkg == APP && lines.first() == "앱별 창 개수" &&
                    lines.any { row -> row in setOf("DualTouch Test Left 2개", "$LEFT 2개") } &&
                    lines.any { row -> row in setOf("DualTouch Test Right 1개", "$RIGHT 1개") }
            }
            observations.put(JSONObject().put("blocked_initial_panel_verified", true)
                .put("window_counts_by_owner", JSONObject().put(LEFT, 2).put(RIGHT, 1))
                .put("blocker_summary", summary.text).put("recovery_instruction_verified", true))
            if (localTrial) screenshot("blocked-initial", "three actual windows, per-app counts and recovery instruction", false)
            tap(awaitWithScroll(APP, "native blocker details action", allowOverlay = true) {
                it.isNativeAction("차단 창 정보")
            })
            awaitNode("blocker details title") { it.pkg == APP && it.text == "차단 창 정보" }
            awaitNode("specific blocker reason in window details") { it.pkg == APP && it.text.contains(blockerReason) }
            awaitNode("blocker details count") { it.pkg == APP && it.text == "검사에 포함된 창 3개" }
            awaitWithScroll(APP, "application type in blocked window details", allowOverlay = true) {
                it.text == "앱 창 · Android 창 유형 번호 1"
            }
            awaitWithScroll(APP, "readable owner in blocked window details", allowOverlay = true) {
                it.text == LEFT || it.text == "DualTouch Test Left"
            }
            check(automation.windows.any { it.id == blockerId }) { "Fixture dialog disappeared during diagnosis" }
            check(visibleNodes().none { it.pkg == APP && (it.text in LOCAL_DIRECTIONS.values ||
                it.text in setOf(START, "실행", "중지")) }) {
                "Window diagnostics must not offer approval with an extra window"
            }
            observations.put(JSONObject().put("blocked_window_details_verified", true)
                .put("actual_blocking_type", AccessibilityWindowInfo.TYPE_APPLICATION)
                .put("actual_application_window_count", 3))
        } finally {
            runOnMainSync { dialog.dismiss() }
        }
        stage = "home-return / rediscover after closing extra window"
        waitFor("exactly the two original split windows", 8000) {
            runCatching { exactProbeWindows() == original }.getOrDefault(false)
        }
        tapWithScroll(APP, "다시 검색", allowOverlay = true)
        awaitNode("pair selection title after removing blocker") { it.pkg == APP && it.text == "현재 분할 앱 연결" }
    }

    // Change the pane's children after discovery, leaving both Android window identities intact.
    // Only this idle fixture uses the extra views. Never enter text or request execution.
    private fun verifyComplexReapproval(
        probe: Activity, direction: String, original: Set<ProbeWindowIdentity>, cycle: Int,
    ) {
        stage = "home-return $cycle / nested content after discovery"
        check(exactProbeWindows() == original)
        val leftId = original.single { it.pkg == LEFT }.id
        val labels = (1..48).map { "QA-$it" }.toSet()
        var installed: Result<Pair<LinearLayout, EditText>>? = null
        runOnMainSync {
            installed = runCatching {
                check(probe.isInMultiWindowMode && !probe.isFinishing && !probe.isDestroyed)
                val panel = LinearLayout(probe).apply {
                    orientation = LinearLayout.VERTICAL
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                for (cells in labels.chunked(6)) {
                    val row = LinearLayout(probe).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    }
                    for (label in cells) {
                        row.addView(TextView(probe).apply { text = label },
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    }
                    panel.addView(row)
                }
                val field = EditText(probe).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    isFocusableInTouchMode = true
                    showSoftInputOnFocus = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                panel.addView(field)
                probe.addContentView(panel, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                check(field.requestFocus()) { "QA field must gain input focus without showing the keyboard" }
                panel to field
            }
        }
        val (panel, field) = checkNotNull(installed).getOrThrow()
        fun awaitFixture(passwordExpected: Boolean) {
            waitFor("observed nested probe content, password expected=$passwordExpected") {
                automation.clearCache()
                val root = automation.windows.singleOrNull { it.id == leftId }?.root ?: return@waitFor false
                if (root.packageName?.toString() != LEFT) return@waitFor false
                val seen = mutableSetOf<String>()
                var passwords = 0
                fun inspect(node: AccessibilityNodeInfo, depth: Int) {
                    check(depth <= 40 && node.windowId == leftId)
                    if (node.isPassword) {
                        check(node.isFocused) { "QA password has lost input focus" }
                        passwords++
                    } else {
                        node.text?.toString()?.takeIf { it in labels }?.let { seen.add(it) }
                    }
                    for (index in 0 until node.childCount) {
                        val child = node.getChild(index) ?: continue
                        inspect(child, depth + 1)
                    }
                }
                inspect(root, 0)
                val input = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                seen == labels && passwords == (if (passwordExpected) 1 else 0) &&
                    (input?.isPassword == true) == passwordExpected
            }
            check(exactProbeWindows() == original) { "Nested probe changed the approved window candidates" }
            check(automation.windows.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD })
        }
        try {
            awaitFixture(passwordExpected = true)
            stage = "home-return $cycle / refuse approval after sensitive content change"
            tap(awaitNode("original approval direction") { it.isNativeAction(direction) })
            awaitNode("actual sensitive input denial") {
                it.pkg == APP && it.text.contains("비밀번호나 활성 입력 칸이 있습니다.")
            }
            // The floating button's display tick can follow the denial panel.
            awaitNode("approval denial on floating button") { it.isBlockedThumb() }
            val denied = visibleNodes().filter { it.pkg == APP }
            check(denied.any { it.text == "직전 연결 승인 실패" } &&
                denied.none { it.isReadyThumb() || it.text in LOCAL_DIRECTIONS.values ||
                    it.text in setOf(START, "실행", "중지") })
            check(exactProbeWindows() == original)
            observations.put(JSONObject().put("cycle", cycle).put("complex_sensitive_approval_blocked", true)
                .put("nested_probe_labels", labels.size).put("password_focus_verified", true))

            stage = "home-return $cycle / manual reapproval of unchanged nested probe"
            runOnMainSync { panel.removeView(field) }
            awaitFixture(passwordExpected = false)
            tapWithScroll(APP, "다시 검색", allowOverlay = true)
            val retry = awaitWithScroll(APP, "manual direction approval after removal", allowOverlay = true) {
                it.isNativeAction(direction)
            }
            check(visibleNodes().none { it.isReadyThumb() }) { "Unexpected automatic approval" }
            tap(retry)
            awaitNode("approved nested probe without sensitive fields") { it.isReadyThumb() }
            awaitReadyMenu(direction)
            check(exactProbeWindows() == original)
            observations.put(JSONObject().put("cycle", cycle).put("complex_reapproval_verified", true)
                .put("nested_probe_labels", labels.size).put("same_split_windows", true))
        } finally {
            runOnMainSync { (panel.parent as? ViewGroup)?.removeView(panel) }
        }
    }

    private fun unapprovedConnection(): VisibleNode {
        val connection = awaitNode("single connection action") { it.text in CONNECTION_LABELS && it.isNativeAction(it.text) }
        val menu = visibleNodes().filter { it.pkg == APP }
        check(menu.count { it.text in CONNECTION_LABELS } == 1 &&
            menu.any { it.text == "영점 조절" } &&
            menu.none { it.text in setOf(START, "실행", "중지", "변경") || it.isReadyThumb() }) {
            "An unapproved pair must offer connection without a separate Run action"
        }
        return connection
    }

    private fun verifyCancelledSelection(connection: VisibleNode): VisibleNode {
        stage = "cancel initial connection and search again"
        val original = exactProbeWindows()
        tap(connection)
        val direction = awaitPairApprovalAfterSearch()
        tap(awaitWithScroll(APP, "cancel selection", allowOverlay = true) { it.isNativeAction("닫기") })
        val unconnected = thumb("연결")
        check(visibleNodes().menuClosed() && original == exactProbeWindows()) {
            "Cancelling must leave the same split unapproved and inactive"
        }
        tap(unconnected)
        val retry = unapprovedConnection()
        val vertical = direction.text == UPPER_TO_LOWER
        check(retry.text == if (vertical) "상하 선택과 앱 연결" else "좌우 선택과 앱 연결") {
            "Connection label does not match the discovered split orientation"
        }
        observations.put(JSONObject().put("connection_cancelled_without_approval", true))
        return retry
    }

    private fun connectAndOpenReadyMenu(captureDesigns: Boolean, probeForBlockerCheck: Activity? = null) {
        stage = "app connection"
        SystemClock.sleep(1500)
        requireSplit()
        tap(thumb("연결"))
        val first = unapprovedConnection()
        recordOverlayInventory("menu_before_pair_selection")
        observations.put(JSONObject().put("unapproved_connection_action_verified", true))
        if (localTrial && scenario == "left-to-right" && !dragTrial) {
            SystemClock.sleep(300)
            screenshot("connect", "one connection action and calibration before approval", false)
        }
        val connection = if (scenario == "home-return" || scenario == "vertical-idle") {
            verifyCancelledSelection(first)
        } else first
        if (probeForBlockerCheck == null) tap(connection) else verifyBlockerDetailsWithProbeDialog(probeForBlockerCheck)
        awaitNode("pair selection title") { it.pkg == APP && it.text == "현재 분할 앱 연결" }
        requireSplit()
        val approval = awaitPairApprovalAfterSearch()
        val pairNodes = visibleNodes().filter { it.pkg == APP }
        check(pairNodes.any { it.text.contains(LEFT) } && pairNodes.any { it.text.contains(RIGHT) }) {
            "The approval panel must identify both actual probe packages"
        }
        if (usesVerticalSplit) {
            requireVerticalSplit()
            val labels = pairNodes.map { it.text }
            check(UPPER_TO_LOWER in labels &&
                "아래쪽 조작 → 위쪽 전달" in labels &&
                "왼쪽 조작 → 오른쪽 전달" !in labels &&
                "오른쪽 조작 → 왼쪽 전달" !in labels) {
                "Approval choices must match actual upper/lower geometry"
            }
            observations.put(JSONObject().put("vertical_directions_verified", true))
        }
        if (captureDesigns) screenshot("DES-08-pair-selection", "two actual probe windows and explicit approval")
        if (scenario == "home-return") {
            val original = exactProbeWindows()
            for (cycle in 1..PROBE_CYCLES) {
                if (cycle > 1) {
                    stage = "home-return $cycle / reopen picker from approved state"
                    tap(awaitNode("change approved pair") { it.isNativeAction("변경") })
                    awaitNode("new approval direction") { it.isNativeAction(approval.text) }
                }
                verifyComplexReapproval(checkNotNull(probeForBlockerCheck), approval.text, original, cycle)
            }
        } else {
            // Wait for the picker to settle before the only explicit approval.
            // A new window, moved split or changed direction is a failed trial.
            val before = exactProbeWindows()
            automation.waitForIdle(350L, 5_000L)
            automation.clearCache()
            val current = awaitNode("stable approval direction") { it.isNativeAction(approval.text) }
            check(before == exactProbeWindows() && current.bounds == approval.bounds)
            tap(current)
        }

        stage = "ready thumb and menu"
        val result = awaitNode("actual approval result", 15000) {
            it.isReadyThumb() || it.isBlockedThumb() ||
                (it.pkg == APP && it.text == "현재 분할 앱 연결")
        }
        if (!result.isReadyThumb()) {
            recordOverlayInventory("after_explicit_approval_blocked")
            observations.put(JSONObject().put("approval_outcome", "blocked")
                .put("controller_thumb_state", visibleNodes().firstOrNull {
                    it.pkg == APP && it.description.startsWith("DualTouch 플로팅 버튼.")
                }?.description ?: JSONObject.NULL))
            error("Explicit approval did not reach ready state: " + result.description.ifBlank { result.text })
        }
        // Approval must return to the main menu by itself, with input still off.
        awaitReadyMenu(approval.text)
        if (localTrial && scenario == "left-to-right" && !dragTrial) {
            SystemClock.sleep(300)
            screenshot("ready", "returned menu before the separate start tap", false)
        }
        observations.put(JSONObject().put("approval_outcome", "ready").put("automatic_menu_return_verified", true))
        if (touchTrial) {
            observations.put(JSONObject().put("approved_direction", if (localTrial) scenario else "upper_to_lower"))
        }
        requireSplit()
        // Only visual scenarios need a separate shot of the idle thumb. Tap and drag
        // trials press Start in the returned menu without toggling the thumb first.
        if (captureDesigns) closeReadyMenu()
        if (scenario == "vertical-idle") {
            val targetLabels = setOf("좌상", "우상", CENTER, "좌하", "우하")
            waitFor("ready Thumb leaves all ten probe buttons clear", 5000) {
                val nodes = visibleNodes()
                val button = nodes.singleOrNull { it.isReadyThumb() } ?: return@waitFor false
                val targets = nodes.filter {
                    it.pkg in setOf(LEFT, RIGHT) && it.text in targetLabels &&
                        it.className == "android.widget.Button" && it.clickable && it.enabled
                }
                targets.size == 2 * targetLabels.size &&
                    targets.filter { it.pkg == LEFT }.map { it.text }.toSet() == targetLabels &&
                    targets.filter { it.pkg == RIGHT }.map { it.text }.toSet() == targetLabels &&
                    targets.none { Rect.intersects(button.bounds, it.bounds) }
            }
            observations.put(JSONObject().put("vertical_thumb_probe_targets_uncovered", true))
        }
        if (captureDesigns) {
            screenshot("DES-06-thumb-ready", "approved pair; input not running")
            tap(thumb("대기"))
            awaitReadyMenu(approval.text)
            requireSplit()
            screenshot("DES-07-thumb-menu", "approved pair; manual start, change and calibration")
        }
    }

    private fun verticalMarkersUncovered(): Boolean {
        if (scenario != "vertical-idle") return false
        val nodes = visibleNodes().filter { it.pkg == APP }
        val direct = nodes.singleOrNull { it.text == "직접" && it.description.startsWith("직접 터치 보정점") }
            ?: return false
        val automatic = nodes.singleOrNull { it.text == "자동" && it.description.startsWith("자동 터치 보정점") }
            ?: return false
        val save = nodes.singleOrNull { it.isNativeAction("영점 저장") } ?: return false
        val cancel = nodes.singleOrNull { it.isNativeAction("취소") } ?: return false
        if (Rect.intersects(save.bounds, cancel.bounds) ||
            nodes.none { it.isNativeAction("영점 설정 펼치기") } ||
            nodes.none { it.isThumb() && it.state == "보정" } ||
            nodes.any { it.text in setOf(START, "실행", "중지", "영점 초기화") ||
                it.text.startsWith("중앙 기준선 위치:") }) return false
        val panels = mutableListOf<Rect>()
        for (window in automation.windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val root = window.root ?: continue
            try {
                if (root.packageName?.toString() != APP) continue
                val matches = root.findAccessibilityNodeInfosByText("영점 설정 펼치기")
                val found = try { matches.any { it.text?.toString() == "영점 설정 펼치기" && it.isVisibleToUser } }
                finally { matches.forEach { it.recycle() } }
                if (found) {
                    val bounds = Rect()
                    window.getBoundsInScreen(bounds)
                    panels.add(bounds)
                }
            } finally { root.recycle() }
        }
        val panel = panels.singleOrNull() ?: return false
        return !panel.isEmpty && panel.contains(save.bounds) && panel.contains(cancel.bounds) &&
            !Rect.intersects(panel, direct.bounds) && !Rect.intersects(panel, automatic.bounds)
    }

    private fun openCalibration() {
        recordOverlayInventory("before_calibration")
        tapText(APP, "영점 조절")
        val calibrationResult = awaitNode("calibration entry outcome", 15000) {
            (it.pkg == APP && it.text == "직접" && it.description.startsWith("직접 터치 보정점")) ||
                it.isBlockedThumb()
        }
        if (calibrationResult.isBlockedThumb()) {
            recordOverlayInventory("calibration_entry_blocked")
            error("Calibration blocked: " + calibrationResult.description)
        }
        awaitNode("automatic reference") { it.pkg == APP && it.text == "자동" && it.description.startsWith("자동 터치 보정점") }
        awaitNode("calibration title") { it.pkg == APP && it.text == "영점 조절" }
    }

    private fun captureCalibration() {
        stage = "calibration"
        val approvedSplit = exactProbeWindows()
        openCalibration()
        awaitWithScroll(APP, "guide position", allowOverlay = true) { it.text.startsWith("중앙 기준선 위치:") }
        recordOverlayInventory("calibration_visible")
        requireSplit()
        if (scenario == "vertical-idle") {
            requireVerticalSplit()
            awaitNode("actual upper/lower calibration label") {
                it.pkg == APP && it.text.contains("앱 분할 배치: 세로 (상·하)")
            }
            awaitNode("default horizontal guide for vertical split") {
                it.pkg == APP && it.text == "가로/세로 기준선 변경 · 가로 기준선"
            }
        }
        screenshot("DES-10-calibration", "real calibration overlay; reference markers present in the accessibility state")
        if (scenario == "vertical-idle") {
            stage = "vertical calibration / fold panel"
            tapText(APP, "기준점 조절 · 패널 접기")
            waitFor("folded panel keeps native actions visible and both actual markers clear", 12000) {
                verticalMarkersUncovered()
            }
            requireVerticalSplit()
            screenshot("QA-vertical-markers-uncovered", "actual calibration panel folded; both marker bounds unobstructed", false)
            check(verticalMarkersUncovered()) { "Marker visibility changed during capture" }
            observations.put(JSONObject().put("vertical_marker_panel_uncovered", true))
            tapText(APP, "영점 설정 펼치기")
            awaitNode("expanded horizontal guide") {
                it.pkg == APP && it.text == "가로/세로 기준선 변경 · 가로 기준선"
            }
            awaitNode("unchanged default guide value") {
                it.pkg == APP && it.text == "중앙 기준선 위치: 50%"
            }
            observations.put(JSONObject().put("vertical_calibration_panel_reexpanded", true))
            verifyHorizontalCalibrationNudge()
            cancelCalibration(approvedSplit)
            requireVerticalSplit()
            observations.put(JSONObject().put("vertical_calibration_verified", true)
                .put("calibration_pair_unchanged", true))
        } else {
            verifyShortLandscapeCalibration(approvedSplit)
        }
    }

    private fun calibrationButton(label: String): VisibleNode =
        awaitNode("fully visible native calibration $label", 5000) { it.isNativeAction(label) }

    private fun calibrationActions(): Pair<Rect, Rect> {
        val nodes = visibleNodes()
        val save = checkNotNull(nodes.singleOrNull { it.isNativeAction("영점 저장") }) {
            "Calibration Save needs a visible native 48dp target"
        }.bounds
        val cancel = checkNotNull(nodes.singleOrNull { it.isNativeAction("취소") }) {
            "Calibration Cancel needs a visible native 48dp target"
        }.bounds
        check(!Rect.intersects(save, cancel)) { "Calibration Save and Cancel overlap" }
        return save to cancel
    }

    private fun calibrationOffset() = awaitWithScroll(APP, "calibration offset", allowOverlay = true) {
        it.text.startsWith("보정값:")
    }.text

    private fun reopenCalibration() {
        tap(thumb("대기"))
        openCalibration()
    }

    private fun verifyShortLandscapeCalibration(approvedSplit: Set<ProbeWindowIdentity>) {
        stage = "short landscape calibration / save"
        check(approvedSplit.maxOf { it.bounds.right } - approvedSplit.minOf { it.bounds.left } > 1200 &&
            approvedSplit.maxOf { it.bounds.bottom } - approvedSplit.minOf { it.bounds.top } <= 960) {
            "Expected the configured short landscape split"
        }
        val actions = calibrationActions()
        val initial = calibrationOffset()
        verifyHorizontalCalibrationNudge()
        val changed = calibrationOffset()
        check(changed != initial) { "Calibration draft did not change" }
        check(calibrationActions() == actions) { "Calibration footer moved when the body scrolled" }
        tap(calibrationButton("영점 저장"))
        awaitCalibrationExit(approvedSplit)

        stage = "short landscape calibration / confirm saved value on reopen"
        reopenCalibration()
        awaitWithScroll(APP, "saved calibration", allowOverlay = true) { it.text == "저장된 영점 있음" }
        val saved = calibrationOffset()
        check(saved == changed) { "Reopened calibration did not restore the saved value" }
        verifyHorizontalCalibrationNudge()
        check(calibrationOffset() != saved) { "The draft must change before cancellation" }
        cancelCalibration(approvedSplit)

        stage = "short landscape calibration / reopen after cancelling changed draft"
        reopenCalibration()
        awaitWithScroll(APP, "saved calibration after cancellation", allowOverlay = true) {
            it.text == "저장된 영점 있음"
        }
        check(calibrationOffset() == saved) { "Cancellation changed the previously saved calibration" }
        cancelCalibration(approvedSplit)
        observations.put(JSONObject().put("short_landscape_calibration_verified", true)
            .put("calibration_native_footer_targets_48dp", true)
            .put("calibration_saved_value_restored", true)
            .put("calibration_cancel_kept_saved_value", true)
            .put("calibration_pair_unchanged", true))
    }

    private fun cancelCalibration(approvedSplit: Set<ProbeWindowIdentity>) {
        stage = "calibration / cancel"
        tap(calibrationButton("취소"))
        val idle = awaitCalibrationExit(approvedSplit)
        observations.put(JSONObject().put("calibration_cancel_action_accepted", true)
            .put("calibration_cancel_thumb_state", idle.description))
    }

    private fun awaitCalibrationExit(approvedSplit: Set<ProbeWindowIdentity>): VisibleNode {
        // Let the real post-cancel inspection run without competing full-tree
        // observer polling during its 500 ms safety budget. No product deadline,
        // pair approval, or fail-closed condition is changed.
        SystemClock.sleep(1000)
        val exitState = awaitNode("actual calibration exit result", 15000) {
            it.isReadyThumb() || it.isBlockedThumb()
        }
        observations.put(JSONObject().put("calibration_exit_thumb_state", exitState.description))
        check(exitState.isReadyThumb()) {
            "Calibration exit did not restore approved idle state: " + exitState.description
        }
        requireSplit()
        check(visibleNodes().none { it.pkg == APP &&
            (it.description.startsWith("직접 터치 보정점") ||
                it.description.startsWith("자동 터치 보정점") || it.text == "영점 저장") }) {
            "Calibration controls remained after exit"
        }
        check(exactProbeWindows() == approvedSplit) { "Calibration exit changed the approved split" }
        val probes = visibleNodes()
        check(probeCenterCount(probes, LEFT) == 0 && probeCenterCount(probes, RIGHT) == 0) {
            "Calibration delivered an unintended probe click"
        }
        return exitState
    }

    private fun verifyHorizontalCalibrationNudge() {
        val left = awaitWithScroll(APP, "accessible automatic marker left nudge", allowOverlay = true) {
            it.text == "왼쪽" && it.description == "자동점 미세 이동, 왼쪽"
        }
        fun List<VisibleNode>.marker(kind: String): Rect? = firstOrNull {
            it.pkg == APP && it.description.startsWith("$kind 터치 보정점")
        }?.bounds
        val before = visibleNodes()
        val direct = checkNotNull(before.marker("직접"))
        val automatic = checkNotNull(before.marker("자동"))
        tap(left)
        waitFor("only the automatic marker moves left", 5000) {
            val updated = visibleNodes()
            val actual = updated.marker("자동")
            updated.marker("직접") == direct && actual != null &&
                actual.centerX() < automatic.centerX() && actual.centerY() == automatic.centerY()
        }
        requireSplit()
        observations.put(JSONObject().put("horizontal_calibration_nudge_verified", true))
    }

    private fun VisibleNode.isRunningThumb() = isThumb() &&
        Regex("(?:[1-9]|1[0-9]|20)초").matches(state) &&
        description.startsWith("DualTouch 플로팅 버튼. 실행 중 · 남은 시간 $state · 볼륨 아래 긴급 중지")

    private fun VisibleNode.isUnlimitedThumb() = isThumb() &&
        state == "실행 중" &&
        description.startsWith("DualTouch 플로팅 버튼. 실행 중 · 시간 제한 없음 · 볼륨 아래 긴급 중지")

    private fun startSession(): VisibleNode {
        requireSplit()
        check(selectedRunDurationSeconds == if (dragTrial) 0 else 20) { "Duration not selected in settings" }
        tap(awaitNode("manual start after connection") { it.isNativeAction(START) })
        val running = awaitNode("actual active duration or safety block", 7000) {
            it.isBlockedThumb() || (if (dragTrial) it.isUnlimitedThumb() else it.isRunningThumb())
        }
        check(!running.isBlockedThumb()) { "Start blocked: " + running.description }
        requireSplit()
        return running
    }

    private fun verifyManualStop() {
        stage = "countdown / manual stop"
        val approvedSplit = exactProbeWindows()
        tap(startSession())
        tap(awaitNode("manual stop action while running") { it.isNativeAction("중지") })
        waitFor("stopped menu with connected pair and manual restart") { visibleNodes().hasReadyMenu() }
        check(exactProbeWindows() == approvedSplit)
        val probes = visibleNodes()
        check(probeCenterCount(probes, LEFT) == 0 && probeCenterCount(probes, RIGHT) == 0) {
            "Opening the menu or stopping delivered an unintended probe click"
        }
        observations.put(JSONObject().put("manual_stop_menu_verified", true))
    }

    private fun captureCountdown() {
        verifyManualStop()
        stage = "countdown / explicit restart"
        startSession()
        screenshot("DES-09-thumb-running", "active real countdown; no mirrored taps issued")
    }

    private fun probeCenterCount(nodes: List<VisibleNode>, pkg: String): Int {
        val label = if (pkg == LEFT) "LEFT" else "RIGHT"
        val initialText = "$label · 탭 0회\n5개 테스트 위치의 카운터를 확인하세요."
        val countedText = Regex("""총 (\d+) 회 · 마지막 중앙\n좌상 0, 우상 0, 중앙 (\d+), 좌하 0, 우하 0""")
        val status = nodes.singleOrNull { it.pkg == pkg && (it.text == initialText || it.text.startsWith("총 ")) }
            ?: error("Expected one visible status for $pkg")
        if (status.text == initialText) return 0
        val counts = countedText.matchEntire(status.text)
            ?: error("Unexpected probe location for $pkg")
        val total = counts.groupValues[1].toInt()
        check(total == counts.groupValues[2].toInt()) { "Non-center count changed for $pkg" }
        return total
    }

    private fun verifySplitTouch() {
        stage = "split touch fixture"
        if (usesVerticalSplit) requireVerticalSplit() else requireSplit()
        val approvedSplit = exactProbeWindows()
        if (localTrial && scenario == "right-to-left") verifyManualStop()
        val sessions = if (localTrial) 1 else PROBE_CYCLES
        for (cycle in 1..sessions) {
            if (cycle > 1) {
                stage = "split touch $cycle / reopen menu after verified expiry"
                check(exactProbeWindows() == approvedSplit)
                tap(awaitNode("expired floating button") { it.isExpiredThumb() })
                awaitNode("enabled manual restart") { it.isNativeAction(START) }
            }
            verifyTouchSession(approvedSplit, cycle)
        }
    }

    private fun VisibleNode.isExpiredThumb() = isThumb() && state == "대기" &&
        description.startsWith("DualTouch 플로팅 버튼. 실행 시간이 끝났습니다.") && description.contains(START)

    private fun verifyTouchSession(approvedSplit: Set<ProbeWindowIdentity>, cycle: Int) {
        stage = "split touch $cycle / counters before arming"
        check(exactProbeWindows() == approvedSplit)
        val windows = approvedSplit.associate { it.pkg to it.bounds }
        val sorted = windows.entries.sortedBy { if (usesVerticalSplit) it.value.top else it.value.left }
        val (first, second) = sorted
        if (!usesVerticalSplit) check(first.value.right <= second.value.left &&
            maxOf(first.value.top, second.value.top) < minOf(first.value.bottom, second.value.bottom)) {
            "The actual probe windows are not a left/right split"
        }
        val reverse = scenario in setOf("right-to-left", "bottom-to-top")
        val (direct, replica) = if (reverse) second to first else first to second
        val before = visibleNodes()
        val tapsPerSession = if (localTrial) 1 else 2
        val initial = (cycle - 1) * tapsPerSession
        check(probeCenterCount(before, direct.key) == initial && probeCenterCount(before, replica.key) == initial) {
            "Both visible probes must start at $initial"
        }
        val sourceButton = before.single { it.pkg == direct.key && it.text == CENTER }.bounds
        val targetButton = before.single { it.pkg == replica.key && it.text == CENTER }.bounds
        val x = sourceButton.centerX()
        val y = sourceButton.centerY()
        check(direct.value.contains(x, y)) { "Source button is outside the approved direct window" }
        val projectedX = replica.value.left + (x - direct.value.left) * replica.value.width() / direct.value.width()
        val projectedY = replica.value.top + (y - direct.value.top) * replica.value.height() / direct.value.height()
        check(targetButton.contains(projectedX, projectedY)) { "Projected point does not hit the replica probe center" }
        if (localTrial) screenshot("before", "approved split probes at zero", false)

        stage = "split touch $cycle / input"
        startSession()
        val countdownObservedAt = SystemClock.uptimeMillis()
        fun readCounts(): Pair<Int, Int> {
            check(exactProbeWindows() == approvedSplit) { "Approved split changed during verification" }
            val nodes = visibleNodes()
            return probeCenterCount(nodes, direct.key) to probeCenterCount(nodes, replica.key)
        }

        val proofs = mutableListOf<JSONObject>()
        for (tapNumber in 1..tapsPerSession) {
            stage = "split touch $cycle / tap $tapNumber"
            val previous = initial + tapNumber - 1
            val next = previous + 1
            // A second request must use the restored capture of this same countdown.
            if (tapNumber > 1) {
                val state = awaitNode("input ready after first tap", 3000) {
                    it.isRunningThumb() || it.isBlockedThumb() || it.isExpiredThumb()
                }
                check(state.isRunningThumb()) { "Capture did not resume: ${state.description}" }
            }
            check(exactProbeWindows() == approvedSplit) { "Approved split changed after arming" }
            val ready = visibleNodes()
            check(ready.any { it.isRunningThumb() }) { "Input is not ready for tap $tapNumber" }
            check(probeCenterCount(ready, direct.key) == previous && probeCenterCount(ready, replica.key) == previous) {
                "Probe counts changed before the test touch"
            }
            check(ready.single { it.pkg == direct.key && it.text == CENTER }.bounds == sourceButton &&
                ready.single { it.pkg == replica.key && it.text == CENTER }.bounds == targetButton) {
                "Probe buttons moved after arming"
            }
            val request = JSONObject().put("source_commit", source).put("scenario", scenario)
                .put("cycle", cycle).put("x", x).put("y", y)
            if (!localTrial) request.put("tap", tapNumber)
            writeJson("touch-request.json", request)
            val marker = if (localTrial) "$source:$scenario" else "$source:$scenario:$cycle:$tapNumber"
            sendStatus(1, Bundle().apply { putString("dualtouch_touch_ready", marker) })
            // Keep competing accessibility reads out of the paired dispatch.
            SystemClock.sleep(4500)

            val expected = next to next
            waitFor("one new center click in each approved probe", 7000) {
                val (upperCount, lowerCount) = readCounts()
                check(upperCount in previous..next && lowerCount in previous..next) { "Unexpected probe counts" }
                upperCount to lowerCount == expected
            }
            val observationEnd = SystemClock.uptimeMillis() + DUPLICATE_OBSERVATION_MS
            do {
                SystemClock.sleep(250)
                check(readCounts() == expected) { "Probe counts did not remain at $next" }
            } while (SystemClock.uptimeMillis() < observationEnd)

            val receivers = visibleNodes().filter { it.pkg == direct.key || it.pkg == replica.key }
            fun receipt(pkg: String) = receivers.single { it.pkg == pkg && it.text.startsWith("총 ") }.tapEvidence
            val timing = checkNotNull(receipt(direct.key)) { "Direct probe did not receive one complete pointer" }
            check(timing.size == 3 && timing.first() == next.toLong() &&
                timing[1] >= countdownObservedAt && timing[2] > timing[1] && timing == receipt(replica.key)) {
                "Expected identical DOWN and UP times on both approved windows"
            }
            val proof = if (localTrial) {
                JSONObject().put("direct_package", direct.key).put("replica_package", replica.key)
                    .put("direct_center_before", 0).put("replica_center_before", 0)
                    .put("direct_center_after", expected.first).put("replica_center_after", expected.second)
            } else {
                JSONObject().put("cycle", cycle).put("tap", tapNumber).put("vertical_touch_verified", true)
                    .put("upper_package", direct.key).put("lower_package", replica.key)
                    .put("upper_center_before", previous).put("lower_center_before", previous)
                    .put("upper_center_after", expected.first).put("lower_center_after", expected.second)
            }
            proof.put("synchronized_touch", true).put("duplicate_observation_ms", DUPLICATE_OBSERVATION_MS)
                .put("approved_window_identity_preserved", true)
                .put("selected_run_duration_seconds", checkNotNull(selectedRunDurationSeconds))
                .put("session_expired", false)
            proofs.add(proof)
            observations.put(proof)
            if (localTrial) screenshot("after", "one center click per probe after duplicate observation", false)
        }

        stage = "split touch $cycle / session expiry"
        // Allow the actual timer to reach its deadline without a loop of app
        // and overlay accessibility-tree reads throughout the active session.
        val expirySampleAt = countdownObservedAt + 20_750
        SystemClock.sleep((expirySampleAt - SystemClock.uptimeMillis()).coerceAtLeast(0))
        val terminal = awaitNode("20-second session expiry", 5000) {
            it.isBlockedThumb() || it.isExpiredThumb()
        }
        check(!terminal.isBlockedThumb()) { "Session paused before expiry: ${terminal.description}" }
        val finalCount = initial + tapsPerSession
        check(readCounts() == (finalCount to finalCount)) { "Probe counts changed before session expiry" }
        proofs.forEach { it.put("session_expired", true) }
        if (localTrial) {
            // A non-touchable, non-focusable notice can be rendered without being
            // listed as an interactive accessibility window. Inspect its pixels on the host.
            screenshot("session-ended", "two counters immediately after the 20-second session expired", false)
            proofs.single().put("session_expiry_frame_captured", true)
        }
    }

    private fun capturesContains(filename: String): Boolean =
        (0 until captures.length()).any { captures.getJSONObject(it).optString("file") == filename }

    private fun recordKeyFilterConfiguration() {
        // Read only enabled-service metadata. Do not record other service IDs
        // or change their flags. Enabled metadata is not proof of dispatch.
        runCatching {
            val manager = targetContext.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                ?: error("AccessibilityManager unavailable")
            val enabled = manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
            val own = enabled.filter { it.resolveInfo?.serviceInfo?.packageName == APP }
            val flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            val capability = AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS
            observations.put(JSONObject().put("key_filter_metadata",
                JSONObject().put("controller_enabled_count", own.size)
                    .put("controller_requests_filter", own.any { (it.flags and flag) != 0 })
                    .put("controller_has_filter_capability", own.any { (it.capabilities and capability) != 0 })
                    .put("other_enabled_filter_requests", enabled.count {
                        it.resolveInfo?.serviceInfo?.packageName != APP && (it.flags and flag) != 0
                    })
                    .put("observer_requests_filter", (checkNotNull(automation.serviceInfo).flags and flag) != 0)))
        }.onFailure {
            observations.put(JSONObject().put("key_filter_metadata_unavailable", true))
        }
    }

    private fun homeAfterWindowChangeVisible(): Boolean {
        if (activeApplicationPackage() != APP || splitVisible()) return false
        val nodes = visibleNodes().filter { it.pkg == APP }
        val texts = nodes.map { it.text }
        return "현재 상태" in texts && "분할 앱 연결" in texts &&
            "연결 필요" in texts && "연결됨 · 실행 대기" !in texts &&
            texts.none { it == LEFT || it == RIGHT || it.endsWith("조작 → 오른쪽 전달") ||
                it.endsWith("조작 → 왼쪽 전달") || it.endsWith("조작 → 위쪽 전달") ||
                it.endsWith("조작 → 아래쪽 전달") } &&
            nodes.none { it.description.startsWith("DualTouch 플로팅 버튼.") &&
                it.description.contains("실행 중") }
    }

    private fun controllerOverlayRemoved(): Boolean =
        automation.windows.none { window ->
            if (window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) false
            else {
                val root = window.getRoot(0)
                try { root == null || root.packageName?.toString() == APP }
                finally { root?.recycle() }
            }
        }

    private fun captureHomeReturn() {
        // This is a separate idle scenario. Never start mirroring, and never
        // keep a stale approval just to reproduce the original DES-04 draft.
        stage = "home-return / close ready menu"
        closeReadyMenu()
        requireSplit()
        stage = "home-return / actual window change"
        returnToControllerHome()
        waitFor("actual home without a stale approved pair", 15000) { homeAfterWindowChangeVisible() }
        SystemClock.sleep(500)
        check(homeAfterWindowChangeVisible()) { "Home state changed before capture" }
        screenshot("QA-home-after-window-change",
            "actual controller home after leaving approved split; not connected-home draft", false)
        check(homeAfterWindowChangeVisible()) { "Home state changed after capture" }
        observations.put(JSONObject().put("home_return_safe_state_verified", true)
            .put("original_connected_home_design_verified", false))
        stage = "home-return / primary split reconnection guide"
        val guide = awaitNode("visible native split reconnection guide action") {
            it.isNativeAction("분할 화면 연결 안내")
        }
        tap(guide)
        awaitNode("actual split connection guide destination") {
            it.pkg == APP && it.text == "실제 분할 앱 연결"
        }
        awaitWithScroll(APP, "reconnection instruction using the floating button") {
            it.text.contains("좌우 선택과 앱 연결") && it.text.contains("상하 선택과 앱 연결")
        }
        awaitWithScroll(APP, "explicit start after returning to the menu") { it.text.contains(START) }
        shell("input keyevent KEYCODE_BACK")
        waitFor("home still has no stale approval after reading the guide") { homeAfterWindowChangeVisible() }
        observations.put(JSONObject().put("home_reconnection_guide_verified", true))
        stage = "home-return / hide floating"
        val labels = visibleNodes().filter { it.pkg == APP }.map { it.text }
        val safeHomeLabel = labels.firstOrNull { it in setOf(
            "입력 중지", "분할 앱 연결 필요", "분할 앱 다시 연결 필요", "플로팅 표시 대기", "접근성 권한 필요"
        ) }
        observations.put(JSONObject().put("actual_safe_home_status", safeHomeLabel ?: JSONObject.NULL))
        if ("플로팅 숨기기" in labels) {
            tapWithScroll(APP, "플로팅 숨기기")
            observations.put(JSONObject().put("hide_action_used", true))
        } else {
            check("플로팅 표시" in labels && controllerOverlayRemoved()) { "Hide state is unavailable" }
            observations.put(JSONObject().put("hide_action_used", false))
        }
        waitFor("home after floating control removed") {
            activeApplicationPackage() == APP && controllerOverlayRemoved() &&
                visibleNodes().any { it.pkg == APP && it.text == "플로팅 표시" } &&
                homeAfterWindowChangeVisible()
        }
        screenshot("QA-home-after-hide", "actual idle home; controller overlay removed", false)
        check(controllerOverlayRemoved() && homeAfterWindowChangeVisible()) { "Hidden state changed" }
        observations.put(JSONObject().put("home_hide_verified", true))
    }

    private fun stopScenario(name: String) {
        stage = "$name / emergency stop"
        // Never start another scenario until the controller and any armed input
        // have actually stopped. No automatic reactivation of a failed run.
        val approvedSplit = exactProbeWindows()
        recordOverlayInventory("before_emergency_stop_$name")
        val currentThumb = awaitNode("actual controller before emergency stop", 2000) {
            it.pkg == APP && it.description.startsWith("DualTouch 플로팅 버튼.")
        }
        observations.put(JSONObject().put("stop_requested_scenario", name)
            .put("thumb_before_hardware_key", currentThumb.description))
        if (name == "countdown" && capturesContains("DES-09-thumb-running.png")) {
            check(currentThumb.isRunningThumb()) {
                "Countdown is no longer active before the hardware key"
            }
        }
        recordKeyFilterConfiguration()
        checkpoint()
        // The host sends one emulator hardware-button press/release when this
        // instrumentation status arrives. A shell-injected key is not used as
        // evidence of the real accessibility key callback.
        sendStatus(1, Bundle().apply { putString("dualtouch_stop_ready", "$source:$name") })
        try {
            waitFor("all controller overlays removed by volume-down", 8000) {
            automation.windows.none { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) false
                else {
                    val root = window.getRoot(0)
                    try { root == null || root.packageName?.toString() == APP }
                    finally { root?.recycle() }
                }
            }
            }
        } catch (failure: Exception) {
            recordOverlayInventory("emergency_stop_failed_$name")
            observations.put(JSONObject().put("scenario", name)
                .put("emergency_stop_overlay_removed", false)
                .put("thumb_state", visibleNodes().firstOrNull {
                    it.pkg == APP && it.description.startsWith("DualTouch 플로팅 버튼.")
                }?.description ?: JSONObject.NULL))
            throw failure
        }
        recordOverlayInventory("after_emergency_stop_$name")
        requireSplit()
        check(exactProbeWindows() == approvedSplit) { "Emergency stop changed a probe window" }
        val probeNodes = visibleNodes()
        check(probeCenterCount(probeNodes, LEFT) == 0 && probeCenterCount(probeNodes, RIGHT) == 0) {
            "Emergency stop produced an unintended probe click"
        }
        observations.put(JSONObject().put("scenario", name).put("emergency_stop_overlay_removed", true))
        observations.put(JSONObject().put("emergency_stop_probe_safety_verified", true))
        if (name == "countdown") screenshot("QA-stopped", "emergency stop; both probe windows remain", false)
    }

    // Only the local drag host consumes this transient request. No coordinate file or log.
    private fun sendDragRequest(json: String) {
        check(dragTrial && !json.contains('\n') && !json.contains('\r'))
        sendStatus(1, Bundle().apply { putString("stream", "DRAG_REQUEST:$json\n") })
    }

    private fun stopCoordinateSession() {
        tap(awaitNode("open running menu") { it.isUnlimitedThumb() })
        tap(awaitNode("stop coordinate replay") { it.isNativeAction("중지") })
        waitFor("stopped menu after drag trial") { visibleNodes().hasReadyMenu() }
        closeReadyMenu()
    }

    private fun verifyRightMenuSession() {
        stage = "explicit right-to-left menu approval"
        val original = exactProbeWindows()
        val direction = LOCAL_DIRECTIONS.getValue("right-to-left")
        tap(thumb("대기"))
        tap(awaitNode("change approved direction") { it.isNativeAction("변경") })
        val approval = awaitNode("right-to-left approval") { it.isNativeAction(direction) }
        automation.waitForIdle(350L, 5_000L)
        automation.clearCache()
        val current = awaitNode("stable reversed direction") { it.isNativeAction(direction) }
        check(original == exactProbeWindows() && current.bounds == approval.bounds)
        tap(current)
        awaitReadyMenu(direction)
        stage = "right-to-left edge menus"
        startSession()
        check(original == exactProbeWindows())
        verifyRightMenuTaps(automation, observations, source, ::sendDragRequest)
        stopCoordinateSession()
    }

    private fun runCapture() {
        // Each scenario runs in its own disposable emulator. A failed
        // emergency stop never permits another session in the same emulator.
        stage = "permission flow"
        configureService()
        stage = "real split"
        val monitor = if (scenario == "home-return" || (scenario == "left-to-right" && !dragTrial)) {
            addMonitor(PROBE_ACTIVITY, null, false)
        } else null
        val probeForBlockerCheck = try {
            openSplit()
            monitor?.let { checkNotNull(it.lastActivity) { "The left probe activity was not available for the fixture" } }
        } finally {
            monitor?.let { removeMonitor(it) }
        }
        connectAndOpenReadyMenu(captureDesigns = !touchTrial, probeForBlockerCheck = probeForBlockerCheck)
        if (dragTrial) {
            stage = "unlimited drag"
            startSession()
            val verifyStoppedTouch = verifyDragTrial(automation, output, observations, source, ::sendDragRequest)
            stage = "manual stop after coordinate input"
            stopCoordinateSession()
            observations.put(JSONObject().put("manual_stop_verified", true))
            verifyStoppedTouch()
            verifyRightMenuSession()
            SystemClock.sleep(1000)
            return
        }
        if (touchTrial) {
            verifySplitTouch()
            return
        }
        if (scenario == "home-return") {
            captureHomeReturn()
            return
        }
        if (scenario == "vertical-idle") {
            // Idle-only visual verification; never press Execute or dispatch input.
            captureCalibration()
            requireVerticalSplit()
            tap(thumb("대기"))
            awaitNode("ready menu after vertical calibration cancellation") {
                it.pkg == APP && it.text == "영점 조절"
            }
            captureHomeReturn()
            return
        }

        val errors = mutableListOf<String>()
        try {
            when (scenario) {
                "countdown" -> captureCountdown()
                "calibration" -> captureCalibration()
                else -> error("Unknown scenario")
            }
            observations.put(JSONObject().put("scenario", scenario).put("capture_completed", true))
        } catch (failure: Exception) {
            val message = "$stage: ${failure.message ?: failure.javaClass.simpleName}"
            errors.add(message)
            observations.put(JSONObject().put("scenario", scenario).put("error", message))
            runCatching { screenshot("diagnostic-$scenario", "diagnostic only; not a design match", false) }
        }
        try {
            stopScenario(scenario)
        } catch (failure: Exception) {
            val message = "$stage: ${failure.message ?: failure.javaClass.simpleName}"
            errors.add(message)
            observations.put(JSONObject().put("scenario", scenario).put("stop_error", message))
            runCatching { screenshot("diagnostic-stop-failure", "diagnostic only; not a design match", false) }
        }
        observations.put(JSONObject().put("DES-04", "not captured: opening controller home can invalidate the approved pair"))
        stage = "scenario results"
        check(errors.isEmpty()) { errors.joinToString("; ") }
    }

}
