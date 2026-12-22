"""Prueba de protocolo con un cliente falso (sin tocar el teléfono).

Recorre la lista de la pieza: conexión y autenticación, token inválido
rechazado, latido → ack, registro de presencia consultable, silencio
> umbral detectado y recuperación al volver un latido. El umbral se baja
a 600 ms por configuración para que la prueba sea rápida; la lógica es
la misma que corre con los 5 min reales.
"""

import asyncio
import http.client
import json

import pytest
from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

from enlace_server.app import EnlaceServer
from enlace_server.config import Config

TOKEN = "token-de-prueba"
DEVICE = "Fake Phone"


@pytest.fixture()
def server_config(tmp_path):
    token_file = tmp_path / "pairing-token"
    token_file.write_text(TOKEN + "\n", encoding="utf-8")
    return Config(
        bind="127.0.0.1",
        port=0,  # puerto efímero
        token_file=token_file,
        state_file=tmp_path / "presence.json",
        silence_ms=600,
        check_seconds=0.1,
    )


async def _run_scenario(config: Config) -> None:
    server = EnlaceServer(config)
    async with serve(
        server.handle, config.bind, config.port, process_request=server.process_request
    ) as ws_server:
        port = ws_server.sockets[0].getsockname()[1]
        uri = f"ws://127.0.0.1:{port}/enlace"
        watcher = asyncio.create_task(server.watch_silence())
        try:
            # 1. Token inválido: la conexión se cierra en la autenticación.
            async with connect(uri) as ws:
                await ws.send(json.dumps({"type": "auth", "token": "malo"}))
                with pytest.raises(ConnectionClosed):
                    await ws.recv()

            # 2. Token válido + latido → ack y presencia registrada.
            async with connect(uri) as ws:
                await ws.send(
                    json.dumps(
                        {
                            "type": "auth",
                            "token": TOKEN,
                            "device": DEVICE,
                            "app": "Enlace",
                            "appVersion": "0.1.0",
                        }
                    )
                )
                await _heartbeat(ws)
                ack = json.loads(await ws.recv())
                assert ack["type"] == "ack"

                state = json.loads(config.state_file.read_text(encoding="utf-8"))
                record = state["devices"][DEVICE]
                assert record["batteryPct"] == 87
                assert record["network"] == "wifi"
                assert record["shizukuPresent"] is True
                assert record["connected"] is True
                assert record["silent"] is False

                # 3. /presence por HTTP exige el token y devuelve lo mismo.
                # (to_thread: una llamada HTTP bloqueante dentro del bucle
                # de eventos pararía también al servidor, que vive en él)
                status, body = await asyncio.to_thread(_http_get, port, "/presence", TOKEN)
                assert status == 200
                assert json.loads(body)["devices"][DEVICE]["batteryPct"] == 87
                status, _ = await asyncio.to_thread(_http_get, port, "/presence", "malo")
                assert status == 401
                status, _ = await asyncio.to_thread(_http_get, port, "/health", None)
                assert status == 200

                # 4. Silencio mayor que el umbral: detectado y registrado.
                await asyncio.sleep(1.0)
                state = json.loads(config.state_file.read_text(encoding="utf-8"))
                assert state["devices"][DEVICE]["silent"] is True

                # 5. Un latido nuevo: ack y recuperación registrada.
                await _heartbeat(ws)
                ack = json.loads(await ws.recv())
                assert ack["type"] == "ack"
                state = json.loads(config.state_file.read_text(encoding="utf-8"))
                assert state["devices"][DEVICE]["silent"] is False
        finally:
            watcher.cancel()


async def _heartbeat(ws) -> None:
    await ws.send(
        json.dumps(
            {
                "type": "heartbeat",
                "ts": 1766000000000,
                "device": DEVICE,
                "appVersion": "0.1.0",
                "batteryPct": 87,
                "charging": True,
                "network": "wifi",
                "foregroundApp": "com.marodriguezd.enlace",
                "shizukuPresent": True,
                "shizukuPackage": "moe.shizuku.privileged.api",
            }
        )
    )


def _http_get(port: int, path: str, token: str | None) -> tuple[int, str]:
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    conn.request("GET", path, headers=headers)
    resp = conn.getresponse()
    body = resp.read().decode("utf-8")
    conn.close()
    return resp.status, body


def test_full_protocol_with_fake_client(server_config):
    asyncio.run(_run_scenario(server_config))
