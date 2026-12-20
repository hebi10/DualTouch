"""Transport integrity regression; no ADB, keys, device, or network."""
import hashlib
import struct
import subprocess
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import Mock
import capture_evidence
from capture_evidence import PNG, pending_touch_cycle, read_verified_png, verify_reapproval_cycles, verify_touch_cycles

# Only the header matters here; the expected digest binds the full byte sequence.
DATA = PNG + struct.pack(">I", 13) + b"IHDR" + struct.pack(">II", 1680, 1440) + bytes(9)
DIGEST = hashlib.sha256(DATA).hexdigest()

class CaptureEvidenceTest(unittest.TestCase):
    def test_valid_bytes_returned_once(self):
        read = Mock(return_value=DATA)
        self.assertEqual(read_verified_png(read, "screen.png", DIGEST, 1680, 1440, lambda _: None), DATA)
        self.assertEqual(read.call_count, 1)

    def test_transient_bad_bytes_can_be_recovered_without_new_capture(self):
        read = Mock(side_effect=[b"run-as: error", subprocess.TimeoutExpired("adb", 1), DATA])
        self.assertEqual(read_verified_png(read, "screen.png", DIGEST, 1680, 1440, lambda _: None), DATA)
        self.assertEqual(read.call_count, 3)

    def test_wrong_hash_never_passes(self):
        read = Mock(return_value=DATA + b"changed")
        with self.assertRaises(AssertionError):
            read_verified_png(read, "screen.png", DIGEST, 1680, 1440, lambda _: None)
        self.assertEqual(read.call_count, 3)

    def test_wrong_size_never_passes_even_with_matching_hash(self):
        with self.assertRaises(AssertionError):
            read_verified_png(lambda _: DATA, "screen.png", DIGEST, 1, 1, lambda _: None)


class RunSettingsTest(unittest.TestCase):
    def setUp(self):
        self.screen = ET.Element("hierarchy")
        for i, label in enumerate(("무제한", "20초", "1분", "5분", "10분", "반대편 터치 위치 표시")):
            ET.SubElement(self.screen, "node", {
                "class": "android.widget.Switch" if i == 5 else "android.widget.RadioButton",
                "package": "com.hebi.dualtouch", "text": label, "enabled": "true",
                "clickable": "true", "checkable": "true", "checked": "true" if i in (0, 5) else "false",
                "bounds": f"[10,{i * 96}][480,{(i + 1) * 96}]",
            })

    def test_visible_default_controls_require_unlimited_and_marker_on(self):
        self.assertEqual(capture_evidence.visible_run_defaults(self.screen, 320),
                         {"무제한", "20초", "1분", "5분", "10분", "반대편 터치 위치 표시"})
        for index in (0, 1, 5):
            old = self.screen[index].get("checked")
            self.screen[index].set("checked", "true" if old == "false" else "false")
            with self.assertRaises(AssertionError):
                capture_evidence.visible_run_defaults(self.screen, 320)
            self.screen[index].set("checked", old)

    def test_clipped_or_foreign_options_do_not_count_as_visible_targets(self):
        self.screen[0].set("bounds", "[10,1][480,96]")
        self.screen[1].set("package", "other")
        self.assertEqual(capture_evidence.visible_run_defaults(self.screen, 320),
                         {"1분", "5분", "10분", "반대편 터치 위치 표시"})


