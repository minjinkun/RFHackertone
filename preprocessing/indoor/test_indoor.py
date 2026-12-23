"""Adapter and safety tests only. Never used as training rows or performance evidence."""

import json
import math
from datetime import UTC, datetime

import pytest

from .gate import decide, load_room, replay, spatial, valid_key
from .windows import features

FIXED = "ibeacon:" + "0" * 32 + ":1:1"
OTHER = FIXED[:-1] + "2"
TEMP = "uid:" + "0" * 20 + ":" + "0" * 12


def context():
    name = {"school": "학교", "building": "건물", "room": "A"}
    room = {
        "name": name,
        "savedAt": 1,
        "layout": {"scale": {"firstX": 7, "firstY": 2, "lastX": 1, "lastY": 4}},
    }
    policy = {
        "name": name,
        "savedAt": 1,
        "verified": True,
        "fixed": [FIXED],
        "session_id": "s",
        "frame": "room",
        "floor": "3",
        "from_ms": 0,
        "until_ms": 5000,
        "attendance": "fixed",
        "walls_m": [0, 0, 8, 6],
    }
    fix = {
        "schema_version": "1.0",
        "event_id": "e",
        "session_id": "s",
        "track_id": "t",
        "quality": 0.9,
        "timestamp": datetime.fromtimestamp(0, UTC).isoformat(),
        "status": "FIXED",
        "tracking_state": "TRACKING",
        "method": "RSSI_MULTILATERATION",
        "position": {"x_m": 4, "y_m": 3},
        "contributing_sensor_ids": ["a", "b", "c"],
        "uncertainty": {
            "confidence": 0.95,
            "major_axis_m": 2,
            "minor_axis_m": 1,
            "angle_deg": 90,
        },
    }
    obs = {
        "time_ms": 100,
        "event_id": "e",
        "track_id": "t",
        "session_id": "s",
        "frame": "room",
        "floor": "3",
        "savedAt": 1,
        "key": OTHER,
        "rssi_dbm": -60,
        "estimate": fix,
        "source_bound": True,
    }
    return room, policy, obs


def test_registration_and_expiry():
    room, p, o = context()
    assert decide(room, p, o) == "KEEP"
    assert decide(room, p, dict(o, key=FIXED, estimate=None)) == "DROP_ATTENDANCE"
    assert decide(room, p, dict(o, key=TEMP)) == "KEEP"
    assert decide(room, dict(p, attendance="phone"), o) == "DROP_ATTENDANCE"
    assert (
        decide(room, dict(p, attendance="phone", temporary=[TEMP]), dict(o, key=TEMP))
        == "DROP_ATTENDANCE"
    )
    assert (
        decide(room, dict(p, verified_external_fixed=[OTHER]), dict(o, estimate=None))
        == "DROP_OUTSIDE"
    )
    for change in (
        {"verified": False},
        {"fixed": []},
        {"fixed": ["uid:"]},
        {"from_ms": 101},
        {"until_ms": 100},
        {"savedAt": 3},
        {"attendance": None},
        {"name": {}},
    ):
        assert decide(room, dict(p, **change), o).startswith("DROP_")
    for key in (FIXED[:-1] + "65536", FIXED[:-1] + "01", "", None, TEMP[:-1]):
        assert not valid_key(key)


@pytest.mark.parametrize(
    "change",
    [
        {"track_id": "bad"},
        {"event_id": "bad"},
        {"session_id": "bad"},
        {"source_bound": False},
        {"frame": "wrong"},
        {"floor": "4"},
        {"time_ms": 2001},
        {"time_ms": -1},
        {"estimate": None},
        {"rssi_dbm": float("nan")},
        {"key": None},
        {"savedAt": 0},
    ],
)
def test_no_unverified_pass(change):
    room, p, o = context()
    assert decide(room, p, dict(o, **change)).startswith("DROP_")


def test_uncertainty_is_diameter_and_grid_is_not_wall():
    room, p, o = context()
    assert decide(room | {"layout": {}}, p, o) == "DROP_GEOMETRY"
    for field, value in [
        ("tracking_state", "LOST"),
        ("quality", 0.69),
        ("status", "DEGRADED"),
        ("timestamp", "bad"),
        ("contributing_sensor_ids", ["x", "x", "z"]),
    ]:
        assert decide(
            room, p, dict(o, estimate={**o["estimate"], field: value})
        ).startswith("DROP_")
    b = p["walls_m"]
    assert spatial(b, 9.5, 2, 2, 1, 0) == "DROP_BOUNDARY"
    assert spatial(b, 9.5, 2, 2, 1, 90) == "DROP_OUTSIDE"
    assert spatial(b, 4, 3, 0, 0, 0) == "DROP_GEOMETRY"
    assert spatial(b, 4, 3, 2, 1, math.nan) == "DROP_GEOMETRY"


def test_filtered_before_features():
    room, p, o = context()
    out = dict(o["estimate"], position={"x_m": 12, "y_m": 2})
    samples = [
        o,
        dict(o, time_ms=1100),
        dict(o, key=FIXED, rssi_dbm=-2),
        dict(o, rssi_dbm=-1, estimate=out),
        dict(o, rssi_dbm=-3, key=TEMP),
        dict(o, estimate=None),
    ]
    audit, windows = replay(room, p, samples)
    assert audit == {
        "KEEP": 2,
        "DROP_ATTENDANCE": 1,
        "DROP_OUTSIDE": 1,
        "DROP_LOCATION": 1,
        "DROP_BINDING": 1,
    }
    assert len(windows) == 1
    assert windows[0]["values"]["max2"] == -60 and windows[0]["values"]["count2"] == 2
    assert all(k not in json.dumps(windows) for k in (OTHER, FIXED, TEMP, "track_id"))
    assert replay(room, {}, samples)[1] == []


def test_causality_and_gap():
    stream = {0: [-30], 3: [-80], 4: [-75], 5: [-10]}
    assert features(stream, 4) == [-77.5, 2, 2.5, -75] * 2
    assert features(stream, 2) == [None] * 8


def test_live_backend_room_reader(tmp_path):
    service = pytest.importorskip("rf_backend.service")
    settings = pytest.importorskip("rf_backend.config").Settings
    room, policy, _ = context()
    path = tmp_path / "rf.sqlite3"
    backend = service.Service(settings(db_path=str(path)))
    try:
        backend.rooms.save(room)
        assert load_room(path, policy["name"]) == room
        assert load_room(path, dict(policy["name"], room="B")) is None
    finally:
        backend.close()
