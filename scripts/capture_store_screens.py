"""Capture real emulator UI; this does not validate touch mirroring."""
import hashlib
import json
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

from capture_evidence import controller_focus_verified, controller_resumed, messages_anr_focused, focused_windows
from capture_evidence import INDICATOR, RUN_OPTIONS, visible_run_defaults
from pathlib import Path

PACKAGE = "com.hebi.dualtouch"
OUTPUT = Path("qa/store-screenshots")
OUTPUT.mkdir(parents=True, exist_ok=True)
records = []
consent_checks = []
fixture_launcher_recovered = False
fixture_messages_recovered = False
CONSENT_CHECK = "내용을 확인했으며 동의합니다"
CONSENT_PROCEED = "동의하고 설정 열기"
CONSENT_DECLINE = "나중에"
CONSENT_OVERVIEW = (
    "두 앱에 탭과 드래그 전달",
    "화면 저장·전송 없음",
    "원래 터치 취소 가능",
    "설정에서 직접 켜기",
)
CONSENT_SCROLL_HINT = "스크롤해 자세히 보기"

def prepare_fixture():
    # This script changes display configuration and must only run in disposable CI.
    assert os.environ.get("GITHUB_ACTIONS") == "true", "CI fixture only"
    assert shell("getprop", "ro.kernel.qemu").strip() == "1", "Emulator required"
    deadline = time.monotonic() + 60
    while True:
        if (shell("getprop", "sys.boot_completed").strip() == "1" and
            shell("settings", "get", "global", "device_provisioned").strip() == "1" and
            shell("settings", "get", "secure", "user_setup_complete").strip() == "1"):
            break
        if time.monotonic() >= deadline:
            raise AssertionError("CI emulator setup did not finish")
        time.sleep(3)
    time.sleep(5)

def recover_initial_launcher_anr(activity_dump=None):
    global fixture_launcher_recovered
    if records or fixture_launcher_recovered:
        return False
    if os.environ.get("GITHUB_ACTIONS") != "true" or shell("getprop", "ro.kernel.qemu").strip() != "1":
        return False
    if (shell("getprop", "sys.boot_completed").strip() != "1" or
        shell("settings", "get", "global", "device_provisioned").strip() != "1" or
        shell("settings", "get", "secure", "user_setup_complete").strip() != "1"):
        return False
    if shell("settings", "get", "secure", "accessibility_enabled").strip() == "1":
        return False
    # Do not dismiss unknown dialogs, app ANRs, consent, or permission prompts.
    pattern = r"(?m)^\s*mCurrentFocus=Window\{[^\n]*Application Not Responding: com\.google\.android\.apps\.nexuslauncher\}"
    focus = shell("dumpsys", "window", "windows")
    if not re.search(pattern, focus):
        # The final activity diagnostic in R11 included the exact focus line;
        # use that bounded final observation as well, never a generic ANR match.
        if activity_dump is None or not re.search(pattern, activity_dump):
            return False
        # Confirm the focused window is still the exact launcher ANR before
        # acting on the saved observation. Do not use an old screenshot alone.
        fresh = shell("dumpsys", "activity", "activities")
        if not re.search(pattern, fresh):
            return False
    fixture_launcher_recovered = True
    (OUTPUT / "fixture-launcher-anr.png").write_bytes(adb("exec-out", "screencap", "-p"))
    (OUTPUT / "fixture-recovery.json").write_text(json.dumps({
        "source_commit": os.environ.get("SOURCE_SHA", "unknown"),
        "reason": "confirmed Pixel Launcher ANR before initial app capture",
        "action": "force-stop exact launcher package in provisioned CI emulator only"
    }, ensure_ascii=False, indent=2), encoding="utf-8")
    shell("am", "force-stop", "com.google.android.apps.nexuslauncher")
    time.sleep(3)
    launch()
    return True



def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=45)


def shell(*args):
    return adb("shell", *args).decode("utf-8", errors="replace")


