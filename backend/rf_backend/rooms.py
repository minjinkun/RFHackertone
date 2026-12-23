"""감독관끼리 함께 쓰는 교실 구조도. layout은 앱이 보낸 그대로 저장하고 해석하지 않는다."""

from __future__ import annotations

import json
import unicodedata
from typing import TYPE_CHECKING, Any

from .contract import bad_request

if TYPE_CHECKING:
    from .service import Service

NAME_FIELDS = ("school", "building", "room")
MAX_NAME = 100

SCHEMA = """
CREATE TABLE IF NOT EXISTS rooms (
  school TEXT NOT NULL, building TEXT NOT NULL, room TEXT NOT NULL,
  saved_at INTEGER NOT NULL, doc TEXT NOT NULL, PRIMARY KEY (school, building, room));
"""


def parse_room(raw: Any) -> dict[str, Any]:
    if not isinstance(raw, dict) or set(raw) != {"name", "layout", "savedAt"}:
        raise bad_request("a room needs exactly name, layout and savedAt")
    name = raw["name"]
    if not isinstance(name, dict) or set(name) != set(NAME_FIELDS):
        raise bad_request("name needs exactly school, building and room")
    if not all(isinstance(v, str) and len(v) <= MAX_NAME for v in name.values()):
        raise bad_request(f"name fields must be strings of at most {MAX_NAME} characters")
    if not name["room"].strip():
        raise bad_request("name.room must not be empty")
    if not isinstance(raw["layout"], dict):
        raise bad_request("layout must be an object")
    saved_at = raw["savedAt"]
    if type(saved_at) is not int or not 0 <= saved_at < 2**53:
        raise bad_request("savedAt must be epoch milliseconds")
    return raw


def _key(name: dict[str, str]) -> tuple[str, ...]:
    """앞뒤 공백이나 한글 조합 방식만 다른 이름은 같은 교실로 본다."""
    return tuple(unicodedata.normalize("NFC", name[f]).strip() for f in NAME_FIELDS)


class RoomStore:
    def __init__(self, service: Service) -> None:
        self.service = service
        self.db = service.db
        self.db.executescript(SCHEMA)

    def save(self, raw: Any) -> dict[str, Any]:
        room = parse_room(raw)
        doc = json.dumps(room, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
        try:
            doc.encode()
        except UnicodeEncodeError:
            raise bad_request("room contains invalid Unicode") from None
        with self.service.transaction():
            self.db.execute(
                "INSERT OR REPLACE INTO rooms VALUES (?, ?, ?, ?, ?)",
                (*_key(room["name"]), room["savedAt"], doc),
            )
        return room

    def all(self) -> list[dict[str, Any]]:
        """최근에 저장한 교실부터."""
        rows = self.db.execute(
            "SELECT doc FROM rooms ORDER BY saved_at DESC, school, building, room"
        )
        return [json.loads(row["doc"]) for row in rows]
