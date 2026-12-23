"""Join SensorLab's original rectangles to C windows, without using model features."""

import ast
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from itertools import pairwise
from zipfile import ZipFile

from ..public_rf.sources import CAPTURES, raw_file

CAPTURE = next(c for c in CAPTURES if c.dataset == "logatec")
DAY = datetime.fromisoformat(CAPTURE.info["capture_date"])
# ISO readings have no zone. This offset must map every expert endpoint to a reading.
ZERO = int(DAY.replace(tzinfo=timezone(timedelta(hours=2))).timestamp())
US = 1_000_000
CUTOFFS = (0, 3, 6, 10)
MIN_SPAN = 3 * US
MIN_COVERAGE = US


def microseconds(epoch):
    return round((float(epoch) - ZERO) * US)


@dataclass(frozen=True)
class Box:
    start: int
    end: int
    low: int
    high: int
    line: int


def parse(text):
    clips = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip():
            continue
        if not line.startswith("{"):
            start, end = map(microseconds, line.split())
            if not 0 <= start < end <= CAPTURE.seconds * US or (start, end) in clips:
                raise ValueError(f"Invalid review at line {number}")
            clips[start, end] = []
            continue
        fields = ast.literal_eval(line)
        box = Box(
            microseconds(fields["StartTime"]),
            microseconds(fields["EndTime"]),
            fields["StartChannel"],
            fields["EndChannel"],
            number,
        )
        if not (
            clips
            and start <= box.start <= box.end <= end
            and 0 <= box.low <= box.high < CAPTURE.bins
        ):
            raise ValueError(f"Out-of-bounds annotation at line {number}")
        clips[start, end].append(box)
    return clips


def reviews(raw):
    with ZipFile(raw_file(CAPTURE, raw, fetch=False)) as archive:
        names = {name.lower(): name for name in archive.namelist()}
        files = {}
        for cutoff in CUTOFFS:
            for expert in (1, 2):
                name = names[f"labels/expert{expert}_{cutoff}db_noise_cutoff"]
                files[cutoff, expert] = parse(archive.read(name).decode())
        clips = sorted(files[0, 1])
        if (
            len(clips) != 112
            or any(sorted(f) != clips for f in files.values())
            or any(end >= other for (_, end), (other, _) in pairwise(clips))
        ):
            raise ValueError("Expected 112 disjoint reviews shared by all eight files")
        endpoints = {t for clip in clips for t in clip}
        for file in files.values():
            for boxes in file.values():
                for box in boxes:
                    endpoints.update((box.start, box.end))
        # Check both the zone assumption and the microsecond conversion against raw RF.
        # Only the first JSON field is needed from each ~6 KB line of this pinned ZIP.
        with archive.open(CAPTURE.info["member"]) as stream:
            for line in stream:
                reading = datetime.fromisoformat(line.split(b'"', 4)[3].decode())
                endpoints.discard((reading - DAY) // timedelta(microseconds=1))
        if endpoints:
            raise ValueError(f"{len(endpoints)} annotation endpoints missing in raw RF")
    return {
        clip: {db: (files[db, 1][clip], files[db, 2][clip]) for db in CUTOFFS} for clip in clips
    }


def agree(a, b, start, end):
    """At least half the union of inclusive FFT bins and a common sustained span."""
    shared = min(a.high, b.high) - max(a.low, b.low) + 1
    union = max(a.high, b.high) - min(a.low, b.low) + 1
    left, right = max(a.start, b.start), min(a.end, b.end)
    return (
        2 * shared >= union
        and right - left >= MIN_SPAN
        and min(right, end) - max(left, start) >= MIN_COVERAGE
    )


def classify(clip, settings, second):
    """Return a proxy label and source line numbers. No extrapolation outside a review."""
    start, end = second * US, (second + 2) * US
    if start < clip[0] or end > clip[1]:
        return "UNKNOWN", "outside_review", ""
    matches, candidates = [], []
    for db, pair in settings.items():
        votes = []
        for expert, boxes in enumerate(pair, 1):
            hits = []
            for box in boxes:
                if box.start >= end or box.end < start:
                    continue
                # A short box clipped at either display edge cannot clear a negative.
                if box.end - box.start >= MIN_SPAN or box.start == clip[0] or box.end == clip[1]:
                    hits.append(box)
                    candidates.append(f"{db}/{expert}/{box.line}")
            votes.append(hits)
        for a in votes[0]:
            for b in votes[1]:
                if agree(a, b, start, end):
                    matches.append(f"{db}/{a.line}/{b.line}")
    if matches:
        return "ANOMALY", "shared_span", " ".join(matches)
    if candidates:
        return "UNKNOWN", "uncertain", " ".join(candidates)
    return "NORMAL", "no_sustained_mark", ""
