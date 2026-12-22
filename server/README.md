# Servidor de Enlace (F1) — implementación de referencia

> **Estado tras la inversión del canal (22 dic 2026):** el despliegue
> vigente pone el oyente **dentro de la app, en el propio A059**, y el
> extremo de Astel pasa a ser un cliente Python (ver
> `docs/PROTOCOL.md`). Este servidor queda como **implementación de
> referencia** del protocolo — la que lo probó de punta a punta con
> cliente falso — y como posible anfitrión el día que el Tailscale de
> Muse acepte entrantes. No borrarlo: es la evidencia ejecutable del
> protocolo y la base del cliente (registro de presencia y
> `SilenceTracker` se reutilizan tal cual).

En este paquete vive también **el cliente del agente**
(`enlace_server/client.py`, el extremo vigente tras la inversión):
marca al oyente de la app en el A059 con backoff exponencial (5 s →
60 s), se autentica con el token de su contraparte
(`ENLACE_CLIENT_TOKEN_FILE`, creado en la app y copiado una vez),
confirma cada presencia con `ack`, mantiene el mismo registro de
presencia consultable (`presence.json`) y aplica la vigilancia de
silencio simétrica reutilizando `SilenceTracker`. Arranque:
`ENLACE_DEVICE_HOST=<ip-tailscale-del-A059> uv run python -m
enlace_server.client`. Probado contra un oyente falso equivalente
(`tests/test_client.py`); la app se prueba en su lado con el mismo
protocolo en loopback.

**F4 (22 dic 2026): el cliente de presencia corre como servicio
systemd** (`enlace-client.service`, instalado por el mismo
`install.sh`, `Restart=always`): el canal queda levantado sin
arranque manual y su traza vive en el journal. Su configuración va
en el fichero de entorno del directorio de estado (0600), incluida la
salida por proxy — con una lección de plataforma: la credencial del
proxy de sesión (`HTTPS_PROXY`) es de vida corta y un proceso longevo
recibe 407; la que el proxy de la tailnet acepta de forma estable es
la credencial larga de esta VM (la de los `gradle.properties`, puerto
3130), y `install.sh` la toma de ahí.

**Piel TS, lado Python (P3, 22 dic 2026):** `DeviceSession` habla
ya la semántica de la cola — cada orden lleva su `cmd` (reenviable
sin re-ejecutar: la app responde `deduped`), `submit_batch` entrega
conjuntos de ejecución autónoma con su `batch_ack`,
`batch_status` pliega su estado y `sync_history` recoge del
registro del teléfono lo que una reconexión se perdió. La app falsa
de los tests implementa la misma semántica (20 tests).

Y **la sesión de operaciones** (`enlace_server/device.py`, pieza 5 de
F2): `DeviceSession` abre su propia conexión autenticada y ofrece
órdenes de la lista cerrada, subida de APKs verificada, instalación
completa (`install_apk` = subir + `install_from_path`), árbol de
pantalla y capturas descargadas con SHA-256 comprobado. Como
herramienta de pasada: `uv run python -m enlace_server.device
ops.json` ejecuta una tanda de operaciones desde un fichero JSON y
devuelve una línea de resultado por operación. Probada contra una
app falsa con el protocolo completo (`tests/test_device.py`).

El resto de este documento describe el servidor de referencia. Es un
servidor WebSocket en Python (uv, `websockets`) que implementa
`docs/PROTOCOL.md`:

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

## Despliegue: decisión cerrada (Miguel, 22 dic 2026)

**El servidor vive en el backend propio de Astel (esta VM), y en
ninguna máquina de Miguel.** En sus palabras: «Tiene que ser tu propio
backend mientras trabajemos juntos como ahora, esto busca
estabilidad». La opción de alojarlo en su portátil quedó **rechazada**:
el servidor no depende de que el portátil de Miguel esté encendido.

⚠️ **Bloqueo de plataforma, no de este código:** el cliente Tailscale
de esta VM es de **solo salida**: hace conexiones salientes y **no
acepta ninguna entrante** — no se la puede alcanzar desde la tailnet
ni puede alojar servicios (doc del conector Tailscale de Muse: «It
joins as a client only. It makes outgoing connections and accepts
none, hosts nothing»; `serve`/`funnel` no están disponibles y no se
debe instalar otro cliente ni debilitar el aislamiento). Hoy no existe
ruta para que el móvil entre a la VM por la tailnet.

Consecuencia: el servicio queda **instalado, supervisado y corriendo
en local** (`ENLACE_BIND=127.0.0.1`), listo, y su despliegue en la
tailnet queda **aparcado** a la espera de que el Tailscale de Muse
acepte entrantes (sin fecha). El canal, mientras tanto, no espera:
por la inversión decidida el mismo día (10:40) vive en el propio
A059, con este servidor como referencia (ver la nota inicial). **No moverlo al portátil ni a ninguna
máquina de Miguel.** Si la plataforma cambia, la activación es
inmediata: fijar `ENLACE_BIND=100.64.0.20` (la dirección tailnet de
la VM) en `enlace-server.env` y reinstalar con `install.sh`; el
endpoint de la app será `ws://100.64.0.20:8787/enlace`.

Mientras tanto, la primera prueba de F1 en el A059 se hace en **modo
presencia local** de la app (sin endpoint configurado: presencia y
latidos en el propio dispositivo), hasta que el canal exista.

El emparejamiento con la app, cuando el despliegue esté activo: Miguel
introduce en la app el endpoint y el token del fichero `pairing-token`
de esta VM (una sola vez; la app lo guarda cifrado).
