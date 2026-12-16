"""진동 신호처리 핵심 수치 연산 모듈 (주파수 필터·창함수·단측 FFT·Welch PSD·SRSS·IFFT 왕복 검증·회전 고조파).

역할 및 책임:
- 영위상(zero-phase) 주파수 영역 Butterworth HPF/LPF 및 Gaussian Notch 필터 적용(`spectral_filter`).
- 8종 FFT 창함수(`Rectangular`, `Hann`, `Hamming`, `Blackman`, `Blackman-Harris`, `Flat Top`, `Bartlett`, `Kaiser`)
  캐싱과 진폭/에너지 보정 계수 계산.
- 단측 진폭 스펙트럼(`fft_peak`), 오버랩 구간 평균 단측 Welch PSD(`welch_packet_psd`),
  Parseval 기반 축별 SRSS 전력(`srss_axis_power`), FFT/IFFT 복원 오차 진단(`fft_roundtrip_diagnostic`),
  회전체 RPM 기반 블레이드/기어 잇수 고조파 후보 탐색(`rotating_candidates`)을 제공한다.

주요 연동 대상:
- NumPy(`np.fft`), `app.analysis_curves`, `app.vibration_service`, `app.settings_schema`.
"""

from __future__ import annotations

import functools
from typing import Any

import numpy as np

G0 = 9806.65  # 표준 중력가속도: 1 g = 9806.65 mm/s^2 (가속도 -> 속도 적분 환산 상수)
FFT_WINDOWS = ("Rectangular", "Hann", "Hamming", "Blackman", "Blackman-Harris", "Flat Top", "Bartlett", "Kaiser")
WINDOW_CORRECTIONS = ("보정 없음", "진폭 보정", "에너지 보정")
DEFAULT_WINDOW_CORRECTION = "진폭 보정"
PSD_SEGMENTS = ("전체", "8192", "4096", "2048", "1024", "512", "256", "128")


def spectral_filter(
    x: Any,
    fs: float,
    *,
    hpf: bool = False,
    hp_cutoff: float = 10.0,
    hp_order: int = 4,
    lpf: bool = False,
    lp_cutoff: float | None = 3000.0,
    lp_order: int = 4,
    notch: bool = False,
    notch_center: float = 975.0,
    notch_width: float = 20.0,
) -> np.ndarray:
    """주파수 영역 실수 마스크 곱셈(rfft -> 응답 곱 -> irfft)으로 영위상 HPF/LPF/Notch 필터를 적용한다.

    Args:
        x: 1차원 시계열 샘플 배열.
        fs: 샘플링 주파수(Hz).
        hpf / hp_cutoff / hp_order: Butterworth 크기 응답 고역통과 필터 활성화·차단주파수(Hz)·차수.
        lpf / lp_cutoff / lp_order: Butterworth 크기 응답 저역통과 필터(`lp_cutoff=None`이면 우회).
        notch / notch_center / notch_width: 반치폭(FWHM) 기준 가우시안 노치 필터 중심주파수·폭(Hz).

    Returns:
        원본과 동일한 길이의 필터링된 `float64` 시계열 배열.
    """
    data = np.asarray(x, dtype=np.float64)
    if data.size < 2 or not (hpf or lpf or notch):
        return data.copy()
    bins = np.fft.rfftfreq(len(data), d=1.0 / fs)
    resp = np.ones_like(bins)
    if hpf:
        if not 0 < hp_cutoff < fs / 2.0:
            raise ValueError("HPF 컷오프는 Fs/2보다 작아야 합니다")
        # DC 성분(0 Hz)은 0으로 제거하고 양의 주파수에만 Butterworth 크기 응답 |H(f)|를 적용한다.
        p = np.zeros_like(bins)
        mask = bins > 0
        p[mask] = 1.0 / np.sqrt(1.0 + (hp_cutoff / bins[mask]) ** (2 * hp_order))
        resp *= p
    if lpf and lp_cutoff is not None:
        if not 0 < lp_cutoff < fs / 2.0:
            raise ValueError("LPF 컷오프는 Fs/2보다 작아야 합니다")
        resp *= 1.0 / np.sqrt(1.0 + (bins / lp_cutoff) ** (2 * lp_order))
    if notch:
        if not (0 < notch_center < fs / 2.0 and 0 < notch_width < fs / 2.0):
            raise ValueError("Notch 주파수/폭은 0~Fs/2 안으로 설정하세요")
        # 반치폭(FWHM = notch_width)을 가우시안 표준편차 sigma로 환산해 중심 주파수를 감쇠한다.
        sigma = notch_width / (2.0 * np.sqrt(2.0 * np.log(2.0)))
        resp *= 1.0 - np.exp(-0.5 * ((bins - notch_center) / sigma) ** 2)
    return np.fft.irfft(np.fft.rfft(data) * resp, n=len(data))


