"""Canonical JSONL loader for collector-to-model feature records."""

from __future__ import annotations

import json
import math
from collections.abc import Iterable, Iterator, Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

FEATURE_NAMES = (
    "mean_rssi_dbm",
    "max_rssi_dbm",
    "noise_floor_dbm",
    "occupancy_ratio",
    "active_bin_ratio",
    "spectral_entropy",
    "burst_count",
    "mean_burst_ms",
    "rssi_delta_db",
)

BASELINE_PHASES = frozenset({"BASELINE_EMPTY", "BASELINE_PRE_EXAM"})
VALID_PHASES = BASELINE_PHASES | {
    "VALIDATION_NORMAL",
    "INJECTED_ANOMALY",
    "LIVE",
}
VALID_GROUND_TRUTH = frozenset({"NORMAL", "ANOMALY", "UNKNOWN"})


class FeatureValidationError(ValueError):
    """Raised when a record cannot be safely used by the model."""


@dataclass(frozen=True, slots=True)
class FeatureRecord:
    sample_id: str
    timestamp: datetime
    sensor_id: str
    band_name: str
    features: tuple[float, ...]
    session_id: str
    phase: str
    scenario: str | None
    ground_truth: str
    window_seconds: float = 2.0
    band_limits: tuple[float, float] | None = None

    @property
    def channel_key(self) -> tuple[str, str]:
        return self.sensor_id, self.band_name


def _required_string(value: Any, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise FeatureValidationError(f"{field} must be a non-empty string")
    return value


def _parse_timestamp(value: Any) -> datetime:
    text = _required_string(value, "timestamp")
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError as exc:
        raise FeatureValidationError("timestamp must be ISO 8601") from exc
    if parsed.tzinfo is None:
        raise FeatureValidationError("timestamp must include a timezone")
    return parsed.astimezone(UTC)


def parse_record(raw: Mapping[str, Any]) -> FeatureRecord:
    if not isinstance(raw, Mapping):
        raise FeatureValidationError("record must be an object")
    if raw.get("schema_version") != "1.0":
        raise FeatureValidationError("unsupported schema_version")

    band = raw.get("band")
    collection = raw.get("collection")
    features = raw.get("features")
    if not isinstance(band, Mapping):
        raise FeatureValidationError("band must be an object")
    if not isinstance(collection, Mapping):
        raise FeatureValidationError("collection must be an object")
    if not isinstance(features, Mapping):
        raise FeatureValidationError("features must be an object")

    for obj, keys, label in (
        (
            raw,
            {
                "schema_version",
                "sample_id",
                "timestamp",
                "sensor_id",
                "window_seconds",
                "band",
                "features",
                "collection",
            },
            "record",
        ),
        (features, set(FEATURE_NAMES), "features"),
        (band, {"name", "start_mhz", "end_mhz"}, "band"),
        (collection, {"session_id", "phase", "scenario", "ground_truth"}, "collection"),
    ):
        if obj.keys() != keys:
            raise FeatureValidationError(
                f"{label}: missing or unexpected fields {keys ^ obj.keys()}"
            )

    window_seconds = raw.get("window_seconds")
    if (
        isinstance(window_seconds, bool)
        or not isinstance(window_seconds, (int, float))
        or not math.isfinite(float(window_seconds))
        or window_seconds <= 0
    ):
        raise FeatureValidationError("window_seconds must be positive and finite")

    start_mhz = band.get("start_mhz")
    end_mhz = band.get("end_mhz")
    if not all(
        isinstance(value, (int, float)) and not isinstance(value, bool)
        for value in (start_mhz, end_mhz)
    ):
        raise FeatureValidationError("band frequencies must be numeric")
    if not 0 <= float(start_mhz) < float(end_mhz) < math.inf:
        raise FeatureValidationError("band.start_mhz must be lower than band.end_mhz")

    values: list[float] = []
    for name in FEATURE_NAMES:
        value = features.get(name)
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise FeatureValidationError(f"features.{name} must be numeric")
        numeric = float(value)
        if not math.isfinite(numeric):
            raise FeatureValidationError(f"features.{name} must be finite")
        if name in {"occupancy_ratio", "active_bin_ratio", "spectral_entropy"} and not (
            0 <= numeric <= 1
        ):
            raise FeatureValidationError(f"features.{name} must be between 0 and 1")
        if name == "burst_count" and (not isinstance(value, int) or value < 0):
            raise FeatureValidationError("features.burst_count must be a non-negative integer")
        if name == "mean_burst_ms" and numeric < 0:
            raise FeatureValidationError("features.mean_burst_ms must be non-negative")
        values.append(numeric)

    phase = _required_string(collection.get("phase"), "collection.phase")
    ground_truth = _required_string(collection.get("ground_truth"), "collection.ground_truth")
    scenario = collection.get("scenario")
    if phase not in VALID_PHASES:
        raise FeatureValidationError(f"unsupported collection.phase {phase}")
    if ground_truth not in VALID_GROUND_TRUTH:
        raise FeatureValidationError(f"unsupported collection.ground_truth {ground_truth}")
    if scenario is not None and not isinstance(scenario, str):
        raise FeatureValidationError("collection.scenario must be a string or null")

    return FeatureRecord(
        sample_id=_required_string(raw.get("sample_id"), "sample_id"),
        timestamp=_parse_timestamp(raw.get("timestamp")),
        sensor_id=_required_string(raw.get("sensor_id"), "sensor_id"),
        band_name=_required_string(band.get("name"), "band.name"),
        features=tuple(values),
        session_id=_required_string(collection.get("session_id"), "collection.session_id"),
        phase=phase,
        scenario=scenario,
        ground_truth=ground_truth,
        window_seconds=float(window_seconds),
        band_limits=(float(start_mhz), float(end_mhz)),
    )


def read_jsonl(
    lines: Iterable[str], source: str = "stdin", *, ordered: bool = False
) -> Iterator[FeatureRecord]:
    seen_ids: set[str] = set()
    observed = set()
    previous = None
    for line_number, line in enumerate(lines, 1):
        if not line.strip():
            continue
        try:
            raw = json.loads(line)
            record = parse_record(raw)
        except (json.JSONDecodeError, FeatureValidationError, OverflowError) as exc:
            raise FeatureValidationError(f"{source}:{line_number}: {exc}") from exc
        if record.sample_id in seen_ids:
            raise FeatureValidationError(
                f"{source}:{line_number}: duplicate sample_id {record.sample_id}"
            )
        seen_ids.add(record.sample_id)
        if ordered and record.timestamp != previous:
            if previous is not None and record.timestamp < previous:
                raise FeatureValidationError(f"{source}:{line_number}: timestamps out of order")
            previous = record.timestamp
            observed.clear()
        key = (record.session_id, record.channel_key, record.timestamp)
        if key in observed:
            raise FeatureValidationError(f"{source}:{line_number}: duplicate channel timestamp")
        observed.add(key)
        yield record


def load_jsonl(path: str | Path) -> list[FeatureRecord]:
    with Path(path).open(encoding="utf-8") as lines:
        return list(read_jsonl(lines, str(path)))


def baseline_records(records: Iterable[FeatureRecord]) -> list[FeatureRecord]:
    selected = [
        record
        for record in records
        if record.phase in BASELINE_PHASES and record.ground_truth == "NORMAL"
    ]
    return sorted(selected, key=lambda record: record.timestamp)