def recover_messages_anr(activity_dump):
    global fixture_messages_recovered
    if fixture_messages_recovered or os.environ.get("GITHUB_ACTIONS") != "true":
        return False
    if shell("getprop", "ro.kernel.qemu").strip() != "1":
        return False
    if any(shell(*command).strip() != "1" for command in (
        ("getprop", "sys.boot_completed"),
        ("settings", "get", "global", "device_provisioned"),
        ("settings", "get", "secure", "user_setup_complete"),
    )):
        return False
    if shell("settings", "get", "secure", "accessibility_enabled").strip() == "1":
        return False
    # Require the observed and fresh resumed controller, plus the exact current ANR.
    if not controller_resumed(activity_dump) or not messages_anr_focused(activity_dump):
        return False
    fresh_activity = shell("dumpsys", "activity", "activities")
    if not controller_resumed(fresh_activity) or not messages_anr_focused(fresh_activity):
        return False
    fresh_window = shell("dumpsys", "window", "windows")
    if focused_windows(fresh_window) and not messages_anr_focused(fresh_window):
        return False
    fixture_messages_recovered = True
    (OUTPUT / "fixture-messages-anr.png").write_bytes(adb("exec-out", "screencap", "-p"))
    (OUTPUT / "fixture-messages-recovery.json").write_text(json.dumps({
        "source_commit": os.environ["SOURCE_SHA"],
        "reason": "confirmed Google Messages ANR over a resumed DualTouch Activity",
        "scope": "provisioned isolated emulator, accessibility disabled, one attempt",
        "action": "force-stop exact fixture package only; no controller relaunch"
    }, ensure_ascii=False, indent=2), encoding="utf-8")
    shell("am", "force-stop", "com.google.android.apps.messaging")
    time.sleep(3)
    return True


def current_controller_focus():
    window = shell("dumpsys", "window", "windows")
    activity = shell("dumpsys", "activity", "activities")
    return controller_focus_verified(window, activity)


def nodes():
    for _ in range(6):
        if recover_initial_launcher_anr():
            time.sleep(2)
        try:
            shell("rm", "-f", "/sdcard/dualtouch-window.xml")
            shell("uiautomator", "dump", "--compressed", "/sdcard/dualtouch-window.xml")
            raw = adb("exec-out", "cat", "/sdcard/dualtouch-window.xml")
            tree = ET.fromstring(raw)
            if (any(n.get("package") == PACKAGE for n in tree.iter("node")) and
                    current_controller_focus()):
                return tree
        except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass
        time.sleep(2)
    activity = shell("dumpsys", "activity", "activities")
    (OUTPUT / "diagnostic-screen.png").write_bytes(adb("exec-out", "screencap", "-p"))
    (OUTPUT / "diagnostic-activity.txt").write_text(activity, encoding="utf-8")
    (OUTPUT / "diagnostic-window.txt").write_text(shell("dumpsys", "window", "windows"), encoding="utf-8")
    (OUTPUT / "diagnostic-crash.txt").write_text(shell("logcat", "-d", "-b", "crash"), encoding="utf-8")
    # Preserve the first failure evidence, then permit the existing one-time
    # guarded launcher recovery if the ANR appeared during the last dump.
    if recover_initial_launcher_anr(activity_dump=activity) or recover_messages_anr(activity):
        return nodes()
    raise AssertionError("App accessibility root or focus was unavailable after bounded retries")


