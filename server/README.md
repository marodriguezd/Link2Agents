# Servidor de Enlace (F1)

El extremo del canal en el lado de Astel: un servidor WebSocket en
Python (uv, `websockets`) que implementa `docs/PROTOCOL.md`:

- Autentica cada conexión con el **token de emparejamiento** (primer
  frame; si no vale, cierra con 1008).
- Responde **`ack`** a cada latido de la app.
- Mantiene el **registro de presencia** (batería, carga, red, app en
  primer plano, presencia de Shizuku, último latido) en
  `~/.local/share/enlace-server/presence.json` y por HTTP en
  `GET /presence` (cabecera `Authorization: Bearer <token>`); `GET
  /health` responde sin token.
- **Stay alive simétrico:** si la app calla más de ~5 min, el
  dispositivo se presume caído: queda marcado `silent: true` en el
  registro y en el log (`SILENCIO: ...`); al volver un latido consta
  `RECUPERADO: ...`.

## Endpoint

- Puerto: **8787**. Ruta WebSocket: **`/enlace`**.
- Dirección de escucha: `ENLACE_BIND` (ver «Despliegue» abajo).

## Configuración (variables de entorno)

| Variable | Defecto | Qué es |
|---|---|---|
| `ENLACE_BIND` | `127.0.0.1` | Dirección de escucha |
| `ENLACE_PORT` | `8787` | Puerto |
| `ENLACE_TOKEN_FILE` | `~/.local/share/enlace-server/pairing-token` | Token (0600; se genera al primer arranque) |
| `ENLACE_STATE_FILE` | `~/.local/share/enlace-server/presence.json` | Registro de presencia |
| `ENLACE_SILENCE_MS` | `300000` | Umbral de silencio (~5 min) |
| `ENLACE_CHECK_SECONDS` | `15` | Cada cuánto se evalúa el silencio |

El servicio systemd lee estas variables de
`~/.local/share/enlace-server/enlace-server.env` si existe.

## Arranque y supervisión

Servicio **systemd supervisado** (`enlace-server.service`,
`Restart=always`), nada de procesos sueltos:

```bash
bash server/install.sh        # instala/actualiza y arranca (idempotente)
systemctl status enlace-server
journalctl -u enlace-server -f
```

Supervivencia a reemplazos de VM: el código (este repo), el token y el
estado viven bajo `$HOME` y persisten; la unidad instalada en
`/etc/systemd/system` no persiste, así que tras un reemplazo de VM se
vuelve a ejecutar `server/install.sh` y el servicio queda como estaba
(la copia de la unidad queda además en
`~/.local/share/enlace-server/enlace-server.service`).

## Pruebas (sin tocar el A059)

```bash
cd server && uv sync --group dev && uv run pytest
```

La prueba de integración levanta el servidor en un puerto efímero y lo
recorre con un **cliente falso**: token inválido rechazado, latido →
`ack`, presencia registrada y consultable por HTTP, silencio > umbral
detectado (umbral rebajado a 600 ms por configuración en la prueba) y
recuperación al volver un latido.

## Despliegue: estado (22 dic 2026)

⚠️ **La VM de Astel no puede alojar el servidor todavía.** El cliente
Tailscale de esta VM es de **solo salida**: hace conexiones salientes y
**no acepta ninguna entrante** — no se la puede alcanzar desde la
tailnet ni puede alojar servicios (doc del conector Tailscale de Muse:
«It joins as a client only. It makes outgoing connections and accepts
none, hosts nothing»; `serve`/`funnel` no están disponibles y no se
debe instalar otro cliente ni debilitar el aislamiento). Por eso el
servicio queda instalado y verificado en local (`ENLACE_BIND=
127.0.0.1`) y el despliegue en la tailnet espera la **decisión de
alojamiento** de Miguel (subida al chat principal el 22 dic 2026):

- **Opción recomendada:** alojarlo en el **portátil de Miguel**
  (nodo Tailscale completo, 100.85.224.72): la app conectaría a
  `ws://100.85.224.72:8787/enlace` y Astel consultaría la presencia
  desde la VM como conexión saliente, que sí está permitida. Este
  mismo paquete se instala allí con su `install.sh` (systemd).
- Cuando se decida, basta fijar `ENLACE_BIND` a la dirección Tailscale
  de la máquina anfitriona en su `enlace-server.env` y reinstalar.

El emparejamiento con la app, cuando el despliegue esté activo: Miguel
introduce en la app el endpoint y el token del fichero
`pairing-token` de la máquina anfitriona (una sola vez; la app lo
guarda cifrado).