@functools.lru_cache(maxsize=64)
def _fft_window_cached(n: int, name: str, beta: float) -> np.ndarray:
    """지정 길이(`n`)·이름·Kaiser `beta`에 해당하는 창함수 가중치 배열을 계산하고 LRU 캐시한다."""
    if name == "Rectangular":
        return np.ones(n)
    if name == "Hamming":
        return np.hamming(n)
    if name == "Blackman":
        return np.blackman(n)
    if name == "Bartlett":
        return np.bartlett(n)
    if name == "Kaiser":
        return np.kaiser(n, beta)
    if name == "Blackman-Harris":
        # 4-term 최소 사이드로브 Blackman-Harris 코사인 합 계수
        a = np.arange(n) * 2.0 * np.pi / max(1, n - 1)
        return 0.35875 - 0.48829 * np.cos(a) + 0.14128 * np.cos(2.0 * a) - 0.01168 * np.cos(3.0 * a)
    if name == "Flat Top":
        # 5-term 진폭 정확도 특화 Flat Top 코사인 합 계수
        a = np.arange(n) * 2.0 * np.pi / max(1, n - 1)
        return (
            0.21557895
            - 0.41663158 * np.cos(a)
            + 0.277263158 * np.cos(2.0 * a)
            - 0.083578947 * np.cos(3.0 * a)
            + 0.006947368 * np.cos(4.0 * a)
        )
    return np.hanning(n)


def fft_window(n: int, name: str = "Blackman", beta: float = 8.6) -> np.ndarray:
    """캐시된 FFT 창함수 배열의 복사본을 반환한다(호출자 변조 방지)."""
    return _fft_window_cached(int(n), str(name), float(beta)).copy()


def window_correction_mode(value: Any) -> str:
    """창함수 보정 모드 문자열을 허용값(`보정 없음`/`진폭 보정`/`에너지 보정`)으로 정규화한다."""
    text = str(value or "").strip()
    return text if text in WINDOW_CORRECTIONS else DEFAULT_WINDOW_CORRECTION


def window_correction_ratio(w: np.ndarray, mode: str) -> float:
    """진폭 보정(`1/Σw` 정규화) 대비 지정 보정 모드(`mode`)의 상대 배율을 계산한다.

    - `진폭 보정`(ACF, `C = N/Σw`): 이미 `1/Σw`로 나누므로 추가 배율 `1.0`.
    - `에너지 보정`(ECF, `C = √(N/Σw²)`): `Σw / √(N·Σw²)`.
    - `보정 없음`(`C = 1`): `Σw / N`을 곱해 `1/N` 정규화로 되돌린다.
    """
    w = np.asarray(w, dtype=float)
    if len(w) < 2:
        return 1.0
    gain = float(np.sum(w))
    m = window_correction_mode(mode)
    if m == "보정 없음":
        return gain / len(w)
    if m == "에너지 보정":
        return gain / np.sqrt(len(w) * float(np.sum(w * w)))
    return 1.0


def window_correction_label(w: np.ndarray, mode: str) -> str:
    """UI 표시용 창함수 보정계수 수식 및 배율 문자열(예: `C=N/Σw = ×2.3810 (N=4096)`)을 만든다."""
    w = np.asarray(w, dtype=float)
    n = len(w)
    if n < 2:
        return "보정계수: 데이터 대기"
    m = window_correction_mode(mode)
    if m == "보정 없음":
        formula, factor = "C=1", 1.0
    elif m == "에너지 보정":
        formula, factor = "C=√(N/Σw²)", 1.0 / np.sqrt(np.mean(w * w))
    else:
        formula, factor = "C=N/Σw", 1.0 / np.mean(w)
    if not (np.isfinite(factor) and factor > 0):
        return "보정계수: 유효하지 않은 Window"
    return f"{formula} = ×{factor:.4f} (N={n})"


