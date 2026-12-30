"""Sirve la FakeApp de la suite Python en un puerto fijo para
probar el cliente Blood contra el mismo doble que juzga al
cliente Python (paridad de la migración).

Uso: fake_app_server.py <puerto> <fichero-token> <dir-server>
Escribe el token de la FakeApp en <fichero-token> al arrancar.
"""

import asyncio
import sys
from pathlib import Path

import websockets


async def main() -> None:
    port = int(sys.argv[1])
    token_file = Path(sys.argv[2])
    server_dir = Path(sys.argv[3])
    sys.path.insert(0, str(server_dir))
    sys.path.insert(0, str(server_dir / "tests"))
    from test_device import TOKEN, FakeApp

    token_file.write_text(TOKEN)
    app = FakeApp()
    async with websockets.serve(
        app.handler, "127.0.0.1", port, max_size=4 * 1024 * 1024
    ):
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
