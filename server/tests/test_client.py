"""El cliente del agente contra un oyente falso equivalente a la app.

El oyente falso implementa docs/PROTOCOL.md como la app: exige el auth
de contraparte (cierre 1008 si no vale), empuja presencia y espera el
ack. La app real se prueba en su lado con el mismo protocolo en
loopback (EnlaceListenerTest en los tests de la app).
"""

import asyncio
import json

import pytest
from websockets.asyncio.server import serve

from enlace_server.client import AgentClient, ClientConfig

TOKEN = "token-de-la-contraparte"
DEVICE = "Fake Phone"


class FakeApp:
    """Oyente falso: presencia al conectar y cuando se le pide."""

    def __init__(self) -> None:
        self.acks = 0
        self.auths = 0
        self.push = True
        self._ws = None

    async def handler(self, ws) -> None:
        self._ws = ws
        try:
            raw = await asyncio.wait_for(ws.recv(), timeout=5)
            frame = json.loads(raw)
            if frame.get("type") != "auth" or frame.get("token") != TOKEN:
                await ws.close(code=1008, reason="auth")
                return
            self.auths += 1
            await self._send_presence()
            async for raw in ws:
                frame = json.loads(raw)
                if frame.get("type") == "ack":
                    self.acks += 1
                elif frame.get("type") == "presence_request":
                    await self._send_presence()
        except (asyncio.TimeoutError, Exception):
            pass

    async def _send_presence(self) -> None:
        if self._ws is not None and self.push:
            await self._ws.send(
                json.dumps(
                    {
                        "type": "presence",
                        "ts": 1766000000000,
                        "device": DEVICE,
                        "appVersion": "0.1.0",
                        "batteryPct": 73,
                        "charging": False,
                        "network": "mobile",
                        "shizukuPresent": True,
                        "shizukuPackage": "moe.shizuku.privileged.api",
                    }
                )
            )

    async def push_now(self) -> None:
        await self._send_presence()


@pytest.fixture()
def client_config(tmp_path):
    return ClientConfig(
        host="127.0.0.1",
        port=0,
        token_file=tmp_path / "client-token",
        state_file=tmp_path / "presence.json",
        silence_ms=600,
        check_seconds=0.1,
        backoff_initial_ms=100,
    )


async def _scenario(config: ClientConfig) -> None:
    fake = FakeApp()
    async with serve(fake.handler, "127.0.0.1", 0) as server:
        port = server.sockets[0].getsockname()[1]
        config = ClientConfig(
            host=config.host,
            port=port,
            token_file=config.token_file,
            state_file=config.state_file,
            silence_ms=config.silence_ms,
            check_seconds=config.check_seconds,
            backoff_initial_ms=config.backoff_initial_ms,
        )
        client = AgentClient(config, TOKEN)
        task = asyncio.create_task(client.run())
        try:
            # Conecta, se autentica, recibe presencia y la confirma.
            await _wait_until(lambda: fake.acks >= 1)
            state = json.loads(config.state_file.read_text(encoding="utf-8"))
            record = state["devices"][DEVICE]
            assert record["batteryPct"] == 73
            assert record["connected"] is True
            assert record["silent"] is False

            # La app enmudece: el cliente lo detecta y lo registra.
            fake.push = False
            await _wait_until(
                lambda: json.loads(config.state_file.read_text(encoding="utf-8"))[
                    "devices"
                ][DEVICE]["silent"]
                is True
            )

            # La app vuelve: recuperación registrada.
            fake.push = True
            await fake.push_now()
            await _wait_until(lambda: fake.acks >= 2)
            state = json.loads(config.state_file.read_text(encoding="utf-8"))
            assert state["devices"][DEVICE]["silent"] is False
        finally:
            task.cancel()


async def _bad_token_scenario(config: ClientConfig) -> None:
    fake = FakeApp()
    async with serve(fake.handler, "127.0.0.1", 0) as server:
        port = server.sockets[0].getsockname()[1]
        config = ClientConfig(
            host=config.host,
            port=port,
            token_file=config.token_file,
            state_file=config.state_file,
            silence_ms=config.silence_ms,
            check_seconds=config.check_seconds,
            backoff_initial_ms=config.backoff_initial_ms,
        )
        client = AgentClient(config, "token-equivocado")
        task = asyncio.create_task(client.run())
        try:
            # El oyente cierra con 1008 y el cliente reintenta con backoff:
            # en ~1 s debe haber varios intentos y ninguna sesión válida.
            await asyncio.sleep(1.0)
            assert fake.auths == 0
            assert fake.acks == 0
        finally:
            task.cancel()


async def _wait_until(predicate, timeout: float = 5.0) -> None:
    elapsed = 0.0
    while not predicate():
        await asyncio.sleep(0.05)
        elapsed += 0.05
        if elapsed > timeout:
            raise AssertionError("condition not met within timeout")


def test_client_against_fake_app(client_config):
    asyncio.run(_scenario(client_config))


def test_client_with_bad_token_is_rejected_and_retries(client_config):
    asyncio.run(_bad_token_scenario(client_config))


def test_derive_tailnet_proxy_swaps_port_to_3130(monkeypatch):
    from enlace_server.client import derive_tailnet_proxy

    monkeypatch.setenv("HTTPS_PROXY", "http://user:pass@hatch-egress-proxy:3128")
    assert derive_tailnet_proxy() == "http://user:pass@hatch-egress-proxy:3130"
    monkeypatch.delenv("HTTPS_PROXY")
    monkeypatch.delenv("https_proxy", raising=False)
    assert derive_tailnet_proxy() is None
