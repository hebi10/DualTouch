"""Verify coordinate drags and taps on the dedicated API 36 probe emulator.

Use --prior-consent-report from the first local_split_touch.py trial on a reused AVD.
Only guest contact IDs and times are retained from the touchscreen stream.
"""
import argparse
import json
import re
import subprocess
import threading
import time
from datetime import datetime
from pathlib import Path

import local_split_touch as split

SCENARIO = "left-to-right"
MODES = ("live", "live", "delayed", "delayed", "tap")


def expected_modes(live_series, coordinates=False):
    if coordinates:
        return ("delayed",) * 4 + ("tap",)
    return MODES + ("live",) * 30 if live_series else MODES


def drag_seconds(number):
    return 1.2 if number in (1, 2) or number > 5 else 0.75


def decode_request(line, source, expected, live_series=False):
    if b"DRAG_REQUEST:" not in line:
        return None
    marker = re.fullmatch(rb"(?:INSTRUMENTATION_STATUS: stream=)?DRAG_REQUEST:(\{[^\r\n]+\})\r?\n", line)
    if not marker:
        raise RuntimeError("Incomplete drag request")
    try:
        request = json.loads(marker[1])
    except (ValueError, UnicodeError):
        raise RuntimeError("Invalid drag request") from None
    numeric = {"id", "x", "y", "dx", "dy"}
    if (set(request) != numeric | {"source_sha", "scenario"} or
            any(type(request[k]) is not int for k in numeric) or
            request["source_sha"] != source or request["scenario"] != SCENARIO or
            request["id"] != expected or not 1 <= expected <= len(expected_modes(live_series))):
        raise RuntimeError("Unexpected or stale drag request")
    if (request["dx"] == request["dy"] == 0) != (expected == 5):
        raise RuntimeError("Expected four swipes followed by one short contact")
    return request


def motion_steps(request):
    """One continuous contact. Finish the return stroke before releasing id 4."""
    if request["id"] == 5:
        if request.get("covered"):
            return [(0.035, request["x"] - 12, request["y"])]
        return []
    steps = []
    count = 20 if drag_seconds(request["id"]) > 1 else 12
    interval = drag_seconds(request["id"]) / (count + 1)
    for index in range(1, count + 1):
        fraction = 1 - abs(1 - 2 * index / count) if request["id"] == 4 else index / count
        steps.append((interval * index,
                      request["x"] + round(request["dx"] * fraction),
                      request["y"] + round(request["dy"] * fraction)))
    return steps


