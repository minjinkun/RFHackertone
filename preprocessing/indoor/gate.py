"""Local, source-specific prefilter. Never infer a wall from a desk grid."""

import argparse
import json
import math
import re
import sqlite3
import sys
import unicodedata
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path

from .windows import FIELDS, features

# Keys are canonicalized on the handset. Only full tuples can be registered.
KEY = re.compile(
    r"ibeacon:[0-9a-f]{32}:([0-9]{1,5}):([0-9]{1,5})|uid:[0-9a-f]{20}:[0-9a-f]{12}"
)


def valid_key(key):
    match = KEY.fullmatch(key) if isinstance(key, str) else None
    return bool(
        match
        and all(
            s is None or (str(int(s)) == s and int(s) <= 65535) for s in match.groups()
        )
    )


def room_key(name):
    key = tuple(
        unicodedata.normalize("NFC", name[f]).strip()
        for f in ("school", "building", "room")
    )
    if not all(key):
        raise ValueError("room identity incomplete")
    return key


def load_room(db, name):
    """B RoomStore is read-only. The profile lives outside its database."""
    conn = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        row = conn.execute(
            "SELECT doc FROM rooms WHERE school=? AND building=? AND room=?",
            room_key(name),
        ).fetchone()
        return json.loads(row[0]) if row else None
    finally:
        conn.close()


def finite(*values):
    return all(type(v) in (int, float) and math.isfinite(v) for v in values)


def spatial(bounds, x, y, major, minor, angle, margin=0.5):
    """Conservative projections of a 95% ellipse, axes are full diameters in metres."""
    left, bottom, right, top = bounds
    if not finite(*bounds, x, y, major, minor, angle, margin) or not (
        left < right
        and bottom < top
        and major >= minor > 0
        and -180 <= angle <= 180
        and margin >= 0
    ):
        return "HOLD_GEOMETRY"
    c, s = math.cos(math.radians(angle)), math.sin(math.radians(angle))
    dx = math.hypot(major * c, minor * s) / 2 + margin
    dy = math.hypot(major * s, minor * c) / 2 + margin
    if x + dx < left or x - dx > right or y + dy < bottom or y - dy > top:
        return "DROP_OUTSIDE"
    if left < x - dx and x + dx < right and bottom < y - dy and y + dy < top:
        return "KEEP"
    return "HOLD_BOUNDARY"


def bound_to(room, policy):
    if not room or room_key(room["name"]) != room_key(policy["name"]):
        return False
    if type(room["savedAt"]) is not int or room["savedAt"] != policy["savedAt"]:
        return False
    scale = room["layout"].get("scale")
    if not scale:
        return False
    x0, y0, x1, y1 = policy["walls_m"]
    # first/last can be reversed. These are desk centres, not wall coordinates.
    return (
        finite(
            x0, y0, x1, y1, *(scale[k] for k in ("firstX", "firstY", "lastX", "lastY"))
        )
        and all(x0 < scale[k] < x1 for k in ("firstX", "lastX"))
        and all(y0 < scale[k] < y1 for k in ("firstY", "lastY"))
    )


def location(policy, obs):
    fix = obs.get("estimate")
    if not fix:
        return "HOLD_LOCATION"
    # The E payload lacks floor/frame and beacon linkage. Require local, explicit bindings.
    if (
        obs.get("source_bound") is not True
        or not all(
            isinstance(policy[k], str) and policy[k] and obs[k] == policy[k]
            for k in ("session_id", "frame", "floor")
        )
        or obs["savedAt"] != policy["savedAt"]
        or not all(
            isinstance(obs[k], str) and obs[k] and fix[k] == obs[k]
            for k in ("session_id", "event_id", "track_id")
        )
    ):
        return "HOLD_BINDING"
    sensors = fix["contributing_sensor_ids"]
    if (
        fix["schema_version"] != "1.0"
        or fix["status"] != "FIXED"
        or fix["method"] != "RSSI_MULTILATERATION"
        or fix["tracking_state"] != "TRACKING"
        or not finite(fix["quality"])
        or not 0.7 <= fix["quality"] <= 1
        or not isinstance(sensors, list)
        or not all(isinstance(s, str) and s for s in sensors)
        or len(set(sensors)) < 3
    ):
        return "HOLD_LOCATION"
    measured = datetime.fromisoformat(fix["timestamp"])
    if (
        measured.tzinfo is None
        or not 0 <= obs["time_ms"] - round(measured.timestamp() * 1000) <= 2000
    ):
        return "HOLD_STALE"
    point, ellipse = fix["position"], fix["uncertainty"]
    if ellipse["confidence"] != 0.95:
        return "HOLD_LOCATION"
    return spatial(
        policy["walls_m"],
        point["x_m"],
        point["y_m"],
        ellipse["major_axis_m"],
        ellipse["minor_axis_m"],
        ellipse["angle_deg"],
    )


