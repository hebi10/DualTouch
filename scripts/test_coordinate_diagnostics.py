import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import local_drag_trial as drag
import overlay_evidence as audit


class DiagnosticTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.sha = "e" * 40

    def put(self, name, data):
        (self.root / name).write_text(json.dumps(data))

    def test_video_or_partial_files_cannot_substitute_for_verdict(self):
        (self.root / "emulator-review.mp4").touch()
        issues = audit.inspect(self.root, "coordinate-drag", self.sha, self.sha)
        self.assertIn("coordinate-result.json", issues)
        self.assertIn("report.json", issues)
        self.assertEqual(json.loads((self.root / "diagnostics.json").read_text())["missing_or_invalid"], issues)

    def test_interrupted_trial_distinguishes_unverified_from_not_sent(self):
        events = [dict(drag_id=1, both_verified=True, duplicate_free=True),
                  dict(trial_step=2, probe_counts=[[2, 2, 0, 3], [2, 1, 1, 4]]), dict(failed_stage="trial")]
        summary = audit.progress(events, [{"id": 1}, {"id": 2}], [], [])
        self.assertEqual(summary["last_completed"], "drag-1")
        self.assertEqual(summary["first_unverified"], "drag-2")
        self.assertEqual(summary["not_sent"][0], "drag-3")
        self.assertEqual(summary["probe_counts"][0]["left_right_down_up"], [[2, 2], [2, 1]])
        codes = []
        self.assertTrue(drag.serve_requests([b"INSTRUMENTATION_CODE: 0\n"], self.sha, None, [], exit_codes=codes))
        self.assertEqual(codes, [0])

    def complete_trial(self):
        steps = [dict(drag_id=n, both_verified=True, duplicate_free=True) for n in range(1, 6)]
        steps += [dict(burst_gap_ms=n, direct_taps=2, replica_taps=2) for n in drag.BURST_GAPS]
        routes = []
        for n, case in enumerate(drag.ROUTING):
            routes.append(dict(case=case, press_us=(100 + n * 10) * 1000))
            if case in drag.MENU_CASES:
                steps.append(dict(menu_case=case, resumed=True, menu_counts=[[1, 1, 1, 1], [1, 1, 1, 1]]))
            if case == "stopped":
                steps.extend([dict(manual_stop_verified=True),
                              dict(routing_step=case, probe_counts=[[18, 18, 0], [19, 19, 0]])])
            steps.append(dict(routing_verified=case))
            if case == "stopped":
                steps.append(dict(single_after_stop_verified=True))
        stop = routes[drag.ROUTING.index("stopped")]["press_us"] // 1000
        counts = [[stop - 1, 17, 17, 19, 19], [stop + 1, 18, 18, 19, 19], [stop + 5, 18, 18, 19, 19]]
        if drag.ROUTING[-1] != "stopped":
            counts.append([stop + 11, 19, 19, 20, 20])
        self.put("pane-counts.json", counts)
        self.put("transport.json", [dict(id=n, press_us=n * 10000) for n in range(1, 6)])
        self.put("burst-transport.json", [dict(gap_ms=n, press_us=60000 + i * 10000)
                                         for i, n in enumerate(drag.BURST_GAPS)])
        self.put("routing-transport.json", routes)
        self.put("instrumentation-exit.json", dict(source_commit=self.sha, process_exit=0, instrumentation_codes=[-1]))
        self.put("build.json", dict(source_commit=self.sha))
        self.put("coordinate-result.json", dict(source_commit=self.sha, emulator_pair_verified=True,
                                                 manual_stop_verified=True, physical_device_verified=False))
        report = dict(base_commit=self.sha, completed=True, scenario=drag.SCENARIO, observations=steps)
        self.put("report.json", report)
        return report, counts

    def test_success_requires_same_sha_and_final_stop(self):
        report, _ = self.complete_trial()
        self.assertFalse(audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
        self.assertTrue(audit.inspect(self.root, "coordinate-drag", self.sha, "c" * 40))
        for key in ("manual_stop_verified", "single_after_stop_verified", "routing_step"):
            with self.subTest(key=key):
                steps = [e for e in report["observations"] if key not in e]
                self.put("report.json", dict(report, observations=steps))
                self.assertIn("single input after stop", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))

    def test_stop_rejects_contradictory_or_missing_counter_evidence(self):
        report, counts = self.complete_trial()
        start, first, last = counts[:3]
        for name, rows in {
            "late mirrored contact": [start, first, [last[0], 18, 18, 20, 20]],
            "late second direct tap": [start, first, [last[0], 19, 19, 19, 19]],
            "unreleased press": [start, [first[0], 18, 17, 19, 19], last],
            "no baseline": [first, last], "no late sample": [start, first],
            "duplicate time": [start, first, first], "no direct tap": [start, [first[0], *start[1:]], last],
        }.items():
            with self.subTest(name=name):
                self.put("pane-counts.json", rows)
                self.assertIn("single input after stop", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
                status = json.loads((self.root / "diagnostics.json").read_text())["progress"]
                self.assertFalse(status["all_stages_verified"])
                self.assertFalse(status["stop_input_verified"])
                self.assertEqual(status["first_unverified"], "stopped")
        self.put("pane-counts.json", counts)
        next(e for e in report["observations"] if "routing_step" in e)["probe_counts"][1][0] += 1
        self.put("report.json", report)
        self.assertIn("single input after stop", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))

    def test_route_markers_cannot_replace_menu_contact_and_click_counts(self):
        report, _ = self.complete_trial()
        events = report["observations"]
        duplicate = next(event for event in events if event.get("routing_verified") == "right-bottom-right")
        counts = next(event for event in events if event.get("menu_case") == "right-bottom-right")
        for broken in (events + [duplicate], events + [counts], [e for e in events if e != counts] + [counts]):
            self.put("report.json", dict(report, observations=broken))
            self.assertIn("paired gestures", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
        for i, event in enumerate(events):
            if "menu_case" not in event:
                continue
            for bad in ({}, dict(event, resumed=False),
                        dict(event, menu_counts=[[1, 0, 1, 1], [1, 1, 1, 1]]),
                        dict(event, menu_counts=[[1, 1, 1, 1], [1, 1, 1, 0]]),
                        dict(event, menu_counts=[[1, 1, 2, 2], [1, 1, 1, 1]]),
                        dict(event, menu_counts=[[1, 1, 1, 1], [1, 1, 1, True]])):
                with self.subTest(case=event["menu_case"], bad=bad):
                    self.put("report.json", dict(report, observations=events[:i] + [bad] + events[i + 1:]))
                    self.assertIn("paired gestures", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
                    status = json.loads((self.root / "diagnostics.json").read_text())["progress"]
                    self.assertEqual(status["first_unverified"], event["menu_case"])

    def test_corner_failure_and_separate_right_session(self):
        # A later, explicitly approved right-to-left trial has its own inputs.
        order = ("menu-edge", "menu-corner", "left-bottom-left", "left-bottom-center", "left-bottom-right",
                 "stopped", "right-top", "right-bottom", "right-bottom-left", "right-bottom-center", "right-bottom-right")
        with patch.object(drag, "ROUTING", order):
            report, _ = self.complete_trial()
            self.assertFalse(audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
            first = next(i for i, event in enumerate(report["observations"])
                         if event.get("routing_verified") == "menu-corner")
            self.put("report.json", dict(report, completed=False,
                     observations=report["observations"][:first] + [dict(failed_stage="unlimited drag")]))
            routes = json.loads((self.root / "routing-transport.json").read_text())
            self.put("routing-transport.json", routes[:2])
            self.put("pane-counts.json", [])
            self.assertIn("single input after stop", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
            status = json.loads((self.root / "diagnostics.json").read_text())["progress"]
            self.assertEqual(status["last_completed"], "menu-edge")
            self.assertEqual(status["first_unverified"], "menu-corner")
            self.assertEqual(status["not_sent"], list(order[2:]))
            self.assertFalse(status["stop_input_verified"])

    def test_menu_taps_and_stop_have_separate_counter_samples(self):
        names = ("menu-corner", "stopped", "right-top")
        times = [dict(case=name, press_us=(i + 1) * 1000) for i, name in enumerate(names)]
        samples = audit.recorded_counts([[1, 1, 1, 1, 1], [2, 2, 2, 1, 1], [3, 3, 3, 2, 2]], times)
        self.assertEqual([s["stage"] for s in samples], list(names))
        self.assertEqual(samples[1]["right_down_up"], samples[0]["right_down_up"])
        self.assertEqual(samples[2]["left_down_up"], [3, 3])

    def test_capture_requires_original_png(self):
        png = self.root / "DES-06-thumb-ready.png"
        png.write_bytes(b"fixture")
        self.put("report.json", dict(source_commit=self.sha, checkout_commit=self.sha, scenario="countdown",
                                     host_capture_verified=True, host_scenario_verified=True, completed=True,
                                     final_report_available=True, captures=[dict(file=png.name,
                                     sha256=hashlib.sha256(png.read_bytes()).hexdigest())]))
        self.assertFalse(audit.inspect(self.root, "countdown", self.sha, self.sha))
        png.unlink()
        self.assertTrue(audit.inspect(self.root, "countdown", self.sha, self.sha))
