"""진동(ADXL·PIEZO) 및 초음파(ULTRASONIC) 분석 API 오케스트레이션 및 매시간 통계 계산 서비스.

역할 및 책임:
- `POST /internal/compute/vibration` : DB 패킷 묶음 조회 -> RAW/FFT/Welch PSD/SRSS/gN 또는 IFFT 왕복 검증.
- `POST /internal/compute/vibration-history` : 세트(MEMS)/패킷(PIEZO)별 독립 Welch PSD 속도 RMS(mm/s) 시간 이력.
- `POST /internal/compute/vibration-export` : CSV 4종 + 설정 JSON ZIP 생성 및 Base64 인코딩.
- `POST /internal/compute/vibration-frame` : 수신 모니터·`fft-check`용 HEX 프레임 직접 계산(DB 순단 시 기본값 폴백).
- `POST /internal/compute/ultrasonic` : 초음파 패킷 디코드 -> 크기(M) 및 추정 dB SPL 스펙트럼 패킹.
- `compute_adxl_set_stats` / `compute_piezo_packet_stats` : 통계 워커(`StatsWorker`)용 `stat_profile` 기반
  ISO 20816-3 SRSS 속도 RMS(mm/s) 및 가속도 통계 산출.

주요 연동 대상:
- `app.main`, `app.analysis_curves`, `app.signal_proc`, `app.mems`, `app.ultrasonic_db`,
  `app.limits`, `app.decode`, `app.view_pack`, `app.workers.stats_worker`, MariaDB, NumPy.
"""

from __future__ import annotations

import base64
import copy
import math
from datetime import datetime
from typing import Any, Callable

import numpy as np

from app import analysis_curves as ac
from app import limits, mems, signal_proc as sp, ultrasonic_db
from app.decode import decode_ultrasonic_hex, decode_vibration_hex, group_adxl_complete_sets
from app.view_pack import envelope_index, pack_pair, take

PIEZO_RAW_UNITS = ("자동 (g/mg/µg)", "Count", "mV", "g", "mg", "µg")
PIEZO_FFT_UNITS = ("자동 (g RMS)", "Count Peak", "mV Peak", "g Peak", "g RMS", "mm/s RMS")
PIEZO_WINDOWS = ("Blackman", "Hann", "Hamming", "Rectangular")
ADXL_RAW_UNITS = ("자동 (g/mg/µg)", "Count", "g", "mg", "µg")
ADXL_FFT_UNITS = ("자동 (g RMS)", "Count Peak", "g Peak", "g RMS", "mm/s RMS")

DEFAULT_STAT_FILTERS = {
    "hpf": {"on": True, "hz": 10.0, "order": 4},
    "lpf": {"on": True, "hz": 1000.0, "order": 4},
    "notch": {"on": False, "hz": 975.0, "width": 20.0},
}
DEFAULT_STAT_PSD = {"segment": "전체", "overlap": 50.0, "target": 30}
DEFAULT_STAT_PIEZO = {"vmax": 3.89, "amax": 4096.0, "sensitivity": 100.0}

FFT_CHECK_NOTE = (
    "① 입력 -> ② 양측 FFT -> ③ 단측 FFT | "
    "② 복소수 FFT -> ④ IFFT 복원 · 평균 제거/SRSS/물리단위 보정은 검증 제외"
)


def _flag(value: Any, default: bool = False) -> bool:
    """다양한 불리언/문자열 입력(`'0'`, `'false'`, `'off'` 등)을 bool로 정규화한다."""
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() not in {"0", "false", "off", "no", ""}


def _num(value: Any, default: float) -> float:
    """유한한 실수로 파싱하고 실패하거나 NaN/Inf이면 `default`를 반환한다."""
    try:
        n = float(value)
        return n if np.isfinite(n) else float(default)
    except (TypeError, ValueError):
        return float(default)