def decide(room, policy, obs):
    """Private local records only. Missing proof is never evidence of normality."""
    try:
        if not policy or policy.get("verified") is not True:
            return "HOLD_ENROLLMENT"
        t = obs["time_ms"]
        if (
            not all(type(v) is int for v in (policy["from_ms"], t, policy["until_ms"]))
            or not policy["from_ms"] <= t < policy["until_ms"]
            or not policy["session_id"]
            or obs["session_id"] != policy["session_id"]
            or not room
            or room_key(room["name"]) != room_key(policy["name"])
            or room["savedAt"] != policy["savedAt"]
            or obs["savedAt"] != policy["savedAt"]
        ):
            return "HOLD_SCOPE"
        fixed = policy["fixed"]
        if not isinstance(fixed, list) or not fixed or not all(map(valid_key, fixed)):
            return "HOLD_ENROLLMENT"
        key = obs.get("key")
        if not valid_key(key):
            return "HOLD_IDENTITY"
        if key in fixed:
            return "DROP_ATTENDANCE"
        mode = policy.get("attendance")
        if mode == "phone":
            active = policy.get("temporary")
            if (
                not isinstance(active, list)
                or not active
                or not all(map(valid_key, active))
            ):
                return "HOLD_ATTENDANCE"
            if key in active:
                return "DROP_ATTENDANCE"
        elif mode not in ("fixed", "code", "inactive"):
            return "HOLD_ATTENDANCE"
        # Operator-confirmed fixed infrastructure beyond these walls can be
        # rejected even on a lone phone. Never infer this inventory from RSSI.
        known_outside = policy.get("verified_external_fixed", [])
        if not isinstance(known_outside, list) or not all(
            map(valid_key, known_outside)
        ):
            return "HOLD_ENROLLMENT"
        if key in known_outside:
            return "DROP_OUTSIDE"
        if not bound_to(room, policy):
            return "HOLD_GEOMETRY"
        if not finite(obs["rssi_dbm"]) or not -127 <= obs["rssi_dbm"] < 0:
            return "HOLD_SIGNAL"
        return location(policy, obs)
    except (KeyError, TypeError, ValueError, AttributeError, OverflowError, OSError):
        return "HOLD_INVALID"


def screen(room, policy, observations, on_keep):
    """Only timestamp and RSSI of admitted samples reach a per-track buffer."""
    audit = Counter()
    bindings = {}
    for obs in observations:
        outcome = decide(room, policy, obs)
        if (
            outcome == "KEEP"
            and bindings.setdefault(obs["track_id"], obs["key"]) != obs["key"]
        ):
            outcome = "HOLD_BINDING"
        audit[outcome] += 1
        if outcome == "KEEP":
            on_keep(obs["track_id"], obs["time_ms"], obs["rssi_dbm"])
    return audit


def replay(room, policy, observations):
    """Local finite replay. Only KEEP measurements can form a model input."""
    streams = defaultdict(lambda: defaultdict(list))

    def add(track, ms, rssi):
        streams[track][ms // 1000].append(rssi)

    audit = screen(room, policy, observations, add)
    windows = []
    for number, stream in enumerate(streams.values(), 1):
        for second in sorted(stream):
            if second - 1 in stream:
                windows.append(
                    {
                        "profile": "shib-indoor-v1",
                        "stream": number,
                        "second": second,
                        "values": dict(
                            zip(FIELDS, features(stream, second), strict=True)
                        ),
                    }
                )
    return audit, sorted(windows, key=lambda r: (r["second"], r["stream"]))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("room_db", type=Path)
    parser.add_argument("private_policy", type=Path)
    args = parser.parse_args()
    policy = json.loads(args.private_policy.read_text())
    room = (
        load_room(args.room_db, policy["name"])
        if policy.get("verified") is True
        else None
    )
    counts, windows = replay(room, policy, (json.loads(line) for line in sys.stdin))
    for window in windows:
        print(json.dumps(window, allow_nan=False))
    print(json.dumps(counts), file=sys.stderr)
