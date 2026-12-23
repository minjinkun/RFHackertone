"""Aggregate signal shape only. No address, payload, channel decoding or attribution."""

import numpy as np
from scipy.fft import fft, fftshift

IQ_NAMES = (
    "occupied90",
    "effective_bins",
    "entropy",
    "crest_db",
    "time_iqr_db",
    "tail_db",
    "middle_jump_db",
)
SPEC_NAMES = (
    "spread",
    "peak",
    "trough",
    "row_var",
    "col_var",
    "row_edge",
    "col_edge",
    "col_peak",
    "col_std",
    "tail",
)
SPS = 1_920_000


def spectrum(iq, sps=SPS):
    """One contiguous two-second capture. 15 kHz bins at the NIST sample rate."""
    if sps != SPS or iq.shape != (2 * sps,) or not np.iscomplexobj(iq) or not np.isfinite(iq).all():
        raise ValueError("expected 2 s complex IQ at 1.92 MS/s")
    tiles = iq.reshape(2000, 15, 128)
    power = np.square(np.abs(fft(tiles, axis=-1)))
    density = fftshift(power.mean(axis=(0, 1), dtype=np.float64))
    energy = power.mean(axis=(1, 2), dtype=np.float64)
    if not np.isfinite(energy).all() or (energy <= 0).any() or (density <= 0).any():
        raise ValueError("empty or invalid power")
    db = 10 * np.log10(energy)
    q25, med, q75, q99 = np.percentile(db, [25, 50, 75, 99])
    p = density / density.sum()
    lo, hi = np.searchsorted(np.cumsum(p), [0.05, 0.95])
    return [
        (1 + hi - lo) / len(p),
        1 / (len(p) * (p @ p)),
        -(p @ np.log(p)) / np.log(len(p)),
        10 * np.log10(p.max() / np.median(p)),
        q75 - q25,
        q99 - med,
        abs(np.median(db[1000:]) - np.median(db[:1000])),
    ]


def spectrogram(frame):
    """Summarize five adjacent 6 ms tiles together, never across two parent frames."""
    if frame.shape != (224, 224, 5) or not np.isfinite(frame).all():
        raise ValueError("expected five finite spectrogram tiles")
    per_column = frame.mean(axis=0)
    return [
        frame.std(),
        frame.max(),
        frame.min(),
        frame.mean(axis=1).std(),
        per_column.std(),
        np.abs(np.diff(frame, axis=0)).mean(),
        np.abs(np.diff(frame, axis=1)).mean(),
        per_column.max(),
        frame.std(axis=0).std(),
        np.quantile(frame, 0.995),
    ]
