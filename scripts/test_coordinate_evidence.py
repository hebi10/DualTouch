import unittest

from ci_coordinate_trial import verify_controls


class TrialEvidence(unittest.TestCase):
    def setUp(self):
        self.events = [{key: True} for key in (
            "declined_without_permission", "disclosure_reopened_and_end_visible",
            "actual_consent_dialog_tapped", "system_service_enabled_after_confirmation",
            "automatic_menu_return_verified", "unlimited_verified")]
        self.events += [dict(drag_id=index, mode="tap" if index == 5 else "delayed", before_release=False)
                        for index in range(1, 6)]
        self.events += [{"manual_stop_verified": True}, {"single_after_stop_verified": True}]

    def test_does_not_claim_live_or_physical_verification(self):
        result = verify_controls({"observations": self.events})
        self.assertFalse(result["physical_device_verified"])
        self.assertFalse(result["live_drag_supported"])
        self.assertEqual(result["both_before_release"], [False] * 4)

    def test_missing_or_reordered_proof_is_rejected(self):
        for i in range(len(self.events)):
            with self.assertRaises(RuntimeError):
                verify_controls({"observations": self.events[:i] + self.events[i + 1:]})
        with self.assertRaises(RuntimeError):
            verify_controls({"observations": self.events[::-1]})
