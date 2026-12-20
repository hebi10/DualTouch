import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from local_split_touch import guest_contact, release_wait, verify_expiry_pixels


class ExpiryNoticeTest(unittest.TestCase):
    def test_new_action_label_must_be_visible_in_the_full_expiry_notice(self):
        with tempfile.TemporaryDirectory() as directory:
            frame = Path(directory) / "session-ended.png"
            frame.write_bytes(b"captured frame")
            evidence = frame.with_name("expiry-ocr.json")
            # Substitute only Windows OCR, leaving the actual frame contract in place.
            with patch("local_split_touch.subprocess.check_output", return_value=(
                "20초가 끝났습니다. 계속하려면 플로팅 버튼에서\n연결 후 실행을 누르세요."
            )):
                verify_expiry_pixels(frame)
            self.assertIs(json.loads(evidence.read_text(encoding="utf-8"))["whitespace_normalized_match"], True)
            for stale in ("20초가 끝났습니다.", "20초가 끝났습니다. 계속하려면 플로팅 버튼에서 실행하세요."):
                with patch("local_split_touch.subprocess.check_output", return_value=stale):
                    with self.assertRaises(RuntimeError):
                        verify_expiry_pixels(frame)
                self.assertIs(json.loads(evidence.read_text(encoding="utf-8"))["whitespace_normalized_match"], False)


class GuestContactTest(unittest.TestCase):
    def test_round_trip_counts_toward_press(self):
        self.assertAlmostEqual(release_wait(5.0, 5.020), 0.055)
        self.assertEqual(release_wait(5.0, 5.100), 0)
        self.assertEqual(release_wait(5.0, 5.490), 0)

    def test_guest_timing_distinguishes_long_contact_from_delivery_timeout(self):
        for duration, is_short in [(101100, True), (500000, True), (641300, False)]:
            lines = ("[  345.000000] EV_ABS ABS_MT_TRACKING_ID 00000101\n"
                     f"[  345.{duration:06}] EV_ABS ABS_MT_TRACKING_ID ffffffff\n")
            stats = guest_contact(lines)
            self.assertEqual(stats["guest_press_us"], duration)
            self.assertEqual(stats["short_contact"], is_short)
            self.assertEqual(stats["tracking_presses"], 1)
            self.assertEqual(stats["tracking_releases"], 1)

    def test_missing_out_of_order_and_multiple_contacts_are_not_proof(self):
        down = "[ 120.000000] EV_ABS ABS_MT_TRACKING_ID 00000003\n"
        up = "[ 120.099999] EV_ABS ABS_MT_TRACKING_ID ffffffff\n"
        for sample in ("", down, up + down, down + down + up, down + up + down + up, down + "SYN_DROPPED\n" + up):
            self.assertFalse(guest_contact(sample)["short_contact"])
