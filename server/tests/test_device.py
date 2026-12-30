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
from enlace_server import device as device_module
from enlace_server.device import DeviceError, DeviceSession

TOKEN = "d" * 64
JPEG = bytes(range(256)) * 40  # 10 240 bytes «de captura»


# The fake's mirror of the closed list (ops/catalog.json is the
# source of truth; scripts/check-catalog.py fails on drift). Ops
# without specific fake semantics get a generic ok in _order.
KNOWN_OPS = {
    "ping", "launch_app", "grant_permission", "revoke_permission",
    "uninstall", "force_stop", "install_from_path", "shell", "screen_tree", "tap",
    "swipe", "type_text", "press_key", "screenshot",
    "logcat", "tombstone", "meminfo", "fetch_batch", "push_batch", "tap_input", "swipe_input", "input_sequence",
}

# The fake's mirror of the bridge catalog (ops/catalog.json
# "bridges"; scripts/check-catalog.py fails on drift).
KNOWN_BRIDGES = {
    "vm_service_tunnel",
}


class FakeApp:
    def __init__(self) -> None:
        self.uploaded: dict[str, bytes] = {}
        self.installed: list[str] = []
        self.launched: list[str] = []
        self.pushed: list[dict] = []
        self.input_events: list[tuple] = []
        # Upload mirror: seqs whose first ack is swallowed, to prove
        # the client resends and the receiver re-acks idempotently.
        self.drop_chunk_acks: set[int] = set()
        # Bridges: an echo endpoint behind every accepted bridge.
        self.bridges: dict[str, dict] = {}
        self.bridges_closed: list[str] = []
        # Queue semantics (P2 mirror): commands by id, an execution
        # log (one entry per real execution — dedupe keeps it at 1)
        # and a mini history with seq for sync_history.
        self.page_size: int | None = None  # history_sync paging (app, 23 dic 2026)
        # Vía rápida de subida (F3): la app falsa solo la anuncia si
        # el test lo pide; las tramas binarias recibidas se anotan.
        self.binary_uploads = False
        self.binary_frames: list[int] = []
        # S1: seqs binarias recibidas, en orden de llegada.
        self.binary_seqs: list[int] = []
        # S1: los datos se escriben pero ningún ack binario sale
        # (solo responde la sonda upload_status, por la vía de texto).
        self.mute_binary_acks = False
        # S1: la primera llegada de estas seqs se descarta entera
        # (hueco real: ni se escribe ni avanza la marca).
        self.drop_binary_chunks: set[int] = set()
        # S1: tras el ack de upload_start, la conexión se cierra.
        self.close_after_upload_start = False
        self.commands: dict[str, dict] = {}
        self.executions: list[str] = []
        self.history: list[dict] = []
        self._seq = 0

    def _record(self, cmd, batch, op, status, ok, detail) -> None:
        self._seq += 1
        self.history.append(
            {
                "seq": self._seq, "cmd": cmd, "batch": batch, "op": op,
                "status": status, "ok": ok, "detail": detail,
                "counterpart": "test", "summary": "", "ts": self._seq,
            }
        )

    async def handler(self, ws) -> None:
        auth = json.loads(await ws.recv())
        if auth.get("type") != "auth" or auth.get("token") != TOKEN:
            await ws.close(code=1008)
            return
        presence = asyncio.create_task(self._presence(ws))
        uploads: dict[str, dict] = {}
        try:
            async for raw in ws:
                if isinstance(raw, (bytes, bytearray)):
                    await self._upload_binary_frame(ws, uploads, bytes(raw))
                    continue
                frame = json.loads(raw)
                kind = frame.get("type")
                if kind == "order":
                    await self._order(ws, frame)
                elif kind == "bridge_open":
                    await self._bridge_open(ws, frame)
                elif kind == "bridge_data":
                    # Echo: the same chunk comes back, plus the
                    # cumulative window ack the real app sends.
                    await ws.send(json.dumps(
                        {
                            "type": "bridge_data",
                            "bridge": frame["bridge"],
                            "seq": frame["seq"],
                            "data": frame["data"],
                        }
                    ))
                    await ws.send(json.dumps(
                        {
                            "type": "bridge_ack",
                            "bridge": frame["bridge"],
                            "ok": True,
                            "upto": frame["seq"],
                        }
                    ))
                elif kind == "bridge_ack":
                    pass  # the client's window acks: nothing to do
                elif kind == "bridge_close":
                    self.bridges.pop(frame["bridge"], None)
                    self.bridges_closed.append(frame["bridge"])
                elif kind == "batch":
                    await self._batch(ws, frame)
                elif kind == "batch_status":
                    await self._batch_status(ws, frame)
                elif kind == "sync_history":
                    since = int(frame.get("sinceSeq", 0))
                    entries = [e for e in self.history if e["seq"] > since]
                    page = {"type": "history_sync", "entries": entries, "lastSeq": self._seq}
                    if self.page_size is not None:
                        slice_ = entries[: self.page_size]
                        page["entries"] = slice_
                        page["more"] = len(entries) > len(slice_)
                        page["nextSince"] = slice_[-1]["seq"] if slice_ else since
                    await ws.send(json.dumps(page))
                elif kind == "upload_start":
                    uploads[frame["uploadId"]] = {
                        "name": frame["fileName"],
                        "size": frame["sizeBytes"],
                        "sha": frame["sha256"],
                        "data": bytearray(),
                        "next": 0,
                    }
                    await ws.send(json.dumps(
                        {
                            "type": "upload_ack",
                            "uploadId": frame["uploadId"],
                            "ok": True,
                            "binary": self.binary_uploads,
                        }
                    ))
                    if self.close_after_upload_start:
                        await ws.close()
                        return
                elif kind == "upload_status":
                    up = uploads.get(frame["uploadId"])
                    await ws.send(json.dumps(
                        {
                            "type": "upload_ack",
                            "uploadId": frame["uploadId"],
                            "ok": up is not None,
                            "nextSeq": up["next"] if up else 0,
                        }
                    ))
                elif kind == "upload_chunk":
                    up = uploads[frame["uploadId"]]
                    seq = frame["seq"]
                    if seq == up["next"]:
                        up["data"] += base64.b64decode(frame["data"])
                        up["next"] += 1
                    elif seq == up["next"] - 1 and up["next"] > 0:
                        pass  # retransmisión del último: re-ack sin reescribir
                    else:
                        uploads.pop(frame["uploadId"], None)
                        await ws.send(json.dumps(
                            {
                                "type": "upload_ack",
                                "uploadId": frame["uploadId"],
                                "ok": False,
                                "detail": f"seq esperado {up['next']}, recibido {seq} (subida abortada)",
                            }
                        ))
                        continue
                    if seq in self.drop_chunk_acks:
                        self.drop_chunk_acks.discard(seq)
                        continue  # el ack se pierde por el camino
                    await ws.send(json.dumps(
                        {
                            "type": "upload_ack",
                            "uploadId": frame["uploadId"],
                            "ok": True,
                            "nextSeq": up["next"],
                        }
                    ))
                elif kind == "upload_finish":
                    up = uploads.pop(frame["uploadId"])
                    data = bytes(up["data"])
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
                elif kind == "fetch_ack":
                    pass  # el fake no aplica ventana: transmite y punto
                elif kind == "fetch_start":
                    batch_id = frame["batchId"]
                    entries = self.fetch_batches.get(batch_id, [])
                    ok_count = 0
                    fail_count = 0
                    for index, entry in enumerate(entries):
                        await ws.send(json.dumps({
                            "type": "fetch_file", "batchId": batch_id,
                            "index": index, "name": entry["name"],
                            "size": entry["size"], "ok": entry["ok"],
                            "detail": entry["detail"],
                        }))
                        if not entry["ok"]:
                            fail_count += 1
                            continue
                        data = self.FETCH_DISK[entry["path"]]
                        chunk = 64 * 1024
                        for off in range(0, len(data), chunk):
                            await ws.send(data[off:off + chunk])
                        await ws.send(json.dumps({
                            "type": "fetch_file_end", "batchId": batch_id,
                            "index": index, "ok": True,
                            "sha256": hashlib.sha256(data).hexdigest(),
                            "detail": "",
                        }))
                        ok_count += 1
                    await ws.send(json.dumps({
                        "type": "fetch_finish", "batchId": batch_id,
                        "ok": fail_count == 0,
                        "okCount": ok_count, "failCount": fail_count,
                    }))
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

    async def _bridge_open(self, ws, frame) -> None:
        bridge = frame["bridge"]
        use = frame.get("use", "")
        package = (frame.get("args") or {}).get("package", "")
        if use not in KNOWN_BRIDGES:
            detail = f"uso de puente fuera del catálogo: {use}"
        elif not package.startswith("com.marodriguezd."):
            detail = f"el túnel es solo para paquetes de la flota: {package}"
        else:
            self.bridges[bridge] = {"use": use, "package": package}
            await ws.send(json.dumps(
                {"type": "bridge_ack", "bridge": bridge, "ok": True, "port": 43210}
            ))
            return
        await ws.send(json.dumps(
            {"type": "bridge_ack", "bridge": bridge, "ok": False, "detail": detail}
        ))

    async def _presence(self, ws) -> None:
        while True:
            await ws.send(json.dumps(
                {"type": "presence", "device": "Fake Phone", "batteryPct": 99, "ts": 1}
            ))
            await asyncio.sleep(30)

    # fetch_batch: el disco fingido y los batches preparados.
    FETCH_DISK: dict = {}
    fetch_batches: dict = {}

    def _execute(self, op, args, frame_id) -> dict:
        """The fake's per-op semantics (no protocol wrapping)."""
        if op == "ping":
            return {"ok": True, "detail": "pong"}
        if op == "launch_app":
            self.launched.append(args["package"])
            return {"ok": True, "detail": "lanzada"}
        if op == "install_from_path":
            if args["path"] in self.uploaded:
                self.installed.append(args["path"])
                return {"ok": True, "detail": "instalado"}
            return {"ok": False, "detail": "no está en la bandeja"}
        if op == "fetch_batch":
            paths = json.loads(args["paths"])
            entries = []
            for path in paths:
                data = self.FETCH_DISK.get(path)
                if data is None:
                    entries.append({
                        "path": path, "name": path.rsplit("/", 1)[-1],
                        "size": 0, "ok": False,
                        "detail": "no se pudo leer (stat falló)",
                    })
                else:
                    entries.append({
                        "path": path, "name": path.rsplit("/", 1)[-1],
                        "size": len(data), "ok": True, "detail": "",
                    })
            batch_id = f"fetch-{frame_id}"
            self.fetch_batches[batch_id] = entries
            return {
                "ok": True,
                "detail": "fetch_batch (fake)",
                "output": json.dumps({"batchId": batch_id, "files": entries}),
            }
        if op == "push_batch":
            manifest = json.loads(args["files"])
            verdicts = []
            for entry in manifest:
                name = entry["path"].rsplit("/", 1)[-1]
                if entry["path"] not in self.uploaded:
                    verdicts.append({
                        "path": entry["path"], "name": name,
                        "dest": f"/storage/emulated/0/Download/{name}",
                        "size": 0, "sha256": "", "ok": False,
                        "detail": "no está en la bandeja de subidas",
                    })
                elif name == "ya-existe.bin" and entry.get("overwrite") != "true":
                    verdicts.append({
                        "path": entry["path"], "name": name,
                        "dest": "/storage/emulated/0/Download/ya-existe.bin",
                        "size": 0, "sha256": "", "ok": False,
                        "detail": "ya existe en destino y overwrite es false",
                    })
                else:
                    self.pushed.append(entry)
                    verdicts.append({
                        "path": entry["path"], "name": name,
                        "dest": f"/storage/emulated/0/Download/{name}",
                        "size": 0, "sha256": "", "ok": True,
                        "detail": "entregado y verificado en destino",
                    })
            ok_count = sum(1 for v in verdicts if v["ok"])
            return {
                "ok": True,
                "detail": f"push_batch (fake): {ok_count}/{len(verdicts)}",
                "output": json.dumps({"files": verdicts}),
            }
        if op == "screenshot":
            return {
                "ok": True,
                "detail": "captura lista",
                "output": json.dumps(
                    {
                        "downloadId": frame_id,
                        "sizeBytes": len(JPEG),
                        "sha256": hashlib.sha256(JPEG).hexdigest(),
                        "chunkCount": 1,
                    }
                ),
            }
        if op == "screen_tree":
            return {"ok": True, "detail": "árbol", "output": "- FrameLayout"}
        if op == "logcat":
            return {
                "ok": True,
                "detail": f"logcat {args.get('buffer', 'crash')} de {args['package']}",
                "output": "F libc: Fatal signal 6 (SIGABRT) en com.marodriguezd.aura",
            }
        if op == "tombstone":
            return {
                "ok": True,
                "detail": f"tombstone más reciente de {args['package']}",
                "output": "== /data/tombstones/tombstone_03 ==\n"
                "Cmdline: com.marodriguezd.aura",
            }
        if op == "tap_input":
            self.input_events.append(("tap", int(args["x"]), int(args["y"])))
            return {"ok": True, "detail": "toque input"}
        if op == "swipe_input":
            self.input_events.append((
                "swipe", int(args["x1"]), int(args["y1"]),
                int(args["x2"]), int(args["y2"]),
            ))
            return {"ok": True, "detail": "deslizamiento input"}
        if op == "input_sequence":
            steps = json.loads(args["steps"])
            for step in steps:
                kind = step["do"]
                if kind == "tap_input":
                    self.input_events.append(
                        ("tap", int(step["x"]), int(step["y"])))
                elif kind == "swipe_input":
                    self.input_events.append((
                        "swipe", int(step["x1"]), int(step["y1"]),
                        int(step["x2"]), int(step["y2"]),
                    ))
                elif kind == "wait":
                    self.input_events.append(("wait", int(step["ms"])))
            result = {
                "ok": True,
                "detail": f"secuencia completada: {len(steps)} pasos",
            }
            if args.get("capture") != "false":
                result["output"] = json.dumps(
                    {
                        "downloadId": frame_id,
                        "sizeBytes": len(JPEG),
                        "sha256": hashlib.sha256(JPEG).hexdigest(),
                        "chunkCount": 1,
                    }
                )
            return result
        if op in KNOWN_OPS:
            return {"ok": True, "detail": "ok (fake)"}
        return {"ok": False, "detail": "fuera de la lista cerrada"}

    async def _run_command(self, ws, cmd, op, args, frame_id, batch="") -> None:
        """Queue execution of one command: record, execute, record, answer."""
        self.executions.append(cmd)
        result = self._execute(op, args, frame_id)
        self.commands[cmd] = {
            "op": op, "batch": batch, "status": "done",
            "ok": result["ok"], "detail": result["detail"],
        }
        self._record(cmd, batch, op, "final", result["ok"], result["detail"])
        await ws.send(json.dumps(
            {"type": "result", "id": frame_id, "cmd": cmd, **result}
        ))

    async def _order(self, ws, frame) -> None:
        cmd = frame.get("cmd") or frame["id"]
        known = self.commands.get(cmd)
        if known and known["status"] == "done":
            await ws.send(json.dumps(
                {
                    "type": "result", "id": frame["id"], "cmd": cmd,
                    "ok": known["ok"], "detail": known["detail"],
                    "deduped": True,
                }
            ))
            return
        if known and known["status"] == "queued":
            await ws.send(json.dumps({"type": "ack", "id": frame["id"], "cmd": cmd}))
            return
        self.commands[cmd] = {
            "op": frame["op"], "batch": "", "status": "queued",
            "ok": False, "detail": "aceptado en cola",
        }
        self._record(cmd, "", frame["op"], "accepted", False, "aceptado en cola")
        await ws.send(json.dumps({"type": "ack", "id": frame["id"], "cmd": cmd}))
        await self._run_command(
            ws, cmd, frame["op"], frame.get("args", {}), frame["id"]
        )

    async def _batch(self, ws, frame) -> None:
        batch = frame["batch"]
        ops = frame.get("ops", [])
        bad = next((s for s in ops if s.get("op") not in KNOWN_OPS), None)
        if bad is not None or not ops:
            detail = "conjunto vacío" if not ops else f"operación fuera de la lista: {bad.get('op')}"
            await ws.send(json.dumps(
                {"type": "batch_ack", "batch": batch, "accepted": False, "detail": detail}
            ))
            return
        prepared = []
        for spec in ops:
            cmd = spec.get("cmd") or f"{batch}-{len(prepared)}"
            if cmd not in self.commands:
                self.commands[cmd] = {
                    "op": spec["op"], "batch": batch, "status": "queued",
                    "ok": False, "detail": "aceptado en cola",
                }
                self._record(cmd, batch, spec["op"], "accepted", False, "aceptado en cola")
            prepared.append((cmd, spec))
        await ws.send(json.dumps(
            {"type": "batch_ack", "batch": batch, "accepted": True, "count": len(prepared)}
        ))
        for cmd, spec in prepared:
            if self.commands[cmd]["status"] == "done":
                continue
            await self._run_command(
                ws, cmd, spec["op"], spec.get("args", {}), f"{batch}/{cmd}", batch=batch
            )

    async def _batch_status(self, ws, frame) -> None:
        batch = frame["batch"]
        states = [
            {
                "cmd": cmd, "op": c["op"], "status": c["status"],
                "ok": c["ok"], "detail": c["detail"],
            }
            for cmd, c in self.commands.items()
            if c["batch"] == batch
        ]
        await ws.send(json.dumps(
            {
                "type": "batch_status", "batch": batch,
                "done": bool(states) and all(s["status"] == "done" for s in states),
                "ops": states,
            }
        ))


    async def _upload_binary_frame(self, ws, uploads, raw: bytes) -> None:
        """Una trama binaria de subida (F3): [16 B id][4 B seq][datos].

        Misma disciplina que la app: en orden escribe, duplicado
        re-confirma sin reescribir, hueco responde la marca sin
        abortar; toda salida es un ack acumulativo con nextSeq.
        """
        upload_id = raw[:16].hex()
        seq = int.from_bytes(raw[16:20], "big")
        self.binary_frames.append(len(raw))
        self.binary_seqs.append(seq)
        up = uploads.get(upload_id)
        if up is None:
            await ws.send(json.dumps(
                {
                    "type": "upload_ack",
                    "uploadId": upload_id,
                    "ok": False,
                    "detail": f"subida desconocida: {upload_id}",
                }
            ))
            return
        if seq in self.drop_binary_chunks:
            self.drop_binary_chunks.discard(seq)
            # Hueco: no se escribe; la marca no avanza (abajo se
            # responde con la marca actual, como la app real).
        elif seq == up["next"]:
            up["data"] += raw[20:]
            up["next"] += 1
        if self.mute_binary_acks:
            return
        await ws.send(json.dumps(
            {
                "type": "upload_ack",
                "uploadId": upload_id,
                "ok": True,
                "nextSeq": up["next"],
            }
        ))