def srss_window_ratio(w: np.ndarray, mode: str) -> float:
    """SRSS 전력 계산 시 창 보정 모드에 따른 진폭 비율(`보정 없음`일 때 `√(mean(w²))`, 그 외 `1.0`)을 반환한다."""
    if window_correction_mode(mode) == "보정 없음":
        return float(np.sqrt(np.mean(np.square(np.asarray(w, dtype=float)))))
    return 1.0


def srss_mode_text(mode: str) -> str:
    """SRSS 결과 라벨에 표시할 보정 모드 문구(`보정 없음` 또는 `에너지 보정`)를 반환한다."""
    return "보정 없음" if window_correction_mode(mode) == "보정 없음" else "에너지 보정"


def fft_peak(
    x: Any,
    fs: float,
    window: str = "Blackman",
    window_size: int | None = None,
    beta: float = 8.6,
    correction: str = DEFAULT_WINDOW_CORRECTION,
) -> tuple[np.ndarray, np.ndarray]:
    """중앙 절단 + DC 평균 제거 + 창함수 적용 후 단측 FFT Peak 진폭 스펙트럼을 계산한다.

    Args:
        x: 입력 시계열(Count 또는 물리 단위).
        fs: 샘플링 주파수(Hz).
        window: 창함수 이름(`FFT_WINDOWS` 중 하나).
        window_size: FFT 구간 길이 N(`None`이면 전체 샘플 사용, 지정 시 중앙 구간 슬라이스).
        beta: Kaiser 창 형상 파라미터.
        correction: 창 보정 모드(`보정 없음`, `진폭 보정`, `에너지 보정`).

    Returns:
        `(주파수 Hz 배열, 단측 Peak 진폭 배열)` 튜플.
    """
    arr = np.asarray(x, dtype=np.float64)
    n = len(arr) if window_size is None else min(len(arr), max(2, int(window_size)))
    if n < 2:
        return np.array([]), np.array([])
    # window_size < len(arr)이면 신호 중앙 구간을 추출하고 DC 성분을 제거한다.
    offset = (len(arr) - n) // 2
    arr = arr[offset : offset + n]
    arr = arr - np.mean(arr)
    win = fft_window(n, window, beta)
    scale = float(win.sum())
    if scale <= 0:
        raise ValueError("FFT 창 함수 합계가 0입니다.")
    # 단측 스펙트럼 변환(양의 주파수 2배); DC(0번)와 짝수 N의 Nyquist(마지막)는 1배로 복원한다.
    mag = 2.0 * np.abs(np.fft.rfft(arr * win)) / scale * window_correction_ratio(win, correction)
    mag[0] /= 2.0
    if n % 2 == 0:
        mag[-1] /= 2.0
    return np.fft.rfftfreq(n, d=1.0 / fs), mag


