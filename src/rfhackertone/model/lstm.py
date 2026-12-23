"""Causal RF sequence reconstruction with a CPU LSTM autoencoder."""

from __future__ import annotations

from collections import deque

import numpy as np
import torch
from torch import nn

from .dataset import FEATURE_NAMES, FeatureRecord
from .detector import ScoreExplanation, percentiles, robust_scale

STEPS = 12
WIDTH = len(FEATURE_NAMES)
BATCH_SIZE = 256
EPOCHS = 12


def sequences(
    rows: list[FeatureRecord],
    history: dict[tuple[str, str, str], deque[FeatureRecord]] | None = None,
    *,
    stride: float = 1.0,
) -> np.ndarray:
    """Right-align real readings, with a separate validity bit for startup padding."""
    if history is None:
        history = {}
    result = np.zeros((len(rows), STEPS, WIDTH + 1))
    for i, row in enumerate(rows):
        key = (row.session_id, *row.channel_key)
        recent = history.setdefault(key, deque(maxlen=STEPS))
        if recent:
            gap = (row.timestamp - recent[-1].timestamp).total_seconds()
            if gap <= 0:
                raise ValueError("LSTM timestamps must increase per session and channel")
            if gap > 1.5 * stride:
                recent.clear()
        recent.append(row)
        result[i, -len(recent) :, :WIDTH] = [r.features for r in recent]
        result[i, -len(recent) :, WIDTH] = 1
    return result


class _Autoencoder(nn.Module):
    def __init__(self):
        super().__init__()
        self.encoder = nn.LSTM(WIDTH + 1, 24, batch_first=True)
        self.bottleneck = nn.Linear(24, 8)
        self.decoder = nn.LSTM(8, 24, batch_first=True)
        self.readout = nn.Linear(24, WIDTH)

    def forward(self, x):
        _, (hidden, _) = self.encoder(x)
        code = self.bottleneck(hidden[-1])
        decoded, _ = self.decoder(code[:, None, :].expand(-1, STEPS, -1))
        return self.readout(decoded)


class LSTMDetector:
    def __init__(self, random_state: int):
        self.seed = random_state
        self.losses: list[float] = []

    def _tensor(self, values):
        scaled = np.arcsinh((values[:, :, :WIDTH] - self.median) / self.scale)
        mask = values[:, :, WIDTH:]
        x = np.concatenate((scaled * mask, mask), axis=-1)
        return torch.as_tensor(x, dtype=torch.float32)

    def fit(self, training, calibration):
        # Count each observation once when estimating the scale, regardless of gaps.
        train = training[:, -1, :WIDTH]
        self.median = np.median(train, axis=0)
        self.scale = robust_scale(train, self.median)
        x = self._tensor(training)
        with torch.random.fork_rng(devices=[]):
            torch.random.default_generator.manual_seed(self.seed)
            self.network = _Autoencoder()
        rng = torch.Generator().manual_seed(self.seed)
        optimizer = torch.optim.Adam(self.network.parameters(), lr=0.003)
        self.losses = []
        for _ in range(EPOCHS):
            loss_sum = 0.0
            for indices in torch.randperm(len(x), generator=rng).split(BATCH_SIZE):
                batch = x[indices]
                mask = batch[:, :, WIDTH]
                error = nn.functional.smooth_l1_loss(
                    self.network(batch), batch[:, :, :WIDTH], reduction="none"
                ).mean(dim=2)
                # Reconstruct the sequence while emphasizing the newest reading.
                loss = ((error * mask).sum() / mask.sum() + error[:, -1].mean()) / 2
                optimizer.zero_grad(set_to_none=True)
                loss.backward()
                nn.utils.clip_grad_norm_(self.network.parameters(), 1.0, error_if_nonfinite=True)
                optimizer.step()
                loss_sum += loss.item() * len(batch)
            self.losses.append(loss_sum / len(x))
        # Higher precision keeps batch and streaming residuals on the same
        # side of narrow empirical percentile boundaries.
        self.network.double().eval()
        self.reference = np.sort(self._errors(calibration).mean(axis=1))
        return self

    @torch.inference_mode()
    def _errors(self, values):
        # Score the newest step, avoiding repeated counts of the same residual.
        errors = []
        for batch in self._tensor(values).split(BATCH_SIZE):
            batch = batch.to(self.network.readout.weight.dtype)
            delta = self.network(batch)[:, -1] - batch[:, -1, :WIDTH]
            errors.append(delta.square())
        return torch.cat(errors).numpy()

    def score_samples(self, values):
        return percentiles(self._errors(values).mean(axis=1), self.reference)

    def explain(self, values, *, top_k=3):
        errors = self._errors(values)
        scores = percentiles(errors.mean(axis=1), self.reference)
        return [
            ScoreExplanation(
                float(score),
                tuple(FEATURE_NAMES[i] for i in np.argsort(row)[::-1][:top_k]),
                None,
                None,
            )
            for score, row in zip(scores, errors, strict=True)
        ]