def run_with_app(app: FakeApp, scenario) -> None:
    async def main() -> None:
        # max_size: la librería corta a 1 MiB por defecto y un chunk
        # binario de la vía rápida es 1 MiB + cabecera (la app real
        # acepta hasta 1 MiB + 1024; aquí se deja margen).
        async with websockets.serve(app.handler, "127.0.0.1", 0, max_size=4 * 1024 * 1024) as srv:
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


def test_upload_survives_a_lost_chunk_ack(tmp_path: Path, monkeypatch):
    """Un ack perdido ya no mata la subida: el cliente reenvía el
    chunk y la app lo re-confirma sin reescribirlo (el hash final
    sigue mandando). Réplica del fallo real con un APK de 86 MB."""
    app = FakeApp()
    app.drop_chunk_acks = {1}
    monkeypatch.setattr(device_module, "ACK_TIMEOUT_S", 0.2)
    apk = tmp_path / "grande.apk"
    payload = os.urandom(70_000)
    apk.write_bytes(payload)

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            path = await device.upload_apk(apk)
        assert path == "/cache/uploads/grande.apk"

    run_with_app(app, scenario)
    assert app.uploaded["/cache/uploads/grande.apk"] == payload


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


def test_logcat_and_tombstone_wrappers():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            crash = await device.logcat("com.marodriguezd.aura", minutes=30)
            stone = await device.tombstone("com.marodriguezd.aura")
        assert "SIGABRT" in crash
        assert "Cmdline: com.marodriguezd.aura" in stone

    run_with_app(app, scenario)


