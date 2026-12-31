import hashlib
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import call, patch

import local_split_touch as split
from local_split_touch import guest_contact, release_wait, verify_expiry_pixels


class ApkVerificationTest(unittest.TestCase):
    data = b"test APK contents"
    digest = hashlib.sha256(data).hexdigest()
    path = "/data/app/~~A_B==/com.hebi.dualtouch-A2==/base.apk"

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.apk = Path(folder.name) / "app-debug.apk"
        self.apk.write_bytes(self.data)
        self.pause = self.enterContext(patch("local_split_touch.time.sleep"))
        self.adb = self.enterContext(patch("local_split_touch.adb"))
        self.paths = self.enterContext(patch("local_split_touch.installed_path"))

    def verify(self):
        return split.install_verified_apk(split.APP, self.apk)

    def test_late_path_and_truncated_readback_do_not_repeat_install(self):
        self.paths.side_effect = [None, None, self.path, self.path]
        self.adb.side_effect = [b"Success", b"17", f"{self.digest}  {self.path}\n".encode(),
                                self.data[:8], self.data]
        self.assertEqual(self.verify(), self.digest)
        self.assertEqual(self.adb.call_args_list, [
            call("install", "-r", self.apk.resolve(), timeout=100),
            call("shell", "stat", "-c", "%s", self.path),
            call("shell", "sha256sum", self.path),
            call("exec-out", "cat", self.path), call("exec-out", "cat", self.path),
        ])
        self.assertEqual(self.pause.call_count, 2)

    def test_missing_path_is_bounded(self):
        self.paths.return_value = None
        with self.assertRaisesRegex(RuntimeError, "path unavailable"):
            self.verify()
        self.adb.assert_called_once()
        self.assertEqual(self.paths.call_count, 6)

    def test_wrong_device_file_fails_immediately(self):
        for size, digest, message in ((18, self.digest, "size mismatch"), (17, "0" * 64, "SHA-256 mismatch"),
                                      (17, "bad", "Invalid installed APK")):
            with self.subTest(message=message):
                self.adb.reset_mock()
                self.paths.side_effect = [None, self.path]
                self.adb.side_effect = [b"Success", str(size).encode(), f"{digest}  {self.path}".encode()]
                with self.assertRaisesRegex(RuntimeError, message):
                    self.verify()
                self.assertEqual(self.adb.call_count, 3)
                self.pause.assert_not_called()

    def test_corrupt_or_oversized_readback_must_not_be_retried(self):
        self.paths.return_value = self.path
        for bad in (b"?", b"?" * len(self.data), self.data + b"?"):
            with self.subTest(length=len(bad)):
                self.adb.side_effect = [b"17", f"{self.digest}  {self.path}".encode(), bad]
                with self.assertRaisesRegex(RuntimeError, "readback differs"):
                    self.verify()
                self.pause.assert_not_called()

    def test_truncation_is_bounded_and_path_changes_fail_closed(self):
        self.paths.return_value = self.path
        self.adb.side_effect = [b"17", f"{self.digest}  {self.path}".encode(), b"", b"te", b"test"]
        with self.assertRaisesRegex(RuntimeError, "truncated APK readback"):
            self.verify()
        self.assertEqual(self.pause.call_count, 2)
        self.paths.side_effect = [self.path, None]
        self.adb.side_effect = [b"17", f"{self.digest}  {self.path}".encode(), self.data]
        with self.assertRaisesRegex(RuntimeError, "changed during verification"):
            self.verify()


class ApkPathTest(unittest.TestCase):
    @patch("local_split_touch.subprocess.run")
    def test_only_one_application_base_apk_is_allowed(self, run):
        path = ApkVerificationTest.path
        run.return_value = subprocess.CompletedProcess([], 1, b"", b"")
        self.assertIsNone(split.installed_path(split.APP))
        run.return_value = subprocess.CompletedProcess([], 0, f"package:{path}\n".encode(), b"")
        self.assertEqual(split.installed_path(split.APP), path)
        for output in (f"package:{path}\npackage:{path}", "package:/data/app/../base.apk",
                       f"package:{path} invalid", "package:/sdcard/base.apk"):
            run.return_value = subprocess.CompletedProcess([], 0, output.encode(), b"")
            with self.assertRaises(RuntimeError):
                split.installed_path(split.APP)
        run.return_value = subprocess.CompletedProcess([], 1, b"", b"device unavailable")
        with self.assertRaises(subprocess.CalledProcessError):
            split.installed_path(split.APP)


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
