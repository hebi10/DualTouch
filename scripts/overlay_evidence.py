"""Summarize only synthetic probe evidence, including incomplete instrumentation."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

import local_drag_trial as drag


def recorded_counts(rows, times):
    # Both the instrumented probe and getevent use guest monotonic time, not host wall time.
    samples = []
    for row in rows:
        if not (isinstance(row, list) and len(row) == 5 and all(type(n) is int for n in row)):
            raise ValueError("Bad pane counter row")
        stage = "setup"
        for event in times:
            if event["press_us"] > row[0] * 1000:
                break
            stage = event.get("case") or (f"drag-{event['id']}" if "id" in event else f"burst-{event['gap_ms']}")
        samples.append(dict(stage=stage, uptime_ms=row[0], left_down_up=row[1:3], right_down_up=row[3:]))
    return samples


def progress(events, contacts, bursts, routes):
    expected = [f"drag-{i}" for i in range(1, 6)] + [f"burst-{n}" for n in drag.BURST_GAPS] + list(drag.ROUTING)
    sent = ([f"drag-{e.get('id')}" for e in contacts] + [f"burst-{e.get('gap_ms')}" for e in bursts]
            + [e.get("case") for e in routes])
    complete = []
    samples = []
    for event in events:
        if event.get("both_verified") is True and event.get("duplicate_free") is True:
            complete.append(f"drag-{event.get('drag_id')}")
        if "burst_gap_ms" in event and event.get("direct_taps") == event.get("replica_taps") == 2:
            complete.append(f"burst-{event['burst_gap_ms']}")
        if "routing_verified" in event:
            complete.append(event["routing_verified"])
        if "probe_counts" in event:
            samples.append({"stage": event.get("routing_step") or f"drag-{event.get('trial_step')}",
                            "left_right_down_up": [pane[:2] for pane in event["probe_counts"]]})
    index = 0
    while index < min(len(complete), len(sent), len(expected)) and complete[index] == sent[index] == expected[index]:
        index += 1
    return {
        "last_completed": expected[index - 1] if index else None,
        "first_unverified": expected[index] if index < len(expected) else None,
        "failed_stage": next((e["failed_stage"] for e in events if "failed_stage" in e), None),
        "not_sent": [name for name in expected if name not in sent],
        "all_stages_verified": complete == sent == expected,
        "probe_counts": samples,
    }


def inspect(folder, scenario, sha, checkout):
    folder.mkdir(exist_ok=True, parents=True)
    issues = []
    result = {"scenario": scenario, "source_commit": sha, "checkout": checkout, "missing_or_invalid": issues}

    def read(name, kind=dict):
        try:
            value = json.loads((folder / name).read_text())
            if isinstance(value, kind) and (kind is not list or all(isinstance(row, dict) for row in value)):
                return value
        except (OSError, ValueError):
            pass
        issues.append(name)
        return kind()

    def require(ok, label):
        if not ok:
            issues.append(label)

    require(sha == checkout and re.fullmatch("[0-9a-f]{40}", sha), "checkout SHA")
    report = read("report.json")
    require(report.get("completed") is True, "completed report")
    if scenario == "coordinate-drag":
        build = read("build.json")
        verdict = read("coordinate-result.json")
        exit_info = read("instrumentation-exit.json")
        contacts, bursts, routes = [read(name + "transport.json", list) for name in ("", "burst-", "routing-")]
        try:
            counts = json.loads((folder / "pane-counts.json").read_text())
            result["count_timeline"] = recorded_counts(counts, contacts + bursts + routes)
            require(result["count_timeline"], "pane counter samples")
        except (OSError, TypeError, ValueError, KeyError):
            issues.append("pane-counts.json")
        result["exit"] = exit_info
        require(report.get("base_commit") == sha and report.get("scenario") == drag.SCENARIO, "drag source")
        require(all(r.get("source_commit") == sha for r in (build, verdict, exit_info)), "coordinate source")
        require(exit_info.get("process_exit") == 0 and exit_info.get("instrumentation_codes") == [-1],
                "instrumentation exit")
        require(verdict.get("emulator_pair_verified") is True and verdict.get("manual_stop_verified") is True
                and verdict.get("physical_device_verified") is False, "coordinate verdict")
        try:
            events = report.get("observations", [])
            result["progress"] = progress(events, contacts, bursts, routes)
            require(result["progress"]["all_stages_verified"], "paired gestures")
            require(any(e.get("single_after_stop_verified") is True for e in events), "single input after stop")
        except (AttributeError, KeyError, TypeError):
            issues.append("malformed observations")
    else:
        require(report.get("source_commit") == report.get("checkout_commit") == sha
                and report.get("scenario") == scenario, "scenario source")
        flag = "emulator_touch_mirroring_verified" if scenario == "vertical-touch" else "host_capture_verified"
        require(all(report.get(k) is True for k in (flag, "host_scenario_verified", "final_report_available")),
                "final host verdict")
        captures = report.get("captures")
        if isinstance(captures, list) and (captures or scenario == "vertical-touch"):
            for capture in captures:
                try:
                    name = capture["file"]
                    if not re.fullmatch(r"[A-Za-z0-9_-]+[.]png", name):
                        raise ValueError()
                    require(hashlib.sha256((folder / name).read_bytes()).hexdigest() == capture["sha256"], name)
                except (KeyError, TypeError, OSError, ValueError):
                    issues.append("missing or invalid screenshot")
        else:
            issues.append("captures")
    (folder / "diagnostics.json").write_text(json.dumps(result, indent=2) + "\n")
    return issues


if __name__ == "__main__":
    head = subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    invalid = inspect(Path("qa/overlay-screenshots"), os.environ["OVERLAY_SCENARIO"], os.environ["SOURCE_SHA"], head)
    if invalid:
        raise SystemExit("Incomplete evidence (see diagnostics.json): " + ", ".join(invalid))