def test_input_injection_wrappers():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            await device.tap_input(540, 1200)
            await device.swipe_input(100, 2000, 100, 500, duration_ms=450)
        assert app.input_events == [
            ("tap", 540, 1200),
            ("swipe", 100, 2000, 100, 500),
        ]

    run_with_app(app, scenario)


def test_input_sequence_wrapper_drives_blind_and_returns_one_capture():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            result, shot = await device.input_sequence([
                {"do": "tap_input", "x": 540, "y": 1200},
                {"do": "wait", "ms": 500},
                {"do": "swipe_input", "x1": 540, "y1": 1800,
                 "x2": 540, "y2": 600},
            ])
            _, shotless = await device.input_sequence(
                [{"do": "tap_input", "x": 1, "y": 2}], capture=False)
        assert app.input_events == [
            ("tap", 540, 1200),
            ("wait", 500),
            ("swipe", 540, 1800, 540, 600),
            ("tap", 1, 2),
        ]
        assert "3 pasos" in result["detail"]
        assert shot == JPEG
        assert shotless is None

    run_with_app(app, scenario)


def test_bad_token_never_reaches_operations():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        with pytest.raises(Exception):
            async with DeviceSession(config, "e" * 64) as device:
                await device.order("ping", timeout=3)

    run_with_app(app, scenario)


