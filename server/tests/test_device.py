"""Pieza 5 de F2: la sesión de operaciones contra una app falsa que
implementa el protocolo completo (auth, presencia, órdenes, subida
verificada, descarga) con la semántica de la app real."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import os
from pathlib import Path

import pytest
import websockets

from enlace_server.client import ClientConfig
from enlace_server.device import DeviceError, DeviceSession

TOKEN = "d" * 64
JPEG = bytes(range(256)) * 40  # 10 240 bytes «de captura»


# The fake's mirror of the closed list (ops/catalog.json is the
# source of truth; scripts/check-catalog.py fails on drift). Ops
# without specific fake semantics get a generic ok in _order.
KNOWN_OPS = {
    "ping", "launch_app", "grant_permission", "revoke_permission",
    "uninstall", "install_from_path", "shell", "screen_tree", "tap",
    "swipe", "type_text", "press_key", "screenshot",
}


class FakeApp:
    def __init__(self) -> None:
        self.uploaded: dict[str, bytes] = {}
        self.installed: list[str] = []
        self.launched: list[str] = []

    async def handler(self, ws) -> None:
        auth = json.loads(await ws.recv())
        if auth.get("type") != "auth" or auth.get("token") != TOKEN:
            await ws.close(code=1008)
            return
        presence = asyncio.create_task(self._presence(ws))
        uploads: dict[str, dict] = {}
        try:
            async for raw in ws:
                frame = json.loads(raw)
                kind = frame.get("type")
                if kind == "order":
                    await self._order(ws, frame)
                elif kind == "upload_start":
                    uploads[frame["uploadId"]] = {
                        "name": frame["fileName"],
                        "size": frame["sizeBytes"],
                        "sha": frame["sha256"],
                        "chunks": {},
                    }
                    await ws.send(json.dumps(
                        {"type": "upload_ack", "uploadId": frame["uploadId"], "ok": True}
                    ))
                elif kind == "upload_chunk":
                    up = uploads[frame["uploadId"]]
                    up["chunks"][frame["seq"]] = base64.b64decode(frame["data"])
                    await ws.send(json.dumps(
                        {
                            "type": "upload_ack",
                            "uploadId": frame["uploadId"],
                            "ok": True,
                            "nextSeq": frame["seq"] + 1,
                        }
                    ))
                elif kind == "upload_finish":
                    up = uploads.pop(frame["uploadId"])
                    data = b"".join(up["chunks"][s] for s in sorted(up["chunks"]))
                    ok = (
                        len(data) == up["size"]
                        and hashlib.sha256(data).hexdigest() == up["sha"]
                    )
                    if ok:
                        path = f"/cache/uploads/{up['name']}"
                        self.uploaded[path] = data
                        await ws.send(json.dumps(
                            {
                                "type": "upload_ack",
                                "uploadId": frame["uploadId"],
                                "ok": True,
                                "path": path,
                            }
                        ))
                    else:
                        await ws.send(json.dumps(
                            {
                                "type": "upload_ack",
                                "uploadId": frame["uploadId"],
                                "ok": False,
                                "detail": "sha256 no coincide",
                            }
                        ))
                elif kind == "download_start":
                    download_id = frame["downloadId"]
                    chunk = 24 * 1024
                    for seq in range((len(JPEG) + chunk - 1) // chunk):
                        part = JPEG[seq * chunk : (seq + 1) * chunk]
                        await ws.send(json.dumps(
                            {
                                "type": "download_chunk",
                                "downloadId": download_id,
                                "seq": seq,
                                "data": base64.b64encode(part).decode(),
                            }
                        ))
                    await ws.send(json.dumps(
                        {"type": "download_finish", "downloadId": download_id, "ok": True}
                    ))
        finally:
            presence.cancel()

    async def _presence(self, ws) -> None:
        while True:
            await ws.send(json.dumps(
                {"type": "presence", "device": "Fake A059", "batteryPct": 99, "ts": 1}
            ))
            await asyncio.sleep(30)

    async def _order(self, ws, frame) -> None:
        op = frame["op"]
        args = frame.get("args", {})
        if op == "ping":
            result = {"ok": True, "detail": "pong"}
        elif op == "launch_app":
            self.launched.append(args["package"])
            result = {"ok": True, "detail": "lanzada"}
        elif op == "install_from_path":
            if args["path"] in self.uploaded:
                self.installed.append(args["path"])
                result = {"ok": True, "detail": "instalado"}
            else:
                result = {"ok": False, "detail": "no está en la bandeja"}
        elif op == "screenshot":
            result = {
                "ok": True,
                "detail": "captura lista",
                "output": json.dumps(
                    {
                        "downloadId": frame["id"],
                        "sizeBytes": len(JPEG),
                        "sha256": hashlib.sha256(JPEG).hexdigest(),
                        "chunkCount": 1,
                    }
                ),
            }
        elif op == "screen_tree":
            result = {"ok": True, "detail": "árbol", "output": "- FrameLayout"}
        elif op in KNOWN_OPS:
            result = {"ok": True, "detail": "ok (fake)"}
        else:
            result = {"ok": False, "detail": "fuera de la lista cerrada"}
        await ws.send(json.dumps(
            {"type": "result", "id": frame["id"], **result}
        ))


def run_with_app(app: FakeApp, scenario) -> None:
    async def main() -> None:
        async with websockets.serve(app.handler, "127.0.0.1", 0) as srv:
            port = srv.sockets[0].getsockname()[1]
            config = ClientConfig(host="127.0.0.1", port=port, proxy=None)
            await scenario(config)

    asyncio.run(main())


def test_order_roundtrip_and_closed_list():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            pong = await device.order("ping")
            assert pong["ok"] and pong["detail"] == "pong"
            bad = await device.order("factory_reset")
            assert bad["ok"] is False
            with pytest.raises(DeviceError):
                await device.order_checked("factory_reset")

    run_with_app(app, scenario)


def test_upload_and_install_flow(tmp_path: Path):
    app = FakeApp()
    apk = tmp_path / "aura.apk"
    payload = os.urandom(70_000)
    apk.write_bytes(payload)

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            result = await device.install_apk(apk)
        assert result["ok"]

    run_with_app(app, scenario)
    assert app.uploaded["/cache/uploads/aura.apk"] == payload
    assert app.installed == ["/cache/uploads/aura.apk"]


def test_screenshot_download_is_verified():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            data = await device.screenshot()
        assert data == JPEG

    run_with_app(app, scenario)


def test_screen_tree_output():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            tree = await device.screen_tree()
        assert "FrameLayout" in tree

    run_with_app(app, scenario)


def test_bad_token_never_reaches_operations():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        with pytest.raises(Exception):
            async with DeviceSession(config, "e" * 64) as device:
                await device.order("ping", timeout=3)

    run_with_app(app, scenario)
