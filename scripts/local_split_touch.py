"""Run one counter trial on the dedicated local API 36 AVD using its virtual touchscreen.

On a fresh AVD start with top-to-bottom to record the in-app disclosure and Android consent.
For a later direction, pass that first report.json with --prior-consent-report. Every run
has its own evidence directory. --check-notice-ocr verifies the expiry text on Windows.
"""

import argparse
import hashlib
import json
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from datetime import datetime
from pathlib import Path


LEFT = "com.hebi.dualtouch.probeleft"
APP = "com.hebi.dualtouch"
RUNNER = f"{LEFT}.test/{LEFT}.OverlayCaptureRunner"
DIRECTIONS = ("top-to-bottom", "bottom-to-top", "left-to-right", "right-to-left")
EXPIRY_NOTICE = "20초가 끝났습니다. 계속하려면 플로팅 버튼에서 연결 후 실행을 누르세요."
REPO = Path(__file__).resolve().parents[1]
ADB = ["adb", "-s", "emulator-5580"]


def adb(*args, timeout=30):
    return subprocess.check_output([*ADB, *map(str, args)], timeout=timeout)


def shell(*args):
    return adb("shell", *args).decode().strip()


def put(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def verify_expiry_pixels(screenshot):
    output = subprocess.check_output(
        ["powershell.exe", "-NoProfile", "-File", str(REPO / "scripts/local_expiry_ocr.ps1"),
         "-ImagePath", str(screenshot.resolve())], encoding="utf-8", timeout=30)
    matched = "".join(EXPIRY_NOTICE.split()) in "".join(output.split())
    put(screenshot.parent / "expiry-ocr.json", {
        "method": "local Windows Korean OCR", "whitespace_normalized_match": matched,
        "expected_text": EXPIRY_NOTICE, "screenshot_sha256": hashlib.sha256(screenshot.read_bytes()).hexdigest(),
    })
    if not matched:
        raise RuntimeError("Korean OCR did not match the complete notice. Inspect the preserved expiry frame.")


def installed_path(package):
    result = subprocess.run([*ADB, "shell", "pm", "path", package], capture_output=True, timeout=15)
    if result.returncode in (0, 1) and not result.stdout.strip() and not result.stderr.strip():
        return None
    result.check_returncode()
    match = re.fullmatch(r"package:(/data/app/(?:[\w~+=.-]+/)+base\.apk)", result.stdout.decode().strip(), re.ASCII)
    if not match or ".." in match[1].split("/"):
        raise RuntimeError("Expected a single installed APK")
    return match[1]


def apk_identity(path):
    size = shell("stat", "-c", "%s", path)
    digest = shell("sha256sum", path).split()
    if (not re.fullmatch(r"[1-9][0-9]*", size) or len(digest) != 2 or digest[1] != path or
            not re.fullmatch(r"[0-9a-f]{64}", digest[0])):
        raise RuntimeError("Invalid installed APK size or SHA-256 response")
    return int(size), digest[0]


def install_verified_apk(package, apk):
    expected = apk.read_bytes()
    identity = len(expected), hashlib.sha256(expected).hexdigest()
    path = installed_path(package)
    if path is None or apk_identity(path) != identity:
        adb("install", "-r", apk.resolve(), timeout=100)
        # Retry only an absent Package Manager entry, never install a second time.
        for attempt in range(5):
            if attempt:
                time.sleep(0.25)
            path = installed_path(package)
            if path is not None:
                break
        if path is None:
            raise RuntimeError(f"{package}: installed APK path unavailable")
        size, digest = apk_identity(path)
        if size != identity[0]:
            raise RuntimeError(f"{package}: installed APK size mismatch")
        if digest != identity[1]:
            raise RuntimeError(f"{package}: installed APK SHA-256 mismatch")

    # Retain host-side verification. Only a short, exact prefix can be a truncated
    # transfer of the file already independently verified on the emulator.
    for attempt in range(3):
        if attempt:
            time.sleep(0.25)
        data = adb("exec-out", "cat", path)
        if len(data) < len(expected) and expected.startswith(data):
            continue
        if (len(data), hashlib.sha256(data).hexdigest()) != identity:
            raise RuntimeError(f"{package}: APK readback differs from the specified build")
        if installed_path(package) != path:
            raise RuntimeError(f"{package}: installed APK changed during verification")
        return identity[1]
    raise RuntimeError(f"{package}: truncated APK readback ({len(data)}/{len(expected)} bytes)")


def ensure_prior_system_consent(report_path, out):
    previous = json.loads(report_path.read_text(encoding="utf-8"))
    records = previous["observations"]
    if not (any(item.get("controller_button_action_accepted") == "동의하고 설정 열기" for item in records) and
            all(any(item.get(key) is True for item in records) for key in
                ("actual_consent_dialog_tapped", "system_service_enabled_after_confirmation"))):
        raise RuntimeError("A previous trial showing the actual in-app and system consent is required")
    permission = APP + "/" + APP + ".TouchMirrorService"
    enabled = lambda: permission in shell("settings", "get", "secure", "enabled_accessibility_services").split(":")
    if enabled():
        return
    shell("wm", "user-rotation", "lock", "0")
    shell("input", "keyevent", "KEYCODE_HOME")
    shell("am", "start", "-W", "-f", "0x14000000", "-n", APP + "/.MainActivity")
    shell("am", "start", "-W", "-f", "0x14000000", "-a", "android.settings.ACCESSIBILITY_SETTINGS")

    def settings_nodes():
        data = adb("exec-out", "uiautomator", "dump", "/dev/stdout")
        end = data.index(b"</hierarchy>") + len(b"</hierarchy>")
        root = ET.fromstring(data[:end])
        return [node for node in root.iter("node") if node.get("package") == "com.android.settings"]

    def tap_one(nodes, predicate):
        found = [node for node in nodes if predicate(node.get("text", "")) and node.get("enabled") == "true"]
        if len(found) != 1:
            raise RuntimeError("Expected one enabled native Settings control")
        l, t, r, b = map(int, re.findall(r"\d+", found[0].get("bounds", "")))
        shell("input", "tap", (l + r) // 2, (t + b) // 2)
        time.sleep(0.4)

    tap_one(settings_nodes(), lambda s: s == "DualTouch")
    tap_one(settings_nodes(), lambda s: s.startswith(("Use DualTouch", "DualTouch 사용")))
    dialog = settings_nodes()
    if not any("DualTouch" in n.get("text", "") and any(
            s in n.get("text", "").lower() for s in ("full control", "전체 제어", "완전한 제어")) for n in dialog):
        raise RuntimeError("Expected the DualTouch-specific full-control consent dialog")
    tap_one(dialog, lambda s: s in ("Allow", "허용", "확인", "OK"))
    if not enabled():
        raise RuntimeError("Android did not enable the service after native confirmation")
    put(out / "system-consent.json", {"previous_explicit_consent_report": str(report_path.resolve()),
                                      "native_system_permission_confirmed_again": True})


def touchscreen(panel):
    dump = shell("dumpsys", "input")
    match = re.search(r"Viewport INTERNAL: displayId=0,.*?orientation=(\d+), "
                      r"logicalFrame=\[0, 0, (\d+), (\d+)\], physicalFrame=\[0, 0, (\d+), (\d+)\], "
                      r"deviceSize=\[(\d+), (\d+)\]", dump)
    if not match:
        raise RuntimeError("Primary touchscreen viewport unavailable")
    rotation, w, h, physical_w, physical_h, device_w, device_h = map(int, match.groups())
    expected_size = panel[::-1] if rotation == 1 else panel
    if rotation not in (0, 1) or (device_w, device_h) != expected_size or (w, h) != (physical_w, physical_h):
        raise RuntimeError("Expected a full native portrait or landscape viewport")
    devices = shell("getevent", "-p")
    device = re.search(r'add device \d+: (/dev/input/event\d+)\s+name:\s+"virtio_input_multi_touch_1"', devices)
    if not device:
        raise RuntimeError("Primary virtual multi-touch device missing")
    return rotation, w, h, device[1]


def release_wait(start, now):
    # The adb press command may already have consumed part of the intended hold.
    return max(0.0, 0.075 - (now - start))


def guest_contact(event_lines):
    # Measure on the guest clock, without persisting the raw events or coordinates.
    events = re.findall(r"\[\s*(\d+)\.(\d{6})\]\s+EV_ABS\s+ABS_MT_TRACKING_ID\s+([0-9a-fA-F]+)", event_lines)
    stamps = [(int(s) * 1_000_000 + int(us), int(value, 16) != 0xffffffff) for s, us, value in events]
    presses = sum(pressed for _, pressed in stamps)
    single = len(stamps) == 2 and stamps[0][1] and not stamps[1][1] and "SYN_DROPPED" not in event_lines
    elapsed = stamps[1][0] - stamps[0][0] if single else None
    return {"tracking_presses": presses, "tracking_releases": len(stamps) - presses,
            "guest_press_us": elapsed, "short_contact": elapsed is not None and 0 < elapsed <= 500_000}


def send_finger(request, panel, expected_horizontal, evidence):
    rotation, width, height, device = touchscreen(panel)
    x, y = request["x"], request["y"]
    if type(x) is not int or type(y) is not int or not (0 < x < width and 0 < y < height):
        raise RuntimeError("Requested button outside the primary viewport")
    if bool(rotation) != expected_horizontal:
        raise RuntimeError("Display rotation does not match the requested split")
    physical_x, physical_y = (panel[0] - 1 - y, x) if rotation == 1 else (x, y)
    event_command = ("emu", "event", "mouse", str(physical_x), str(physical_y), "0")
    events = subprocess.Popen([*ADB, "shell", "getevent", "-lt", device], stdout=subprocess.PIPE)
    try:
        time.sleep(0.25)
        try:
            start = time.monotonic()
            evidence["press_ok"] = adb(*event_command, "1", timeout=3).strip() == b"OK"
            time.sleep(release_wait(start, time.monotonic()))
        finally:
            evidence["release_ok"] = adb(*event_command, "0", timeout=3).strip() == b"OK"
        time.sleep(0.20)
    finally:
        events.terminate()
        event_lines = events.communicate(timeout=4)[0].decode("ascii", errors="replace")
    evidence.update(guest_contact(event_lines))
    evidence["rotation"] = rotation
    if not (evidence["press_ok"] and evidence["release_ok"] and
            evidence["tracking_presses"] == evidence["tracking_releases"] == 1):
        raise RuntimeError("Guest did not observe one virtual finger press and release")
    if not evidence["short_contact"]:
        raise RuntimeError("Guest did not observe a short tap; check guest_press_us")


def run(args):
    if adb("emu", "avd", "name").decode().split()[0] != "DualTouchReview36" or shell(
            "getprop", "ro.build.version.sdk") != "36" or shell("getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("This local trial requires the dedicated API 36 DualTouchReview36 emulator")
    panel = re.fullmatch(r"Physical size: (\d+)x(\d+)", shell("wm", "size"))
    if not panel:
        raise RuntimeError("Expected a native panel without a guest size override")
    size = tuple(map(int, panel.groups()))
    horizontal = args.direction in DIRECTIONS[2:]
    trial = datetime.now().strftime("%Y%m%d-%H%M%S-%f") + "-" + args.direction
    out = args.out / trial
    out.mkdir(parents=True)
    print(out, flush=True)
    base = subprocess.check_output(["git", "-C", REPO, "rev-parse", "HEAD"], text=True).strip()
    packages = [(APP, args.app), (LEFT, args.left), ("com.hebi.dualtouch.proberight", args.right),
                (LEFT + ".test", args.instrumentation)]
    hashes = {package: install_verified_apk(package, apk) for package, apk in packages}
    put(out / "build.json", {"base_commit": base, "direction": args.direction, "installed_apk_sha256": hashes})
    previous_density = shell("wm", "density")
    previous_rotation = shell("wm", "user-rotation").split()
    density = re.search(r"Override density: (\d+)", previous_density)
    remote = f"files/local-touch/{trial}/"
    read_fixture = lambda name: adb("exec-out", "run-as", LEFT, "cat", remote + name)
    marker = f"INSTRUMENTATION_STATUS: dualtouch_touch_ready={base}:{args.direction}".encode()
    transport = {"method": "emulator console event mouse, device 0 (touchscreen)", "press_ok": False,
                 "release_ok": False, "marker_count": 0}
    try:
        shell("am", "force-stop", "com.hebi.dualtouch.proberight")
        shell("am", "force-stop", LEFT)
        if args.prior_consent_report:
            ensure_prior_system_consent(args.prior_consent_report, out)
            shell("input", "keyevent", "KEYCODE_HOME")
            shell("am", "start", "-W", "-f", "0x14000000", "-n", APP + "/.MainActivity")
        shell("wm", "density", "320" if horizontal else "420")
        shell("wm", "user-rotation", "lock", "1" if horizontal else "0")
        shell("wm", "dismiss-keyguard")
        command = [*ADB, "shell", "am", "instrument", "-w", "-r", "-e", "source_sha", base,
                   "-e", "scenario", args.direction, "-e", "trial", trial, RUNNER]
        stream = out / "instrumentation.txt"
        with stream.open("wb") as log:
            p = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 360
                while p.poll() is None:
                    if not transport["marker_count"] and marker in stream.read_bytes().splitlines():
                        transport["marker_count"] = 1
                        try:
                            request = json.loads(read_fixture("touch-request.json"))
                            if request["source_commit"] != base or request["scenario"] != args.direction:
                                raise RuntimeError("Touch request identity mismatch")
                            send_finger(request, size, horizontal, transport)
                        except Exception as error:
                            transport["error"] = str(error)
                    if time.monotonic() >= deadline:
                        raise TimeoutError("Local instrumentation did not finish within six minutes")
                    time.sleep(0.15)
            finally:
                if p.poll() is None:
                    p.terminate()
                    p.wait(timeout=5)
        report = json.loads(read_fixture("report.json"))
        put(out / "report.json", report)
        for capture in report["captures"]:
            name = capture["file"]
            if Path(name).name != name or not name.endswith(".png"):
                raise ValueError("Unexpected capture name")
            data = read_fixture(name)
            if hashlib.sha256(data).hexdigest() != capture["sha256"]:
                raise ValueError("Screenshot digest mismatch")
            (out / name).write_bytes(data)
        proof = next((item for item in report["observations"] if "direct_center_before" in item), {})
        if not (p.returncode == 0 and stream.read_bytes().splitlines().count(marker) == 1 and
                report["completed"] and report["scenario"] == args.direction and report["base_commit"] == base and
                proof.get("selected_run_duration_seconds") == 20 and
                proof.get("synchronized_touch") is True and proof.get("session_expired") and proof["approved_window_identity_preserved"] and
                [proof[key] for key in ("direct_center_before", "replica_center_before",
                                         "direct_center_after", "replica_center_after")] == [0, 0, 1, 1] and
                proof["duplicate_observation_ms"] >= 1500 and transport.get("tracking_presses") == 1 and
                transport.get("tracking_releases") == 1 and not transport.get("error")):
            raise RuntimeError(transport.get("error") or report["error"] or "Missing trial evidence")
        if not proof.get("session_expiry_frame_captured") or not (out / "session-ended.png").is_file():
            raise RuntimeError("Missing frame captured after session expiry")
        if args.check_notice_ocr:
            verify_expiry_pixels(out / "session-ended.png")
        put(out / "result.json", {
            "emulator_center_touch_verified": True, "physical_device_verified": False,
            "direction": args.direction, "installed_app_sha256": hashes[APP],
            "installed_instrumentation_sha256": hashes[LEFT + ".test"], **proof,
            "guest_finger_presses": transport["tracking_presses"],
            "guest_finger_releases": transport["tracking_releases"],
        })
        print("PASS", args.direction)
    finally:
        put(out / "transport.json", transport)
        shell("wm", "density", density[1] if density else "reset")
        shell("wm", "user-rotation", *previous_rotation)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("direction", choices=DIRECTIONS)
    for name, module, suffix in [("app", "app", "debug/app-debug.apk"),
                                 ("left", "probe-left", "debug/probe-left-debug.apk"),
                                 ("right", "probe-right", "debug/probe-right-debug.apk"),
                                 ("instrumentation", "probe-left", "androidTest/debug/probe-left-debug-androidTest.apk")]:
        parser.add_argument("--" + name, type=Path,
                            default=REPO / module / "build/outputs/apk" / suffix)
    parser.add_argument("--out", type=Path, default=REPO / "qa/local-split-touch")
    parser.add_argument("--prior-consent-report", type=Path,
                        help="On a reused AVD, a prior report proving explicit disclosure and system confirmation")
    parser.add_argument("--check-notice-ocr", action="store_true",
                        help="Match the full expiry text in the screenshot using installed Windows Korean OCR")
    run(parser.parse_args())