def test_resent_command_is_deduped_not_reexecuted():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            first = await device.order("launch_app", {"package": "com.marodriguezd.aura"}, cmd="cmd-1")
            assert first["ok"] and not first.get("deduped")
            resent = await device.order("launch_app", {"package": "com.marodriguezd.aura"}, cmd="cmd-1")
            assert resent["ok"] and resent.get("deduped") is True
            assert app.executions.count("cmd-1") == 1
            assert app.launched == ["com.marodriguezd.aura"]

    run_with_app(app, scenario)


def test_batch_runs_whole_and_status_folds():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            ack = await device.submit_batch(
                [
                    {"op": "ping"},
                    {"op": "launch_app", "args": {"package": "com.marodriguezd.aura"}},
                ],
                batch_id="lote-1",
            )
            assert ack["accepted"] is True and ack["count"] == 2
            status = await device.batch_status("lote-1")
            assert status["done"] is True
            assert [o["status"] for o in status["ops"]] == ["done", "done"]
            assert app.launched == ["com.marodriguezd.aura"]

    run_with_app(app, scenario)


def test_batch_with_a_bad_op_is_rejected_whole():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            ack = await device.submit_batch(
                [
                    {"op": "launch_app", "args": {"package": "com.marodriguezd.aura"}},
                    {"op": "factory_reset"},
                ],
                batch_id="lote-malo",
            )
            assert ack["accepted"] is False
            assert app.launched == []
            assert app.executions == []

    run_with_app(app, scenario)


