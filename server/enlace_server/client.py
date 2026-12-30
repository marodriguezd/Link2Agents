"""Cliente de Enlace: el extremo del agente tras la inversión del canal.

La app aloja el oyente en el propio teléfono (solo en su dirección
Tailscale); este cliente marca hacia él como conexión saliente — la
única dirección que el Tailscale de la VM permite — con backoff
exponencial, se autentica con el token de su contraparte, confirma
cada presencia con un `ack` y mantiene el registro de presencia
consultable, con la vigilancia de silencio simétrica (docs/PROTOCOL.md).

Configuración por entorno:
- ENLACE_DEVICE_HOST: dirección Tailscale del teléfono (obligatoria).
- ENLACE_PORT: 8787 por defecto.
- ENLACE_CLIENT_TOKEN_FILE: token de la contraparte «VM del agente»,
  creado en la app y copiado aquí una vez (0600). Defecto:
  ~/.local/share/enlace-server/client-token
- ENLACE_STATE_FILE: registro de presencia (defecto: presence.json
  junto al token).
- ENLACE_SILENCE_MS / ENLACE_CHECK_SECONDS: viveza (5 min / 15 s).
- ENLACE_BACKOFF_INITIAL_MS: primer reintento (5 s por defecto).
- ENLACE_PROXY: proxy HTTP CONNECT para alcanzar la tailnet, para
  entornos donde la tailnet solo se alcanza a través de un proxy;
  `client.py` lo deriva de HTTPS_PROXY si ENLACE_PROXY no está
  fijado.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import time
import urllib.parse
from dataclasses import dataclass
from pathlib import Path

from websockets.asyncio.client import connect

from .app import PresenceRegistry
from .backoff import BackoffPolicy
from .config import DEFAULT_STATE_DIR
from .liveness import SilenceTracker

log = logging.getLogger("enlace-client")

CLIENT_NAME = "Agent VM"
CLIENT_VERSION = "0.1.0"


def now_ms() -> int:
    return int(time.time() * 1000)


def derive_tailnet_proxy() -> str | None:
    """El proxy CONNECT de la tailnet en la VM del agente: el del entorno
    (HTTPS_PROXY) con el puerto cambiado a 3130, que es el que enruta a
    la tailnet. None si no hay proxy en el entorno."""
    raw = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    if not raw:
        return None
    parsed = urllib.parse.urlparse(raw)
    if not parsed.hostname:
        return None
    auth = ""
    if parsed.username:
        auth = urllib.parse.quote(parsed.username, safe="")
        if parsed.password:
            auth += ":" + urllib.parse.quote(parsed.password, safe="")
        auth += "@"
    return f"http://{auth}{parsed.hostname}:3130"


@dataclass(frozen=True)
class ClientConfig:
    host: str = ""
    port: int = 8787
    token_file: Path = DEFAULT_STATE_DIR / "client-token"
    state_file: Path = DEFAULT_STATE_DIR / "presence.json"
    silence_ms: int = 5 * 60 * 1000
    check_seconds: float = 15.0
    backoff_initial_ms: int = 5_000
    proxy: str | None = None

    @classmethod
    def from_env(cls) -> "ClientConfig":
        state_dir = Path(os.environ.get("ENLACE_STATE_DIR", str(DEFAULT_STATE_DIR)))
        return cls(
            host=os.environ.get("ENLACE_DEVICE_HOST", ""),
            port=int(os.environ.get("ENLACE_PORT", "8787")),
            token_file=Path(
                os.environ.get("ENLACE_CLIENT_TOKEN_FILE", str(state_dir / "client-token"))
            ),
            state_file=Path(
                os.environ.get("ENLACE_STATE_FILE", str(state_dir / "presence.json"))
            ),
            silence_ms=int(os.environ.get("ENLACE_SILENCE_MS", str(5 * 60 * 1000))),
            check_seconds=float(os.environ.get("ENLACE_CHECK_SECONDS", "15")),
            backoff_initial_ms=int(os.environ.get("ENLACE_BACKOFF_INITIAL_MS", "5000")),
            proxy=os.environ.get("ENLACE_PROXY") or derive_tailnet_proxy(),
        )

    @property
    def uri(self) -> str:
        return f"ws://{self.host}:{self.port}/enlace"


class AgentClient:
    def __init__(self, config: ClientConfig, token: str) -> None:
        self.config = config
        self.token = token
        self.presence = PresenceRegistry(config.state_file)
        self.tracker = SilenceTracker(config.silence_ms)
        self.backoff = BackoffPolicy(initial_ms=config.backoff_initial_ms)
        self.device: str | None = None

    async def run(self) -> None:
        attempt = 0
        while True:
            try:
                await self._session()
                attempt = 0  # sesión limpia: el próximo fallo empieza de cero
            except Exception as exc:  # conexión rechazada, caída, auth…
                delay = self.backoff.delay_ms(attempt)
                attempt += 1
                log.warning(
                    "sesión terminada (%s); nuevo intento en %s ms", exc, delay
                )
                await asyncio.sleep(delay / 1000)

    async def _session(self) -> None:
        log.info("marcando a %s", self.config.uri)
        # Sesión de presencia (S1): sin tráfico pesado, el
        # keepalive de la librería sí es seguro aquí — pero con los
        # valores explícitos, no los heredados por defecto.
        async with connect(
            self.config.uri,
            proxy=self.config.proxy,
            ping_interval=25,
            ping_timeout=20,
            close_timeout=10,
            compression=None,
        ) as ws:
            await ws.send(
                json.dumps(
                    {
                        "type": "auth",
                        "token": self.token,
                        "client": CLIENT_NAME,
                        "clientVersion": CLIENT_VERSION,
                    }
                )
            )
            log.info("autenticado; esperando presencia")
            watcher = asyncio.create_task(self._watch_silence())
            try:
                async for raw in ws:
                    await self._on_frame(ws, raw)
            finally:
                watcher.cancel()
                if self.device:
                    self.presence.mark(self.device, connected=False)

    async def _on_frame(self, ws, raw: str | bytes) -> None:
        try:
            frame = json.loads(raw)
        except (ValueError, TypeError):
            log.info("frame no JSON: ignorado")
            return
        if not isinstance(frame, dict):
            return
        if frame.get("type") == "presence":
            at = now_ms()
            self.device = str(frame.get("device") or "desconocido")
            if self.tracker.beat(at):
                log.info("RECUPERADO: %s vuelve a enviar presencia", self.device)
            self.presence.record_heartbeat(self.device, frame, at)
            self.presence.mark(self.device, connected=True)
            await ws.send(json.dumps({"type": "ack", "ts": at}))
        else:
            log.info("frame de la app (tipo %s): registrado", frame.get("type"))

    async def _watch_silence(self) -> None:
        while True:
            await asyncio.sleep(self.config.check_seconds)
            if self.device and self.tracker.check(now_ms()):
                self.presence.mark(self.device, silent=True)
                log.warning(
                    "SILENCIO: sin presencia de %s desde hace más de %s ms: "
                    "dispositivo presumido caído o sin red",
                    self.device,
                    self.config.silence_ms,
                )


def load_token(token_file: Path) -> str:
    if not token_file.exists():
        raise SystemExit(
            f"falta el token de la contraparte en {token_file}: "
            "créala en la app (Contrapartes) y copia el token a ese fichero"
        )
    token = token_file.read_text(encoding="utf-8").strip()
    if not token:
        raise SystemExit(f"el fichero de token {token_file} está vacío")
    return token


def main() -> None:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s",
    )
    config = ClientConfig.from_env()
    if not config.host:
        raise SystemExit(
            "falta ENLACE_DEVICE_HOST (la dirección Tailscale del teléfono)"
        )
    token = load_token(config.token_file)
    asyncio.run(AgentClient(config, token).run())


if __name__ == "__main__":
    main()
