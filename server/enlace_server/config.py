"""Configuración del servidor por variables de entorno.

Sin secretos en el repo: el token de emparejamiento vive en un fichero
local (0600) fuera del repo, el mismo valor que el dueño introduce una vez
en la app. Ver README.md.
"""

from __future__ import annotations

import os
import secrets
from dataclasses import dataclass
from pathlib import Path

DEFAULT_PORT = 8787
DEFAULT_STATE_DIR = Path.home() / ".local" / "share" / "enlace-server"


@dataclass(frozen=True)
class Config:
    bind: str = "127.0.0.1"
    port: int = DEFAULT_PORT
    token_file: Path = DEFAULT_STATE_DIR / "pairing-token"
    state_file: Path = DEFAULT_STATE_DIR / "presence.json"
    silence_ms: int = 5 * 60 * 1000
    check_seconds: float = 15.0
    auth_timeout_seconds: float = 30.0

    @classmethod
    def from_env(cls) -> "Config":
        state_dir = Path(
            os.environ.get("ENLACE_STATE_DIR", str(DEFAULT_STATE_DIR))
        )
        return cls(
            bind=os.environ.get("ENLACE_BIND", "127.0.0.1"),
            port=int(os.environ.get("ENLACE_PORT", str(DEFAULT_PORT))),
            token_file=Path(
                os.environ.get("ENLACE_TOKEN_FILE", str(state_dir / "pairing-token"))
            ),
            state_file=Path(
                os.environ.get("ENLACE_STATE_FILE", str(state_dir / "presence.json"))
            ),
            silence_ms=int(os.environ.get("ENLACE_SILENCE_MS", str(5 * 60 * 1000))),
            check_seconds=float(os.environ.get("ENLACE_CHECK_SECONDS", "15")),
        )


def load_or_create_token(token_file: Path) -> str:
    """Lee el token de emparejamiento; si no existe, genera uno (0600).

    El valor nunca se registra en logs ni sale de esta máquina salvo que
    el dueño lo copie a la app al emparejar.
    """
    if token_file.exists():
        token = token_file.read_text(encoding="utf-8").strip()
        if token:
            return token
    token_file.parent.mkdir(parents=True, exist_ok=True)
    token = secrets.token_hex(32)
    token_file.write_text(token + "\n", encoding="utf-8")
    token_file.chmod(0o600)
    return token
