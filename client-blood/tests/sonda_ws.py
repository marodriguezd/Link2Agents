"""Servidor WebSocket crudo (sockets, sin librería) para las
regresiones de protocolo del cliente Blood: las sondas de la
crítica fresca de la PR #41 convertidas en casos permanentes.

Modos (argv[2]):
- fragment: el resultado llega partido en dos tramas
  (texto FIN=0 + continuación) — M-2.
- silent: handshake y auth correctos, y nunca responde a la
  orden — M-3 (el cliente debe morir por su propio plazo).
- hugelen: tras la auth envía una cabecera con 2^33 bytes
  declarados y nada más — M-3 (debe rechazarla sin esperar).

Uso: sonda_ws.py <fichero-puerto> <modo> <fichero-token>
Acepta el token que sea: escribe «listo» en el fichero-puerto
con el puerto efímero elegido.
"""

import base64
import hashlib
import socket
import sys
import threading
from pathlib import Path

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
RESULT = (
    b'{"type": "result", "id": "XID", "cmd": "XCMD", '
    b'"ok": true, "detail": "pong-sonda"}'
)


def frame(opcode: int, payload: bytes, fin: bool = True) -> bytes:
    b0 = (0x80 if fin else 0) | opcode
    n = len(payload)
    if n < 126:
        head = bytes([b0, n])
    elif n <= 65535:
        head = bytes([b0, 126, (n >> 8) & 255, n & 255])
    else:
        head = bytes([b0, 127]) + n.to_bytes(8, "big")
    return head + payload


def read_exact(conn: socket.socket, n: int) -> bytes:
    data = b""
    while len(data) < n:
        chunk = conn.recv(n - len(data))
        if not chunk:
            raise ConnectionError("cierre")
        data += chunk
    return data


def read_frame(conn: socket.socket) -> tuple[int, bytes]:
    h = read_exact(conn, 2)
    fin = bool(h[0] & 0x80)
    opcode = h[0] & 0x0F
    masked = bool(h[1] & 0x80)
    ln = h[1] & 0x7F
    if ln == 126:
        ln = int.from_bytes(read_exact(conn, 2), "big")
    elif ln == 127:
        ln = int.from_bytes(read_exact(conn, 8), "big")
    mask = read_exact(conn, 4) if masked else b"\x00" * 4
    payload = bytearray(read_exact(conn, ln)) if ln else bytearray()
    for i in range(ln):
        payload[i] ^= mask[i % 4]
    return (opcode, bytes(payload)) if fin else (opcode, bytes(payload))


def handle(conn: socket.socket, mode: str) -> None:
    try:
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = conn.recv(4096)
            if not chunk:
                return
            buf += chunk
        key = ""
        for line in buf.decode("latin-1").split("\r\n"):
            if line.lower().startswith("sec-websocket-key:"):
                key = line.split(":", 1)[1].strip()
        accept = base64.b64encode(
            hashlib.sha1((key + GUID).encode()).digest()
        ).decode()
        conn.sendall(
            (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            ).encode()
        )
        # auth
        read_frame(conn)
        if mode == "hugelen":
            # Cabecera con longitud declarada 2^33, sin cuerpo.
            conn.sendall(bytes([0x81, 127]) + (2**33).to_bytes(8, "big"))
            threading.Event().wait(30)
            return
        # la orden
        _, payload = read_frame(conn)
        if mode == "silent":
            threading.Event().wait(60)
            return
        if mode == "fragment":
            import json

            orden = json.loads(payload)
            result = RESULT.replace(b"XID", orden["id"].encode()).replace(
                b"XCMD", orden["cmd"].encode()
            )
            mitad = len(result) // 2
            conn.sendall(frame(1, result[:mitad], fin=False))
            conn.sendall(frame(0, result[mitad:], fin=True))
            threading.Event().wait(5)
            return
    except (ConnectionError, OSError):
        return
    finally:
        try:
            conn.close()
        except OSError:
            pass


def main() -> None:
    port_file = Path(sys.argv[1])
    mode = sys.argv[2]
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    port_file.write_text(str(srv.getsockname()[1]))
    conn, _ = srv.accept()
    handle(conn, mode)
    srv.close()


if __name__ == "__main__":
    main()