class RepeatedProbeTest(unittest.TestCase):
    def setUp(self):
        self.approvals = []
        self.commands = []
        self.proofs = []
        self.timings = []
        for cycle in (1, 2):
            self.approvals.extend([
                dict(cycle=cycle, complex_sensitive_approval_blocked=True, password_focus_verified=True,
                     nested_probe_labels=48),
                dict(cycle=cycle, complex_reapproval_verified=True, nested_probe_labels=48,
                     same_split_windows=True),
            ])
        for cycle, tap, before, after in ((1, 1, 0, 1), (1, 2, 1, 2), (2, 1, 2, 3), (2, 2, 3, 4)):
            self.commands.append(dict(cycle=cycle, tap=tap, press_ok=True, release_ok=True))
            self.proofs.append(dict(
                cycle=cycle, tap=tap, upper_package="com.hebi.dualtouch.probeleft",
                lower_package="com.hebi.dualtouch.proberight", upper_center_before=before,
                lower_center_before=before, upper_center_after=after, lower_center_after=after,
                approved_window_identity_preserved=True, synchronized_touch=True, duplicate_observation_ms=1500,
                session_expired=True, selected_run_duration_seconds=20,
            ))
            self.timings.append(dict(stage="paired", outcome="complete", total_ms=25))

    def test_reapproval_requires_focused_password_evidence_without_keyboard(self):
        for i in (0, 2):
            evidence = self.approvals.copy()
            evidence[i] = dict(evidence[i], password_focus_verified=False)
            with self.assertRaises(AssertionError):
                verify_reapproval_cycles(evidence)

    def test_two_explicit_reapprovals_and_two_expired_sessions(self):
        verify_reapproval_cycles(self.approvals)
        self.timings.insert(2, dict(stage="paired_recheck", outcome="complete", total_ms=74))
        verify_touch_cycles(self.commands, self.proofs, self.timings)

    def test_expiration_requires_explicit_twenty_second_selection_in_both_sessions(self):
        for index in range(4):
            for seconds in (None, 0, 60):
                proofs = self.proofs.copy()
                proofs[index] = dict(proofs[index], selected_run_duration_seconds=seconds)
                with self.assertRaises(AssertionError):
                    verify_touch_cycles(self.commands, proofs, self.timings)

    def test_stale_or_out_of_order_approval_evidence_fails(self):
        a, b, c, d = self.approvals
        for events in ([a, b], [a, b, a, b], [a, b, d, c], [a, b, c, dict(d, same_split_windows=False)]):
            with self.assertRaises(AssertionError):
                verify_reapproval_cycles(events)

    def test_one_sided_duplicate_or_early_stop_in_either_session_fails(self):
        for index in range(4):
            for change in (dict(lower_center_after=index), dict(upper_center_after=index + 2),
                           dict(upper_center_after=index), dict(lower_center_after=index + 2),
                           dict(lower_center_before=index + 1), dict(approved_window_identity_preserved=False),
                           dict(session_expired=False), dict(synchronized_touch=False), dict(duplicate_observation_ms=1499)):
                proofs = self.proofs.copy()
                proofs[index] = dict(proofs[index], **change)
                with self.assertRaises(AssertionError):
                    verify_touch_cycles(self.commands, proofs, self.timings)

    def test_failed_or_repeated_host_touch_cannot_pass(self):
        one, two, three, four = self.commands
        for commands in ([one, three], [one, one, three, four], [one, two, four, three],
                         [one, dict(two, release_ok=False), three, four], [one, two, three, dict(four, press_ok=False)]):
            with self.assertRaises(AssertionError):
                verify_touch_cycles(commands, self.proofs, self.timings)

    def test_missing_or_repeated_second_tap_proof_cannot_pass(self):
        one, two, three, four = self.proofs
        for proofs in ([one, three], [one, two, three], [one, dict(two, tap=1), three, four],
                       [one, two, three, dict(four, cycle=1)]):
            with self.assertRaises(AssertionError):
                verify_touch_cycles(self.commands, proofs, self.timings)

    def test_only_one_touch_per_complete_marker_and_no_retry_after_failure(self):
        marker = b"INSTRUMENTATION_STATUS: dualtouch_touch_ready=source:vertical-touch"
        first, second = marker + b":1:1\r\n", marker + b":1:2\n"
        third, fourth = marker + b":2:1\n", marker + b":2:2\n"
        self.assertIsNone(pending_touch_cycle(first[:-1], marker, []))
        self.assertEqual(pending_touch_cycle(first, marker, []), (1, 1))
        self.assertIsNone(pending_touch_cycle(first, marker, self.commands[:1]))
        self.assertEqual(pending_touch_cycle(first + second, marker, self.commands[:1]), (1, 2))
        self.assertEqual(pending_touch_cycle(first + second + third, marker, self.commands[:2]), (2, 1))
        full = first + second + third + fourth
        self.assertEqual(pending_touch_cycle(full, marker, self.commands[:3]), (2, 2))
        self.assertIsNone(pending_touch_cycle(full, marker, self.commands))
        for stream in (second, first + first, first + second + second, first + third, full + fourth):
            with self.assertRaises(AssertionError):
                pending_touch_cycle(stream, marker, self.commands[:1])
        with self.assertRaises(AssertionError):
            pending_touch_cycle(first + second, marker, [dict(self.commands[0], release_ok=False)])

    def test_extra_check_missing_paired_input_sequential_or_timeout_fails(self):
        paired = self.timings[0]
        extra = dict(paired, stage="paired_recheck")
        for timings in (self.timings[:-1], self.timings + [paired], [extra] + self.timings,
                        self.timings + [extra, extra], self.timings[:-1] + [dict(paired, total_ms=501)],
                        [dict(paired, stage=stage) for stage in ("direct", "replica")] * 4,
                        self.timings[:-1] + [dict(paired, outcome="timeout")]):
            with self.assertRaises(AssertionError):
                verify_touch_cycles(self.commands, self.proofs, timings)