def swipe_content(tree, forward=True):
    # Use the actual scrollable vertical container. This avoids swiping a
    # SeekBar or the empty margin outside a centered reading column.
    candidates = []
    for node in tree.iter("node"):
        if node.get("package") != PACKAGE or node.get("class") != "android.widget.ScrollView":
            continue
        bounds = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
        if len(bounds) == 4:
            left, top, right, bottom = bounds
            if right > left and bottom > top:
                candidates.append((left, top, right, bottom))
    assert candidates, "No visible controller scroll container"
    left, top, right, bottom = max(candidates, key=lambda b: (b[2]-b[0])*(b[3]-b[1]))
    # Inside the left edge of content; leave room for a centered narrow page.
    x = left + max(1, (right-left)//4)
    high, low = top + (bottom-top)//4, top + (bottom-top)*3//4
    start, end = (low, high) if forward else (high, low)
    shell("input", "swipe", str(x), str(start), str(x), str(end), "450")
    time.sleep(0.7)


def tap(text):
    for attempt in range(16):
        tree = nodes()
        for node in tree.iter("node"):
            if node.get("package") == PACKAGE and node.get("text") == text:
                bounds = [int(v) for v in re.findall(r"\d+", node.get("bounds", ""))]
                if len(bounds) == 4 and bounds[2] > bounds[0] and bounds[3] > bounds[1]:
                    shell("input", "tap", str((bounds[0] + bounds[2]) // 2),
                          str((bounds[1] + bounds[3]) // 2))
                    time.sleep(1)
                    return
        swipe_content(tree, forward=attempt < 8)
    raise AssertionError("Missing visible control: " + text)


def visible_texts(tree):
    result = set()
    for node in tree.iter("node"):
        if node.get("package") != PACKAGE:
            continue
        bounds = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
        if len(bounds) == 4 and bounds[2] > bounds[0] and bounds[3] - bounds[1] >= 16:
            result.add(node.get("text", ""))
    return result


def scroll_to_visible_text(text, max_steps=9):
    for _ in range(max_steps):
        tree = nodes()
        if text in visible_texts(tree):
            return
        swipe_content(tree)
    raise AssertionError("Missing visible section: " + text)


def verify_run_settings():
    density = int(re.findall(r"(\d+)", shell("wm", "density"))[-1])
    remaining = RUN_OPTIONS | {INDICATOR}
    for _ in range(8):
        tree = nodes()
        remaining -= visible_run_defaults(tree, density)
        if not remaining:
            return
        swipe_content(tree)
    raise AssertionError(f"Run settings missing visible 48dp controls: {sorted(remaining)}")


def launch():
    shell("am", "force-stop", PACKAGE)
    started = shell("am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
    print(started, flush=True)
    assert "Error:" not in started, "Activity launch failed"
    time.sleep(2)


def consent_controls(tree, checked):
    density_dpi = int(re.findall(r"(\d+)", shell("wm", "density"))[-1])
    minimum = 48 * density_dpi / 160
    controls = {}
    leaves = list(tree.iter("node"))
    for label, class_name in ((CONSENT_CHECK, "android.widget.CheckBox"),
                              (CONSENT_DECLINE, "android.widget.Button"),
                              (CONSENT_PROCEED, "android.widget.Button")):
        matches = [node for node in leaves
                   if node.get("package") == PACKAGE and node.get("class") == class_name
                   and node.get("text") == label]
        assert len(matches) == 1, f"Expected one native consent control: {label}"
        node = matches[0]
        bounds = tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))
        assert len(bounds) == 4 and bounds[2] - bounds[0] >= minimum and bounds[3] - bounds[1] >= minimum, (
            f"Consent control lacks a visible 48dp target: {label}"
        )
        enabled = label != CONSENT_PROCEED or checked
        assert (node.get("enabled") == "true") == enabled, f"Unexpected control availability: {label}"
        if label == CONSENT_CHECK:
            assert node.get("checkable") == "true" and (node.get("checked") == "true") == checked, (
                "Consent checkbox state differs"
            )
        for other in controls.values():
            assert bounds[3] <= other[1] or other[3] <= bounds[1] or bounds[2] <= other[0] or other[2] <= bounds[0], (
                "Consent targets overlap"
            )
        controls[label] = bounds
    return controls


def verify_consent_overview(tree):
    expected = {"접근성 권한", CONSENT_SCROLL_HINT, *CONSENT_OVERVIEW}
    for scroll in tree.iter("node"):
        if scroll.get("package") != PACKAGE or scroll.get("class") != "android.widget.ScrollView":
            continue
        viewport = tuple(map(int, re.findall(r"\d+", scroll.get("bounds", ""))))
        if len(viewport) != 4:
            continue
        complete = set()
        for node in scroll.iter("node"):
            label = node.get("text")
            if label not in expected or node.get("class") != "android.widget.TextView":
                continue
            bounds = tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))
            # UIAutomator can expose a node's full text even if only a few
            # pixels are visible. A label touching the bottom can be clipped.
            if len(bounds) == 4 and viewport[1] <= bounds[1] < bounds[3] < viewport[3]:
                complete.add(label)
        if complete == expected:
            return
    raise AssertionError("Initial consent overview or scroll hint is clipped")


def verify_disclosure_details():
    remaining = {"사용 목적", "일시적으로 확인하는 정보", "자동 입력의 제한과 위험", "Android 설정"}
    for _ in range(18):
        tree = nodes()
        remaining -= visible_texts(tree)
        if not remaining:
            return
        swipe_content(tree)
    raise AssertionError(f"Missing consent details: {sorted(remaining)}")


def verify_consent_checkbox():
    controls = consent_controls(nodes(), checked=False)
    # A physical tap on the disabled positive CTA must leave this dialog active.
    left, top, right, bottom = controls[CONSENT_PROCEED]
    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    time.sleep(0.5)
    consent_controls(nodes(), checked=False)
    tap(CONSENT_CHECK)
    consent_controls(nodes(), checked=True)


def verify_accessibility_settings():
    tap(CONSENT_DECLINE)
    assert not any(
        node.get("text") == CONSENT_PROCEED for node in nodes().iter("node")
    ), "Dismissal did not return to the app without permission"
    tap("접근성 권한 설정")
    verify_consent_checkbox()
    tap(CONSENT_PROCEED)
    for _ in range(10):
        activities = shell("dumpsys", "activity", "activities")
        if re.search(r"(?:topResumedActivity|mResumedActivity).*com\.android\.settings/.*Accessibility", activities):
            shell("input", "keyevent", "KEYCODE_BACK")
            print("Verified: the dialog can be dismissed and Settings opens only after explicit consent", flush=True)
            return
        time.sleep(1)
    raise AssertionError("The Android accessibility settings screen did not open after consent")


def capture(name):
    tree = nodes()
    assert any(n.get("package") == PACKAGE for n in tree.iter("node")), "App UI missing"
    assert current_controller_focus(), "Controller not focused before screenshot"
    data = adb("exec-out", "screencap", "-p")
    assert current_controller_focus(), "Controller lost focus during screenshot"
    assert data.startswith(b"\x89PNG\r\n\x1a\n"), "Invalid screenshot"
    path = OUTPUT / (name + ".png")
    path.write_bytes(data)
    records.append({"file": path.name, "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                    "size": shell("wm", "size").strip(),
                    "density": shell("wm", "density").strip(),
                    "font_scale": shell("settings", "get", "system", "font_scale").strip(),
                    "controller_focused_before_after": True})
    print("Captured:", name, flush=True)


completed = False
original_font = None
try:
    assert subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() == os.environ["SOURCE_SHA"], "Actual checkout differs from requested source"
    prepare_fixture()
    original_font = shell("settings", "get", "system", "font_scale").strip()
    shell("settings", "put", "system", "font_scale", "1.0")
    shell("wm", "size", "1080x1920")
    shell("wm", "density", "420")
    shell("cmd", "uimode", "night", "no")
    launch()
    capture("phone-01-intro-light")
    scroll_to_visible_text("사용 순서")
    capture("phone-01b-intro-steps-light")
    scroll_to_visible_text("플로팅 버튼에서 실행")
    capture("phone-01c-intro-final-step-light")
    scroll_to_visible_text("나중에")
    assert "내용을 이해하고 계속" in visible_texts(nodes()), "Intro actions not both visible"
    capture("phone-01d-intro-actions-light")
    tap("내용을 이해하고 계속")
    home = nodes()
    home_text = [node.get("text", "") for node in home.iter("node")]
    assert "접근성 권한" in home_text and "설정 필요" in home_text, "Permission progress is missing"
    assert "플로팅 버튼" in home_text and "대기" in home_text, "Floating progress is missing"
    assert "분할 앱 연결" in home_text and "연결 필요" in home_text, "Pair progress is missing"
    assert home_text.count("접근성 권한 설정") == 1 and "플로팅 표시" not in home_text, (
        "Permission setup must be the single primary action during first use"
    )
    capture("phone-02-home-light")
    tap("표시 설정")
    capture("phone-03-settings-light")
    verify_run_settings()
    shell("input", "swipe", "540", "1550", "540", "450", "450")
    time.sleep(1)
    capture("phone-03b-settings-scroll-light")
    # Capture actual lower settings rather than extrapolating off-screen controls.
    for _ in range(5):
        shell("input", "swipe", "540", "1620", "540", "360", "350")
        time.sleep(0.5)
    capture("phone-03c-settings-bottom-light")
    launch()
    tap("접근성 권한 설정")
    verify_consent_overview(nodes())
    capture("phone-04-disclosure-light")
    verify_disclosure_details()
    verify_accessibility_settings()
    consent_checks.append({"viewport": "phone", "system_settings_after_explicit_consent": True})
    tap("분할 화면 안내")
    capture("phone-05-guide-light")
    scroll_to_visible_text("상하")
    assert {"5:5", "6:4", "7:3", "상하"} <= visible_texts(nodes()), "All four actual diagram labels required"
    capture("phone-05c-guide-layouts-light")
    launch()
    tap("오류·중지 안내")
    capture("phone-05b-help-light")
    scroll_to_visible_text("이전 터치 처리 종료를 확인할 수 없을 때")
    capture("phone-05d-help-recovery-light")
    scroll_to_visible_text("Android 접근성 설정 열기")
    assert "플로팅 숨기기" in visible_texts(nodes()), "Help recovery actions not both visible"
    capture("phone-05e-help-actions-light")
    # 1080x2160 at 420dpi approximates the 412x824dp design viewport.
    shell("wm", "size", "1080x2160")
    launch()
    capture("phone-tall-01-home-light")
    tap("표시 설정")
    capture("phone-tall-02-settings-light")
    shell("wm", "size", "1080x1920")
    shell("cmd", "uimode", "night", "yes")
    launch()
    capture("phone-06-home-dark")
    tap("표시 설정")
    capture("phone-07-settings-dark")
    shell("cmd", "uimode", "night", "no")
    for label, size, density in [("tablet-7", "1600x900", "240"),
                                  ("tablet-10", "2560x1440", "320")]:
        shell("wm", "size", size)
        shell("wm", "density", density)
        launch()
        capture(label + "-01-home-light")
        tap("표시 설정")
        capture(label + "-02-settings-light")

    # Resized emulator viewports only; actual hardware QA remains unverified.
    for label, size, density, scale in [
        ("compact320-font200", "960x1920", "480", "2.0"),
        ("expanded-font200", "1800x1440", "320", "2.0"),
        ("short-landscape", "1800x800", "320", "1.0"),
    ]:
        shell("wm", "size", size)
        shell("wm", "density", density)
        shell("settings", "put", "system", "font_scale", scale)
        launch()
        assert float(shell("settings", "get", "system", "font_scale").strip()) == float(scale)
        scroll_to_visible_text("현재 상태", max_steps=15)
        capture(label + "-home")
        launch()
        tap("표시 설정")
        scroll_to_visible_text("실행 시간")
        capture(label + "-run-settings")
        verify_run_settings()
        scroll_to_visible_text("미리보기", max_steps=15)
        capture(label + "-settings")
        if scale == "2.0":
            scroll_to_visible_text("접근성 사용 동의 철회", max_steps=40)
            capture(label + "-settings-bottom")
            launch()
            scroll_to_visible_text("접근성 권한 안내", max_steps=25)
            tap("접근성 권한 안내")
            dialog_nodes = nodes()
            verify_consent_overview(dialog_nodes)
            capture(label + "-disclosure")
            verify_disclosure_details()
            # Large text uses one scrollable disclosure instead of pinning the action group.
            for _ in range(16):
                tree = nodes()
                if {CONSENT_CHECK, CONSENT_PROCEED, CONSENT_DECLINE} <= visible_texts(tree):
                    swipe_content(tree)
                    break
                swipe_content(tree)
            consent_controls(nodes(), checked=False)
            capture(label + "-disclosure-actions")
            verify_consent_checkbox()
            tap(CONSENT_DECLINE)
            assert not any(n.get("text") == CONSENT_PROCEED for n in nodes().iter("node")), "Consent dismissal failed"
            consent_checks.append({"viewport": label, "initial_overview_visible": True,
                                   "native_targets_at_least_48dp": True, "disabled_before_checkbox": True,
                                   "enabled_after_checkbox": True, "decline_returned_to_app": True})
    completed = True
finally:
    (OUTPUT / "capture-metadata.json").write_text(json.dumps({
        "source_commit": os.environ.get("SOURCE_SHA", "unknown"),
        "workflow_commit": os.environ.get("GITHUB_SHA", "unknown"),
        "checkout_commit": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
        "run_attempt": os.environ.get("GITHUB_RUN_ATTEMPT", "unknown"),
        "android_api": shell("getprop", "ro.build.version.sdk").strip(),
        "environment": "Android emulator; 9:16 phone plus resized 16:9 tablet viewports",
        "physical_tablet_verified": False,
        "touch_mirroring_verified": False,
        "physical_foldable_verified": False,
        "completed": completed,
        "captures": records,
        "consent_checks": consent_checks,
    }, ensure_ascii=False, indent=2), encoding="utf-8")
    if original_font is not None:
        if original_font == "null":
            shell("settings", "delete", "system", "font_scale")
        else:
            shell("settings", "put", "system", "font_scale", original_font)
        shell("wm", "size", "reset")
        shell("wm", "density", "reset")
        shell("cmd", "uimode", "night", "no")
