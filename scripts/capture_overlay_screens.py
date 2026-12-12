"""Drive the optional probe instrumentation on a disposable CI emulator only."""
import hashlib
import json
import os
import re
import subprocess
import time
from pathlib import Path

from overlay_hardware_stop import press_and_release, observe_guest_volume_events
from capture_evidence import read_verified_png

ROOT = Path("qa/overlay-apk")
OUT = Path("qa/overlay-screenshots")
OUT.mkdir(parents=True, exist_ok=True)
PKG = "com.hebi.dualtouch.probeleft"
RUNNER = PKG + ".test/" + PKG + ".OverlayCaptureRunner"
SOURCE = os.environ["SOURCE_SHA"]
SCENARIO = os.environ["OVERLAY_SCENARIO"]
SDK_SETUP = "com.google.android.googlesdksetup"
COMMON = {"DES-06-thumb-ready.png", "DES-07-thumb-menu.png", "DES-08-pair-selection.png"}
SCENARIO_CAPTURE = {"countdown": "DES-09-thumb-running.png", "calibration": "DES-10-calibration.png"}
IDLE_SCENARIOS = {"home-return", "vertical-idle"}
VERTICAL_TOUCH = "vertical-touch"
INSPECTION_TIMING = re.compile(
    r"inspection total_ms=(?P<total_ms>\d+) windows_ms=\d+ app_root_ms=\d+ overlay_root_ms=\d+ "
    r"tree_ms=\d+ work_area_ms=\d+ other_ms=\d+ outcome=(?P<outcome>complete|timeout|exception)"
    r"(?: stage=(?P<stage>direct(?:_recheck)?|replica(?:_recheck)?|event_layout|other|search|refresh|approval|start|idle))?"
)
DISPATCH_BLOCK = re.compile(r"dispatch_block stage=(?:direct|replica|replica_recheck|event) reason=[A-Z_]+")
assert SCENARIO in set(SCENARIO_CAPTURE) | IDLE_SCENARIOS | {VERTICAL_TOUCH}
EXPECTED = COMMON | ({SCENARIO_CAPTURE[SCENARIO]} if SCENARIO in SCENARIO_CAPTURE else set())
if SCENARIO == "vertical-idle":
    EXPECTED |= {"DES-10-calibration.png"}
if SCENARIO == VERTICAL_TOUCH:
    EXPECTED = set()
HOME_EVIDENCE = {"QA-home-after-window-change.png", "QA-home-after-hide.png"}
ALLOWED = EXPECTED | {"QA-stopped.png", "diagnostic-failure.png",
                      "diagnostic-countdown.png", "diagnostic-calibration.png",
                      "diagnostic-stop-failure.png", "diagnostic-launcher-anr.png"}
if SCENARIO in IDLE_SCENARIOS:
    ALLOWED |= HOME_EVIDENCE
if SCENARIO == "vertical-idle":
    ALLOWED |= {"QA-vertical-markers-uncovered.png"}


def adb(*args, timeout=45):
    return subprocess.check_output(["adb", *args], timeout=timeout)


def shell_text(*args):
    return adb("shell", *args).decode("utf-8", errors="replace").strip()


def prepare_fixture():
    """Keep the known Google SDK setup ANR out of a fully provisioned CI fixture.

    This never disables a package, writes a setting, or changes accessibility
    permissions. Never run the preparation on a physical or unprovisioned device.
    """
    observations = {"source_commit": SOURCE, "setup_package": SDK_SETUP}
    report_path = OUT / "fixture-readiness.json"
    try:
        assert os.environ.get("GITHUB_ACTIONS") == "true", "CI fixture only"
        assert shell_text("getprop", "ro.kernel.qemu") == "1", "Emulator required"
        deadline = time.monotonic() + 60
        while True:
            booted = shell_text("getprop", "sys.boot_completed") == "1"
            provisioned = shell_text("settings", "get", "global", "device_provisioned") == "1"
            setup_complete = shell_text("settings", "get", "secure", "user_setup_complete") == "1"
            observations.update(boot_completed=booted, device_provisioned=provisioned,
                                user_setup_complete=setup_complete)
            if booted and provisioned and setup_complete:
                break
            if time.monotonic() >= deadline:
                raise AssertionError("CI emulator setup did not finish; no setup process was stopped")
            time.sleep(3)
        present = shell_text("pm", "path", SDK_SETUP).startswith("package:")
        observations["sdk_setup_present"] = present
        if present:
            # The exact process shown in R3's ANR. It is not DualTouch, Settings,
            # SystemUI, or a permission controller. Only after completed setup.
            adb("shell", "am", "force-stop", SDK_SETUP)
            observations["sdk_setup_force_stopped"] = True
        time.sleep(5)
        assert shell_text("getprop", "sys.boot_completed") == "1"
        assert shell_text("settings", "get", "global", "device_provisioned") == "1"
        assert shell_text("settings", "get", "secure", "user_setup_complete") == "1"
        observations["ready"] = True
    except Exception as error:
        observations.update(ready=False, error=str(error))
        raise
    finally:
        report_path.write_text(json.dumps(observations, ensure_ascii=False, indent=2),
                               encoding="utf-8")


