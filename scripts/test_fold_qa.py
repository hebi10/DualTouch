"""Exercise the manual Fold worksheet using only synthetic counts."""
import csv
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class FoldQaTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "fold.csv"

    def cli(self, command, *options, expected=0):
        result = subprocess.run(
            [sys.executable, "-B", "-X", "utf8", Path(__file__).with_name("fold_qa.py"),
             command, self.path, *options], capture_output=True, encoding="utf-8")
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result.stdout + result.stderr

    def read(self):
        with self.path.open(encoding="utf-8-sig", newline="") as stream:
            return list(csv.reader(stream))

    def write(self, rows):
        with self.path.open("w", encoding="utf-8-sig", newline="") as stream:
            csv.writer(stream).writerows(rows)

    def change_cell(self, rows, row, column, value):
        altered = [r.copy() for r in rows]
        altered[row][column] = value
        self.write(altered)

    def complete(self, *options):
        self.cli("init", *options)
        rows = self.read()
        for row in rows[1:]:
            if row[2] == "-":
                row[-1] = "1"
            else:
                row[5:9] = ["1", "1", "0", "0"]
        return rows

    def test_init_provides_six_groups_of_five_empty_trials_per_direction(self):
        self.cli("init")
        _, *rows = self.read()
        self.assertEqual(len(rows), 76)
        for direction in ("좌→우", "우→좌"):
            selected = [r for r in rows if r[:2] == ["최초", direction]]
            self.assertEqual([r[3] for r in selected if r[-1] == ""], ["검색", "방향승인", "실행", "첫탭", "민감화면", "키보드", "긴급중지", "20초만료"])
            for group, target in enumerate(("중앙", "중앙", "좌상", "우상", "좌하", "우하"), 1):
                taps = [r for r in selected if r[2] == str(group)]
                self.assertEqual([r[3:9] for r in taps], [[target, str(i), "", "", "", ""] for i in range(1, 6)])

    def test_vertical_retry_is_labeled_and_cannot_replace_a_first_attempt(self):
        self.path = self.path.parent / "qa" / "first.csv"
        self.cli("init")
        first = self.path.read_bytes()
        self.cli("init", "--retry", expected=2)
        self.assertEqual(first, self.path.read_bytes())
        self.path = self.path.with_name("retry.csv")
        self.cli("init", "--split", "상하", "--retry")
        self.assertEqual({tuple(r[:2]) for r in self.read()[1:]},
                         {("재시도", "상→하"), ("재시도", "하→상")})

    def test_check_reports_each_direction_of_a_complete_retry_separately(self):
        self.write(self.complete("--split", "상하", "--retry"))
        output = self.cli("check")
        for direction in ("상→하", "하→상"):
            self.assertIn(f"재시도 {direction} 기록=30/30 양쪽정확=30/30", output)
        self.assertEqual(output.count("긴급중지=정상"), 2)
        self.assertEqual(output.count("20초만료=정상"), 2)

    def test_wrong_location_and_duplicates_can_coexist_without_masking_a_miss(self):
        rows = self.complete()
        rows[9][5:9] = ["0", "2", "0", "1"]
        rows[10][5:9] = ["1", "1", "1", "0"]
        rows[11][5:9] = ["3", "0", "0", "0"]
        self.write(rows)
        output = self.cli("check", expected=1)
        self.assertIn("최초 좌→우 기록=30/30 양쪽정확=27/30", output)
        self.assertIn("원본 정확=27 누락=1 중복=1 오위치=1", output)
        self.assertIn("복제 정확=28 누락=1 중복=1 오위치=1", output)
        self.assertIn("최초 우→좌 기록=30/30 양쪽정확=30/30", output)

    def test_unattempted_taps_after_connection_failure_are_not_misses(self):
        self.cli("init")
        rows = self.read()
        rows[2][-1] = "0"
        self.write(rows)
        output = self.cli("check", expected=1)
        self.assertIn("기록=0/30", output)
        self.assertIn("방향승인=실패 실행=미확인 첫탭=미확인", output)
        self.assertIn("긴급중지=미확인 20초만료=미확인", output)
        self.assertNotIn("누락=30", output)

    def test_failed_or_unverified_safety_check_alone_is_reported(self):
        rows = self.complete()
        for index, value in ((5, "0"), (6, ""), (7, "0"), (8, "0"), (7, ""), (8, "")):
            with self.subTest(check=rows[index][3], value=value):
                rows[index][-1] = value
                self.write(rows)
                output = self.cli("check", expected=1)
                self.assertIn(rows[index][3] + ("=실패" if value else "=미확인"), output)
                rows[index][-1] = "1"

    def test_invalid_counts_and_partly_filled_taps_are_rejected_without_echoing(self):
        rows = self.complete()
        for row, column, value in ((9, 5, "-1"), (9, 6, "1.0"), (9, 7, "2"), (9, 8, "2"),
                                   (9, 6, ""), (2, 9, "2"), (1, 9, "private-text")):
            with self.subTest(row=row, column=column, value=value):
                self.change_cell(rows, row, column, value)
                output = self.cli("check", expected=2)
                self.assertIn(f"{row + 1}행", output)
                self.assertNotIn("private-text", output)

    def test_mixed_attempts_duplicate_or_missing_rows_and_changed_targets_are_rejected(self):
        rows = self.complete()
        for altered in ([], rows[:-1], rows + [rows[4]], rows[:4] + rows[5:6] + rows[5:]):
            with self.subTest(length=len(altered)):
                self.write(altered)
                self.cli("check", expected=2)
        for row, column, value in ((0, 0, "표"), (1, 1, "private-text"), (40, 0, "재시도"),
                                   (40, 1, "좌→우"), (4, 3, "좌상")):
            with self.subTest(row=row, column=column):
                self.change_cell(rows, row, column, value)
                self.assertNotIn("private-text", self.cli("check", expected=2))


if __name__ == "__main__":
    unittest.main()