def _merge(base: dict[str, Any], raw: dict[str, Any] | None) -> dict[str, Any]:
    """중첩 옵션 딕셔너리 `base` 위에 사용자 입력 `raw`를 재귀적으로 병합한 깊은 복사본을 반환한다."""
    if not isinstance(raw, dict):
        return copy.deepcopy(base)
    out = copy.deepcopy(base)
    for k, v in raw.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _merge(out[k], v)
        else:
            out[k] = v
    return out


def _filter_block(hpf_hz: float, lpf_hz: float) -> dict[str, Any]:
    """센서별 기본 필터 블록(HPF/LPF/Notch, 기본 OFF, LPF 자동 Fs/2)을 생성한다."""
    return {
        "HPF": {"raw": False, "fft": False, "freq": hpf_hz, "extra": 4},
        "LPF": {"raw": False, "fft": False, "freq": lpf_hz, "extra": 4, "auto": True},
        "Notch": {"raw": False, "fft": False, "freq": 975.0, "extra": 20.0},
    }


def default_analysis_options(db: Any | None = None) -> dict[str, Any]:
    """분석 화면의 기본 옵션 구조(PIEZO·ADXL·PSD·FFT 평균·현재 DB 저장 MEMS 보정)를 반환한다."""
    return {
        "fft_log_x": False,
        "fft_log_y": False,
        "fft_avg": False,
        "fft_avg_count": "16",
        "psd": {"on": False, "segment": "전체", "overlap": 50.0, "target": 30},
        "piezo": {
            "raw_unit": PIEZO_RAW_UNITS[0],
            "fft_unit": PIEZO_FFT_UNITS[0],
            "vmax": 3.89,
            "amax": 4096.0,
            "sensitivity": 100.0,
            "window": "Blackman",
            "window_correction": sp.DEFAULT_WINDOW_CORRECTION,
            "window_n": "전체",
            "filters": _filter_block(10.0, 3000.0),
        },
        "adxl": {
            "axes": {"X": True, "Y": True, "Z": True, "gN": True, "SRSS": True},
            "raw_unit": ADXL_RAW_UNITS[0],
            "fft_unit": ADXL_FFT_UNITS[0],
            "g_per_lsb": mems.load_mems_g_per_lsb(db),
            "window": "Blackman",
            "window_correction": sp.DEFAULT_WINDOW_CORRECTION,
            "window_n": "전체",
            "beta": 8.6,
            "filters": _filter_block(10.0, 1000.0),
            "correction": mems.load_mems_correction(db),
            "rpm": 1800.0,
            "rot_axis": "X",
            "rot_type": "미지정",
        },
    }


def resolve_options(raw: dict[str, Any] | None, db: Any | None = None) -> dict[str, Any]:
    """사용자 요청 옵션을 현재 DB 기준 기본 분석 옵션과 병합해 완성된 옵션 딕셔너리를 반환한다."""
    return _merge(default_analysis_options(db), raw)


def _filter_kwargs(filters: dict[str, Any] | None, kind: str) -> dict[str, Any]:
    """옵션의 `filters` 블록에서 RAW 또는 FFT 단계용 `spectral_filter` 키워드 인자를 추출한다."""
    filters = filters or {}
    hpf = filters.get("HPF") or {}
    lpf = filters.get("LPF") or {}
    notch = filters.get("Notch") or {}
    field = "raw" if kind == "RAW" else "fft"
    return {
        "hpf": _flag(hpf.get(field)),
        "hp_cutoff": _num(hpf.get("freq"), 10.0),
        "hp_order": max(1, int(_num(hpf.get("extra"), 4))),
        "lpf": _flag(lpf.get(field)),
        "lp_cutoff": None if _flag(lpf.get("auto")) else _num(lpf.get("freq"), 3000.0),
        "lp_order": max(1, int(_num(lpf.get("extra"), 4))),
        "notch": _flag(notch.get(field)),
        "notch_center": _num(notch.get("freq"), 975.0),
        "notch_width": _num(notch.get("extra"), 20.0),
    }