def one(directory, pattern):
    files = list(directory.rglob(pattern))
    if len(files) != 1:
        raise AssertionError(f"Expected exactly one {pattern} in {directory}; got {len(files)}")
    return files[0]


def read_private(name):
    return adb("exec-out", "run-as", PKG, "cat", "files/overlay-capture/" + name)


def stop_evidence():
    # Only constant diagnostic markers emitted by the real service callback.
    raw = adb("logcat", "-d", "-v", "raw", "-s", "DualTouchStopQA:I").decode("utf-8", errors="replace")
    return [line.strip() for line in raw.splitlines() if re.fullmatch(
        r"volume_down_received|volume_down_completed input_off=(?:true|false)", line.strip())]


def inspection_timing_lines(include_blocks=False):
    raw = adb("logcat", "-d", "-v", "raw", "-s", "DualTouchInspection:I")
    return [line for line in raw.decode("utf-8", errors="replace").splitlines()
            if INSPECTION_TIMING.fullmatch(line) or (include_blocks and DISPATCH_BLOCK.fullmatch(line))]


def send_hardware_volume_down():
    evidence = {"scenario": SCENARIO, "source_commit": SOURCE,
                "method": "emulator_grpc_send_key_evdev",
                "press_ok": False, "release_ok": False}
    try:
        serial = adb("get-serialno", timeout=3).decode().strip()
        proto_dir = Path(os.environ["ANDROID_SDK_ROOT"]) / "emulator" / "lib"
        command, guest = observe_guest_volume_events(
            serial, lambda: press_and_release(serial, proto_dir))
        evidence.update(command)
        evidence["guest_volume_observation"] = guest
    except Exception as error:
        evidence["transport_error"] = type(error).__name__
    finally:
        (OUT / "hardware-stop-command.json").write_text(
            json.dumps(evidence, indent=2), encoding="utf-8")
    return evidence


def send_guest_touch():
    evidence = {"scenario": SCENARIO, "source_commit": SOURCE,
                "method": "emulator_grpc_send_touch", "press_ok": False, "release_ok": False}
    try:
        serial = adb("get-serialno", timeout=3).decode().strip()
        assert re.fullmatch(r"emulator-\d+", serial), "Disposable emulator required"
        physical = re.fullmatch(r"Physical size: (\d+)x(\d+)", shell_text("wm", "size"))
        assert physical, "Native panel size required without a guest size override"
        width, height = map(int, physical.groups())
        assert height > width, "Natural portrait emulator panel required"
        request = json.loads(read_private("touch-request.json").decode("utf-8"))
        assert request["source_commit"] == SOURCE and request["scenario"] == SCENARIO
        x, y = request["x"], request["y"]
        assert type(x) is int and type(y) is int and 0 < x < width and 0 < y < height
        proto_dir = Path(os.environ["ANDROID_SDK_ROOT"]) / "emulator" / "lib"

        def event(pressure):
            payload = json.dumps({"display": 0, "touches": [
                {"x": x, "y": y, "identifier": 0, "pressure": pressure}
            ]})
            command = ["grpcurl", "-plaintext", "-max-time", "2", "-import-path", str(proto_dir),
                       "-proto", "emulator_controller.proto", "-d", payload, "127.0.0.1:8556",
                       "android.emulation.control.EmulatorController/sendTouch"]
            return subprocess.run(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                  timeout=3, check=False).returncode == 0

        try:
            evidence["press_ok"] = event(512)
            time.sleep(0.075)
        finally:
            # A lost reply may still leave the virtual finger pressed.
            evidence["release_ok"] = event(0)
    except Exception as error:
        evidence["transport_error"] = type(error).__name__
    finally:
        (OUT / "guest-touch-command.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")
    return evidence


