"""Score C's filtered offline replay. No operational events are sent."""

import argparse
import json
import math
import sys
from pathlib import Path

from .indoor import SINGLE


def score(profile, sample):
    if (
        profile["profile"] != "shib-indoor-v1"
        or tuple(profile["features"]) != SINGLE
        or set(sample) != {"profile", "stream", "second", "values"}
        or sample["profile"] != profile["profile"]
        or set(sample["values"]) != set(SINGLE)
        or type(sample["second"]) is not int
        or type(sample["stream"]) is not int
    ):
        raise ValueError("expected one filtered offline indoor window")
    x = [sample["values"][k] for k in SINGLE]
    if any(type(v) not in (int, float) or not math.isfinite(v) for v in x):
        raise ValueError("invalid data")
    for i in (0, 4):
        med, n, iqr, peak = x[i : i + 4]
        if not -127 <= med <= peak < 0 or type(n) is not int or n < 1 or not 0 <= iqr <= 127:
            raise ValueError("invalid summary")
    if x[5] < x[1] or x[7] < x[3]:
        raise ValueError("short window excluded from history")
    z = profile["bias"] + sum(w * v for w, v in zip(profile["weights"], x, strict=True))
    if not math.isfinite(z):
        raise ValueError("invalid score")
    return 1 / (1 + math.exp(-z)) if z >= 0 else math.exp(z) / (1 + math.exp(z))


def replay(profile, samples):
    """Expose both offline operating points, without carrying scores across gaps."""
    size = profile["balanced"]["span"]
    if type(size) is not int or not 1 <= size <= 8:
        raise ValueError("invalid causal history")
    history = {}
    for row in samples:
        value = score(profile, row)
        stream = row["stream"]
        now = row["second"]
        last, values = history.get(stream, (now - 2, []))
        if last >= now:
            raise ValueError("non-monotone replay for a stream")
        values = (values + [value])[-size:] if now == last + 1 else [value]
        history[stream] = (now, values)
        mean = sum(values) / len(values)
        yield {
            "stream": stream,
            "second": now,
            "room_score": value,
            "above_cut": value >= profile["threshold"],
            "rolling_score": mean,
            "rolling_above_cut": mean >= profile["balanced"]["threshold"],
            "replay_only": True,
        }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", type=Path)
    args = parser.parse_args()
    model = json.loads(args.profile.read_text())
    for result in replay(model, (json.loads(line) for line in sys.stdin)):
        print(json.dumps(result, allow_nan=False))