def welch_packet_psd(
    samples: Any,
    fs: float,
    window: str = "Blackman",
    segment: int | None = None,
    overlap: float = 50.0,
    beta: float = 8.6,
    max_segments: int | None = None,
) -> tuple[np.ndarray, np.ndarray, int]:
    """단일 패킷에 대해 오버랩 구간 평균 단측 Welch PSD(unit²/Hz)를 계산한다.

    각 세그먼트마다 평균(DC)을 제거한 뒤 창함수를 곱해 `|RFFT(z*w)|² / (fs * Σw²)`로 정규화하고,
    단측 전력 보존을 위해 내부 주파수 빈(DC·Nyquist 제외)에 2를 곱해 평균한다.

    Args:
        samples: 입력 1차원 시계열 샘플 배열.
        fs: 샘플링 주파수(Hz).
        window: 창함수 이름.
        segment: 세그먼트 길이 N(`None`이면 패킷 전체를 1개 세그먼트로 사용).
        overlap: 세그먼트 간 겹침 비율(0 <= overlap < 100, %).
        beta: Kaiser 창 파라미터.
        max_segments: 최대 누적 세그먼트 수 제한(다중 패킷 목표 구간 제어용).

    Returns:
        `(주파수 Hz 배열, 평균 단측 PSD 밀도 배열[unit²/Hz], 실제 사용 구간 수)` 튜플.
    """
    x = np.asarray(samples, dtype=float)
    n = len(x) if segment is None else int(segment)
    if not np.isfinite(fs) or fs <= 0 or n < 2 or n > len(x):
        raise ValueError("PSD 구간 N은 2 이상, 패킷 샘플 수 이하여야 합니다.")
    if not np.isfinite(overlap) or not 0 <= overlap < 100:
        raise ValueError("Overlap은 0 이상 100 미만이어야 합니다.")
    w = fft_window(n, window, beta)
    power = float(np.dot(w, w))
    if power <= 0 or not np.isfinite(power):
        raise ValueError("PSD Window 에너지 오류")
    # 오버랩 비율로부터 홉(이동) 샘플 수를 산출한다.
    step = max(1, n - int(n * overlap / 100.0))
    total = np.zeros(n // 2 + 1)
    count = 0
    for start in range(0, len(x) - n + 1, step):
        if max_segments is not None and count >= max_segments:
            break
        z = x[start : start + n]
        z = z - np.mean(z)
        # 단측 PSD 밀도 정규화: |X(f)|² / (Fs * Σw²)
        p = np.abs(np.fft.rfft(z * w)) ** 2 / (fs * power)
        if n % 2 == 0:
            p[1:-1] *= 2.0
        else:
            p[1:] *= 2.0
        total += p
        count += 1
    if count == 0:
        raise ValueError("PSD 구간을 하나도 쓰지 못했습니다.")
    return np.fft.rfftfreq(n, 1.0 / fs), total / count, count


def srss_axis_power(peak: Any, n: int, window: np.ndarray) -> float:
    """단측 FFT Peak 진폭 배열에서 Parseval 정리 기반 단일 축 평균제곱 전력(RMS²)을 계산한다.

    DC(0 Hz)는 제외하고, 일반 양의 주파수 빈에는 0.5(Peak² -> RMS²), 짝수 N의 Nyquist 빈에는 1.0 가중치를 적용하며,
    창함수 진폭 보정(`Σw`)에서 에너지 보정(`N·Σw²`)으로 환산한다.
    """
    a = np.asarray(peak, dtype=float)
    w = np.asarray(window, dtype=float)
    if n < 2 or len(w) != n or len(a) != n // 2 + 1 or not np.all(np.isfinite(a)):
        raise ValueError("SRSS: FFT N/Window mismatch")
    den = n * float(np.sum(w * w))
    if den <= 0:
        raise ValueError("SRSS: invalid window")
    # Peak 진폭을 RMS 전력으로 변환(DC 제외, 양의 주파수 1/2, Nyquist 1.0) 후 에너지 정규화한다.
    weights = np.full(len(a), 0.5)
    weights[0] = 0.0
    if n % 2 == 0:
        weights[-1] = 1.0
    return float(np.sum(weights * a * a) * float(np.sum(w)) ** 2 / den)


def fft_roundtrip_diagnostic(samples: Any, fs: float, gain: float | None = None) -> dict[str, Any]:
    """원시 샘플에 대해 복소수 FFT -> IFFT 왕복 복원 정확도를 검증한다(fft-check 전용).

    평균 제거·창함수·물리단위 보정 없이 순수 수치 변환 오차(최대 오차, RMS 오차, 잔류 허수)와
    양측/단측 스펙트럼을 함께 반환한다.
    """
    x = np.asarray(samples, dtype=np.float64)
    fs = float(fs)
    if x.ndim != 1 or len(x) < 2 or fs <= 0 or not np.isfinite(fs) or not np.all(np.isfinite(x)):
        raise ValueError("유효한 RAW 샘플과 Fs가 필요합니다.")
    n = len(x)
    # 복소수 FFT 후 곧바로 IFFT로 복원하여 수치 가역성을 검증한다.
    spectrum = np.fft.fft(x)
    reconstructed = np.fft.ifft(spectrum)
    f = np.fft.fftshift(np.fft.fftfreq(n, d=1.0 / fs))
    shifted = np.fft.fftshift(spectrum)
    g = float(n if gain is None else gain)
    if not np.isfinite(g) or g <= 0:
        raise ValueError("FFT 정규화 분모 오류")
    single_f = np.fft.rfftfreq(n, d=1.0 / fs)
    single_mag = np.abs(spectrum[: n // 2 + 1]) / g
    if n % 2 == 0:
        single_mag[1:-1] *= 2.0
    else:
        single_mag[1:] *= 2.0
    err = reconstructed.real - x
    return {
        "t": np.arange(n) / fs,
        "x": x,
        "f": f,
        "magnitude": np.abs(shifted) / g,
        "single_f": single_f,
        "single_magnitude": single_mag,
        "restored": reconstructed.real,
        "error": err,
        "max_error": float(np.max(np.abs(err))),
        "rms_error": float(np.sqrt(np.mean(err ** 2))),
        "imag_error": float(np.max(np.abs(reconstructed.imag))),
        "passed": bool(np.allclose(reconstructed.real, x, rtol=1e-10, atol=1e-8)),
        "gain": g,
        "fs": fs,
        "n": n,
    }


def fft_diagnostic_text(d: dict[str, Any], label: str) -> str:
    """`fft_roundtrip_diagnostic` 결과를 요약 진단 문자열로 포맷한다."""
    return (
        f"{label} | N={d['n']:,} / Fs={d['fs']:g} Hz | "
        f"IFFT {'PASS' if d['passed'] else 'FAIL'} | "
        f"최대 오차={d['max_error']:.3e} Count | RMS 오차={d['rms_error']:.3e} | "
        f"잔류 허수={d['imag_error']:.3e}"
    )


def rotating_candidates(freqs: Any, amps: Any, rpm: float, min_count: int = 2, max_count: int = 48):
    """회전 속도(RPM)와 FFT 피크를 대조해 블레이드/기어 잇수(차수 `count`) 상위 5개 후보를 점수화한다.

    Args:
        freqs: FFT 주파수 배열(Hz).
        amps: FFT 진폭 배열.
        rpm: 축 회전 속도(RPM, `rot = rpm / 60` Hz).
        min_count / max_count: 탐색할 부품 개수(회전 차수) 범위(기본 2~48).

    Returns:
        점수 내림차순 상위 5개 `(score, count, base_hz, matched_harmonics)` 튜플 리스트.
    """
    f = np.asarray(freqs)
    a = np.asarray(amps)
    if rpm <= 0 or len(f) < 5:
        return []
    # 지역 극대 피크를 추출하고 노이즈 플로어(중앙값의 3배 또는 최대 진폭의 1.5%) 이상 상위 120개만 유지한다.
    peaks = np.where((a[1:-1] > a[:-2]) & (a[1:-1] >= a[2:]))[0] + 1
    if len(peaks) == 0:
        return []
    floor = np.median(a[a > 0]) if np.any(a > 0) else 0.0
    peaks = peaks[a[peaks] >= max(3.0 * floor, 0.015 * np.max(a))]
    peaks = peaks[np.argsort(a[peaks])[-120:]]
    df = float(np.median(np.diff(f)))
    rot = rpm / 60.0
    results = []
    # 각 후보 부품 수(count)에 대해 기본 주파수(base = rot * count)와 최대 5차 고조파 일치도를 합산한다.
    for count in range(min_count, max_count + 1):
        base = rot * count
        if base >= f[-1] - df:
            continue
        score = 0.0
        matched = []
        for h in range(1, min(5, int(f[-1] // base)) + 1):
            target = base * h
            tol = max(1.5 * df, 0.015 * target)
            idx = peaks[np.abs(f[peaks] - target) <= tol]
            if len(idx) == 0:
                continue
            j = idx[np.argmax(a[idx])]
            ratio = float(a[j] / max(np.max(a), 1e-12))
            proximity = max(0.0, 1.0 - abs(f[j] - target) / tol)
            score += (ratio ** 0.5) * (0.5 + 0.5 * proximity) / (h ** 0.6)
            matched.append((h, round(float(f[j]), 2)))
        if matched:
            # 1차 기본 주파수 미일치 시 감점(0.35배), 다중 고조파 일치 시 가산점을 부여한다.
            score *= 1.0 if any(h == 1 for h, _ in matched) else 0.35
            score *= 1.0 + 0.18 * min(len(matched) - 1, 3)
            results.append((score, count, base, matched))
    return sorted(results, reverse=True)[:5]
