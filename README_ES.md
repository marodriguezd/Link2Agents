# Link2Agents

Link2Agents permite que un agente de IA trabaje en tu teléfono
Android — instalar y desinstalar apps, lanzarlas, conceder
permisos, ejecutar un pequeño conjunto de comprobaciones por shell
y ver y tocar la pantalla — a través de un canal que solo existe
dentro de tu propia red de [Tailscale](https://tailscale.com). El
endpoint vive en el propio teléfono; tu agente se conecta a él
desde donde esté.

Nació para sustituir al puente ADB inalámbrico habitual, cuyos
fallos son estructurales: puertos de emparejamiento que cambian,
sesiones que caen a mitad de una instalación, un proceso
reenviador que tiene que seguir vivo. Aquí el trabajo se ejecuta
en el teléfono, el canal reconecta solo y cada operación que hace
el agente queda escrita en un historial que puedes leer en el
propio móvil.

[English README](README.md) · [Deutsch](README_DE.md) ·
[Français](README_FR.md) · [Italiano](README_IT.md) ·
[简体中文](README_ZH.md)

## Puesta en marcha

Necesitas: un teléfono Android (Android 8.0+, API 26) con
Tailscale conectado a tu tailnet, [Shizuku](https://shizuku.rikka.app)
en marcha en él, y una máquina para tu agente que también esté en
la tailnet y pueda ejecutar Python 3.12+.

**Tu parte son cuatro pasos. Tu agente hace todo lo demás.**

1. Instala la app en el teléfono (compílala desde esta repo, ver
   abajo, o usa un APK compilado de ella).
2. Conecta la app a Shizuku: abre Link2Agents, arranca su servicio
   y concede el permiso de Shizuku que te pide. Activa también el
   servicio de accesibilidad de Link2Agents si quieres que el
   agente vea y toque la pantalla.
3. En la app, crea una *contraparte* para tu agente. La app te
   muestra un token, una sola vez.
4. Dale ese token a tu agente. Hecho.

**La parte de tu agente** (esta repo está escrita para que un
agente se la monte solo a partir de ella: señálale `AGENTS.md`):

```bash
git clone https://github.com/marodriguezd/Link2Agents.git
cd Link2Agents/server
uv sync
./install.sh   # instala el cliente de presencia supervisado (systemd)
```

`install.sh` crea un directorio de estado
(`~/.local/share/enlace-server/`) con un fichero de entorno (modo
0600). En él, el agente pone `ENLACE_DEVICE_HOST` con la dirección
Tailscale del teléfono — la app la muestra en su pantalla de
estado — y guarda el token de la contraparte en el fichero de
token que el entorno indica. A partir de ahí el cliente de
presencia mantiene el canal levantado solo: marca al teléfono,
responde a sus latidos y reconecta con backoff cada vez que
cualquiera de los dos lados reinicia.

Conducir el teléfono desde el lado del agente es una API pequeña
de Python (`server/enlace_server/device.py`) y un SDK tipado de
TypeScript (`ops/ts/`):

```python
async with DeviceSession(config, token) as phone:
    await phone.install_apk("app.apk")          # verificado, y luego instalado en silencio
    await phone.order("launch_app", {"package": "com.example.app"})
    tree = await phone.order("screen_tree")     # las contraseñas, siempre enmascaradas
```

## Compilar la app

Requiere JDK 21 y el SDK de Android (compile SDK 37).

```bash
./scripts/gauntlet.sh   # la única puerta: barrido de secretos,
                        # chequeo de deriva del catálogo, tests
                        # unitarios, lint, assembleDebug
```

El APK queda en `app/build/outputs/apk/debug/`. El id de paquete
es `com.marodriguezd.enlace`; se mantiene estable entre versiones
para que las actualizaciones se instalen encima y conserven el
emparejamiento.

## Qué puede hacer el agente

La lista de operaciones es **cerrada**: si una operación no está
en `ops/catalog.json`, el teléfono no la ejecuta. Versión 1:

- `ping`, y presencia con batería, red y estado de la cola cada
  30 s.
- Instalar APKs subidos por el propio canal (en trozos, con
  tamaño y SHA-256 verificados antes de instalar nada),
  desinstalar paquetes, lanzar apps.
- Conceder y revocar permisos de ejecución.
- Un catálogo shell con nombre (`device_info`, `fleet_packages`,
  `battery`, `storage`): plantillas, nunca texto shell libre.
- La pantalla, vía accesibilidad: árbol de nodos (el contenido de
  las contraseñas nunca sale del teléfono), tocar, deslizar,
  teclas, capturas y teclear solo en campos que no sean de
  contraseña.

Las órdenes llevan ids de cliente y se deduplican: reenviar una
orden devuelve su resultado registrado en vez de ejecutarla dos
veces. Las órdenes pueden agruparse en tandas; una tanda se
valida entera antes de que se ejecute nada de ella.

## Modelo de seguridad

- **Un token por contraparte, revocable por separado.** Cada
  agente (o máquina) que emparejas recibe su propio token,
  guardado en el teléfono cifrado con Android Keystore. Revocar
  una contraparte en la app corta el acceso de ese agente al
  instante y no toca nada más. No hay token maestro.
- **El oyente se ata solo a la dirección Tailscale del teléfono**,
  descubierta en tiempo de ejecución en 100.64.0.0/10. Nunca se
  ata a 0.0.0.0: sin superficie en tu LAN ni en internet.
- **Rieles en los bordes peligrosos.** El agente no puede
  desinstalar el propio Link2Agents, no puede desinstalar apps
  fuera del conjunto que permitas, y no existe operación de
  restablecimiento de fábrica. Teclear en campos de contraseña se
  rechaza dos veces, en dos componentes.
- **Un historial visible.** Cada orden aceptada y ejecutada queda
  registrada en el teléfono, en la app, donde puedes leerla.
- **Un interruptor de parada.** Detener el servicio o revocar el
  permiso de Shizuku lo para todo al instante.
- **Sin root.** El privilegio es Shizuku (nivel ADB), nada más.

## Estructura de la repo

- `app/` — la app Android (Kotlin, Jetpack Compose).
- `server/` — el backend Python del lado del agente: cliente de
  presencia, sesión de dispositivo, ejecutor de tandas. Ver
  `server/README.md`.
- `ops/catalog.json` — la lista cerrada de operaciones, la fuente
  única de verdad contra la que se comprueban la app, el cliente
  Python y el SDK TypeScript.
- `ops/ts/` — el SDK TypeScript.
- `docs/PROTOCOL.md` — el protocolo del canal, frame a frame.
- `docs/design-notes.md` — qué se adoptó de Buddy y de
  aShell You, y qué no.
- `docs/dependencias.md` — el registro de dependencias: qué se
  usa y la comprobación de vulnerabilidades detrás de cada
  elección.
- `AGENTS.md` — el contrato de trabajo para un agente que
  desarrolle o despliegue este proyecto.

## Licencia

GPL-3.0. Ver `LICENSE`.