def test_vm_tunnel_echoes_bytes_end_to_end():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            tunnel = await device.open_vm_tunnel("com.marodriguezd.mountain")
            assert tunnel.remote_port == 43210
            assert tunnel.uri("tok123") == f"http://127.0.0.1:{tunnel.port}/tok123/"
            reader, writer = await asyncio.open_connection("127.0.0.1", tunnel.port)
            writer.write(b"GET / HTTP/1.0\r\n\r\n")
            await writer.drain()
            echoed = await asyncio.wait_for(reader.readexactly(18), timeout=5)
            assert echoed == b"GET / HTTP/1.0\r\n\r\n"
            writer.close()
            await tunnel.close()
            assert tunnel.closed
        assert app.bridges_closed, "el cierre llegó a la app falsa"

    run_with_app(app, scenario)


def test_vm_tunnel_rejections():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            with pytest.raises(DeviceError):
                await device.open_vm_tunnel("com.example.otra")
            with pytest.raises(DeviceError):
                await device._open_bridge("generic_tcp", {"package": "com.marodriguezd.mountain"})
        assert app.bridges == {}

    run_with_app(app, scenario)


def test_sync_history_collects_what_was_missed():
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            await device.order("ping", cmd="sync-1")
            sync = await device.sync_history(0)
            seqs = [e["seq"] for e in sync["entries"]]
            assert seqs == sorted(seqs) and len(seqs) >= 2
            assert sync["lastSeq"] == seqs[-1]
            empty = await device.sync_history(sync["lastSeq"])
            assert empty["entries"] == []

    run_with_app(app, scenario)


