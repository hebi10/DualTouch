"""Verify emulator capture bytes and the evidence of completed probe trials."""
import hashlib
import re
import struct
import subprocess
import time

PNG = b"\x89PNG\r\n\x1a\n"
PROBE_CYCLES = (1, 2)
PROBE_TAPS = tuple((cycle, tap) for cycle in PROBE_CYCLES for tap in (1, 2))
RUN_OPTIONS = {"무제한", "20초", "1분", "5분", "10분"}
INDICATOR = "반대편 터치 위치 표시"


def visible_run_defaults(tree, density_dpi):
    """Count only visible native controls with their actual checked state."""
    visible = set()
    minimum = 48 * density_dpi / 160
    for node in tree.iter("node"):
        label = node.get("text")
        if node.get("package") != "com.hebi.dualtouch" or label not in RUN_OPTIONS | {INDICATOR}:
            continue
        bounds = list(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))
        if len(bounds) != 4 or bounds[2] - bounds[0] < minimum or bounds[3] - bounds[1] < minimum:
            continue
        expected = "android.widget.Switch" if label == INDICATOR else "android.widget.RadioButton"
        assert node.get("class") == expected and label not in visible, f"Unexpected run control: {label}"
        assert all(node.get(key) == "true" for key in ("enabled", "clickable", "checkable")), label
        checked = "true" if label in ("무제한", INDICATOR) else "false"
        assert node.get("checked") == checked, f"Incorrect default: {label}"
        visible.add(label)
    return visible


def pending_touch_cycle(stream, marker, commands):
    # Only a complete, fresh line can request a tap. Never retry a lost reply.
    lines = stream.split(b"\n")[:-1]
    seen = [line.rstrip(b"\r") for line in lines if line.startswith(marker)]
    expected = [marker + f":{cycle}:{tap}".encode() for cycle, tap in PROBE_TAPS]
    assert seen == expected[:len(seen)], "Unexpected emulator touch request"
    if len(seen) == len(commands):
        return None
    assert len(seen) == len(commands) + 1, "Skipped or stale emulator touch request"
    assert all(item["press_ok"] and item["release_ok"] for item in commands), "Previous touch command failed"
    return PROBE_TAPS[len(commands)]


def verify_reapproval_cycles(observations):
    denial = "complex_sensitive_approval_blocked"
    approval = "complex_reapproval_verified"
    events = [item for item in observations if denial in item or approval in item]
    assert len(events) == 2 * len(PROBE_CYCLES), "Incomplete or duplicate approval evidence"
    for cycle in PROBE_CYCLES:
        blocked, approved = events[2 * (cycle - 1):2 * cycle]
        assert blocked.get("cycle") == approved.get("cycle") == cycle, "Approval cycle mismatch"
        assert blocked.get("nested_probe_labels") == approved.get("nested_probe_labels") == 48
        assert blocked.get("password_focus_verified") is True, "Missing password focus evidence"
        assert blocked.get(denial) is True and approval not in blocked, "Sensitive field did not block approval"
        assert approved.get(approval) is True and denial not in approved and approved.get("same_split_windows") is True, (
            "Manual reapproval of the same panes missing")


def verify_touch_cycles(commands, proofs, timings):
    assert len(commands) == len(proofs) == len(PROBE_TAPS), "Expected two taps in each of two probe sessions"
    packages = {"com.hebi.dualtouch.probeleft", "com.hebi.dualtouch.proberight"}
    cursor = 0
    for count, (step, command, proof) in enumerate(zip(PROBE_TAPS, commands, proofs), 1):
        for item in (command, proof):
            assert (item.get("cycle"), item.get("tap")) == step, "Touch session or tap mismatch"
        assert command["press_ok"] is True and command["release_ok"] is True, "Guest touchscreen command failed"
        pair = (proof["upper_package"], proof["lower_package"])
        assert set(pair) == packages, "Unexpected probe counter packages"
        assert pair == (proofs[0]["upper_package"], proofs[0]["lower_package"]), "Split order changed"
        for side in ("upper", "lower"):
            assert proof[f"{side}_center_before"] == count - 1 and proof[f"{side}_center_after"] == count, (
                f"Expected exactly one new {side} center click at {step}")
        assert proof["approved_window_identity_preserved"] is True, "Approved windows changed"
        assert proof.get("selected_run_duration_seconds") == 20, "Explicit 20-second option missing"
        assert proof["duplicate_observation_ms"] >= 1500 and proof["session_expired"] is True, (
            "Duplicate observation or session expiry missing")
        assert proof.get("synchronized_touch") is True, f"Missing common DOWN/UP in both probes at {step}"
        assert cursor < len(timings) and timings[cursor]["stage"] == "paired", f"Missing pair check at {step}"
        cursor += 1
        if cursor < len(timings) and timings[cursor]["stage"] == "paired_recheck":
            cursor += 1
    assert cursor == len(timings), "Unexpected touch inspection"
    assert all(item["outcome"] == "complete" and 0 <= item["total_ms"] <= 500 for item in timings), (
        "Touch inspection did not complete within 500ms")


def read_verified_png(reader, name, expected_hash, width, height, pause=time.sleep):
    """Bounded retry of file transport only. Reject wrong bytes on every attempt."""
    last_error = None
    for attempt in range(3):
        try:
            data = reader(name)
            if len(data) < 33 or not data.startswith(PNG) or data[12:16] != b"IHDR":
                raise ValueError("Invalid PNG header")
            if struct.unpack(">II", data[16:24]) != (width, height):
                raise ValueError("PNG size differs from capture report")
            if hashlib.sha256(data).hexdigest() != expected_hash:
                raise ValueError("PNG SHA-256 differs from capture report")
            return data
        except (ValueError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            last_error = error
            if attempt < 2:
                pause(0.3 * (attempt + 1))
    raise AssertionError(f"Cannot recover verified PNG {name}: {last_error}") from last_error


def controller_resumed(dump):
    return bool(re.search(
        r"(?m)^\s*(?:topResumedActivity|mResumedActivity)\s*[:=]\s*ActivityRecord\{[^\n]*\scom\.hebi\.dualtouch/(?:com\.hebi\.dualtouch)?\.(?:MainActivity|SettingsActivity)(?:\s|\})",
        dump,
    ))


def messages_anr_focused(dump):
    return bool(re.search(
        r"(?m)^\s*mCurrentFocus=Window\{[^\n]*Application Not Responding: com\.google\.android\.apps\.messaging\}\s*$",
        dump,
    ))


def focused_windows(dump):
    # Some Android versions omit mCurrentFocus from the window-only dump.
    # An explicit foreign/null focus is not the same as missing metadata.
    return re.findall(r"(?m)^\s*mCurrentFocus\s*=\s*([^\r\n]+)", dump)


def controller_focused(dump):
    windows = focused_windows(dump)
    return bool(windows) and all(re.fullmatch(
        r"Window\{[^\n]*\scom\.hebi\.dualtouch/(?:com\.hebi\.dualtouch)?\.(?:MainActivity|SettingsActivity)\}",
        window.strip(),
    ) for window in windows)


def controller_focus_verified(window_dump, activity_dump):
    # The activity diagnostic used by Android 15 also exposes the current
    # window and resumed Activity. Always require the latter, and reject
    # explicit disagreement; fall back only if the window query omits focus.
    if not controller_resumed(activity_dump):
        return False
    if focused_windows(window_dump):
        if not controller_focused(window_dump):
            return False
        return not focused_windows(activity_dump) or controller_focused(activity_dump)
    return controller_focused(activity_dump)