def execute_scenario():
    stream = OUT / "instrumentation.txt"
    marker_name = "dualtouch_touch_ready" if SCENARIO == VERTICAL_TOUCH else "dualtouch_stop_ready"
    marker = f"INSTRUMENTATION_STATUS: {marker_name}={SOURCE}:{SCENARIO}".encode()
    baseline = stop_evidence()
    requested = False
    command = None
    deadline = time.monotonic() + 480
    with stream.open("wb") as stdout:
        process = subprocess.Popen(
            ["adb", "shell", "am", "instrument", "-w", "-r",
             "-e", "source_sha", SOURCE, "-e", "scenario", SCENARIO, RUNNER],
            stdout=stdout, stderr=subprocess.STDOUT,
        )
        try:
            while process.poll() is None:
                if not requested and marker in stream.read_bytes().splitlines():
                    requested = True
                    if SCENARIO == VERTICAL_TOUCH:
                        command = send_guest_touch()
                    else:
                        assert SCENARIO in SCENARIO_CAPTURE, "Unexpected hardware stop in idle home scenario"
                        # Let instrumentation save its evidence after transport failure.
                        command = send_hardware_volume_down()
                if time.monotonic() >= deadline:
                    raise TimeoutError("Instrumentation scenario exceeded host deadline")
                time.sleep(0.2)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)
    return process.returncode, stream.read_bytes(), requested, baseline, command