def test_sync_history_follows_pages():
    """La app pagina history_sync; el cliente junta las páginas (23 dic 2026)."""
    app = FakeApp()
    app.page_size = 2

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            for i in range(3):
                await device.order("ping", cmd=f"page-{i}")
            sync = await device.sync_history(0)
            seqs = [e["seq"] for e in sync["entries"]]
            assert len(seqs) >= 5 and seqs == sorted(seqs)
            assert sync["lastSeq"] == seqs[-1]

    run_with_app(app, scenario)


def test_upload_binary_windowed_fast_path(tmp_path: Path):
    """F3: con la vía anunciada, la subida va en tramas binarias de
    1 MiB con ventana, y el contenido llega íntegro (el SHA-256
    del finish manda, como en la vía original)."""
    app = FakeApp()
    app.binary_uploads = True
    apk = tmp_path / "grande.apk"
    payload = os.urandom(2_500_000)  # 3 chunks binarios de 1 MiB (el último, parcial)
    apk.write_bytes(payload)

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            path = await device.upload_apk(apk)
        assert path == "/cache/uploads/grande.apk"

    run_with_app(app, scenario)
    assert app.uploaded["/cache/uploads/grande.apk"] == payload
    assert len(app.binary_frames) == 3
    assert max(app.binary_frames) > 1024 * 1024  # chunks reales de 1 MiB


