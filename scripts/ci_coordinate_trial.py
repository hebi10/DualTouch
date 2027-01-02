"""One fresh API 36 emulator. Never use an installed phone, save raw input, or enable a service by shell."""
import hashlib
import json
import os
import re
import subprocess
import time
from pathlib import Path
from types import SimpleNamespace

import local_drag_trial as drag
import local_split_touch as split

ROOT = Path("qa/overlay-apk")
OUT = Path("qa/overlay-screenshots")
MOVIE = "/sdcard/dualtouch-test.mp4"


def verify_controls(report):
    events = report["observations"]
    order = ("declined_without_permission", "disclosure_reopened_and_end_visible",
             "actual_consent_dialog_tapped", "system_service_enabled_after_confirmation",
             "automatic_menu_return_verified", "unlimited_verified",
             "manual_stop_verified", "single_after_stop_verified")
    actual = [key for event in events for key in order if event.get(key) is True]
    if actual != list(order):
        raise RuntimeError("Missing or reordered consent, approval or stop evidence")
    changes = [event for event in events if "drag_id" in event]
    if tuple(event["mode"] for event in changes) != drag.expected_modes(False, coordinates=True):
        raise RuntimeError("Expected four coordinate paths and one tap")
    before = [event["before_release"] for event in changes[:-1]]
    if any(value is not False for value in before):
        raise RuntimeError("Coordinate replay and observed timings disagree")
    return {"both_before_release": before,
            "emulator_pair_verified": True, "physical_device_verified": False,
            "live_drag_supported": all(before), "manual_stop_verified": True}


def capture_transitions(lines):
    events = []
    for line in lines.splitlines():
        match = re.fullmatch(r"capture=(true|false) uptime_ms=(\d+)", line)
        if match:
            events.append({"enabled": match[1] == "true", "at_ms": int(match[2])})
    return events


def probe_events(lines):
    kinds = r"pane_focus_layer|view_focus|content|other_window|follow_read|follow_recheck|handoff_expired|handoff_changed|idle_pair_refresh|missing_(?:expired|empty|partial|ambiguous|recheck)|drag_inspect|drag_source|drag_target|drag_queue|drag_prepare|drag_built|(?:stop|hold)_[A-Z_]+"
    kinds += r"|thumb_(?:paused|processing|error|waiting|hint|state|button|description|other)"
    kinds += (r"|focus_gap_wait|hold_(?:idle|contact|pending|in_flight)|pair_(?:retained|revoked)"
              r"|contact_down|(?:both|direct)_clear|blocked_(?:DIRECT|REPLICA)|tap_submitted|delivery_(?:complete|failed)")
    kinds += (r"|extra_(?:cache_refresh_requested|cached_read|WINDOW_IDENTITY_UNVERIFIED|FOCUS_UNVERIFIED|"
              r"NO_SPLIT_CANDIDATE|MULTIPLE_SPLIT_CANDIDATES|FOCUSED_WINDOW_OUTSIDE_PAIR|UNRELATED_APP_WINDOW|"
              r"AUXILIARY_TOUCH_REGION_UNVERIFIED|AUXILIARY_NOT_BEHIND_PANES|AUXILIARY_TOUCH_AREA_EXPOSED)")
    kinds += (r"|idle_read_(?:unavailable|rechecking|denied|ineligible)|idle_window_(?:app_other|app_bounds_changed|"
              r"app_owner_unavailable|app_owner_changed|app_approved|local_overlay|other_overlay|system|ime|"
              r"control|divider|unknown)_(?:focused|overlap|outside)")
    events = []
    for line in lines.splitlines():
        match = re.fullmatch(rf"event=({kinds}) uptime_ms=([0-9]+)", line)
        if match:
            events.append({"event": match[1], "at_ms": int(match[2])})
    return events[-200:]


def failure_windows(raw, source):
    owners = {"left_probe", "right_probe", "controller", "settings", "system_ui", "pixel_launcher",
              "play_services", "sdk_setup", "unavailable", "other"}
    if not isinstance(raw, dict) or raw.get("source_commit") != source:
        raise ValueError("Unexpected coordinate failure source")
    at, count = raw.get("at_ms"), raw.get("application_count")
    rows, focus = raw.get("applications"), raw.get("foreground")
    anr = raw.get("focused_launcher_anr")
    if (type(at) is not int or at < 0 or type(count) is not int or count < 0
            or not isinstance(rows, list) or len(rows) != min(count, 12)
            or not isinstance(focus, str) or focus not in owners or type(anr) is not bool):
        raise ValueError("Unexpected coordinate failure metadata")
    apps = []
    for row in rows:
        if (not isinstance(row, dict) or not isinstance(row.get("owner"), str)
                or row["owner"] not in owners or type(row.get("focused")) is not bool):
            raise ValueError("Unexpected coordinate failure window")
        apps.append({"owner": row["owner"], "focused": row["focused"]})
    return dict(source_commit=source, at_ms=at, application_count=count, applications=apps,
                foreground=focus, focused_launcher_anr=anr)


