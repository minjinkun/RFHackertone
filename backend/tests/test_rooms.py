from __future__ import annotations

import unicodedata

import pytest
from conftest import SESSION
from test_api import client, serve  # noqa: F401

from rf_backend.config import Settings

URL = "/api/v1/rooms"
LAYOUT = {
    "rows": 1, "cols": 2, "aisles": [0], "scale": {"firstX": 1.0, "lastX": 0.1}, "앱이 추가한 값": None,
    "desks": [{"row": 0, "col": 0, "seats": 1, "found": True}, {"row": 0, "col": 1}],
}


def room(number="101", saved_at=1_798_001_125_000, **extra):
    name = {"school": "세종대학교", "building": "광개토관", "room": number}
    return {"name": name, "layout": LAYOUT, "savedAt": saved_at, **extra}


def test_save_list_and_overwrite(client):  # noqa: F811
    assert client.get(URL).json() == []
    response = client.put(URL, json=room())
    assert (response.status_code, response.json()) == (200, room())
    client.put(URL, json=room("102", 1_798_001_126_000))
    assert client.get(URL).json() == [room("102", 1_798_001_126_000), room()]

    changed = room(saved_at=5, layout={"rows": 9})
    client.put(URL, json=changed)
    assert client.get(URL).json() == [room("102", 1_798_001_126_000), changed]


def test_same_name_written_differently_is_one_room(client):  # noqa: F811
    client.put(URL, json=room("가온홀"))
    client.put(URL, json=room(unicodedata.normalize("NFD", " 가온홀 ")))
    assert len(client.get(URL).json()) == 1


@pytest.mark.parametrize("bad", [
    [], {}, room(layout=[]), room(layout=None), room(savedAt="1"), room(savedAt=1.5),
    room(savedAt=True), room(savedAt=-1), room(" "), room("x" * 101), room(name="101"),
    room(name={"school": "a", "room": "1"}), room(extra=1),
])
def test_rejects_bad_rooms(client, bad):  # noqa: F811
    response = client.put(URL, json=bad)
    assert response.status_code == 400, response.text
    assert response.json()["error"]["code"] == "INVALID_REQUEST"
    assert client.get(URL).json() == []


def test_rejects_unreadable_and_large_bodies(client):  # noqa: F811
    assert client.put(URL, content=b"{").status_code == 400
    broken = b'{"name":{"school":"","building":"","room":"1"},"layout":{"a":"\\ud800"},"savedAt":1}'
    assert client.put(URL, content=broken).status_code == 400
    assert client.put(URL, json=room(layout={"a": "x" * 1_000_000})).status_code == 413
    assert client.get(URL).json() == []


def test_rooms_survive_new_session_and_restart(tmp_path):
    settings = Settings(db_path=str(tmp_path / "rf.sqlite3"))
    with serve(settings) as c:
        c.put(URL, json=room())
        assert c.put("/internal/v1/session", json={"session": SESSION}).status_code == 200
        assert c.get(URL).json() == [room()]
    with serve(settings) as c:
        assert c.get(URL).json() == [room()]


def test_demo_restart_keeps_rooms():
    with serve(Settings(db_path=":memory:", training_db_path=":memory:", demo=True,
                        event_source="model")) as c:
        c.put(URL, json=room())
        c.post("/internal/v1/demo/restart")
        assert c.get("/api/v1/dashboard/snapshot").status_code == 200
        assert c.get(URL).json() == [room()]