def test_upload_binary_lost_acks_probe_without_resend(tmp_path: Path, monkeypatch):
    """S1: si los acks binarios se pierden pero los datos llegan,
    la sonda de estado recupera la marca verdadera y NO se
    reenvía ni un chunk (el reenvío ciego de la ventana era el
    bug: 8 MiB duplicados sobre el TCP congestionado)."""
    app = FakeApp()
    app.binary_uploads = True
    app.mute_binary_acks = True
    monkeypatch.setattr(device_module, "BINARY_CHUNK_BYTES", 30_000)
    monkeypatch.setattr(device_module, "STALL_TIMEOUT_S", 0.3)
    apk = tmp_path / "grande.apk"
    payload = os.urandom(70_000)  # 3 chunks de 30_000
    apk.write_bytes(payload)

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            path = await device.upload_apk(apk)
        assert path == "/cache/uploads/grande.apk"

    run_with_app(app, scenario)
    assert app.uploaded["/cache/uploads/grande.apk"] == payload
    assert app.binary_seqs == [0, 1, 2]  # cada chunk, una sola vez


def test_upload_binary_gap_resends_only_the_tail(tmp_path: Path, monkeypatch):
    """S1: con un hueco real (un chunk se pierde de camino), la
    sonda revela la marca y se reenvía solo la cola perdida —
    el chunk ya escrito no se repite."""
    app = FakeApp()
    app.binary_uploads = True
    app.drop_binary_chunks = {1}
    monkeypatch.setattr(device_module, "BINARY_CHUNK_BYTES", 30_000)
    monkeypatch.setattr(device_module, "STALL_TIMEOUT_S", 0.3)
    apk = tmp_path / "grande.apk"
    payload = os.urandom(70_000)
    apk.write_bytes(payload)

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            path = await device.upload_apk(apk)
        assert path == "/cache/uploads/grande.apk"

    run_with_app(app, scenario)
    assert app.uploaded["/cache/uploads/grande.apk"] == payload
    assert app.binary_seqs == [0, 1, 2, 1, 2]  # la cola, no la ventana


def test_upload_binary_session_death_wakes_immediately(tmp_path: Path):
    """S1: si la sesión muere a mitad de subida (EOF limpio
    incluido), la subida despierta en 0 ms con la causa — antes
    el EOF no fallaba ningún futuro y la subida lo descubría
    por timeouts de atasco, decenas de segundos después."""
    app = FakeApp()
    app.binary_uploads = True
    app.close_after_upload_start = True
    apk = tmp_path / "grande.apk"
    apk.write_bytes(os.urandom(70_000))
    marcas: dict[str, float] = {}

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            marcas["t0"] = asyncio.get_running_loop().time()
            with pytest.raises(device_module.DeviceError):
                await device.upload_apk(apk)
            marcas["t1"] = asyncio.get_running_loop().time()

    run_with_app(app, scenario)
    assert marcas["t1"] - marcas["t0"] < 10  # ni un timeout de atasco (15 s)


class _WsMudo:
    """Sustituto del websocket para los tests del watchdog: su
    ping() devuelve un futuro que nunca se completa (un peer que
    no responde pongs) y su close() deja constancia. El watchdog
    lee device._ws en cada vuelta, así que sustituirlo tras
    conectar surte efecto."""

    def __init__(self) -> None:
        self.closed = False

    async def ping(self):
        return asyncio.get_running_loop().create_future()

    async def close(self) -> None:
        self.closed = True


def test_watchdog_idle_detects_a_mute_peer(monkeypatch):
    """S1 / crítica PR #40 (H-1): el ping de reposo espera el
    PONG de verdad. Con la forma rota (wait_for sobre la
    corrutina de ping, que termina al enviar) el timeout nunca
    medía el pong y el watchdog jamás cerraba: este test se
    quedaría esperando hasta su propia aserción."""
    monkeypatch.setattr(device_module, "IDLE_PING_INTERVAL_S", 0.2)
    monkeypatch.setattr(device_module, "IDLE_PING_TIMEOUT_S", 0.3)
    app = FakeApp()
    stub = _WsMudo()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            device._ws = stub  # el peer deja de responder pongs
            t0 = asyncio.get_running_loop().time()
            while not stub.closed:
                if asyncio.get_running_loop().time() - t0 > 12:
                    raise AssertionError("el watchdog no cerró la sesión muda")
                await asyncio.sleep(0.1)

    run_with_app(app, scenario)
    assert stub.closed


def test_watchdog_transfer_aborts_without_progress(monkeypatch):
    """S1 / crítica PR #40 (L-3): en modo transferencia el
    watchdog cierra la sesión cuando el progreso real de bytes
    se para más allá del umbral."""
    monkeypatch.setattr(device_module, "TRANSFER_STALL_ABORT_S", 1.0)
    app = FakeApp()
    stub = _WsMudo()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            device._ws = stub
            device._transfers_activos = 1
            device._ultimo_progreso = asyncio.get_running_loop().time() - 60
            t0 = asyncio.get_running_loop().time()
            while not stub.closed:
                if asyncio.get_running_loop().time() - t0 > 12:
                    raise AssertionError("el watchdog no abortó la transferencia muerta")
                await asyncio.sleep(0.1)

    run_with_app(app, scenario)
    assert stub.closed