def collect():
    final_report = True
    try:
        report = json.loads(read_private("report.json").decode("utf-8"))
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ValueError):
        # Only already verified screenshots from an atomic checkpoint may be
        # recovered. A missing final report can never pass a scenario.
        final_report = False
        report = json.loads(read_private("checkpoint.json").decode("utf-8"))
    assert report["source_commit"] == SOURCE, "Capture source SHA differs"
    assert report["scenario"] == SCENARIO, "Capture scenario differs"
    assert report["physical_foldable_verified"] is False
    assert report["touch_mirroring_verified"] is False
    report["workflow_commit"] = os.environ.get("GITHUB_SHA", "unknown")
    report["checkout_commit"] = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    assert report["checkout_commit"] == SOURCE, "Actual checkout differs from requested source"
    report["run_attempt"] = os.environ.get("GITHUB_RUN_ATTEMPT", "unknown")
    report["final_report_available"] = final_report
    report["host_capture_verified"] = False
    report["host_scenario_verified"] = False
    if SCENARIO == VERTICAL_TOUCH:
        report["emulator_touch_mirroring_verified"] = False
    (OUT / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    verified = set()
    for capture in report["captures"]:
        name = capture["file"]
        assert name in ALLOWED, "Unexpected screenshot filename"
        data = read_verified_png(read_private, name, capture["sha256"],
                                 capture["width"], capture["height"])
        (OUT / name).write_bytes(data)
        if capture["design_state_verified"]:
            verified.add(name)
    assert final_report, "Only partial capture checkpoint recovered"
    assert report["completed"], report.get("error")
    assert verified == EXPECTED, f"Missing actual design states: {EXPECTED - verified}"
    observations = report["observations"]
    if SCENARIO in IDLE_SCENARIOS:
        captured = {item["file"] for item in report["captures"]}
        assert HOME_EVIDENCE <= captured, "Missing actual home transition evidence"
        assert any(item.get("home_return_safe_state_verified") is True and
                   item.get("original_connected_home_design_verified") is False
                   for item in report["observations"]), "Safe home transition not verified"
        assert any(item.get("home_hide_verified") is True for item in report["observations"]), "Floating hide not verified"
        assert any(item.get("home_reconnection_guide_verified") is True
                   for item in observations), "Home reconnection guidance not verified"
        assert not (verified & HOME_EVIDENCE), "Alternate home state must not count as a connected-design match"
    if SCENARIO == "home-return":
        denied = [i for i, item in enumerate(observations)
                  if item.get("complex_sensitive_approval_blocked") is True and item.get("nested_probe_labels") == 48]
        approved = [i for i, item in enumerate(observations)
                    if item.get("complex_reapproval_verified") is True and item.get("nested_probe_labels") == 48
                    and item.get("same_split_windows") is True]
        assert len(denied) == len(approved) == 1 and denied[0] < approved[0], (
            "Expected a sensitive descendant to block approval before manual reapproval of the same panes")
    if SCENARIO == "vertical-idle":
        assert any(item.get("actual_vertical_bounds_verified") is True and
                   item.get("split_orientation") == "vertical" for item in observations), "No actual upper/lower split evidence"
        assert any(item.get("vertical_directions_verified") is True for item in observations), "Upper/lower approval choices unverified"
        assert any(item.get("calibration_cancel_action_accepted") is True for item in observations), "Calibration Cancel action unverified"
        assert any(item.get("vertical_calibration_verified") is True and
                   item.get("calibration_pair_unchanged") is True for item in observations), "Vertical calibration and unchanged split unverified"
        assert "QA-vertical-markers-uncovered.png" in captured, "Folded panel evidence missing"
        assert any(item.get("vertical_marker_panel_uncovered") is True for item in observations), "Actual reference markers remain covered"
        assert any(item.get("vertical_calibration_panel_reexpanded") is True for item in observations), "Calibration controls not restored"
        assert any(item.get("horizontal_calibration_nudge_verified") is True
                   for item in observations), "Accessible horizontal calibration nudge not verified"
    if SCENARIO == "calibration":
        assert any(all(item.get(key) is True for key in (
            "short_landscape_calibration_verified", "calibration_native_footer_targets_48dp",
            "calibration_saved_value_restored", "calibration_cancel_kept_saved_value",
            "calibration_pair_unchanged",
        )) for item in observations), "Short landscape calibration actions or saved-value behavior not verified"
    report["host_capture_verified"] = SCENARIO != VERTICAL_TOUCH
    (OUT / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    return report


def verify_vertical_touch(report, command, requested, callbacks):
    assert requested and command and command["press_ok"] and command["release_ok"], "Guest touchscreen tap failed"
    assert not callbacks, "Unexpected emergency-stop callback during focused touch trial"
    assert report["android_api"] == 36, "Focused touch trial requires API 36"
    observations = report["observations"]
    assert any(item.get("actual_vertical_bounds_verified") is True and
               item.get("split_orientation") == "vertical" for item in observations), "Actual upper/lower split missing"
    assert any(item.get("approval_outcome") == "ready" for item in observations), "Successful probe pair approval missing"
    assert any(item.get("approved_direction") == "upper_to_lower" for item in observations), "Upper-to-lower approval missing"
    proofs = [item for item in observations if item.get("vertical_touch_verified") is True]
    assert len(proofs) == 1, "Expected one completed probe counter trial"
    proof = proofs[0]
    assert {proof["upper_package"], proof["lower_package"]} == {
        "com.hebi.dualtouch.probeleft", "com.hebi.dualtouch.proberight"
    }, "Unexpected probe counter packages"
    for side in ("upper", "lower"):
        assert proof[f"{side}_center_before"] == 0 and proof[f"{side}_center_after"] == 1, "Expected exactly one click per probe"
    assert proof["approved_window_identity_preserved"] is True, "Approved windows changed during the touchscreen trial"
    assert proof["duplicate_observation_ms"] >= 1500 and proof["session_expired"] is True, "Duplicate observation or expiry missing"

    timings = [INSPECTION_TIMING.fullmatch(line).groupdict() for line in inspection_timing_lines()]
    touch_timings = [{"stage": item["stage"], "outcome": item["outcome"], "total_ms": int(item["total_ms"])}
                     for item in timings if item["stage"] in ("direct", "direct_recheck", "replica", "replica_recheck")]
    stages = tuple(item["stage"] for item in touch_timings)
    assert stages in {
        ("direct", "replica"),
        ("direct", "direct_recheck", "replica"),
        ("direct", "replica", "replica_recheck"),
        ("direct", "direct_recheck", "replica", "replica_recheck"),
    }, "Expected one direct and one replica inspection with at most one recheck each"
    assert all(item["outcome"] == "complete" and item["total_ms"] <= 500
               for item in touch_timings), "Touch inspection did not complete within 500ms"
    report["touch_inspection_timings"] = touch_timings


failure = None
is_emulator = False
try:
    assert re.fullmatch(r"[a-f0-9]{40}", SOURCE)
    assert os.environ.get("GITHUB_ACTIONS") == "true", "Disposable CI only"
    is_emulator = adb("shell", "getprop", "ro.kernel.qemu").strip() == b"1"
    assert is_emulator, "Disposable emulator required"
    # Existing APKs from the same CI build; never use a personal device.
    for path in [
        one(ROOT / "main", "app-debug.apk"),
        one(ROOT / "probes", "probe-left-debug.apk"),
        one(ROOT / "probes", "probe-right-debug.apk"),
        one(ROOT / "test", "*.apk"),
    ]:
        adb("install", "-r", str(path), timeout=90)
    if SCENARIO == "vertical-idle":
        adb("shell", "wm", "size", "1080x2160")
        adb("shell", "wm", "density", "420")
    elif SCENARIO == "calibration":
        adb("shell", "wm", "size", "1680x960")
        adb("shell", "wm", "density", "320")
    elif SCENARIO != VERTICAL_TOUCH:
        adb("shell", "wm", "size", "1680x1440")
        adb("shell", "wm", "density", "320")
    adb("shell", "cmd", "uimode", "night", "no")
    adb("shell", "wm", "dismiss-keyguard")
    prepare_fixture()
    code, stdout, requested, baseline, command = execute_scenario()
    current = stop_evidence()
    # A fresh disposable emulator provides a unique trial. Reject stale,
    # missing or duplicate evidence; no successful inference from screenshots.
    assert current[:len(baseline)] == baseline, "Stop diagnostic sequence changed"
    callbacks = current[len(baseline):]
    (OUT / "hardware-stop-callbacks.json").write_text(json.dumps({
        "scenario": SCENARIO, "source_commit": SOURCE, "requested": requested and SCENARIO != VERTICAL_TOUCH,
        "callbacks": callbacks
    }, indent=2), encoding="utf-8")
    # Copy all verified screenshots before evaluating the stop result.
    report = collect()
    assert code == 0 and b"INSTRUMENTATION_CODE: -1" in stdout, "Instrumentation did not finish successfully"
    if SCENARIO in IDLE_SCENARIOS:
        assert not requested and not callbacks, "Idle scenario must not request or simulate a hardware stop"
    elif SCENARIO == VERTICAL_TOUCH:
        verify_vertical_touch(report, command, requested, callbacks)
        report["emulator_touch_mirroring_verified"] = True
    else:
        assert requested, "No hardware stop request was observed"
        assert command and command["press_ok"] and command["release_ok"], "Emulator hardware-button command failed"
        assert callbacks == ["volume_down_received", "volume_down_completed input_off=true"], "Real key callback and input release not verified"
        assert any(item.get("emergency_stop_probe_safety_verified") is True
                   for item in report["observations"]), "Emergency stop changed a probe counter or window"
    report["host_scenario_verified"] = True
    (OUT / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
except Exception as error:
    failure = str(error)
    failure_report = {
        "source_commit": SOURCE, "scenario": SCENARIO, "error": failure, "physical_foldable_verified": False,
        "touch_mirroring_verified": False,
    }
    if SCENARIO == VERTICAL_TOUCH:
        failure_report["emulator_touch_mirroring_verified"] = False
    (OUT / "host-failure.json").write_text(json.dumps(
        failure_report, ensure_ascii=False, indent=2), encoding="utf-8")
    # Keep a failure report without reclassifying a blocked state as a design capture.
    if is_emulator and not (OUT / "report.json").exists():
        try:
            collect()
        except Exception:
            pass
finally:
    if is_emulator:
        # Retain only the controller's exact numeric diagnostic format; never
        # export general logcat or screen/input data.
        try:
            matches = inspection_timing_lines(include_blocks=True)
            (OUT / "inspection-timing.txt").write_text("\n".join(matches[-200:]) + "\n", encoding="utf-8")
        except Exception:
            (OUT / "inspection-timing.txt").write_text("Numeric timing collection unavailable\n", encoding="utf-8")
    for command in [
        ("am", "force-stop", "com.hebi.dualtouch"),
        ("wm", "size", "reset"),
        ("wm", "density", "reset"),
    ]:
        if is_emulator:
            try:
                adb("shell", *command)
            except Exception:
                pass
if failure:
    raise SystemExit(f"Overlay screenshot capture incomplete: {failure}")