def _window_n(value: Any) -> int | None:
    """FFT 창 길이 N 문자열(`'전체'`/`'0'` -> `None`, 숫자 -> 2 이상 정수)을 파싱한다."""
    text = str(value or "전체").strip()
    if text in {"", "전체", "0"}:
        return None
    count = int(float(text))
    if count < 2:
        raise ValueError("FFT Window N은 2 이상이어야 합니다")
    return count


def _scaled_unit(values: list[np.ndarray], suffix: str) -> tuple[float, str]:
    """최대 절댓값 크기에 따라 `g`/`mg`/`µg` 자동 스케일 배율과 단위 라벨을 선택한다."""
    finite = []
    for item in values:
        data = np.asarray(item, dtype=np.float64)
        if data.size and np.any(np.isfinite(data)):
            finite.append(float(np.max(np.abs(data[np.isfinite(data)]))))
    maxval = max(finite) if finite else 0.0
    if maxval < 0.001:
        return 1e6, "µg" + suffix
    if maxval < 1.0:
        return 1e3, "mg" + suffix
    return 1.0, "g" + suffix


def _decimate_xy(x_values: np.ndarray, y_values: np.ndarray, limit: int = 160) -> tuple[list[float], list[float]]:
    """`fft-check` 미리보기 차트용으로 (X, Y) 쌍을 균일 간격 최대 `limit`개 내로 솎아낸다."""
    x_data = np.asarray(x_values, dtype=np.float64)
    y_data = np.asarray(y_values, dtype=np.float64)
    count = min(x_data.size, y_data.size)
    if count == 0:
        return [], []
    step = max(1, int(np.ceil(count / float(limit))))
    index = np.arange(0, count, step)
    if int(index[-1]) != count - 1:
        index = np.append(index, count - 1)
    return [float(v) for v in x_data[index]], [float(v) for v in y_data[index]]


def fft_check_frames(records: list[tuple[str, np.ndarray, float]], title: str = "") -> dict[str, Any]:
    """각 축 원시 파형 `(label, samples, fs)` 목록에 대해 FFT -> IFFT 왕복 검증 결과를 생성한다."""
    axes_out = []
    for label, samples, fs in records:
        diag = sp.fft_roundtrip_diagnostic(samples, fs)
        two_f, two_y = _decimate_xy(diag["f"], diag["magnitude"])
        one_f, one_y = _decimate_xy(diag["single_f"], diag["single_magnitude"])
        axes_out.append({
            "label": str(label),
            "passed": bool(diag["passed"]),
            "max_error": float(diag["max_error"]),
            "rms_error": float(diag["rms_error"]),
            "imag_error": float(diag["imag_error"]),
            "n": int(diag["n"]),
            "fs": float(diag["fs"]),
            "text": sp.fft_diagnostic_text(diag, str(label)),
            "two_sided": {"f": two_f, "y": two_y},
            "single_sided": {"f": one_f, "y": one_y},
        })
    if not axes_out:
        return {"ok": False, "passed": None, "title": title, "note": FFT_CHECK_NOTE, "message": "선택된 RAW 데이터가 없습니다.", "axes": []}
    passed = all(item["passed"] for item in axes_out)
    return {
        "ok": True,
        "passed": passed,
        "title": title,
        "note": FFT_CHECK_NOTE,
        "message": "IFFT PASS" if passed else "IFFT FAIL",
        "axes": axes_out,
    }