def test_upload_without_binary_announce_uses_legacy(tmp_path: Path):
    """Sin el anuncio en upload_start, el cliente se queda en la
    vía base64 original: compatibilidad con apps anteriores a F3."""
    app = FakeApp()
    apk = tmp_path / "viejo.apk"
    payload = os.urandom(70_000)
    apk.write_bytes(payload)

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            path = await device.upload_apk(apk)
        assert path == "/cache/uploads/viejo.apk"

    run_with_app(app, scenario)
    assert app.uploaded["/cache/uploads/viejo.apk"] == payload
    assert app.binary_frames == []


def test_fetch_files_harvests_a_batch_with_per_file_verdicts(tmp_path: Path):
    app = FakeApp()
    srt = "1\n00:00:01,000 --> 00:00:02,000\nHola\n".encode()
    big = bytes(range(256)) * 900  # 230_400 bytes: varios chunks
    FakeApp.FETCH_DISK = {
        "/storage/emulated/0/Android/data/com.marodriguezd.auratranscribe/files/bench/clip1.srt": srt,
        "/storage/emulated/0/Download/clip1.srt": big,
    }

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            results = await device.fetch_files(
                [
                    "/storage/emulated/0/Android/data/com.marodriguezd.auratranscribe/files/bench/clip1.srt",
                    "/storage/emulated/0/Download/no-esta.srt",
                    "/storage/emulated/0/Download/clip1.srt",
                ],
                tmp_path,
            )
        assert [r["ok"] for r in results] == [True, False, True]
        assert "stat" in results[1]["detail"]
        first = Path(results[0]["local"])
        third = Path(results[2]["local"])
        assert first.read_bytes() == srt
        assert third.read_bytes() == big
        # Colisión de nombre dentro del batch: sufijo determinista.
        assert first.name == "clip1.srt"
        assert third.name == "clip1.srt__2"
        # Sin temporales huérfanos.
        assert not list(tmp_path.glob("*.part"))

    run_with_app(app, scenario)


def test_push_files_delivers_a_batch_with_per_file_verdicts(tmp_path: Path):
    app = FakeApp()
    good = tmp_path / "modelo.gguf"
    good.write_bytes(b"pesos" * 100)
    blocked = tmp_path / "ya-existe.bin"
    blocked.write_bytes(b"choque de nombre")

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            results = await device.push_files(
                [
                    {"local": good, "dest": "downloads"},
                    {"local": blocked, "dest": "downloads"},
                    {
                        "local": good,
                        "dest": "external",
                        "package": "com.marodriguezd.auratranscribe",
                        "subdir": "packs",
                    },
                ]
            )
        # Un fallo dentro del lote no tumba el resto: veredictos
        # por fichero, en el orden pedido.
        assert [r["ok"] for r in results] == [True, False, True]
        assert "ya existe" in results[1]["detail"]
        assert results[0]["dest"].endswith("/Download/modelo.gguf")
        # El manifiesto viajó con los destinos pedidos.
        assert [p["dest"] for p in app.pushed] == ["downloads", "external"]
        assert app.pushed[1]["package"] == "com.marodriguezd.auratranscribe"
        assert app.pushed[1]["subdir"] == "packs"

    run_with_app(app, scenario)


def test_push_files_survives_a_missing_local_file(tmp_path: Path):
    app = FakeApp()
    good = tmp_path / "presente.bin"
    good.write_bytes("aquí estoy".encode())

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            results = await device.push_files(
                [
                    {"local": tmp_path / "fantasma.bin", "dest": "downloads"},
                    {"local": good, "dest": "downloads"},
                ]
            )
        # El fichero que no existe falla solo él; el lote sigue.
        assert [r["ok"] for r in results] == [False, True]
        assert "la subida falló" in results[0]["detail"]

    run_with_app(app, scenario)


def test_fetch_files_refuses_a_second_harvest_on_the_same_session(tmp_path: Path):
    app = FakeApp()

    async def scenario(config: ClientConfig) -> None:
        async with DeviceSession(config, TOKEN) as device:
            device._fetch = {"batchId": "ocupado"}
            with pytest.raises(DeviceError):
                await device.fetch_files(
                    ["/storage/emulated/0/a.srt"], tmp_path
                )

    run_with_app(app, scenario)
