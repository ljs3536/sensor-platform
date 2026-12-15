"""진동 신호처리 핵심 수식: 필터, FFT, Welch PSD, SRSS 전력, FFT/IFFT 왕복 검증 (web_db/src/signal.py 이식)."""

from __future__ import annotations

import functools
from typing import Any

import numpy as np

G0 = 9806.65  # 1 g = 9806.65 mm/s^2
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
    """HPF, LPF, Notch를 주파수 영역에서 적용한다."""
    data = np.asarray(x, dtype=np.float64)
    if data.size < 2 or not (hpf or lpf or notch):
        return data.copy()
    bins = np.fft.rfftfreq(len(data), d=1.0 / fs)
    resp = np.ones_like(bins)
    if hpf:
        if not 0 < hp_cutoff < fs / 2.0:
            raise ValueError("HPF 컷오프는 Fs/2보다 작아야 합니다")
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
        sigma = notch_width / (2.0 * np.sqrt(2.0 * np.log(2.0)))
        resp *= 1.0 - np.exp(-0.5 * ((bins - notch_center) / sigma) ** 2)
    return np.fft.irfft(np.fft.rfft(data) * resp, n=len(data))


@functools.lru_cache(maxsize=64)
def _fft_window_cached(n: int, name: str, beta: float) -> np.ndarray:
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
        a = np.arange(n) * 2.0 * np.pi / max(1, n - 1)
        return 0.35875 - 0.48829 * np.cos(a) + 0.14128 * np.cos(2.0 * a) - 0.01168 * np.cos(3.0 * a)
    if name == "Flat Top":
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
    return _fft_window_cached(int(n), str(name), float(beta)).copy()


def window_correction_mode(value: Any) -> str:
    text = str(value or "").strip()
    return text if text in WINDOW_CORRECTIONS else DEFAULT_WINDOW_CORRECTION


def window_correction_ratio(w: np.ndarray, mode: str) -> float:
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
    if window_correction_mode(mode) == "보정 없음":
        return float(np.sqrt(np.mean(np.square(np.asarray(w, dtype=float)))))
    return 1.0


def srss_mode_text(mode: str) -> str:
    return "보정 없음" if window_correction_mode(mode) == "보정 없음" else "에너지 보정"


def fft_peak(
    x: Any,
    fs: float,
    window: str = "Blackman",
    window_size: int | None = None,
    beta: float = 8.6,
    correction: str = DEFAULT_WINDOW_CORRECTION,
) -> tuple[np.ndarray, np.ndarray]:
    arr = np.asarray(x, dtype=np.float64)
    n = len(arr) if window_size is None else min(len(arr), max(2, int(window_size)))
    if n < 2:
        return np.array([]), np.array([])
    offset = (len(arr) - n) // 2
    arr = arr[offset : offset + n]
    arr = arr - np.mean(arr)
    win = fft_window(n, window, beta)
    scale = float(win.sum())
    if scale <= 0:
        raise ValueError("FFT 창 함수 합계가 0입니다.")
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
    step = max(1, n - int(n * overlap / 100.0))
    total = np.zeros(n // 2 + 1)
    count = 0
    for start in range(0, len(x) - n + 1, step):
        if max_segments is not None and count >= max_segments:
            break
        z = x[start : start + n]
        z = z - np.mean(z)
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
    a = np.asarray(peak, dtype=float)
    w = np.asarray(window, dtype=float)
    if n < 2 or len(w) != n or len(a) != n // 2 + 1 or not np.all(np.isfinite(a)):
        raise ValueError("SRSS: FFT N/Window mismatch")
    den = n * float(np.sum(w * w))
    if den <= 0:
        raise ValueError("SRSS: invalid window")
    weights = np.full(len(a), 0.5)
    weights[0] = 0.0
    if n % 2 == 0:
        weights[-1] = 1.0
    return float(np.sum(weights * a * a) * float(np.sum(w)) ** 2 / den)


def fft_roundtrip_diagnostic(samples: Any, fs: float, gain: float | None = None) -> dict[str, Any]:
    x = np.asarray(samples, dtype=np.float64)
    fs = float(fs)
    if x.ndim != 1 or len(x) < 2 or fs <= 0 or not np.isfinite(fs) or not np.all(np.isfinite(x)):
        raise ValueError("유효한 RAW 샘플과 Fs가 필요합니다.")
    n = len(x)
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
    return (
        f"{label} | N={d['n']:,} / Fs={d['fs']:g} Hz | "
        f"IFFT {'PASS' if d['passed'] else 'FAIL'} | "
        f"최대 오차={d['max_error']:.3e} Count | RMS 오차={d['rms_error']:.3e} | "
        f"잔류 허수={d['imag_error']:.3e}"
    )


def rotating_candidates(freqs: Any, amps: Any, rpm: float, min_count: int = 2, max_count: int = 48):
    f = np.asarray(freqs)
    a = np.asarray(amps)
    if rpm <= 0 or len(f) < 5:
        return []
    peaks = np.where((a[1:-1] > a[:-2]) & (a[1:-1] >= a[2:]))[0] + 1
    if len(peaks) == 0:
        return []
    floor = np.median(a[a > 0]) if np.any(a > 0) else 0.0
    peaks = peaks[a[peaks] >= max(3.0 * floor, 0.015 * np.max(a))]
    peaks = peaks[np.argsort(a[peaks])[-120:]]
    df = float(np.median(np.diff(f)))
    rot = rpm / 60.0
    results = []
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
            score *= 1.0 if any(h == 1 for h, _ in matched) else 0.35
            score *= 1.0 + 0.18 * min(len(matched) - 1, 3)
            results.append((score, count, base, matched))
    return sorted(results, reverse=True)[:5]
