"""현장 상태 판정 정답 파일 생성기 (Phase B: Python site_watch → Java SiteWatchScheduler 교차 검증).

Python `evaluate_sensor_state`로 여러 입력 조합의 판정 결과를 만들어
`backend-spring/src/test/resources/golden/site_watch_cases.json`에 저장한다.
Java `SiteStateEvaluatorTest`가 같은 입력으로 같은 결과(kind/state/link/alarm)가 나오는지 확인한다.

    cd sensor-compute-ai && python -m tests.make_site_watch_golden

판정 규칙을 바꿀 때는 Python·Java를 같이 고치고 이 파일을 다시 만든다(Phase D4에서 Python 쪽 삭제 후에는 Java가 기준).
"""

from __future__ import annotations

import json
import random
from datetime import datetime, timedelta
from pathlib import Path

try:
    import pymysql  # noqa: F401
except ImportError:  # 로컬 PC에 DB 드라이버가 없어도 판정 함수만 쓰므로 테스트와 같은 방식으로 대체한다.
    from tests import test_phase2  # noqa: F401  (pymysql 대체 모듈 등록)

from app.workers.site_watch_worker import evaluate_sensor_state  # noqa: E402

NOW = datetime(2026, 12, 15, 10, 0, 0)
OUT = Path(__file__).resolve().parents[2] / "backend-spring" / "src" / "test" / "resources" / "golden" / "site_watch_cases.json"


def _fmt(dt: datetime) -> str:
    return dt.strftime("%Y-%m-%d %H:%M:%S.") + f"{dt.microsecond // 1000:03d}"


def _recent(rng: random.Random, kind: str) -> list[list[str]]:
    """최근 패킷 시각 목록(오래된 → 최신). 종류별 묶음 규칙(ADXL 3축, 초음파 2초)을 골고루 건드린다."""
    shape = rng.choice(["none", "adxl", "adxl_partial", "ultra", "piezo", "mixed", "few"])
    period = rng.choice([30, 60, 90, 120, 300, 600])
    count = rng.randint(1, 12)
    start = NOW - timedelta(seconds=period * count + rng.randint(0, 400))
    out: list[list[str]] = []
    if shape == "none":
        return out
    for i in range(count):
        base = start + timedelta(seconds=period * i + rng.choice([0, 0, 1.5, -2.25]))
        if shape in ("adxl", "adxl_partial"):
            axes = ["X", "Y", "Z"] if shape == "adxl" else rng.choice([["X", "Y"], ["Y", "Z"], ["X"], ["Z", "X"], ["X", "Y", "Z"]])
            for j, ax in enumerate(axes):
                out.append([_fmt(base + timedelta(milliseconds=400 * j)), rng.choice(["ADXL", "adxl"]), ax])
        elif shape == "ultra":
            for j in range(rng.randint(1, 3)):
                out.append([_fmt(base + timedelta(milliseconds=rng.choice([500, 1500, 2500]) * j)), "ULTRASONIC", ""])
        elif shape == "piezo":
            out.append([_fmt(base), "PIEZO", ""])
        elif shape == "few":
            out.append([_fmt(base), kind or "PIEZO", ""])
        else:
            out.append([_fmt(base), rng.choice(["ADXL", "PIEZO", "ULTRASONIC"]), rng.choice(["X", "Y", "Z", ""])])
    # 일부는 순서를 섞어 정렬 처리도 확인한다.
    if rng.random() < 0.3:
        rng.shuffle(out)
    return out


def _case(rng: random.Random, idx: int) -> dict:
    kind = rng.choice(["ADXL", "PIEZO", "ULTRASONIC", "", "adxl", " ultrasonic "])
    config = rng.choice([
        {},
        {"SENSING_PERIOD": "60"},
        {"SENSING_PERIOD": 300},
        {"SENSING_PERIOD": "abc"},
        {"SENSING_PERIOD": 0},
        {"MODE": 0, "SENSING_PERIOD": "60"},
        {"MODE": 2},
        {"MODE": "2"},
        {"MODE": 1, "SENSING_PERIOD": 120},
        {"SENSORTYPE": "0"},
        {"SENSORTYPE": 1, "SENSING_PERIOD": 60},
        {"SENSORTYPE": "2"},
        {"SENSORTYPE": 3, "SENSING_PERIOD": 600},
        {"SENSORTYPE": "4", "SENSING_PERIOD": "90"},
    ])
    age = rng.choice([None, 0, 5, 59.5, 60, 89.999, 90, 90.001, 120, 149, 150, 151, 200, 400, 700, 1300, 5000, -3])
    limit = rng.choice([None, 4.5, 2.0, 7.1, 0, -1])
    good, caution = rng.choice([(None, None), (1.0, 2.0), (2.0, 1.0), (0.5, 9.0), (1.2, None)])
    vibe = rng.choice([None, 0.3, 1.39, 1.4, 1.5, 2.8, 3.0, 4.49, 4.5, 6.0])
    ai_score = rng.choice([None, 0.001, 0.8])
    ai_anomaly = rng.choice([None, True, False])
    row = {
        "mac": f"aa:bb:{idx:04x}",
        "display_name": f"센서{idx}",
        "last_sensor": kind,
        "last_at": None if age is None else _fmt(NOW - timedelta(seconds=age)),
        "config_payload": json.dumps(config, ensure_ascii=False),
        "limit_mm_s": limit,
        "good_mm_s": good,
        "caution_mm_s": caution,
        "vibe_srss_mms": vibe,
        "ai_score": ai_score,
        "ai_anomaly": ai_anomaly,
        "recent_times": _recent(rng, kind.strip().upper()),
    }
    receiver_on = rng.random() > 0.1
    res = evaluate_sensor_state(dict(row, recent_times=[tuple(t) for t in row["recent_times"]]), receiver_on, NOW)
    return {"input": row, "receiverOn": receiver_on, "expected": res}


def main() -> None:
    rng = random.Random(20261216)
    cases = [_case(rng, i) for i in range(600)]
    OUT.parent.mkdir(parents=True, exist_ok=True)
    payload = {"now": _fmt(NOW), "cases": cases}
    OUT.write_text(json.dumps(payload, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    states: dict[str, int] = {}
    links: dict[str, int] = {}
    for c in cases:
        states[c["expected"]["state"]] = states.get(c["expected"]["state"], 0) + 1
        links[c["expected"]["link"]] = links.get(c["expected"]["link"], 0) + 1
    print(f"wrote {len(cases)} cases -> {OUT}")
    print("state:", dict(sorted(states.items())))
    print("link:", dict(sorted(links.items())))


if __name__ == "__main__":
    main()