def keep_coordinate_failure(source, trial):
    folder = f"files/local-touch/{trial}"
    # Collect the in-fixture frame from before cleanup, even if the observer could not
    # read windows. The frame and metadata do not satisfy any passing assertion.
    try:
        raw = split.adb("exec-out", "run-as", split.LEFT, "cat", f"{folder}/coordinate-failure.json")
        if len(raw) <= 4096:
            split.put(OUT / "coordinate-failure.json", failure_windows(json.loads(raw), source))
    except (OSError, ValueError, subprocess.SubprocessError):
        print("Coordinate fixture window snapshot unavailable.")
    try:
        frame = split.adb("exec-out", "run-as", split.LEFT, "cat", f"{folder}/diagnostic-coordinate.png")
        if frame.startswith(b"\x89PNG\r\n\x1a\n") and len(frame) <= 16_000_000:
            (OUT / "diagnostic-coordinate.png").write_bytes(frame)
            split.put(OUT / "diagnostic-coordinate.json",
                      {"source_commit": source, "sha256": hashlib.sha256(frame).hexdigest()})
    except (OSError, subprocess.SubprocessError):
        print("Coordinate fixture failure frame unavailable.")


def one(directory, pattern):
    path, = (ROOT / directory).rglob(pattern)
    return path


def run():
    source = os.environ["SOURCE_SHA"]
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("OVERLAY_SCENARIO") != "coordinate-drag"
            or not re.fullmatch("[a-f0-9]{40}", source) or head != source):
        raise RuntimeError("Only the checked-out commit in the CI fixture is permitted")
    serial = subprocess.check_output(["adb", "get-serialno"], text=True).strip()
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise RuntimeError("Disposable emulator required")
    split.ADB = ["adb", "-s", serial]
    if (split.shell("getprop", "ro.kernel.qemu") != "1" or split.shell("getprop", "ro.build.version.sdk") != "36"
            or split.shell("settings", "get", "global", "device_provisioned") != "1"
            or split.shell("settings", "get", "secure", "user_setup_complete") != "1"):
        raise RuntimeError("Requires a provisioned API 36 emulator")
    native = re.fullmatch(r"Physical size: ([0-9]+)x([0-9]+)", split.shell("wm", "size"))
    if not native:
        raise RuntimeError("Native panel required")
    panel = tuple(map(int, native.groups()))
    OUT.mkdir(parents=True, exist_ok=True)
    if split.shell("pm", "list", "packages", "com.google.android.googlesdksetup") == "package:com.google.android.googlesdksetup":
        split.shell("am", "force-stop", "com.google.android.googlesdksetup")
    files = SimpleNamespace(app=one("main", "app-debug.apk"), left=one("probes", "probe-left-debug.apk"),
                            right=one("probes", "probe-right-debug.apk"), instrumentation=one("test", "*.apk"))
    hashes = drag.install_build(files)
    split.put(OUT / "build.json", {"source_commit": source, "installed_apk_sha256": hashes})
    try:
        split.shell("wm", "density", "320")
        split.shell("wm", "user-rotation", "lock", "1")
        split.shell("wm", "dismiss-keyguard")
        time.sleep(4)
        # Only the pristine CI guest and synthetic probes. A video never counts as a passing test.
        video = subprocess.Popen([*split.ADB, "shell", "screenrecord", "--size", "1280x576",
                                  "--bit-rate", "2500000", "--time-limit", "175", MOVIE],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            time.sleep(1)
            trial = "ci-" + source
            try:
                report = drag.instrument(trial, source, panel, OUT)
            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError):
                keep_coordinate_failure(source, trial)
                raise
            result = verify_controls(report)
            split.put(OUT / "coordinate-result.json", dict(result, source_commit=source))
            print(json.dumps(result))
        finally:
            if video.poll() is None:
                split.shell("pkill", "-INT", "screenrecord")
                video.wait(timeout=12)
            if video.returncode == 0:
                with (OUT / "emulator-review.mp4").open("wb") as target:
                    subprocess.run([*split.ADB, "exec-out", "cat", MOVIE], stdout=target, check=True, timeout=60)
    finally:
        counts = split.adb("logcat", "-d", "-v", "raw", "-s", "DualTouchDragCounts:I").decode(errors="replace")
        split.put(OUT / "pane-counts.json", [
            list(map(int, row.split())) for row in counts.splitlines()
            if re.fullmatch(r"[0-9]{1,16}(?: [0-9]{1,9}){4}", row)
        ][-500:])
        transitions = split.adb("logcat", "-d", "-v", "raw", "-s", "DualTouchProbeQA:I").decode(errors="replace")
        split.put(OUT / "capture-transitions.json", capture_transitions(transitions))
        split.put(OUT / "probe-events.json", probe_events(transitions))
        timing = split.adb("logcat", "-d", "-v", "raw", "-s", "DualTouchInspection:I").decode(errors="replace")
        pattern = re.compile(r"inspection (?:[a-z_]+_ms=\d+ ){7}outcome=(?:complete|timeout|exception) stage=[a-z_]+"
                             r"|dispatch_block stage=[a-z_]+ reason=[A-Z_]+")
        records = [line for line in timing.splitlines() if pattern.fullmatch(line)]
        (OUT / "inspection-timing.txt").write_text("\n".join(records[-200:]) + "\n", encoding="utf-8")
        split.shell("am", "force-stop", split.APP)
        split.shell("wm", "user-rotation", "free")
        split.shell("wm", "density", "reset")


if __name__ == "__main__":
    run()
