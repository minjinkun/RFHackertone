"""ID/PW 기반 로그인과 서버 발급 Bearer 토큰 저장소."""

from __future__ import annotations

import hashlib
import os
import secrets
from typing import TYPE_CHECKING, Any

from .contract import ApiError, bad_request, iso

if TYPE_CHECKING:
    from .service import Service

PBKDF2_ITERATIONS = 120_000
VALID_ROLES = ("ADMIN", "PROCTOR", "SENSOR")
DEFAULT_ADMIN_USER = "admin"
DEFAULT_ADMIN_PASS = "1234"

SCHEMA = """
CREATE TABLE IF NOT EXISTS auth_users (
  username TEXT PRIMARY KEY,
  password_hash TEXT NOT NULL,
  role TEXT NOT NULL DEFAULT 'ADMIN',
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS auth_tokens (
  token TEXT PRIMARY KEY,
  username TEXT NOT NULL REFERENCES auth_users(username) ON DELETE CASCADE,
  role TEXT NOT NULL,
  created_at TEXT NOT NULL
);
"""


def hash_password(password: str, *, salt: str | None = None) -> str:
    salt_hex = salt or secrets.token_hex(16)
    digest = hashlib.pbkdf2_hmac(
        "sha256",
        password.encode("utf-8"),
        bytes.fromhex(salt_hex),
        PBKDF2_ITERATIONS,
    ).hex()
    return f"pbkdf2_sha256${PBKDF2_ITERATIONS}${salt_hex}${digest}"


def verify_password(password: str, encoded: str) -> bool:
    parts = encoded.split("$")
    if len(parts) != 4 or parts[0] != "pbkdf2_sha256":
        return False
    try:
        iterations = int(parts[1])
        salt = bytes.fromhex(parts[2])
    except ValueError:
        return False
    computed = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, iterations).hex()
    return secrets.compare_digest(computed, parts[3])


def _extract_bearer(header: str | None) -> str | None:
    if not header:
        return None
    parts = header.strip().split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return None
    token = parts[1].strip()
    return token or None


class AuthStore:
    def __init__(self, service: Service) -> None:
        self.service = service
        self.db = service.db
        self.db.executescript(SCHEMA)
        self._seed_defaults()

    def _seed_defaults(self) -> None:
        count = self.db.execute("SELECT COUNT(*) FROM auth_users").fetchone()[0]
        if count == 0:
            self.upsert_user(DEFAULT_ADMIN_USER, DEFAULT_ADMIN_PASS, role="ADMIN")
        extra = os.getenv("RF_AUTH_USERS", "").strip()
        if extra:
            for item in extra.split(","):
                parts = [p.strip() for p in item.split(":")]
                if len(parts) >= 2 and parts[0] and parts[1]:
                    role = parts[2].upper() if len(parts) >= 3 and parts[2].upper() in VALID_ROLES else "ADMIN"
                    self.upsert_user(parts[0], parts[1], role=role)

    def upsert_user(self, username: str, password: str, *, role: str = "ADMIN") -> None:
        if not username or not password:
            raise bad_request("username and password are required")
        if role not in VALID_ROLES:
            raise bad_request(f"role must be one of {', '.join(VALID_ROLES)}")
        self.db.execute(
            "INSERT INTO auth_users (username, password_hash, role, created_at) VALUES (?, ?, ?, ?) "
            "ON CONFLICT(username) DO UPDATE SET password_hash = excluded.password_hash, role = excluded.role",
            (username, hash_password(password), role, iso(self.service.now())),
        )

    def login(self, body: Any) -> dict[str, str]:
        if not isinstance(body, dict):
            raise bad_request("login body must be a JSON object")
        username = body.get("username")
        password = body.get("password")
        if not isinstance(username, str) or not isinstance(password, str) or not username.strip() or not password:
            raise bad_request("username and password are required")
        username = username.strip()
        row = self.db.execute(
            "SELECT username, password_hash, role FROM auth_users WHERE username = ?",
            (username,),
        ).fetchone()
        if row is None or not verify_password(password, row["password_hash"]):
            raise ApiError(401, "UNAUTHORIZED", "아이디 또는 비밀번호가 올바르지 않습니다.")
        token = secrets.token_urlsafe(32)
        with self.service.transaction():
            self.db.execute(
                "INSERT INTO auth_tokens (token, username, role, created_at) VALUES (?, ?, ?, ?)",
                (token, row["username"], row["role"], iso(self.service.now())),
            )
        return {"token": token, "username": row["username"], "role": row["role"]}

    def authenticate(self, header: str | None) -> dict[str, str] | None:
        token = _extract_bearer(header)
        if not token:
            return None
        row = self.db.execute(
            "SELECT token, username, role FROM auth_tokens WHERE token = ?",
            (token,),
        ).fetchone()
        if row is None:
            return None
        return {"token": row["token"], "username": row["username"], "role": row["role"]}

    def logout(self, header: str | None) -> None:
        token = _extract_bearer(header)
        if not token:
            return
        with self.service.transaction():
            self.db.execute("DELETE FROM auth_tokens WHERE token = ?", (token,))
