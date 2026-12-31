import hashlib
import json
from pathlib import Path
import tempfile
import unittest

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

    def test_success_requires_same_sha_and_final_stop(self):
        steps = [dict(drag_id=n, both_verified=True, duplicate_free=True) for n in range(1, 6)]
        steps += [dict(burst_gap_ms=n, direct_taps=2, replica_taps=2) for n in drag.BURST_GAPS]
        steps += [dict(routing_verified=case) for case in drag.ROUTING]
        self.put("pane-counts.json", [[1, 0, 0, 0, 0]])
        self.put("transport.json", [dict(id=n, press_us=n * 10000) for n in range(1, 6)])
        self.put("burst-transport.json", [dict(gap_ms=n) for n in drag.BURST_GAPS])
        self.put("routing-transport.json", [dict(case=case) for case in drag.ROUTING])
        self.put("instrumentation-exit.json", dict(source_commit=self.sha, process_exit=0, instrumentation_codes=[-1]))
        self.put("build.json", dict(source_commit=self.sha))
        self.put("coordinate-result.json", dict(source_commit=self.sha, emulator_pair_verified=True,
                                                 manual_stop_verified=True, physical_device_verified=False))
        report = dict(base_commit=self.sha, completed=True, scenario=drag.SCENARIO, observations=steps)
        self.put("report.json", report)
        self.assertIn("single input after stop", audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
        steps.append(dict(single_after_stop_verified=True))
        self.put("report.json", report)
        self.assertFalse(audit.inspect(self.root, "coordinate-drag", self.sha, self.sha))
        self.assertTrue(audit.inspect(self.root, "coordinate-drag", self.sha, "c" * 40))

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