def drive_finger(request, panel, send, clock=time.monotonic, sleep=time.sleep):
    x, y = request["x"], request["y"]
    steps = motion_steps(request)
    if any(not (0 < sx < panel[1] and 0 < sy < panel[0]) for _, sx, sy in [(0, x, y), *steps]):
        raise RuntimeError("Requested motion leaves the primary viewport")
    start = clock()
    try:
        send(panel[0] - 1 - y, x, True)
        for index, (offset, sx, sy) in enumerate(steps, 1):
            delay = start + offset - clock()
            # Keep the turn and endpoint even on a slow transport. Never replay an input.
            if delay < -steps[0][0] and index not in (len(steps) // 2, len(steps)):
                continue
            sleep(max(0, delay))
            x, y = sx, sy
            send(panel[0] - 1 - y, x, True)
        sleep(split.release_wait(start, clock()) if request["id"] == 5 else
              max(0, start + drag_seconds(request["id"]) - clock()))
        if request["id"] == 3:
            sleep(0.5)  # End the straight drag at rest, then release the same virtual finger.
    finally:
        send(panel[0] - 1 - y, x, False)


def contact_stats(lines):
    stats = split.guest_contact(lines)
    first = re.search(r"\[\s*(\d+)\.(\d{6})\]\s+EV_ABS\s+ABS_MT_TRACKING_ID", lines)
    if not first or not stats["guest_press_us"] or stats["guest_press_us"] < 0:
        raise RuntimeError("Expected one ordered contact without guest event loss")
    start = int(first[1]) * 1_000_000 + int(first[2])
    return {"press_us": start, "release_us": start + stats["guest_press_us"]}


def collect_contact_markers(stream, markers):
    for line in stream:
        if b"ABS_MT_TRACKING_ID" in line or b"SYN_DROPPED" in line:
            markers.append(line.decode("ascii", errors="replace"))


BURST_GAPS = (250, 150, 100)
MIXED_TAPS = ("quick-reverse", "quick-margin")
LEFT_MENUS = ("menu-edge", "menu-corner", "left-bottom-left", "left-bottom-center", "left-bottom-right")
RIGHT_MENUS = ("right-top", "right-bottom", "right-bottom-left", "right-bottom-center", "right-bottom-right")
MENU_CASES = LEFT_MENUS + RIGHT_MENUS
ROUTING = ("blank", "reverse", "margin", "inner", *MIXED_TAPS, "covered", "outer", "corner",
           *LEFT_MENUS, "stopped", *RIGHT_MENUS)


def burst_times(lines, gap_ms):
    # Validate both contacts on the guest clock. Host sleep is not evidence.
    markers = lines.splitlines(keepends=True)
    if len(markers) != 4 or "SYN_DROPPED" in lines:
        raise RuntimeError("Missing or extra burst contact")
    first = contact_stats("".join(markers[:2]))
    last = contact_stats("".join(markers[2:]))
    gap = last["press_us"] - first["press_us"]
    if first["release_us"] >= last["press_us"] or abs(gap - 1000 * gap_ms) > 30_000:
        raise RuntimeError("Guest interval outside 30ms tolerance")
    return {"gap_ms": gap_ms, "measured_gap_us": gap, "press_us": first["press_us"],
            "first_release_us": first["release_us"], "release_us": last["release_us"]}


def verify_received_bursts(events, bursts):
    proofs = [(e["burst_gap_ms"], e["direct_taps"], e["replica_taps"])
              for e in events if "burst_gap_ms" in e]
    timings = [e["paired_tap_times_ms"] for e in events if "paired_tap_times_ms" in e]
    if (tuple(row["gap_ms"] for row in bursts) != BURST_GAPS or
            proofs != [(gap, 2, 2) for gap in BURST_GAPS] or len(timings) != len(bursts)):
        raise RuntimeError("Incomplete paired rapid taps")
    for (first, first_up, last, last_up), actual in zip(timings, bursts):
        if (not all(type(t) is int for t in (first, first_up, last, last_up)) or
                not actual["first_release_us"] // 1000 <= first < first_up < last < last_up or
                last < actual["release_us"] // 1000):
            raise RuntimeError("A rapid tap did not match its guest contact")


def drive_burst(request, panel, send, clock=time.monotonic, sleep=time.sleep):
    x, y = request["x"], request["y"]
    second = request.get("second_x", x)
    if not (0 < x < panel[1] and 0 < y < panel[0] and request["gap_ms"] in BURST_GAPS
            and type(second) is int and 0 < second < panel[1]):
        raise RuntimeError("Unexpected burst geometry or cadence")
    start = clock()
    for delay, x in ((0, x), (request["gap_ms"] / 1000, second)):
        sleep(max(0, start + delay - clock()))
        pressed = clock()
        try:
            send(panel[0] - 1 - y, x, True)
            sleep(max(0, pressed + 0.035 - clock()))
        finally:
            send(panel[0] - 1 - y, x, False)


def send_contact(request, panel):
    rotation, width, height, device = split.touchscreen(panel)
    if rotation != 1 or (width, height) != panel[::-1]:
        raise RuntimeError("Expected native landscape touchscreen rotation 1")

    def emit(x, y, pressed):
        # Avoid printing subprocess errors containing raw input arguments.
        try:
            event = subprocess.run([*split.ADB, "emu", "event", "mouse", str(x), str(y), "0", str(int(pressed))],
                                   stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=3)
        except (OSError, subprocess.SubprocessError):
            raise RuntimeError("Virtual touchscreen communication failed") from None
        if event.returncode or event.stdout.strip() != b"OK":
            raise RuntimeError("Virtual touchscreen command rejected")

    observer = subprocess.Popen([*split.ADB, "shell", "getevent", "-lt", device], stdout=subprocess.PIPE)
    # Long drags can fill a Windows pipe before the final up event. Drain while moving.
    markers = []
    reader = threading.Thread(target=collect_contact_markers, args=(observer.stdout, markers), daemon=True)
    reader.start()
    try:
        time.sleep(0.25)
        (drive_burst if "gap_ms" in request else drive_finger)(request, panel, emit)
        time.sleep(0.2)
    finally:
        observer.terminate()
        observer.wait(timeout=4)
        reader.join(timeout=4)
        if reader.is_alive():
            raise RuntimeError("Gesture observer did not finish")
        observer.stdout.close()
    if "gap_ms" in request:
        return burst_times("".join(markers), request["gap_ms"])
    return contact_stats("".join(markers))


def match_probe_times(observations, contacts):
    # Compare both apps' first content changes with the actual guest release.
    # Host process startup and ADB round trips are not part of that interval.
    for item in observations:
        if "drag_id" not in item:
            continue
        number = item["drag_id"]
        if type(number) is not int or not 1 <= number <= len(contacts):
            raise RuntimeError("Missing guest contact for probe change")
        contact = contacts[number - 1]
        press, release = contact["press_us"] // 1000, contact["release_us"] // 1000
        first = [item.get(key) for key in ("direct_first_ms", "replica_first_ms")]
        if (any(type(t) is not int for t in first) or min(first) < press or
                min(first) < release <= max(first)):
            raise RuntimeError(f"Stale or one-sided timing evidence at step {number}")
        live = max(first) < release
        # Rendering can finish in either order. The two receivers must see the
        # same DOWN and UP event times, or no pointer at all for live controls.
        down, up = item.get("direct_down_ms"), item.get("direct_up_ms")
        other = item.get("replica_down_ms"), item.get("replica_up_ms")
        if (any(type(t) is not int for t in (down, up, *other)) or (down, up) != other or
                (live and (down, up) != (0, 0)) or
                (not live and not (release <= down <= min(first) and down < up))):
            raise RuntimeError(f"Missing or mismatched paired touch times at step {number}")
        if number == 3 and not live and contact["release_us"] - contact["press_us"] >= 1_200_000 and up - down < 500:
            raise RuntimeError("Straight drag lost its terminal dwell")
        item["before_release"] = live
        item["mode"] = "live" if live else ("tap" if number == 5 else "delayed")


def verify_trial(observations, contacts, live_series=False, coordinates=False):
    modes = expected_modes(live_series, coordinates)

    def values(key):
        return [item[key] for item in observations if key in item]

    chosen = values("selected_run_duration_seconds")
    if (chosen != [0] or type(chosen[0]) is not int or values("approved_direction") != [SCENARIO] or
            not any(item.get("approval_outcome") == "ready" and item.get("automatic_menu_return_verified") is True
                    for item in observations) or
            not any(item.get("unlimited_verified") is True and item.get("unlimited_elapsed_ms", 0) >= 21_000
                    for item in observations)):
        raise RuntimeError("Missing explicit approval or unlimited session evidence")
    rings = [item for item in observations if "solid_ring_verified" in item]
    if len(rings) != 1 or rings[0]["solid_ring_verified"] is not True or rings[0].get("ring_samples") != 48:
        raise RuntimeError("Missing complete replica tap marker")
    error = rings[0].get("marker_error_half_px")
    if type(error) is not int or not 0 <= error <= 2:
        raise RuntimeError("The replica marker must align with the received tap within one pixel")
    proofs = [item for item in observations if "drag_id" in item]
    if len(proofs) != len(modes) or len(contacts) != len(modes):
        raise RuntimeError("Missing or repeated probe evidence")
    last_release = 0
    for number, (proof, contact, mode) in enumerate(zip(proofs, contacts, modes), 1):
        start, end = contact.get("press_us"), contact.get("release_us")
        if (contact.get("id") != number or type(start) is not int or type(end) is not int or
                not last_release < start < end or (end - start <= 500_000) != (mode == "tap") or
                (mode == "live" and end - start < 1_000_000)):
            raise RuntimeError(f"Guest contact timing mismatch at step {number}")
        last_release = end
        if (type(proof["drag_id"]) is not int or proof["drag_id"] != number or proof.get("mode") != mode or
                proof.get("both_verified") is not True or proof.get("duplicate_free") is not True or
                proof.get("before_release") is not (mode == "live")):
            raise RuntimeError(f"Probe verification failed at step {number}")


def serve_requests(lines, source, panel, contacts, send=send_contact, live_series=False, bursts=None, routing=None, exit_codes=None):
    # Drain stdout after a bad command so the runner can finish its report.
    # Never send another contact after failure or write the raw stream.
    status = []
    failure = None
    for line in lines:
        if line.startswith(b"INSTRUMENTATION_CODE:"):
            status.append(line.strip())
            if exit_codes is not None:
                code = re.fullmatch(rb"INSTRUMENTATION_CODE: (-?[0-9]{1,9})", line.strip())
                exit_codes.append(int(code[1]) if code else None)
            continue
        if failure:
            continue
        try:
            if bursts is not None and len(contacts) == 5 and b"DRAG_REQUEST:" in line:
                if status:
                    raise RuntimeError("Unexpected burst")
                payload = re.fullmatch(rb"(?:INSTRUMENTATION_STATUS: stream=)?DRAG_REQUEST:(\{[^\r\n]+\})\r?\n", line)
                if payload is None:
                    raise RuntimeError("Invalid burst request")
                try:
                    data = json.loads(payload[1])
                except (ValueError, UnicodeError):
                    raise RuntimeError("Invalid burst request") from None
                if isinstance(data, dict) and "routing" in data:
                    case = data.pop("routing")
                    if (routing is None or len(bursts) != len(BURST_GAPS) or
                            len(routing) >= len(ROUTING) or case != ROUTING[len(routing)]):
                        raise RuntimeError("Unexpected routing test")
                    extra = {"covered": True} if case == "covered" else {}
                    if case in MIXED_TAPS:
                        second = data.pop("second_x", None)
                        if type(second) is not int or second == data.get("x") or not 0 < second < panel[1]:
                            raise RuntimeError("Missing distinct second tap in the test viewport")
                        extra = dict(second_x=second, gap_ms=150)
                    req = decode_request(b"DRAG_REQUEST:" + json.dumps(data).encode() + b"\n", source, 5)
                    timing = send(dict(req, **extra), panel)
                    row = dict(case=case, press_us=timing["press_us"], release_us=timing["release_us"])
                    if case in MIXED_TAPS:
                        row["measured_gap_us"] = timing["measured_gap_us"]
                    routing.append(row)
                    continue
                if len(bursts) >= len(BURST_GAPS):
                    raise RuntimeError("Unexpected burst")
                gap = data.pop("gap_ms", None) if isinstance(data, dict) else None
                if type(gap) is not int or gap != BURST_GAPS[len(bursts)]:
                    raise RuntimeError("Unordered burst")
                req = decode_request(b"DRAG_REQUEST:" + json.dumps(data).encode() + b"\n", source, 5)
                bursts.append(send(dict(req, gap_ms=gap), panel))
                continue
            request = decode_request(line, source, len(contacts) + 1, live_series)
            if request is None:
                continue
            if status:
                raise RuntimeError("Unexpected input after instrumentation exit")
            contact = send(request, panel)
            contacts.append({"id": request["id"], "press_us": contact["press_us"], "release_us": contact["release_us"]})
        except RuntimeError as error:
            failure = str(error)
        except (OSError, subprocess.SubprocessError) as error:
            failure = type(error).__name__
    if status != [b"INSTRUMENTATION_CODE: -1"]:
        return failure or "Instrumentation did not finish successfully"
    return failure


def menu_contact_result(item):
    # Each row is pane DOWN, pane UP, button DOWN and actual click. A missing
    # counter or a JSON boolean cannot stand in for an integer delta.
    counts = item.get("menu_counts")
    valid = (item.get("resumed") is True and counts == [[1, 1, 1, 1]] * 2 and
             all(type(n) is int for row in counts for n in row))
    return item["menu_case"] if valid else None


def verify_menu_contacts(events):
    if tuple(menu_contact_result(item) for item in events if "menu_case" in item) != MENU_CASES:
        raise RuntimeError("Expected exactly one contact and one actual button click per menu and pane")


def safe_report(raw):
    metadata = ("base_commit", "scenario", "android_api", "completed",
                "physical_foldable_verified", "touch_mirroring_verified")
    fields = {"solid_ring_verified", "ring_samples", "marker_error_half_px", "selected_run_duration_seconds", "approval_outcome", "automatic_menu_return_verified",
              "direct_first_ms", "replica_first_ms", "unlimited_elapsed_ms",
              "direct_down_ms", "replica_down_ms", "direct_up_ms", "replica_up_ms",
              "approved_direction", "unlimited_verified", "drag_id", "mode", "both_verified",
              "duplicate_free", "before_release", "controller_button_action_accepted",
              "actual_consent_dialog_tapped", "system_service_enabled_after_confirmation",
              "declined_without_permission", "disclosure_reopened_and_end_visible",
              "burst_gap_ms", "direct_taps", "replica_taps",
              "failure_source", "failure_line", "trial_step", "resumed", "probe_counts", "routing_verified", "routing_step",
              "terminal_dwell_ms", "paired_tap_times_ms",
              "manual_stop_verified", "single_after_stop_verified", "failed_stage",
              "existing_system_permission_bound", "renewed_disclosure_acknowledged"}
    report = {key: raw[key] for key in metadata if key in raw}
    report["observations"] = []
    for item in raw["observations"]:
        entry = {key: item[key] for key in fields.intersection(item)}
        if item.get("menu_case") in MENU_CASES:
            rows = item.get("menu_counts")
            if (type(rows) is list and len(rows) == 2 and all(
                    type(row) is list and len(row) == 4 and all(type(n) is int and 0 <= n <= 99 for n in row)
                    for row in rows)):
                entry.update(menu_case=item["menu_case"], menu_counts=rows)
        if entry:
            report["observations"].append(entry)
    return report


def install_build(args):
    packages = ((split.APP, args.app), (split.LEFT, args.left),
                (split.APP + ".proberight", args.right), (split.LEFT + ".test", args.instrumentation))
    return {package: split.install_verified_apk(package, apk) for package, apk in packages}


def instrument(trial, source, panel, out):
    command = [*split.ADB, "shell", "am", "instrument", "-w", "-r",
               "-e", "source_sha", source, "-e", "scenario", SCENARIO,
               "-e", "trial", trial, "-e", "dragTrial", "true", split.RUNNER]
    contacts = []
    bursts = []
    routing = []
    exit_codes = []
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
        timeout = threading.Timer(360, process.terminate)
        timeout.start()
        try:
            failure = serve_requests(process.stdout, source, panel, contacts, bursts=bursts, routing=routing, exit_codes=exit_codes)
            code = process.wait(timeout=5)
        finally:
            timeout.cancel()
            split.put(out / "transport.json", contacts)
            split.put(out / "burst-transport.json", bursts)
            split.put(out / "routing-transport.json", routing)
            if process.poll() is None:
                process.terminate()
            split.put(out / "instrumentation-exit.json", {
                "source_commit": source, "process_exit": process.poll(), "instrumentation_codes": exit_codes,
            })
    raw = split.adb("exec-out", "run-as", split.LEFT, "cat", f"files/local-touch/{trial}/report.json")
    report = safe_report(json.loads(raw))
    try:
        match_probe_times(report["observations"], contacts)
    finally:
        split.put(out / "report.json", report)
    if failure or code != 0 or report.get("completed") is not True:
        stage = next((o["failed_stage"] for o in report["observations"] if "failed_stage" in o), "unknown")
        raise RuntimeError(f"Drag trial failed at {stage}: {failure or 'incomplete evidence'}")
    if report["scenario"] != SCENARIO or report["base_commit"] != source or report["android_api"] != 36:
        raise RuntimeError("Unexpected drag trial report")
    verify_trial(report["observations"], contacts, coordinates=True)
    verify_received_bursts(report["observations"], bursts)
    verify_menu_contacts(report["observations"])
    if (tuple(e["routing_verified"] for e in report["observations"] if "routing_verified" in e) != ROUTING or
            tuple(row["case"] for row in routing) != ROUTING or
            any(not 0 < row["release_us"] - row["press_us"] <= 500_000 for row in routing)):
        raise RuntimeError("Incomplete position, single-window or boundary test")
    return report


def run(args):
    if (split.adb("emu", "avd", "name").decode().split()[0] != "DualTouchReview36" or
            split.shell("getprop", "ro.build.version.sdk") != "36" or split.shell("getprop", "ro.kernel.qemu") != "1"):
        raise RuntimeError("Requires the dedicated API 36 DualTouchReview36 emulator")
    panel = re.fullmatch(r"Physical size: (\d+)x(\d+)", split.shell("wm", "size"))
    if not panel:
        raise RuntimeError("Expected a native panel with no guest size override")
    trial = datetime.now().strftime("%Y%m%d-%H%M%S-%f-drag")
    out = args.out / trial
    out.mkdir(parents=True)
    print(out, flush=True)
    base = subprocess.check_output(["git", "-C", split.REPO, "rev-parse", "HEAD"], text=True).strip()
    hashes = install_build(args)
    split.put(out / "build.json", {"base_commit": base, "direction": SCENARIO, "installed_apk_sha256": hashes})
    density = re.search(r"Override density: (\d+)", split.shell("wm", "density"))
    rotation = split.shell("wm", "user-rotation").split()
    try:
        split.shell("am", "force-stop", split.APP + ".proberight")
        split.shell("am", "force-stop", split.LEFT)
        if args.prior_consent_report:
            split.ensure_prior_system_consent(args.prior_consent_report, out)
            split.shell("input", "keyevent", "KEYCODE_HOME")
            split.shell("am", "start", "-W", "-f", "0x14000000", "-n", split.APP + "/.MainActivity")
        split.shell("wm", "density", "320")
        split.shell("wm", "user-rotation", "lock", "1")
        split.shell("wm", "dismiss-keyguard")
        instrument(trial, base, tuple(map(int, panel.groups())), out)
    finally:
        split.shell("wm", "density", density[1] if density else "reset")
        split.shell("wm", "user-rotation", *rotation)
    split.put(out / "result.json", {"emulator_drag_verified": True, "physical_device_verified": False,
                                    "direction": SCENARIO, "modes": expected_modes(live_series=False, coordinates=True), "base_commit": base})
    print("PASS", SCENARIO)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name, module, suffix in [("app", "app", "debug/app-debug.apk"),
                                 ("left", "probe-left", "debug/probe-left-debug.apk"),
                                 ("right", "probe-right", "debug/probe-right-debug.apk"),
                                 ("instrumentation", "probe-left", "androidTest/debug/probe-left-debug-androidTest.apk")]:
        parser.add_argument("--" + name, type=Path, default=split.REPO / module / "build/outputs/apk" / suffix)
    parser.add_argument("--out", type=Path, default=split.REPO / "qa/local-drag-trial")
    parser.add_argument("--prior-consent-report", type=Path)
    parser.add_argument("--coordinates", action="store_true", help=argparse.SUPPRESS)
    run(parser.parse_args())
