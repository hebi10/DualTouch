"""실물 Fold 수동 검사용 CSV 기록표. 기기 조작이나 QA 승인을 수행하지 않습니다."""
import argparse
import csv
from pathlib import Path


HEADER = ["시도", "방향", "묶음", "항목", "순번", "원본증가", "복제증가", "원본오위치", "복제오위치", "확인"]
CHECKS = ("검색", "방향승인", "실행", "첫탭", "민감화면", "키보드", "긴급중지", "20초만료")
SPLITS = {"좌우": ("좌→우", "우→좌"), "상하": ("상→하", "하→상")}
STATUS = {"": "미확인", "0": "실패", "1": "정상"}


def template(attempt, directions):
    yield HEADER
    for direction in directions:
        for check in CHECKS:
            yield [attempt, direction, "-", check, "-", "-", "-", "-", "-", ""]
        for group, target in enumerate(("중앙", "중앙", "좌상", "우상", "좌하", "우하"), 1):
            for index in range(1, 6):
                yield [attempt, direction, str(group), target, str(index), "", "", "", "", "-"]


def validate(rows):
    if len(rows) < 2 or rows[0] != HEADER or len(rows[1]) != len(HEADER):
        raise ValueError("CSV 머리글과 첫 기록을 확인하세요.")
    attempt, first = rows[1][:2]
    directions = next((pair for pair in SPLITS.values() if pair[0] == first), None)
    if attempt not in ("최초", "재시도") or not directions:
        raise ValueError("2행의 시도와 방향을 확인하세요.")
    expected = list(template(attempt, directions))
    if len(rows) != len(expected):
        raise ValueError("기록표 행이 추가되거나 빠졌습니다.")
    groups = {d: [] for d in directions}
    for line, (row, fixed) in enumerate(zip(rows[1:], expected[1:]), 2):
        if len(row) != len(HEADER) or any(a and a != b for a, b in zip(fixed, row)):
            raise ValueError(f"{line}행의 고정 칸과 순서를 확인하세요.")
        if row[3] in CHECKS:
            if row[-1] not in STATUS:
                raise ValueError(f"{line}행의 확인은 1, 0 또는 빈칸이어야 합니다.")
        elif any(row[5:9]):
            if not all(s.isascii() and s.isdigit() for s in row[5:9]):
                raise ValueError(f"{line}행의 네 칸 모두 0 이상의 정수로 입력하세요.")
            direct, replica, wrong_direct, wrong_replica = map(int, row[5:9])
            if wrong_direct > direct or wrong_replica > replica:
                raise ValueError(f"{line}행의 오위치 횟수가 증가량보다 큽니다.")
        groups[row[1]].append(row)
    return groups.values()


def report(rows):
    checks = {r[3]: STATUS[r[-1]] for r in rows if r[3] in CHECKS}
    taps = [list(map(int, r[5:9])) for r in rows if r[2] != "-" and any(r[5:9])]
    both = taps.count([1, 1, 0, 0])
    print(f"{rows[0][0]} {rows[0][1]} 기록={len(taps)}/30 양쪽정확={both}/30")
    print("  " + " ".join(f"{key}={value}" for key, value in checks.items()))
    for i, side in enumerate(("원본", "복제")):
        exact = sum(t[i] == 1 and t[i + 2] == 0 for t in taps)
        missed = sum(t[i] == 0 for t in taps)
        duplicate = sum(t[i] > 1 for t in taps)
        wrong = sum(t[i + 2] > 0 for t in taps)
        print(f"  {side} 정확={exact} 누락={missed} 중복={duplicate} 오위치={wrong}")
    return both == 30 and all(value == "정상" for value in checks.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True, dest="command")
    init = commands.add_parser("init", help="빈 기록표 만들기")
    init.add_argument("path", type=Path)
    init.add_argument("--split", choices=SPLITS, default="좌우")
    init.add_argument("--retry", action="store_true", help="재시도 표로 표시")
    check = commands.add_parser("check", help="수동 기록 집계")
    check.add_argument("path", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "check":
            with args.path.open(encoding="utf-8-sig", newline="") as stream:
                groups = validate(list(csv.reader(stream, strict=True)))
            results = [report(rows) for rows in groups]
            return 0 if all(results) else 1
        args.path.parent.mkdir(parents=True, exist_ok=True)
        with args.path.open("x", encoding="utf-8-sig", newline="") as stream:
            csv.writer(stream).writerows(template("재시도" if args.retry else "최초", SPLITS[args.split]))
    except FileExistsError:
        parser.error("기존 기록은 덮어쓸 수 없습니다. 새 파일명을 지정하세요.")
    except (csv.Error, UnicodeError):
        parser.error("UTF-8 CSV 형식을 확인하세요.")
    except ValueError as error:
        parser.error(str(error))
    except OSError:
        parser.error("기록표 파일을 열 수 없습니다.")


if __name__ == "__main__":
    raise SystemExit(main())
