"""Sirve la FakeApp de la suite Python en un puerto efímero
para probar el cliente Blood contra el mismo doble que juzga
al cliente Python (paridad de la migración).

Uso: fake_app_server.py <fichero-puerto> <fichero-token> <dir-server>
Escribe el puerto real y el token de la FakeApp en los
ficheros dados al arrancar.
"""

import asyncio
import sys
from pathlib import Path

import websockets


async def main() -> None:
    port_file = Path(sys.argv[1])
    token_file = Path(sys.argv[2])
    server_dir = Path(sys.argv[3])
    sys.path.insert(0, str(server_dir))
    sys.path.insert(0, str(server_dir / "tests"))
    from test_device import TOKEN, FakeApp

    app = FakeApp()
    async with websockets.serve(
        app.handler, "127.0.0.1", 0, max_size=4 * 1024 * 1024
    ) as srv:
        port = srv.sockets[0].getsockname()[1]
        port_file.write_text(str(port))
        token_file.write_text(TOKEN)
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