def _compute_psd_axis(
    sensor: str,
    samples: np.ndarray,
    fs: float,
    options: dict[str, Any],
    unit: str,
    *,
    max_segments: int | None = None,
) -> tuple[np.ndarray, np.ndarray, int]:
    """통계 워커용 단일 축 Welch PSD 계산(필터 -> Welch PSD -> 물리단위/MEMS 보정 -> 선택적 속도 적분).

    주파수 축이 `frequency_divisor`로 축소되면 `∫P(f)df` 에너지 보존을 위해 PSD 밀도에 `frequency_divisor`를 곱한다.
    """
    psd_opt = options.get("psd") or {}
    seg_text = str(psd_opt.get("segment") or "전체").strip()
    if seg_text not in sp.PSD_SEGMENTS:
        raise ValueError(f"PSD 구간 N 오류: {seg_text}")
    segment = None if seg_text == "전체" else int(seg_text)
    overlap = _num(psd_opt.get("overlap"), 50.0)
    block = options["piezo"] if sensor == "PIEZO" else options["adxl"]
    window = str(block.get("window") or "Blackman").strip()
    if window not in sp.FFT_WINDOWS:
        window = "Blackman"
    beta = _num(block.get("beta"), 8.6) if sensor == "ADXL" else 8.6

    # DC 평균 제거 후 FFT 필터를 적용하고 Welch 구간 평균 PSD(Count²/Hz)를 계산한다.
    src = sp.spectral_filter(samples - np.mean(samples), fs, **_filter_kwargs(block.get("filters"), "FFT"))
    freq, power, used = sp.welch_packet_psd(src, fs, window, segment, overlap, beta, max_segments=max_segments)

    if sensor == "PIEZO":
        # PIEZO: Count -> mV (1000*Vmax/Amax) -> g (/sensitivity) 환산 후 제곱해 PSD 밀도에 반영한다.
        if unit != "Count":
            scale = 1000.0 * _num(block.get("vmax"), 3.89) / _num(block.get("amax"), 4096.0)
            if unit != "mV":
                scale /= _num(block.get("sensitivity"), 100.0)
            power = power * (scale ** 2)
    else:
        # ADXL(MEMS): Count -> g 스케일 후 감도·주파수 보정을 적용하고 주파수 축소분만큼 밀도를 보전한다.
        if unit != "Count":
            scale = _num(block.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
            power = power * (scale ** 2)
        corr = mems.validate_mems_correction(block.get("correction"))
        freq, amp = mems.corrected_mems_fft(freq, np.sqrt(power), corr, apply_sensitivity=(unit != "Count"))
        power = amp ** 2
        if corr["frequency_enabled"]:
            power = power * corr["frequency_divisor"]

    # 속도 PSD[(mm/s)²/Hz] 변환: 주파수 영역 적분 Pv(f) = Pa(f) * (G0 / (2πf))² (DC 제외)
    if unit == "mm/s":
        pos = freq > 0
        vel = np.zeros_like(power)
        vel[pos] = power[pos] * (sp.G0 / (2.0 * np.pi * freq[pos])) ** 2
        power = vel
    return np.asarray(freq, dtype=np.float64), np.asarray(power, dtype=np.float64), int(used)


def _limit_lookup(db: Any | None) -> Callable[[str], float]:
    """장치별 SRSS 한계(mm/s). DB가 없거나 순단이면 기본 4.5."""
    cache: dict[str, float] = {}

    def look(device: str) -> float:
        key = str(device or "").strip().upper()
        if key in cache:
            return cache[key]
        value = limits.ZONE_LIMIT_DEFAULT
        if db is not None and key:
            try:
                row = db.get_srss_limit_row(key)
                if row is not None and row.get("limit_mm_s"):
                    value = float(row["limit_mm_s"])
            except Exception:  # noqa: BLE001 - DB 순단이면 기본값으로 계속 그린다
                value = limits.ZONE_LIMIT_DEFAULT
        cache[key] = value
        return value

    return look


def compute_vibration_from_frames(
    sensor_type: str,
    frames: list[dict[str, Any]],
    options_raw: dict[str, Any] | None = None,
    *,
    mode: str = "curves",
    device: str = "",
    db: Any | None = None,
) -> dict[str, Any]:
    """수신 프레임(HEX)으로 RAW/FFT/PSD/SRSS/gN 또는 IFFT 검증을 계산한다.

    db가 있으면 저장된 MEMS 보정·g/LSB·장치별 SRSS 한계를 쓴다(읽기 실패 시 공장 기본값으로 계속).
    """
    sensor = "PIEZO" if str(sensor_type or "").upper() == "PIEZO" else "ADXL"
    options = resolve_options(options_raw, db=db)
    packet = ac.packet_from_frames(sensor, frames)
    waves = {k: v for k, v in packet.items() if isinstance(v, ac.Wave)}
    if not waves:
        raise ValueError("계산할 진동 프레임이 없습니다.")
    if mode in ("fft_check", "ifft"):
        return fft_check_frames([(axis, w.raw, w.fs) for axis, w in waves.items()], title=device or sensor)
    return ac.curves(sensor, [packet], 0, options, device=device, limit_for=_limit_lookup(db))


def _load_packets(db: Any, groups: list[list[int]]) -> tuple[str, str, list[dict[str, Any]]]:
    """packetIds 묶음(세트 또는 패킷 하나) 목록 → (센서, MAC, 패킷 목록). 순서는 요청 순서 그대로."""
    flat = sorted({int(i) for g in groups for i in g})
    rows = db.fetch_packets_by_ids(flat)
    if not rows:
        raise ValueError("요청한 packetIds에 해당하는 패킷이 없습니다.")
    by_id = {int(r["id"]): r for r in rows}
    sensor_type = str(by_id.get(int(groups[0][0]), rows[0])["sensor_type"]).upper()
    if sensor_type not in ("PIEZO", "ADXL"):
        raise ValueError(f"진동 패킷이 아닙니다: {sensor_type}")
    device = str(by_id.get(int(groups[0][0]), rows[0])["mac"])
    packets = []
    for number, group in enumerate(groups, start=1):
        grp_rows = [by_id[int(i)] for i in group if int(i) in by_id]
        grp_rows = [r for r in grp_rows if str(r["sensor_type"]).upper() == sensor_type and str(r["mac"]) == device]
        if not grp_rows:
            packets.append({"_meta": {"received_at": "", "no": number, "ids": [int(i) for i in group]}})
            continue
        packets.append(ac.packet_from_rows(sensor_type, grp_rows, no=number))
    return sensor_type, device, packets


def _groups_of(packet_ids: list[int] | None, groups: list[list[int]] | None) -> list[list[int]]:
    """`groups` 또는 단일 `packet_ids` 입력을 2차원 `list[list[int]]` 형태로 정규화한다."""
    clean = [[int(i) for i in g] for g in (groups or []) if g]
    if clean:
        return clean
    ids = [int(i) for i in (packet_ids or [])]
    if not ids:
        raise ValueError("packetIds 또는 groups가 필요합니다.")
    return [ids]


def compute_vibration_packets(
    db: Any,
    packet_ids: list[int] | None,
    options_raw: dict[str, Any] | None = None,
    *,
    mode: str = "curves",
    groups: list[list[int]] | None = None,
    index: int = 0,
) -> dict[str, Any]:
    """분석 화면 계산. groups = 화면 목록 순서의 세트/패킷 묶음(평균·PSD 누적 범위), index = 지금 묶음."""
    grp = _groups_of(packet_ids, groups)
    index = max(0, min(len(grp) - 1, int(index)))
    if mode in ("fft_check", "ifft"):
        grp = [grp[index]]
        index = 0
    sensor_type, device, packets = _load_packets(db, grp)
    options = resolve_options(options_raw, db=db)
    if mode in ("fft_check", "ifft"):
        recs = [(k, v.raw, v.fs) for k, v in packets[0].items() if isinstance(v, ac.Wave)]
        result = fft_check_frames(recs, title=device)
    else:
        result = ac.curves(sensor_type, packets, index, options, device=device, limit_for=_limit_lookup(db))
    result["packetIds"] = [i for i in (packets[index].get("_meta") or {}).get("ids") or [] if i is not None]
    result["mac"] = device
    return result


def compute_velocity_history(db: Any, groups: list[list[int]], options_raw: dict[str, Any] | None = None) -> dict[str, Any]:
    """DB에서 패킷 묶음을 로드해 세트/패킷별 독립 Welch PSD 속도 RMS(mm/s) 시간 이력을 계산한다."""
    sensor_type, device, packets = _load_packets(db, _groups_of(None, groups))
    options = resolve_options(options_raw, db=db)
    out = ac.velocity_history(sensor_type, packets, options, device=device, limit_for=_limit_lookup(db))
    out["mac"] = device
    return out


def compute_analysis_export(db: Any, groups: list[list[int]], options_raw: dict[str, Any] | None = None) -> dict[str, Any]:
    """선택된 진동 패킷 묶음의 분석 결과(CSV 4종 + 설정 JSON)를 ZIP으로 압축해 Base64 응답으로 반환한다."""
    sensor_type, device, packets = _load_packets(db, _groups_of(None, groups))
    options = resolve_options(options_raw, db=db)
    data, meta = ac.export_zip(sensor_type, packets, options, device=device, limit_for=_limit_lookup(db))
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    meta.update(
        mac=device,
        sensorType=sensor_type,
        filename=f"analysis_{sensor_type.lower()}_{device}_{stamp}.zip",
        contentBase64=base64.b64encode(data).decode("ascii"),
        size=len(data),
    )
    return meta


def compute_ultrasonic_packets(db: Any, packet_ids: list[int]) -> dict[str, Any]:
    """초음파 패킷 ID 목록을 디코드해 크기(M)·추정 dB SPL·피크 정보를 그래프용 JSON으로 반환한다."""
    rows = db.fetch_packets_by_ids(packet_ids)
    if not rows:
        raise ValueError("요청한 packetIds에 해당하는 패킷이 없습니다.")
    db_cfg = ultrasonic_db.load_config(db)
    formula = ultrasonic_db.describe(db_cfg)
    items = []
    for row in rows:
        amp, freq, meta = decode_ultrasonic_hex(row["sensor_data_hex"])
        level = ultrasonic_db.to_db_spl(freq, amp, db_cfg)
        idx = envelope_index(amp)
        # NaN/Inf dB 빈은 JSON null(None)로 직렬화한다.
        db_spl = [None if not np.isfinite(v) else round(float(v), 6) for v in level[idx]]
        peak_i = int(np.argmax(amp)) if amp.size else 0
        items.append({
            "packetId": int(row["id"]),
            "mac": str(row["mac"]),
            "receivedAt": str(row["received_at"]),
            "freqKhz": take(freq, idx, x_axis=True),
            "magnitude": take(amp, idx),
            "dbSpl": db_spl,
            "dbLabel": ultrasonic_db.UNIT_LABEL,
            "dbFormula": formula,
            "info": (
                f"시작 {meta['minKhz']} kHz / 간격 {meta['intervalHz']} Hz / 320 bins"
                f" | peak {freq[peak_i]:.3f} kHz : {amp[peak_i]:.6g}"
            ),
        })
    return {"items": items, "dbFormula": formula}


# ---------------- 매시간 진동 통계용 (stat_profile 기반) ----------------
def default_stat_profile_settings(db: Any | None = None) -> dict[str, Any]:
    """초기 진동 통계 프로파일(`stat_profile`) 생성 시 사용할 기본 설정 딕셔너리를 반환한다."""
    return {
        "g_per_lsb": mems.load_mems_g_per_lsb(db),
        "correction": mems.load_mems_correction(db),
        "filters": copy.deepcopy(DEFAULT_STAT_FILTERS),
        "window": {"name": "Blackman", "beta": 8.6},
        "psd": dict(DEFAULT_STAT_PSD),
        "piezo": dict(DEFAULT_STAT_PIEZO),
    }


def _stat_options_for_fs(settings: dict[str, Any], fs: float) -> dict[str, Any]:
    """`stat_profile` 설정을 패킷의 실제 `Fs`에 맞춰 분석 옵션 구조로 변환한다.

    컷오프 주파수가 Nyquist(`Fs/2`) 이상인 필터(예: 저속 Fs에서 LPF 1000 Hz)는 자동 비활성화해
    필터 예외 없이 안전하게 통계를 계산하도록 보호한다.
    """
    options = default_analysis_options(db=None)
    f = settings.get("filters") or DEFAULT_STAT_FILTERS
    nyquist = fs / 2.0

    def usable(key: str, cutoff: float, extra: float = 0.0) -> bool:
        item = f.get(key) or {}
        if not item.get("on"):
            return False
        return 0.0 < cutoff - extra and cutoff + extra < nyquist

    hpf_hz = float((f.get("hpf") or {}).get("hz", 10.0))
    lpf_hz = float((f.get("lpf") or {}).get("hz", 1000.0))
    notch_hz = float((f.get("notch") or {}).get("hz", 975.0))
    notch_w = float((f.get("notch") or {}).get("width", 20.0))

    hpf_on = usable("hpf", hpf_hz)
    lpf_on = usable("lpf", lpf_hz)
    notch_on = usable("notch", notch_hz, notch_w / 2.0)

    flt = {
        "HPF": {"raw": False, "fft": hpf_on, "freq": hpf_hz, "extra": int((f.get("hpf") or {}).get("order", 4))},
        "LPF": {"raw": False, "fft": lpf_on, "freq": lpf_hz, "extra": int((f.get("lpf") or {}).get("order", 4)), "auto": not lpf_on},
        "Notch": {"raw": False, "fft": notch_on, "freq": notch_hz, "extra": notch_w},
    }
    win = settings.get("window") or {"name": "Blackman", "beta": 8.6}
    options["adxl"]["filters"] = flt
    options["adxl"]["g_per_lsb"] = float(settings.get("g_per_lsb", mems.MEMS_DEFAULT_G_PER_LSB))
    options["adxl"]["correction"] = mems.validate_mems_correction(settings.get("correction"))
    options["adxl"]["window"] = str(win.get("name") or "Blackman")
    options["adxl"]["beta"] = float(win.get("beta", 8.6))

    options["piezo"]["filters"] = copy.deepcopy(flt)
    options["piezo"]["window"] = str(win.get("name") or "Blackman")
    options["piezo"].update(settings.get("piezo") or DEFAULT_STAT_PIEZO)
    options["psd"] = dict(settings.get("psd") or DEFAULT_STAT_PSD, on=True)
    return options


def compute_adxl_set_stats(axis_rows: dict[str, dict[str, Any]], settings: dict[str, Any]) -> dict[str, Any]:
    """완성된 X/Y/Z ADXL 1세트의 시간/PSD 가속도 통계(g) 및 3축 합성 SRSS 속도 RMS(mm/s)를 계산한다.

    각 축별로 Welch 가속도 PSD `Pa(f)` [g²/Hz]를 구한 뒤 주파수 적분으로
    `Pv(f) = Pa(f) * (G0 / (2πf))²` [(mm/s)²/Hz] -> `vRMS = √(ΣPv·Δf)`를 산출하고,
    3축 합성 `SRSS = √(vX² + vY² + vZ²)`를 계산한다.
    """
    rates, counts, a_time, a_psd = [], [], [], []
    v_rms: dict[str, float] = {}
    peak = 0.0
    g_per_lsb = float(settings.get("g_per_lsb", mems.MEMS_DEFAULT_G_PER_LSB))
    target = int((settings.get("psd") or DEFAULT_STAT_PSD).get("target", 30))

    for axis in ("X", "Y", "Z"):
        row = axis_rows[axis]
        raw, fs = decode_vibration_hex("ADXL", row["sensor_data_hex"], row.get("sample_rate"), num_samples=row.get("sample_count"))
        if raw.size < 2 or not math.isfinite(fs) or fs <= 0:
            raise ValueError(f"{axis}: 샘플/Fs 오류")
        opts = _stat_options_for_fs(settings, fs)
        rates.append(int(round(fs)))
        counts.append(int(raw.size))
        # 시간 영역 필터링 가속도(g)로 축별 RMS와 최대 피크를 산출한다.
        filtered = sp.spectral_filter(raw - np.mean(raw), fs, **_filter_kwargs(opts["adxl"]["filters"], "FFT"))
        grams = filtered * g_per_lsb
        a_time.append(float(np.sqrt(np.mean(np.square(grams)))))
        peak = max(peak, float(np.max(np.abs(grams))))
        # 가속도 PSD[g²/Hz]를 속도 PSD[(mm/s)²/Hz]로 적분해 축별 aRMS(g)와 vRMS(mm/s)를 계산한다.
        freq, acc, used = _compute_psd_axis("ADXL", raw, fs, opts, "g", max_segments=target)
        if used < 1 or len(freq) < 2:
            raise ValueError(f"{axis}: PSD 구간 부족")
        df = float(freq[1] - freq[0])
        vel = np.zeros_like(acc)
        pos = freq > 0
        vel[pos] = acc[pos] * (sp.G0 / (2.0 * np.pi * freq[pos])) ** 2
        a_psd.append(math.sqrt(max(0.0, float(np.sum(acc)) * df)))
        v_rms[axis] = math.sqrt(max(0.0, float(np.sum(vel)) * df))

    # 세 축의 샘플 수나 샘플링 주파수가 다르면 3축 합성 불가로 예외 처리한다.
    if len(set(rates)) != 1 or len(set(counts)) != 1:
        raise ValueError("X/Y/Z 샘플 수 또는 Fs 불일치")

    return {
        "sample_rate": rates[0],
        "sample_count": counts[0],
        "g_per_lsb": g_per_lsb,
        "rms": math.sqrt(sum(v * v for v in a_time)),
        "peak": peak,
        "srss": math.sqrt(sum(v * v for v in a_psd)),
        "srss_mms": math.sqrt(sum(v * v for v in v_rms.values())),
        "x_mms": v_rms["X"],
        "y_mms": v_rms["Y"],
        "z_mms": v_rms["Z"],
    }


def compute_piezo_packet_stats(row: dict[str, Any], settings: dict[str, Any]) -> dict[str, Any]:
    """단일 축 PIEZO 패킷 1건의 가속도(g RMS/Peak) 및 Welch PSD 속도 RMS(mm/s) 통계를 계산한다."""
    raw, fs = decode_vibration_hex(
        "PIEZO",
        row["sensor_data_hex"],
        row.get("sample_rate"),
        num_samples=row.get("sample_count"),
        new_protocol=bool(row.get("acq_status")),
    )
    if raw.size < 2 or not math.isfinite(fs) or fs <= 0:
        raise ValueError("PIEZO: 샘플/Fs 오류")
    opts = _stat_options_for_fs(settings, fs)
    p = settings.get("piezo") or DEFAULT_STAT_PIEZO
    # PIEZO Count -> g 환산 계수: (1000 * Vmax / Amax) [mV/Count] / sensitivity [mV/g]
    scale = 1000.0 * float(p["vmax"]) / float(p["amax"]) / float(p["sensitivity"])
    filtered = sp.spectral_filter(raw - np.mean(raw), fs, **_filter_kwargs(opts["piezo"]["filters"], "FFT"))
    grams = filtered * scale
    target = int((settings.get("psd") or DEFAULT_STAT_PSD).get("target", 30))
    freq, acc, used = _compute_psd_axis("PIEZO", raw, fs, opts, "g", max_segments=target)
    if used < 1 or len(freq) < 2:
        raise ValueError("PIEZO: PSD 구간 부족")
    df = float(freq[1] - freq[0])
    vel = np.zeros_like(acc)
    pos = freq > 0
    vel[pos] = acc[pos] * (sp.G0 / (2.0 * np.pi * freq[pos])) ** 2
    return {
        "sample_rate": int(round(fs)),
        "sample_count": int(raw.size),
        "g_per_lsb": scale,
        "rms": float(np.sqrt(np.mean(np.square(grams)))),
        "peak": float(np.max(np.abs(grams))),
        "srss": math.sqrt(max(0.0, float(np.sum(acc)) * df)),
        "srss_mms": math.sqrt(max(0.0, float(np.sum(vel)) * df)),
        "x_mms": None,
        "y_mms": None,
        "z_mms": None,
    }
