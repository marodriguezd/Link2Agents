"""Servidor WebSocket de Enlace (F1): extremo del canal en el lado del agente.

Implementa docs/PROTOCOL.md:
- Primer frame de cada conexión: autenticación con el token de
  emparejamiento; si no vale, se cierra la conexión.
- A cada latido de la app responde {"type":"ack","ts":...} (la app
  presume parado un servidor que no responde).
- Registro de presencia consultable: último latido de cada dispositivo
  (batería, red, app en primer plano, presencia Shizuku) en un fichero
  JSON de estado y por HTTP en /presence (con el token).
- Stay alive simétrico: si la app calla más del umbral (~5 min), el
  dispositivo se presume caído y queda registrado; al volver un latido,
  consta la recuperación.

Escucha solo donde se le diga (ENLACE_BIND): por diseño el
único transporte es Tailscale, sin superficie pública.
"""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import time
from pathlib import Path
from typing import Any

from websockets.asyncio.server import ServerConnection, serve
from websockets.http11 import Request, Response

from .config import Config, load_or_create_token
from .liveness import SilenceTracker

log = logging.getLogger("enlace-server")

WS_PATH = "/enlace"
CLOSE_AUTH = 1008  # policy violation


def now_ms() -> int:
    return int(time.time() * 1000)


class PresenceRegistry:
    """Último estado conocido de cada dispositivo + escritura atómica
    del fichero de estado consultable."""

    def __init__(self, state_file: Path) -> None:
        self.state_file = state_file
        self.devices: dict[str, dict[str, Any]] = {}

    def record_heartbeat(self, device: str, frame: dict[str, Any], at_ms: int) -> None:
        record = self.devices.setdefault(device, {"device": device})
        record.update(
            {
                "appVersion": frame.get("appVersion"),
                "batteryPct": frame.get("batteryPct"),
                "charging": frame.get("charging"),
                "network": frame.get("network"),
                "foregroundApp": frame.get("foregroundApp"),
                "shizukuPresent": frame.get("shizukuPresent"),
                "shizukuPackage": frame.get("shizukuPackage"),
                "accessibility": frame.get("accessibility"),
                "lastHeartbeatMs": at_ms,
                "connected": True,
                "silent": False,
            }
        )
        self._persist()

    def mark(self, device: str, **changes: Any) -> None:
        if device in self.devices:
            self.devices[device].update(changes)
            self._persist()

    def snapshot(self) -> dict[str, Any]:
        return {"updatedMs": now_ms(), "devices": self.devices}

    def _persist(self) -> None:
        try:
            self.state_file.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.state_file.with_suffix(".tmp")
            tmp.write_text(
                json.dumps(self.snapshot(), ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            tmp.replace(self.state_file)
        except OSError as exc:  # el canal manda; el fichero es consulta
            log.warning("no se pudo escribir el estado de presencia: %s", exc)


class EnlaceServer:
    def __init__(self, config: Config) -> None:
        self.config = config
        self.token = load_or_create_token(config.token_file)
        self.presence = PresenceRegistry(config.state_file)
        self.trackers: dict[str, SilenceTracker] = {}

    # -- HTTP (misma escucha): /health y /presence -------------------------
    async def process_request(
        self, connection: ServerConnection, request: Request
    ) -> Response | None:
        if "upgrade" in request.headers.get("Connection", "").lower():
            return None  # es el WebSocket: sigue su curso
        if request.path == "/health":
            body = json.dumps({"status": "ok", "devices": len(self.presence.devices)})
            return connection.respond(200, body)
        if request.path == "/presence":
            auth = request.headers.get("Authorization", "")
            if not hmac.compare_digest(auth, f"Bearer {self.token}"):
                return connection.respond(401, "unauthorized")
            return connection.respond(
                200, json.dumps(self.presence.snapshot(), ensure_ascii=False)
            )
        return connection.respond(404, "not found")

    # -- WebSocket ---------------------------------------------------------
    async def handle(self, ws: ServerConnection) -> None:
        remote = ws.remote_address
        if ws.request is None or ws.request.path != WS_PATH:
            await ws.close(code=CLOSE_AUTH, reason="path")
            return
        device = await self._authenticate(ws)
        if device is None:
            log.warning("autenticación rechazada desde %s", remote)
            return
        tracker = self.trackers.setdefault(
            device, SilenceTracker(self.config.silence_ms)
        )
        self.presence.mark(device, connected=True)
        log.info("conectado: %s desde %s", device, remote)
        try:
            async for raw in ws:
                await self._on_frame(ws, device, tracker, raw)
        finally:
            self.presence.mark(device, connected=False)
            log.info("desconectado: %s", device)

    async def _authenticate(self, ws: ServerConnection) -> str | None:
        try:
            raw = await asyncio.wait_for(
                ws.recv(), timeout=self.config.auth_timeout_seconds
            )
        except Exception:  # sin frame de auth a tiempo o conexión rota
            await ws.close(code=CLOSE_AUTH, reason="auth timeout")
            return None
        try:
            frame = json.loads(raw)
        except (ValueError, TypeError):
            frame = None
        token = frame.get("token") if isinstance(frame, dict) else None
        if (
            not isinstance(frame, dict)
            or frame.get("type") != "auth"
            or not isinstance(token, str)
            or not hmac.compare_digest(token, self.token)
        ):
            await ws.close(code=CLOSE_AUTH, reason="auth")
            return None
        return str(frame.get("device") or "desconocido")

    async def _on_frame(
        self,
        ws: ServerConnection,
        device: str,
        tracker: SilenceTracker,
        raw: str | bytes,
    ) -> None:
        try:
            frame = json.loads(raw)
        except (ValueError, TypeError):
            log.info("frame no JSON de %s: ignorado", device)
            return
        if not isinstance(frame, dict):
            return
        if frame.get("type") == "heartbeat":
            at = now_ms()
            if tracker.beat(at):
                log.info("RECUPERADO: %s vuelve a latir", device)
            self.presence.record_heartbeat(device, frame, at)
            await ws.send(json.dumps({"type": "ack", "ts": at}))
        else:
            # F1: cualquier otro frame solo se registra. Las órdenes son F2.
            log.info("frame de %s (tipo %s): registrado, sin ejecutor en F1",
                     device, frame.get("type"))

    # -- Vigilancia de silencio --------------------------------------------
    async def watch_silence(self) -> None:
        while True:
            await asyncio.sleep(self.config.check_seconds)
            at = now_ms()
            for device, tracker in self.trackers.items():
                if tracker.check(at):
                    self.presence.mark(device, silent=True)
                    log.warning(
                        "SILENCIO: sin latidos de %s desde hace más de %s ms: "
                        "dispositivo presumido caído o sin red",
                        device,
                        self.config.silence_ms,
                    )

    async def run(self) -> None:
        async with serve(
            self.handle,
            self.config.bind,
            self.config.port,
            process_request=self.process_request,
        ) as server:
            log.info(
                "Enlace escuchando en ws://%s:%s%s (umbral de silencio %s ms)",
                self.config.bind,
                self.config.port,
                WS_PATH,
                self.config.silence_ms,
            )
            watcher = asyncio.create_task(self.watch_silence())
            try:
                await server.serve_forever()
            finally:
                watcher.cancel()


def main() -> None:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s",
    )
    asyncio.run(EnlaceServer(Config.from_env()).run())


if __name__ == "__main__":
    main()