class CaptureFocusTest(unittest.TestCase):
    def test_exact_messages_anr_is_distinct_from_controller(self):
        from capture_evidence import controller_resumed, messages_anr_focused, controller_focused
        resumed = "topResumedActivity=ActivityRecord{117969b u0 com.hebi.dualtouch/.SettingsActivity t8}"
        messages = "mCurrentFocus=Window{4721c98 u0 Application Not Responding: com.google.android.apps.messaging}"
        self.assertTrue(controller_resumed(resumed))
        self.assertTrue(messages_anr_focused(messages))
        self.assertFalse(controller_focused(messages))
        self.assertFalse(messages_anr_focused(messages.replace("com.google.android.apps.messaging", "com.hebi.dualtouch")))
        self.assertFalse(messages_anr_focused(messages.replace("messaging}", "messaging.fake}")))

    def test_controller_focus_requires_exact_app_activity(self):
        from capture_evidence import controller_focused, controller_resumed
        self.assertTrue(controller_focused("mCurrentFocus=Window{abc u0 com.hebi.dualtouch/com.hebi.dualtouch.MainActivity}"))
        self.assertTrue(controller_focused("mCurrentFocus=Window{abc u0 com.hebi.dualtouch/.SettingsActivity}"))
        self.assertFalse(controller_focused("mCurrentFocus=Window{abc u0 com.android.settings/.Settings}"))
        self.assertFalse(controller_resumed("topResumedActivity=ActivityRecord{abc u0 com.hebi.dualtouch.fake/.MainActivity t8}"))

    def test_focus_uses_activity_only_when_window_metadata_is_missing(self):
        from capture_evidence import controller_focus_verified
        activity = (
            "    topResumedActivity=ActivityRecord{5bf37a2 u0 com.hebi.dualtouch/.MainActivity t11}\n"
            "  mCurrentFocus=Window{d60d653 u0 com.hebi.dualtouch/com.hebi.dualtouch.MainActivity}"
        )
        self.assertTrue(controller_focus_verified("WINDOW MANAGER WINDOWS (dumpsys window windows)", activity))
        self.assertTrue(controller_focus_verified(activity, activity))
        self.assertFalse(controller_focus_verified("mCurrentFocus=null", activity))
        self.assertFalse(controller_focus_verified(
            "mCurrentFocus=Window{abc u0 com.android.settings/.Settings}", activity))
        self.assertFalse(controller_focus_verified(
            activity, activity.replace("u0 com.hebi.dualtouch/.MainActivity", "u0 com.android.settings/.Settings")))
        self.assertFalse(controller_focus_verified("", ""))
        self.assertFalse(controller_focus_verified("", activity.splitlines()[0]))

    def test_conflicting_focus_observations_are_rejected(self):
        from capture_evidence import controller_focus_verified
        resumed = "topResumedActivity=ActivityRecord{abc u0 com.hebi.dualtouch/.SettingsActivity t8}"
        own = "mCurrentFocus=Window{def u0 com.hebi.dualtouch/.SettingsActivity}"
        other = "mCurrentFocus=Window{ghi u0 Application Not Responding: com.google.android.apps.messaging}"
        self.assertFalse(controller_focus_verified(own, resumed + "\n" + other))
        self.assertFalse(controller_focus_verified(own + "\n" + other, resumed + "\n" + own))


if __name__ == "__main__":
    unittest.main()
