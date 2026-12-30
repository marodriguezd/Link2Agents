"""Operaciones de Enlace desdel agente (F2, pieza 5): la sesión de órdenes.

`DeviceSession` abre su propia conexión autenticada con la app (la
app admite varias sesiones por contraparte) y ofrece la superficie de
la salida de F2: órdenes de la lista cerrada, subida de APKs en
trozos con verificación, instalación completa (subir + instalar),
árbol de pantalla y capturas descargadas con su SHA-256 comprobado.

Uso como herramienta de pasada (una sesión, una tanda de operaciones):

    python -m enlace_server.device ops.json

donde ops.json es una lista de operaciones, p. ej.:

    [
      {"op": "ping"},
      {"op": "install_apk", "path": "/ruta/aura.apk"},
      {"op": "launch_app", "package": "com.marodriguezd.aura"},
      {"op": "screenshot", "save": "/tmp/captura.jpg"},
      {"op": "screen_tree"}
    ]

y el resultado (una línea JSON por operación) va a stdout. La
configuración es la misma del cliente de presencia (ClientConfig).
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import sys
import time
import uuid
from pathlib import Path

from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed

from .client import CLIENT_NAME, CLIENT_VERSION, ClientConfig, load_token

log = logging.getLogger("enlace-device")

CHUNK_BYTES = 24 * 1024
# Vía rápida de subida (F3): chunks binarios de 1 MiB sin base64 y
# ventana de 8 MiB con ack acumulativo, frente al stop-and-wait de
# 24 KiB de la vía original. Medido en el A059 (23 dic 2026, mismo
# fichero de 20 MiB y misma red): vía original 42 KiB/s; vía rápida
# con chunk de 256 KiB y ventana de 2 MiB, 0,86 MB/s; con 1 MiB y
# 8 MiB, 1,49 MB/s en la corrida oficial (sondas previas ~1,2 MB/s;
# con ventana de 16 MiB no mejora) — la meseta dice que el límite
# ya no es el protocolo sino el camino (proxy de salida +
# tailnet, con relé DERP). La app anuncia la vía en el
# ack de upload_start ("binary": true); sin anuncio, el cliente
# usa la vía original.
BINARY_CHUNK_BYTES = 1024 * 1024
UPLOAD_WINDOW_BYTES = 8 * 1024 * 1024
STALL_TIMEOUT_S = 15.0
ORDER_TIMEOUT_S = 180.0
ACK_TIMEOUT_S = 30.0
# Reenvíos de un chunk cuyo ack no llega: la app re-confirma la
# retransmisión del último chunk sin reescribirlo (UploadManager),
# así que reenviar es seguro; un ack perdido ya no mata la subida.
MAX_CHUNK_RESENDS = 5

# Supervivencia de la transferencia (Pieza S1 del plan Neon,
# 30 dic 2026): la sesión de operaciones conecta SIN keepalive
# RFC 6455 — los defaults de websockets (ping 20 s + timeout 20 s)
# mataban la sesión a los ~50 s cuando el PING quedaba enterrado
# tras la ventana binaria (cortes 1011 medidos el 29–30 dic; la
# sonda P0-B cruzó 147 MB sin keepalive y sin un corte). La vida
# de la sesión la vigila un watchdog de aplicación: en reposo,
# pings explícitos; en transferencia, progreso real de bytes.
IDLE_PING_INTERVAL_S = 25.0
IDLE_PING_TIMEOUT_S = 20.0
# Sin progreso de bytes durante este tiempo en plena transferencia,
# la sesión se declara rota y se cierra (la reanudación de la
# Pieza S2 recoge la operación donde quedó).
TRANSFER_STALL_ABORT_S = 30.0


class _UploadClosed:
    """Centinela que _read_loop inyecta en las colas de subida al
    morir la sesión: _upload_binary despierta en 0 ms con la causa,
    en vez de esperar al timeout de atasco."""

    def __init__(self, reason: str) -> None:
        self.reason = reason

# Puentes de flujo (mecanismo general; uso vm_service_tunnel):
# ventana y trozo espejo de BridgeManager en la app.
BRIDGE_WINDOW = 8
BRIDGE_CHUNK_BYTES = 16 * 1024
BRIDGE_USE_VM_SERVICE = "vm_service_tunnel"


class DeviceError(Exception):
    """La operación no pudo completarse (transporte o respuesta de la app)."""


class _FileSource:
    """Un fichero local leído por trozos desde disco (streaming).

    El emisor cargaba el payload entero en RAM (`read_bytes`):
    con modelos de cientos de MB — y el tope de subida ya en
    2 GiB — el patrón no escala. El sha256 también se calcula
    en streaming, en la misma pasada que abre el fichero.
    """

    def __init__(self, path: Path) -> None:
        self._fh = path.open("rb")
        try:
            self.size = path.stat().st_size
            digest = hashlib.sha256()
            while True:
                block = self._fh.read(1024 * 1024)
                if not block:
                    break
                digest.update(block)
            self.sha256 = digest.hexdigest()
        except BaseException:
            self._fh.close()
            raise

    def read(self, offset: int, length: int) -> bytes:
        self._fh.seek(offset)
        return self._fh.read(length)

    def close(self) -> None:
        self._fh.close()


class DeviceSession:
    def __init__(self, config: ClientConfig, token: str) -> None:
        self.config = config
        self.token = token
        self._ws = None
        self._reader: asyncio.Task | None = None
        self._results: dict[str, asyncio.Future] = {}
        self._upload_acks: dict[str, asyncio.Queue] = {}
        self._downloads: dict[str, dict] = {}
        self._fetch: dict | None = None
        # Piel TS (P3): conjuntos, su estado y la sincronización.
        self._batch_acks: dict[str, asyncio.Future] = {}
        self._batch_status: dict[str, asyncio.Future] = {}
        self._sync_waiter: asyncio.Future | None = None
        self._cmd_acks: dict[str, dict] = {}
        # Puentes de flujo: aperturas en espera y túneles vivos.
        self._bridge_open: dict[str, asyncio.Future] = {}
        self._tunnels: dict[str, VmTunnel] = {}
        # Watchdog de sesión (S1): vida en reposo y progreso en
        # transferencia; _ultimo_progreso se alimenta en _on_frame.
        self._watchdog: asyncio.Task | None = None
        self._closed_reason: str | None = None
        self._transfers_activos = 0
        self._ultimo_progreso = 0.0

    async def __aenter__(self) -> "DeviceSession":
        # Sin keepalive RFC 6455 (S1): con la ventana binaria en
        # vuelo, el PING de la librería quedaba enterrado tras los
        # datos y su timeout mataba sesiones sanas a los ~50 s
        # (1011). La vida la vigila el watchdog de aplicación.
        # max_size 4 MiB: el default de 1 MiB era una mina para los
        # chunks de fetch_batch con cabecera.
        self._ws = await connect(
            self.config.uri,
            proxy=self.config.proxy,
            ping_interval=None,
            ping_timeout=None,
            close_timeout=5,
            max_size=4 * 1024 * 1024,
            write_limit=(256 * 1024, 64 * 1024),
            compression=None,
        )
        await self._ws.send(
            json.dumps(
                {
                    "type": "auth",
                    "token": self.token,
                    "client": CLIENT_NAME,
                    "clientVersion": CLIENT_VERSION,
                }
            )
        )
        self._reader = asyncio.create_task(self._read_loop())
        self._ultimo_progreso = time.monotonic()
        self._watchdog = asyncio.create_task(self._watchdog_loop())
        return self

    async def __aexit__(self, *exc) -> None:
        if self._watchdog:
            self._watchdog.cancel()
        for tunnel in list(self._tunnels.values()):
            await tunnel.close()
        if self._reader:
            self._reader.cancel()
        if self._ws:
            await self._ws.close()

    # -- recepción -----------------------------------------------------

    async def _read_loop(self) -> None:
        reason: str | None = None
        try:
            async for raw in self._ws:
                await self._on_frame(raw)
        except asyncio.CancelledError:
            raise  # cierre local ordenado (__aexit__): no es una caída
        except Exception as exc:  # la conexión cayó
            reason = f"la conexión con la app se cerró: {exc}"
        finally:
            if reason is None and not self._reader_cancelled():
                # EOF limpio sin excepción: la sesión también murió.
                reason = "la conexión con la app se cerró"
            if reason is not None:
                self._fail_all_pending(reason)

    def _reader_cancelled(self) -> bool:
        task = asyncio.current_task()
        return bool(task and task.cancelling() > 0)

    def _fail_all_pending(self, reason: str) -> None:
        """Despierta TODO lo que espera a la sesión, en 0 ms.

        Antes (hasta S1) un EOF limpio no fallaba nada y las colas
        de subida nadie las despertaba: una caída a mitad de
        transferencia se descubría por timeouts de atasco, decenas
        de segundos después, futuro a futuro.
        """
        self._closed_reason = reason
        error = DeviceError(reason)
        for group in (self._results, self._batch_acks, self._batch_status, self._bridge_open):
            for future in group.values():
                if not future.done():
                    future.set_exception(error)
        if self._sync_waiter is not None and not self._sync_waiter.done():
            self._sync_waiter.set_exception(error)
        for state in self._downloads.values():
            state["error"] = reason
            state["done"].set()
        if self._fetch is not None:
            self._fetch["error"] = reason
            self._fetch["done"].set()
        sentinel = _UploadClosed(reason)
        for queue in self._upload_acks.values():
            queue.put_nowait(sentinel)

    async def _watchdog_loop(self) -> None:
        """Vida de la sesión sin keepalive de librería (S1).

        En reposo: un ping explícito cada IDLE_PING_INTERVAL_S con
        su timeout — mantiene vivo el túnel y detecta el corte
        idle. En transferencia: nada de pings (quedarían tras la
        ventana); manda el progreso real de bytes, y si se para
        TRANSFER_STALL_ABORT_S, la sesión se cierra y _read_loop
        despierta a todos con la causa.
        """
        ultimo_ping = time.monotonic()
        while True:
            await asyncio.sleep(5)
            if self._ws is None:
                return
            ahora = time.monotonic()
            if self._transfers_activos > 0:
                if ahora - self._ultimo_progreso > TRANSFER_STALL_ABORT_S:
                    log.warning(
                        "transferencia sin progreso durante %.0f s; cierro la sesión",
                        TRANSFER_STALL_ABORT_S,
                    )
                    await self._cerrar_por_watchdog()
                    return
                continue
            if ahora - ultimo_ping >= IDLE_PING_INTERVAL_S:
                ultimo_ping = ahora
                try:
                    # ping() termina al ENVIAR y devuelve el futuro
                    # del pong: hay que esperar ese futuro, no la
                    # corrutina (crítica fresca PR #40, H-1).
                    pong = await self._ws.ping()
                    await asyncio.wait_for(pong, IDLE_PING_TIMEOUT_S)
                except Exception:
                    log.warning("ping de reposo sin respuesta; cierro la sesión")
                    await self._cerrar_por_watchdog()
                    return

    async def _cerrar_por_watchdog(self) -> None:
        """Cierre activo de una sesión rota (§2.1): close con 2 s de
        margen y abort del transporte si se excede (PR #40, L-1)."""
        try:
            await asyncio.wait_for(self._ws.close(), 2.0)
        except Exception:
            transport = getattr(self._ws, "transport", None)
            if transport is not None:
                transport.abort()

    async def _on_frame(self, raw: str | bytes) -> None:
        if isinstance(raw, bytes):
            # Un chunk de fetch es progreso real de bytes (S1).
            self._ultimo_progreso = time.monotonic()
            # Chunks de un fetch_batch en curso: al fichero actual.
            state = self._fetch
            if state is not None and state.get("current") is not None:
                current = state["current"]
                current["received"] += len(raw)
                current["chunks"] += 1
                if current["received"] > current["size"]:
                    # Más bytes que el tamaño declarado: el temporal
                    # no crece sin tope y el fichero fallará al cierre.
                    current["overflow"] = True
                else:
                    current["fh"].write(raw)
                    current["hasher"].update(raw)
                await self._ws.send(
                    json.dumps(
                        {
                            "type": "fetch_ack",
                            "batchId": state["batchId"],
                            "index": current["index"],
                            "upto": current["chunks"],
                        }
                    )
                )
            return
        try:
            frame = json.loads(raw)
        except (ValueError, TypeError):
            return
        if not isinstance(frame, dict):
            return
        kind = frame.get("type")
        if kind != "presence":
            # Progreso real (S1): toda trama menos la presencia
            # periódica, que llega cada ~30 s aunque la operación
            # en curso esté muerta (crítica fresca PR #40, M-1).
            self._ultimo_progreso = time.monotonic()
        if kind == "presence":
            # Cortesía del protocolo: confirmar cada presencia.
            await self._ws.send(json.dumps({"type": "ack", "ts": frame.get("ts")}))
        elif kind == "result":
            future = self._results.pop(str(frame.get("id")), None)
            if future and not future.done():
                future.set_result(frame)
        elif kind == "ack" and frame.get("cmd"):
            # El acuse de encolado de un comando (P2): se guarda por
            # si el llamante quiere confirmarlo; el resultado manda.
            self._cmd_acks[str(frame["cmd"])] = frame
        elif kind == "batch_ack":
            future = self._batch_acks.pop(str(frame.get("batch")), None)
            if future and not future.done():
                future.set_result(frame)
        elif kind == "batch_status":
            future = self._batch_status.pop(str(frame.get("batch")), None)
            if future and not future.done():
                future.set_result(frame)
        elif kind == "history_sync":
            if self._sync_waiter is not None and not self._sync_waiter.done():
                self._sync_waiter.set_result(frame)
        elif kind == "bridge_ack":
            bridge = str(frame.get("bridge"))
            if "upto" in frame:
                tunnel = self._tunnels.get(bridge)
                if tunnel is not None:
                    tunnel.on_ack(int(frame["upto"]))
            else:
                future = self._bridge_open.pop(bridge, None)
                if future and not future.done():
                    future.set_result(frame)
        elif kind == "bridge_data":
            tunnel = self._tunnels.get(str(frame.get("bridge")))
            if tunnel is not None:
                await tunnel.on_data(int(frame.get("seq", -1)), str(frame.get("data", "")))
        elif kind == "bridge_close":
            tunnel = self._tunnels.get(str(frame.get("bridge")))
            if tunnel is not None:
                await tunnel.on_peer_close(str(frame.get("reason") or ""))
        elif kind == "upload_ack":
            queue = self._upload_acks.get(str(frame.get("uploadId")))
            if queue:
                queue.put_nowait(frame)
        elif kind == "download_chunk":
            state = self._downloads.get(str(frame.get("downloadId")))
            if state is not None:
                state["chunks"][int(frame.get("seq", 0))] = base64.b64decode(
                    frame.get("data", "")
                )
        elif kind == "download_finish":
            state = self._downloads.get(str(frame.get("downloadId")))
            if state is not None:
                if not frame.get("ok", False):
                    state["error"] = str(frame.get("detail") or "descarga rechazada")
                state["done"].set()
        elif kind == "fetch_file":
            state = self._fetch
            if state is not None and str(frame.get("batchId")) == state["batchId"]:
                state["on_file"](frame)
        elif kind == "fetch_file_end":
            state = self._fetch
            if state is not None and str(frame.get("batchId")) == state["batchId"]:
                state["on_file_end"](frame)
        elif kind == "fetch_finish":
            state = self._fetch
            if state is not None and str(frame.get("batchId")) == state["batchId"]:
                state["finish"] = frame
                state["done"].set()

    # -- órdenes ---------------------------------------------------------

    async def order(
        self,
        op: str,
        args: dict[str, str] | None = None,
        timeout: float = ORDER_TIMEOUT_S,
        cmd: str | None = None,
    ) -> dict:
        """Envía una orden de la lista cerrada y devuelve su frame resultado.

        `cmd` es el id único del comando (P2): reenviar el mismo cmd
        tras una reconexión no re-ejecuta — la app devuelve el
        resultado registrado con `deduped: true`.
        """
        order_id = uuid.uuid4().hex
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._results[order_id] = future
        await self._ws.send(
            json.dumps(
                {
                    "type": "order",
                    "id": order_id,
                    "cmd": cmd or uuid.uuid4().hex,
                    "op": op,
                    "args": args or {},
                }
            )
        )
        try:
            return await asyncio.wait_for(future, timeout)
        except asyncio.TimeoutError:
            self._results.pop(order_id, None)
            raise DeviceError(f"sin resultado para {op} en {timeout}s") from None

    # -- conjuntos y sincronización (P2/P3) ------------------------------

    async def submit_batch(
        self, ops: list[dict], batch_id: str | None = None, timeout: float = ACK_TIMEOUT_S
    ) -> dict:
        """Envía un conjunto para ejecución autónoma y devuelve su batch_ack.

        Cada op es {"op": ..., "args": {...}} (con "cmd" opcional).
        La app valida el conjunto entero: accepted=False significa
        que no se ejecutó nada.
        """
        batch = batch_id or uuid.uuid4().hex
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._batch_acks[batch] = future
        prepared = [
            {
                "cmd": spec.get("cmd") or uuid.uuid4().hex,
                "op": spec["op"],
                "args": spec.get("args") or {},
            }
            for spec in ops
        ]
        await self._ws.send(
            json.dumps({"type": "batch", "batch": batch, "ops": prepared})
        )
        try:
            return await asyncio.wait_for(future, timeout)
        except asyncio.TimeoutError:
            self._batch_acks.pop(batch, None)
            raise DeviceError(f"sin batch_ack para {batch} en {timeout}s") from None

    async def batch_status(self, batch_id: str, timeout: float = ACK_TIMEOUT_S) -> dict:
        """El estado plegado de un conjunto: por comando, queued/done."""
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._batch_status[batch_id] = future
        await self._ws.send(json.dumps({"type": "batch_status", "batch": batch_id}))
        try:
            return await asyncio.wait_for(future, timeout)
        except asyncio.TimeoutError:
            self._batch_status.pop(batch_id, None)
            raise DeviceError(f"sin estado para el conjunto {batch_id}") from None

    async def sync_history(self, since_seq: int = 0, timeout: float = ACK_TIMEOUT_S) -> dict:
        """Los asientos del registro del teléfono posteriores a since_seq.

        La app pagina la respuesta (el historial entero en una sola
        trama reventaba los límites del canal y la sincronización
        fallaba en silencio, 23 dic 2026): este método sigue las
        páginas (`more`/`nextSince`) hasta completar y devuelve el
        conjunto entero, con el `lastSeq` de la última página. Con
        una app antigua sin paginación devuelve la única página.
        """
        entries: list = []
        last_seq = since_seq
        since = since_seq
        for _ in range(64):  # cota de seguridad: 64 páginas × 100
            self._sync_waiter = asyncio.get_running_loop().create_future()
            await self._ws.send(json.dumps({"type": "sync_history", "sinceSeq": since}))
            try:
                page = await asyncio.wait_for(self._sync_waiter, timeout)
            except asyncio.TimeoutError:
                self._sync_waiter = None
                raise DeviceError("sin history_sync de la app") from None
            entries.extend(page.get("entries", []))
            last_seq = page.get("lastSeq", last_seq)
            if not page.get("more"):
                break
            since = page.get("nextSince", since)
        return {"entries": entries, "lastSeq": last_seq}

    # -- puentes de flujo (mecanismo general) ----------------------------

    async def _open_bridge(
        self, use: str, args: dict[str, str], timeout: float = ACK_TIMEOUT_S
    ) -> tuple[str, dict]:
        """Abre un puente con un uso del catálogo; devuelve (bridge, ack)."""
        bridge = uuid.uuid4().hex
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._bridge_open[bridge] = future
        await self._ws.send(
            json.dumps({"type": "bridge_open", "bridge": bridge, "use": use, "args": args})
        )
        try:
            ack = await asyncio.wait_for(future, timeout)
        except asyncio.TimeoutError:
            self._bridge_open.pop(bridge, None)
            raise DeviceError(f"sin bridge_ack para {use} en {timeout}s") from None
        if not ack.get("ok"):
            raise DeviceError(f"puente {use} rechazado: {ack.get('detail')}")
        return bridge, ack

    async def open_vm_tunnel(
        self, package: str, timeout: float = ACK_TIMEOUT_S
    ) -> "VmTunnel":
        """El cable del runner: un oyente local que puentea al servicio VM.

        Abre el uso `vm_service_tunnel` para un paquete de la flota y
        levanta un servidor TCP en 127.0.0.1 (puerto efímero) en esta
        máquina: el runner apunta a `tunnel.uri()` como antes
        apuntaba al `adb forward`. La app descubre y verifica el
        puerto del servicio VM en el teléfono; aquí nunca se nombra.
        """
        bridge, ack = await self._open_bridge(
            BRIDGE_USE_VM_SERVICE, {"package": package}, timeout
        )
        tunnel = VmTunnel(self, bridge, remote_port=int(ack.get("port") or 0))
        await tunnel.start()
        self._tunnels[bridge] = tunnel
        return tunnel

    async def _send_bridge_data(self, bridge: str, seq: int, data: bytes) -> None:
        await self._ws.send(
            json.dumps(
                {
                    "type": "bridge_data",
                    "bridge": bridge,
                    "seq": seq,
                    "data": base64.b64encode(data).decode(),
                }
            )
        )

    async def _send_bridge_ack(self, bridge: str, upto: int) -> None:
        await self._ws.send(
            json.dumps({"type": "bridge_ack", "bridge": bridge, "ok": True, "upto": upto})
        )

    async def _send_bridge_close(self, bridge: str) -> None:
        await self._ws.send(json.dumps({"type": "bridge_close", "bridge": bridge}))

    async def order_checked(
        self, op: str, args: dict[str, str] | None = None, timeout: float = ORDER_TIMEOUT_S
    ) -> dict:
        result = await self.order(op, args, timeout)
        if not result.get("ok"):
            raise DeviceError(f"{op} rechazada: {result.get('detail')}")
        return result

    # -- subida e instalación ---------------------------------------------

    async def _await_chunk_ack(self, queue: asyncio.Queue, want_next: int) -> dict:
        """Espera el ack que confirma `nextSeq == want_next`.

        Los acks llevan su propio nextSeq: un duplicado tardío (de un
        chunk ya confirmado, o del reenvío de este) trae un nextSeq
        menor y se descarta sin consumir la espera. Un ack de rechazo
        aborta la subida en la app: es definitivo. El plazo total por
        intento es ACK_TIMEOUT_S; al agotarse, quien llama reenvía.
        """
        loop = asyncio.get_running_loop()
        deadline = loop.time() + ACK_TIMEOUT_S
        while True:
            remaining = deadline - loop.time()
            if remaining <= 0:
                raise TimeoutError
            ack = await asyncio.wait_for(queue.get(), remaining)
            if isinstance(ack, _UploadClosed):
                raise DeviceError(ack.reason) from None
            if not ack.get("ok"):
                raise DeviceError(f"chunk rechazado: {ack.get('detail')}")
            next_seq = ack.get("nextSeq")
            if next_seq is None:
                raise DeviceError(f"ack de chunk sin nextSeq: {ack}")
            if next_seq >= want_next:
                return ack
            log.debug("ack duplicado tardío (nextSeq %s < %s); sigo esperando",
                      next_seq, want_next)

    async def upload_file(self, local_path: Path) -> str:
        """Sube un fichero en trozos verificados; devuelve la ruta en el teléfono.

        La bandeja de subidas es un canal general de ficheros
        (push_batch, 29 dic 2026): el nombre histórico `upload_apk`
        queda como alias porque la subida nació para instalar.
        """
        source = _FileSource(local_path)
        upload_id = uuid.uuid4().hex
        queue: asyncio.Queue = asyncio.Queue()
        self._upload_acks[upload_id] = queue
        self._transfers_activos += 1
        # La transferencia arranca con el reloj fresco: su
        # primer ack/chunk puede tardar (PR #40, M-1).
        self._ultimo_progreso = time.monotonic()
        try:
            return await self._upload_file_inner(source, local_path, upload_id, queue)
        except ConnectionClosed:
            # Enviar sobre un socket ya muerto filtra la excepción
            # de la librería; el contrato de la sesión es DeviceError
            # con la causa registrada por _read_loop si ya la vio.
            raise DeviceError(
                self._closed_reason or "la conexión con la app se cerró"
            ) from None
        finally:
            self._transfers_activos -= 1
            self._upload_acks.pop(upload_id, None)
            source.close()

    async def _upload_file_inner(
        self,
        source: _FileSource,
        local_path: Path,
        upload_id: str,
        queue: asyncio.Queue,
    ) -> str:
        await self._ws.send(
            json.dumps(
                {
                    "type": "upload_start",
                    "uploadId": upload_id,
                    "fileName": local_path.name,
                    "sizeBytes": source.size,
                    "sha256": source.sha256,
                }
            )
        )
        ack = await asyncio.wait_for(queue.get(), ACK_TIMEOUT_S)
        if isinstance(ack, _UploadClosed):
            raise DeviceError(ack.reason) from None
        if not ack.get("ok"):
            raise DeviceError(f"subida rechazada: {ack.get('detail')}")
        if ack.get("binary"):
            await self._upload_binary(source, upload_id, queue)
        else:
            await self._upload_legacy(source, upload_id, queue)
        await self._ws.send(
            json.dumps({"type": "upload_finish", "uploadId": upload_id})
        )
        ack = await asyncio.wait_for(queue.get(), ACK_TIMEOUT_S)
        if isinstance(ack, _UploadClosed):
            raise DeviceError(ack.reason) from None
        if not ack.get("ok"):
            raise DeviceError(f"subida no verificada: {ack.get('detail')}")
        return str(ack.get("path") or "")

    async def _upload_legacy(self, source: _FileSource, upload_id: str, queue: asyncio.Queue) -> None:
        """La vía original: base64 en tramas de texto, ack por chunk."""
        seq = 0
        for start in range(0, source.size, CHUNK_BYTES):
                chunk = source.read(start, CHUNK_BYTES)
                frame = json.dumps(
                    {
                        "type": "upload_chunk",
                        "uploadId": upload_id,
                        "seq": seq,
                        "data": base64.b64encode(chunk).decode(),
                    }
                )
                resends = 0
                while True:
                    await self._ws.send(frame)
                    try:
                        await self._await_chunk_ack(queue, want_next=seq + 1)
                        break
                    except TimeoutError:
                        resends += 1
                        if resends > MAX_CHUNK_RESENDS:
                            raise DeviceError(
                                f"chunk {seq}: sin ack tras {resends} envíos"
                            ) from None
                        log.warning(
                            "chunk %d sin ack en %.0f s; reenvío %d/%d",
                            seq, ACK_TIMEOUT_S, resends, MAX_CHUNK_RESENDS,
                        )
                seq += 1

    async def _upload_binary(self, source: _FileSource, upload_id: str, queue: asyncio.Queue) -> None:
        """La vía rápida (F3): tramas binarias y ventana con ack acumulativo.

        Cada trama es [16 B id][4 B seq big-endian][datos en crudo].
        La app confirma con una marca acumulativa (nextSeq); el
        emisor mantiene hasta UPLOAD_WINDOW_BYTES sin confirmar en
        vuelo y solo se detiene cuando la ventana se llena.

        Atascos (S1, plan Neon): la versión anterior, al no avanzar
        la marca en STALL_TIMEOUT_S, rebobinaba `sent = acked` y
        reinyectaba la ventana entera (8 MiB duplicados sobre el
        mismo TCP congestionado, cada 15 s). Ahora un atasco solo
        provoca una pregunta de estado (upload_status, 64 B): la
        respuesta trae la marca verdadera de la app, y solo si esa
        marca queda por detrás de lo ya enviado (hueco real, no un
        ack tardío) se rebobina hasta ella — se reenvía la cola
        perdida, nunca la ventana a ciegas. Sin progreso durante
        TRANSFER_STALL_ABORT_S la subida muere con la causa (el
        watchdog cierra la sesión en paralelo y la Pieza S2
        reanudará la operación en otra).
        """
        uid = uuid.UUID(upload_id).bytes
        total = (source.size + BINARY_CHUNK_BYTES - 1) // BINARY_CHUNK_BYTES
        sent = 0
        acked = 0
        ultimo_avance = time.monotonic()
        sonda_en_vuelo = False
        while acked < total:
            while (
                sent < total
                and (sent - acked) * BINARY_CHUNK_BYTES < UPLOAD_WINDOW_BYTES
            ):
                chunk = source.read(sent * BINARY_CHUNK_BYTES, BINARY_CHUNK_BYTES)
                await self._ws.send(uid + sent.to_bytes(4, "big") + chunk)
                sent += 1
            try:
                ack = await asyncio.wait_for(queue.get(), STALL_TIMEOUT_S)
            except asyncio.TimeoutError:
                if time.monotonic() - ultimo_avance > TRANSFER_STALL_ABORT_S:
                    raise DeviceError(
                        f"subida binaria sin progreso durante "
                        f"{TRANSFER_STALL_ABORT_S:.0f} s en el chunk {acked}/{total}"
                    ) from None
                if not sonda_en_vuelo:
                    log.warning(
                        "subida binaria sin avance en %.0f s; pregunto el estado "
                        "(sin reenviar la ventana)",
                        STALL_TIMEOUT_S,
                    )
                    sonda_en_vuelo = True
                    await self._ws.send(
                        json.dumps({"type": "upload_status", "uploadId": upload_id})
                    )
                continue
            if isinstance(ack, _UploadClosed):
                raise DeviceError(ack.reason) from None
            if not ack.get("ok"):
                raise DeviceError(f"chunk rechazado: {ack.get('detail')}")
            nxt = ack.get("nextSeq")
            if nxt is None:
                continue
            if sonda_en_vuelo:
                # La respuesta a la sonda es la marca verdadera:
                # manda sobre lo creído, en las dos direcciones.
                sonda_en_vuelo = False
                if nxt < sent:
                    sent = nxt  # hueco real: se reenvía solo la cola perdida
                if nxt != acked:
                    acked = nxt
                    ultimo_avance = time.monotonic()
            elif nxt > acked:
                acked = nxt
                ultimo_avance = time.monotonic()

    async def upload_apk(self, local_path: Path) -> str:
        """Alias histórico de [upload_file] (la subida nació para APKs)."""
        return await self.upload_file(local_path)

    async def install_apk(self, local_path: Path) -> dict:
        """La operación completa de la salida: subir el APK e instalarlo."""
        remote = await self.upload_apk(local_path)
        return await self.order("install_from_path", {"path": remote})

    async def push_files(
        self, items: list[dict], timeout: float = 1800.0
    ) -> list[dict]:
        """La entrega batch (op `push_batch`, 29 dic 2026).

        Cada item es un dict con `local` (Path del fichero aquí),
        `dest` ("downloads" | "external" | "files_dir") y, según el
        destino, `package` (flota), `subdir` y `overwrite` (bool).
        El método sube cada fichero por el canal de subida — su
        SHA-256 ya verifica en streaming al aterrizar en la
        bandeja — y manda UNA orden push_batch con el manifiesto;
        la app copia cada fichero a su destino y verifica tamaño
        y SHA-256 en destino antes de darlo por entregado. Un
        fichero que falla (en la subida o en la entrega) no tumba
        el lote: la lista devuelta lleva un veredicto por item, en
        el orden pedido, con `ok`, `detail` y el `dest` final que
        reporta el teléfono. Un lote de uno es la entrega genérica:
        no hay otra ruta de envío.
        """
        results: list[dict | None] = [None] * len(items)
        manifest: list[dict] = []
        slots: list[int] = []
        for index, item in enumerate(items):
            local = Path(item["local"])
            try:
                remote = await self.upload_file(local)
            except (DeviceError, OSError) as exc:
                # OSError incluido: un fichero local que no existe
                # o no se puede leer es un fallo DE ESE FICHERO,
                # no del lote (crítico fresco, PR #39, M-2).
                results[index] = {
                    "local": str(local),
                    "name": local.name,
                    "ok": False,
                    "detail": f"la subida falló: {exc}",
                    "dest": "",
                }
                continue
            entry: dict = {"path": remote, "dest": item["dest"]}
            if item.get("package"):
                entry["package"] = item["package"]
            if item.get("subdir"):
                entry["subdir"] = item["subdir"]
            entry["overwrite"] = "true" if item.get("overwrite") else "false"
            manifest.append(entry)
            slots.append(index)
        if manifest:
            res = await self.order(
                "push_batch",
                {"files": json.dumps(manifest)},
                timeout=timeout,
            )
            if not res.get("ok"):
                raise DeviceError(f"push_batch rechazado: {res.get('detail')}")
            verdicts = json.loads(res.get("output") or "{}").get("files", [])
            for slot, verdict in zip(slots, verdicts):
                results[slot] = {
                    "local": str(items[slot]["local"]),
                    "name": verdict.get("name", Path(items[slot]["local"]).name),
                    "ok": bool(verdict.get("ok")),
                    "detail": verdict.get("detail", ""),
                    "dest": verdict.get("dest", ""),
                }
            for slot in slots:
                if results[slot] is None:
                    results[slot] = {
                        "local": str(items[slot]["local"]),
                        "name": Path(items[slot]["local"]).name,
                        "ok": False,
                        "detail": "sin veredicto del teléfono",
                        "dest": "",
                    }
        return [r for r in results if r is not None]

    # -- pantalla -----------------------------------------------------------

    async def download(self, download_id: str, timeout: float = 60.0) -> bytes:
        state = {"chunks": {}, "done": asyncio.Event(), "error": None}
        self._downloads[download_id] = state
        try:
            await self._ws.send(
                json.dumps({"type": "download_start", "downloadId": download_id})
            )
            await asyncio.wait_for(state["done"].wait(), timeout)
            if state["error"]:
                raise DeviceError(f"descarga {download_id}: {state['error']}")
            return b"".join(state["chunks"][seq] for seq in sorted(state["chunks"]))
        finally:
            self._downloads.pop(download_id, None)

    async def fetch_files(
        self, paths: list[str], dest_dir: Path, timeout: float = 1800.0
    ) -> list[dict]:
        """La cosecha batch (op `fetch_batch`, 29 dic 2026).

        Una sola orden trae la lista entera: la app hace preflight
        (stat y veredicto por fichero) y transmite cada fichero en
        binario con ventana y acuses; aquí se escribe a un temporal
        y solo aterriza en `dest_dir` si tamaño y SHA-256 verifican
        contra lo declarado al cerrar el fichero. Un fichero que
        falla no aborta el batch: su entrada en la lista devuelta
        lleva ok=False y el motivo. Los nombres son el nombre base
        en el teléfono; si dos ficheros del batch comparten nombre,
        los siguientes llevan sufijo `__2`, `__3`... Un fichero ya
        presente en `dest_dir` con ese nombre se sobrescribe.
        """
        if self._fetch is not None:
            raise DeviceError("ya hay una cosecha en curso en esta sesión")
        result = await self.order_checked(
            "fetch_batch", {"paths": json.dumps(list(paths))}
        )
        meta = json.loads(result.get("output") or "{}")
        batch_id = str(meta.get("batchId") or "")
        files_meta = list(meta.get("files") or [])
        dest = Path(dest_dir)
        dest.mkdir(parents=True, exist_ok=True)

        state: dict = {
            "batchId": batch_id,
            "current": None,
            "results": {},
            "used_names": set(),
            "done": asyncio.Event(),
            "finish": None,
            "error": None,
        }

        def final_name(name: str) -> str:
            candidate = name
            n = 2
            while candidate in state["used_names"]:
                candidate = f"{name}__{n}"
                n += 1
            state["used_names"].add(candidate)
            return candidate

        def on_file(frame: dict) -> None:
            index = int(frame.get("index", -1))
            if not frame.get("ok", False):
                state["results"][index] = {
                    "ok": False,
                    "detail": str(frame.get("detail") or "rechazado en preflight"),
                    "local": None,
                }
                return
            # El nombre viene del teléfono: solo su base, nunca una ruta.
            name = Path(str(frame.get("name") or "")).name or f"fichero-{index}"
            tmp = dest / f".fetch-{batch_id}-{index}.part"
            state["current"] = {
                "index": index,
                "name": name,
                "size": int(frame.get("size", 0)),
                "fh": open(tmp, "wb"),
                "tmp": tmp,
                "hasher": hashlib.sha256(),
                "received": 0,
                "chunks": 0,
            }

        def on_file_end(frame: dict) -> None:
            current = state.get("current")
            if current is None:
                return
            state["current"] = None
            current["fh"].close()
            index = current["index"]
            digest = current["hasher"].hexdigest()
            if not frame.get("ok", False):
                current["tmp"].unlink(missing_ok=True)
                state["results"][index] = {
                    "ok": False,
                    "detail": str(frame.get("detail") or "falló en el teléfono"),
                    "local": None,
                }
            elif current.get("overflow"):
                current["tmp"].unlink(missing_ok=True)
                state["results"][index] = {
                    "ok": False,
                    "detail": "recibidos más bytes que el tamaño declarado",
                    "local": None,
                }
            elif current["received"] != current["size"]:
                current["tmp"].unlink(missing_ok=True)
                state["results"][index] = {
                    "ok": False,
                    "detail": (
                        f"tamaño no verifica: {current['received']} de "
                        f"{current['size']} bytes"
                    ),
                    "local": None,
                }
            elif digest != str(frame.get("sha256") or ""):
                current["tmp"].unlink(missing_ok=True)
                state["results"][index] = {
                    "ok": False,
                    "detail": "sha256 no verifica contra lo enviado",
                    "local": None,
                }
            else:
                target = dest / final_name(current["name"])
                current["tmp"].rename(target)
                state["results"][index] = {
                    "ok": True,
                    "detail": "",
                    "local": str(target),
                }

        state["on_file"] = on_file
        state["on_file_end"] = on_file_end
        self._fetch = state
        self._transfers_activos += 1
        # La transferencia arranca con el reloj fresco: su
        # primer ack/chunk puede tardar (PR #40, M-1).
        self._ultimo_progreso = time.monotonic()
        try:
            await self._ws.send(
                json.dumps({"type": "fetch_start", "batchId": batch_id})
            )
            await asyncio.wait_for(state["done"].wait(), timeout)
        finally:
            self._transfers_activos -= 1
            current = state.get("current")
            if current is not None:
                current["fh"].close()
                current["tmp"].unlink(missing_ok=True)
                state["current"] = None
            self._fetch = None
        if state.get("error"):
            raise DeviceError(f"fetch_batch {batch_id}: {state['error']}")
        out: list[dict] = []
        for index, entry in enumerate(files_meta):
            verdict = state["results"].get(
                index, {"ok": False, "detail": "sin veredicto", "local": None}
            )
            out.append(
                {
                    "path": entry.get("path"),
                    "name": entry.get("name"),
                    "size": entry.get("size"),
                    "ok": bool(verdict["ok"]),
                    "detail": verdict["detail"],
                    "local": verdict["local"],
                }
            )
        return out

    async def screenshot(self) -> bytes:
        result = await self.order_checked("screenshot")
        meta = json.loads(result.get("output") or "{}")
        data = await self.download(str(meta.get("downloadId")))
        digest = hashlib.sha256(data).hexdigest()
        if digest != meta.get("sha256"):
            raise DeviceError(
                f"la captura descargada no verifica: sha256 {digest} != {meta.get('sha256')}"
            )
        return data

    async def screen_tree(self) -> str:
        result = await self.order_checked("screen_tree")
        return str(result.get("output") or "")

    async def logcat(
        self,
        package: str,
        buffer: str = "crash",
        minutes: int | None = None,
        lines: int | None = None,
    ) -> str:
        """Lectura acotada del log para diagnóstico de caídas.

        La app filtra por el paquete (obligatorio, de la flota):
        en el búfer crash por registros completos; en main, por el
        paquete y por sus PID vivos (las líneas propias de la app
        llevan su etiqueta, no el paquete). `minutes` acota la
        ventana de tiempo y `lines` el número de líneas devueltas
        (la app aplica sus topes).
        """
        args: dict[str, str] = {"package": package, "buffer": buffer}
        if minutes is not None:
            args["minutes"] = str(minutes)
        if lines is not None:
            args["lines"] = str(lines)
        result = await self.order_checked("logcat", args)
        return str(result.get("output") or "")

    async def tombstone(self, package: str) -> str:
        """El tombstone de caída nativa más reciente del paquete."""
        result = await self.order_checked("tombstone", {"package": package})
        return str(result.get("output") or "")

    async def meminfo(self, package: str) -> str:
        """La memoria del paquete (dumpsys meminfo: TOTAL PSS y desglose)."""
        result = await self.order_checked("meminfo", {"package": package})
        return str(result.get("output") or "")

    async def force_stop(self, package: str) -> dict:
        """Parada forzada de una app de la flota (am force-stop).

        Solo paquetes de la flota; el ejecutor rechaza siempre el
        propio Enlace (pararlo mataría el canal a mitad de orden).
        El uso que la trajo: cerrar una app de pruebas atascada sin
        gestos, en vez de dejarla viva ocupando el dispositivo.
        """
        return await self.order_checked("force_stop", {"package": package})

    async def tap_input(self, x: int, y: int) -> dict:
        """Toque por inyección shell (superficies del sistema).

        La vía para el selector del sistema (DocumentsUI) y las
        WebViews de SDK, donde el gesto de accesibilidad no
        aterriza. Las superficies de consentimiento se operan por
        defecto (carta del dueño, 26 dic 2026, escrita en el
        catálogo); las verificaciones y lo muy sensible siempre
        suben a él.
        """
        return await self.order_checked(
            "tap_input", {"x": str(x), "y": str(y)}
        )

    async def swipe_input(
        self,
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        duration_ms: int | None = None,
    ) -> dict:
        """Deslizamiento por inyección shell; la misma vía y la
        misma carta del dueño que `tap_input`."""
        args: dict[str, str] = {
            "x1": str(x1), "y1": str(y1), "x2": str(x2), "y2": str(y2),
        }
        if duration_ms is not None:
            args["durationMs"] = str(duration_ms)
        return await self.order_checked("swipe_input", args)

    async def input_sequence(
        self,
        steps: list[dict],
        capture: bool = True,
    ) -> tuple[dict, "bytes | None"]:
        """Conducción a ciegas: un lote de entrada inyectada que el
        dispositivo ejecuta entero, sin captura intermedia.

        Para conducir un flujo que se está midiendo o diagnosticando
        sin que las capturas del canal compitan por la tubería de
        imagen de la app bajo prueba (principio de Miguel, 26 dic
        2026). `steps`: dicts {"do": "tap_input", "x":…, "y":…},
        {"do": "swipe_input", …} y {"do": "wait", "ms":…}. La app
        valida cada paso con los raíles de las ops sueltas y ejecuta
        en orden, fail-fast. Devuelve (resultado, captura): con
        capture=True, la única captura del recorrido llega por la
        vía de descarga de `screenshot` y se verifica por sha256
        igual que allí; si la app dice que no está disponible, la
        captura es None y el detalle lo explica. En superficies de
        consentimiento rige la carta del dueño del catálogo (26 dic
        2026): operadas por defecto; verificaciones y lo muy
        sensible siempre suben a él.
        """
        args = {
            "steps": json.dumps(steps),
            "capture": "true" if capture else "false",
        }
        result = await self.order_checked("input_sequence", args)
        output = result.get("output") or ""
        if not capture or not output:
            return result, None
        meta = json.loads(output)
        data = await self.download(str(meta.get("downloadId")))
        digest = hashlib.sha256(data).hexdigest()
        if digest != meta.get("sha256"):
            raise DeviceError(
                f"la captura final no verifica: sha256 {digest} != {meta.get('sha256')}"
            )
        return result, data


class VmTunnel:
    """Un puente vivo: oyente TCP local ⇄ frames bridge_* ⇄ el teléfono.

    Una sola conexión TCP se acepta (la del runner); el flujo va
    con la misma ventana que aplica la app (BRIDGE_WINDOW trozos
    sin acuse acumulativo como máximo). `close()` avisa al teléfono;
    si el teléfono cierra, el oyente local cae con él.
    """

    def __init__(self, session: DeviceSession, bridge: str, remote_port: int) -> None:
        self._session = session
        self.bridge = bridge
        self.remote_port = remote_port
        self._server: asyncio.Server | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._send_seq = 0
        self._expected_seq = 0
        self._last_ack = -1
        self._ack_event = asyncio.Event()
        self.closed = False
        self.port = 0

    async def start(self) -> None:
        self._server = await asyncio.start_server(self._on_tcp, "127.0.0.1", 0)
        self.port = int(self._server.sockets[0].getsockname()[1])

    def uri(self, token: str = "") -> str:
        """La URI del servicio VM tal como la espera el runner."""
        return f"http://127.0.0.1:{self.port}/" + (f"{token}/" if token else "")

    async def _on_tcp(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        if self._writer is not None or self.closed:
            writer.close()
            return
        self._writer = writer
        try:
            while True:
                data = await reader.read(BRIDGE_CHUNK_BYTES)
                if not data:
                    break
                seq = self._send_seq
                # Ventana: no correr más de BRIDGE_WINDOW sin acuse.
                while seq > self._last_ack + BRIDGE_WINDOW and not self.closed:
                    self._ack_event.clear()
                    try:
                        await asyncio.wait_for(self._ack_event.wait(), ACK_TIMEOUT_S)
                    except asyncio.TimeoutError:
                        raise DeviceError("el teléfono no acusa recibo del puente") from None
                if self.closed:
                    break
                await self._session._send_bridge_data(self.bridge, seq, data)
                self._send_seq += 1
        except (DeviceError, ConnectionError, asyncio.CancelledError):
            pass
        finally:
            if self._writer is writer:
                self._writer = None
            writer.close()

    def on_ack(self, upto: int) -> None:
        if upto > self._last_ack:
            self._last_ack = upto
            self._ack_event.set()

    async def on_data(self, seq: int, base64_data: str) -> None:
        if seq != self._expected_seq or self.closed:
            return
        try:
            data = base64.b64decode(base64_data)
        except ValueError:
            return
        self._expected_seq += 1
        writer = self._writer
        if writer is not None:
            writer.write(data)
            await writer.drain()
        await self._session._send_bridge_ack(self.bridge, seq)

    async def on_peer_close(self, reason: str) -> None:
        await self._teardown(send_close=False)

    async def close(self) -> None:
        await self._teardown(send_close=True)

    async def _teardown(self, send_close: bool) -> None:
        if self.closed:
            return
        self.closed = True
        self._session._tunnels.pop(self.bridge, None)
        if send_close:
            try:
                await self._session._send_bridge_close(self.bridge)
            except Exception:
                pass
        if self._writer is not None:
            self._writer.close()
            self._writer = None
        if self._server is not None:
            self._server.close()
            self._server = None

    async def __aenter__(self) -> "VmTunnel":
        return self

    async def __aexit__(self, *exc) -> None:
        await self.close()


async def run_ops(ops: list[dict]) -> list[dict]:
    config = ClientConfig.from_env()
    if not config.host:
        raise SystemExit("falta ENLACE_DEVICE_HOST (dirección Tailscale del teléfono)")
    token = load_token(config.token_file)
    results: list[dict] = []
    async with DeviceSession(config, token) as device:
        for spec in ops:
            op = str(spec.get("op"))
            try:
                if op == "install_apk":
                    result = await device.install_apk(Path(str(spec["path"])))
                    results.append({"op": op, "ok": result.get("ok"), "detail": result.get("detail")})
                elif op == "screenshot":
                    data = await device.screenshot()
                    target = Path(str(spec.get("save") or "captura.jpg"))
                    target.write_bytes(data)
                    results.append({"op": op, "ok": True, "detail": f"guardada en {target} ({len(data)} bytes)"})
                elif op == "screen_tree":
                    tree = await device.screen_tree()
                    results.append({"op": op, "ok": True, "output": tree})
                else:
                    args = {
                        str(k): str(v)
                        for k, v in spec.items()
                        if k not in ("op", "path", "save")
                    }
                    result = await device.order(op, args)
                    results.append(
                        {
                            "op": op,
                            "ok": result.get("ok"),
                            "detail": result.get("detail"),
                            "output": result.get("output"),
                        }
                    )
            except (DeviceError, KeyError) as exc:
                results.append({"op": op, "ok": False, "detail": str(exc)})
    return results


def main() -> None:
    logging.basicConfig(
        level=logging.WARNING, format="%(asctime)s %(levelname)s %(message)s"
    )
    if len(sys.argv) != 2:
        raise SystemExit("uso: python -m enlace_server.device <ops.json>")
    ops = json.loads(Path(sys.argv[1]).read_text())
    for result in asyncio.run(run_ops(ops)):
        print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
