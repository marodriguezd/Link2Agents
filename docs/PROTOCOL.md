# Protocolo del canal Enlace (F1)

## Quién escucha y quién marca (inversión del 22 dic 2026)

Diseño original: la app marcaba hacia un servidor en la VM de Astel.
Ese diseño chocó con un hecho de plataforma verificado en la doc del
conector Tailscale de Muse: **el cliente Tailscale de la VM es de
solo salida** — «joins as a client only; it makes outgoing connections
and accepts none, hosts nothing» —, así que el móvil nunca podría
entrar a la VM. El A059, en cambio, es un nodo Tailscale completo y sí
acepta entrantes (el puente ADB ya funcionaba así: la VM salía hacia
el móvil).

Por propuesta de Miguel (22 dic 2026, 10:40: «¿Y no se podría entonces
que sea mi propio móvil?»), **el canal se invierte**, con el patrón del
modo tailnet de Buddy:

- **La app es el servidor:** Enlace escucha WebSocket **solo en la
  dirección Tailscale del propio teléfono** (la descubre en tiempo de
  ejecución entre sus interfaces, en el rango 100.64.0.0/10; nunca en
  0.0.0.0: sin superficie en la LAN ni en internet). Puerto **8787**,
  ruta **`/enlace`**.
- **Astel es el cliente:** su extremo marca hacia
  `ws://<ip-tailscale-del-A059>:8787/enlace` como conexión saliente,
  que es justo lo que su VM sí puede hacer, con reconexión y backoff
  exponencial (5 s → 60 s; la lógica `BackoffPolicy` pasa al cliente).
- Tailscale sigue siendo el único transporte (decisión A) y el
  alojamiento no depende de ninguna máquina de escritorio de Miguel
  (decisión de estabilidad del 22 dic 2026): el backend del canal es
  el propio dispositivo servido.

Si Tailscale está caído o el teléfono no tiene dirección tailnet, el
oyente queda apagado y la app sigue en **modo presencia local**
(presencia y latidos visibles en el propio dispositivo).

*Implementado el 22 dic 2026: el oyente vive en la app
(`EnlaceListener` + `MiniWsServer`, RFC 6455 propio — ver
`docs/dependencias.md`) y el cliente de Astel en
`server/enlace_server/client.py`. Verificado sin el A059: el oyente,
en loopback en los tests de la app; el cliente, contra un oyente
falso equivalente en los tests del paquete Python.*

## Emparejamiento: tokens por contraparte

Patrón Buddy: no hay un token único del canal, sino **un token por
contraparte**, revocable por separado desde la app.

- Miguel crea en la app una contraparte (p. ej. «VM de Astel») y la
  app genera su token; ese valor se copia **una vez** al extremo de
  Astel, que lo guarda en su directorio de estado (0600, fuera del
  repo). En la app, los tokens se guardan cifrados con Android
  Keystore (`TokenStore`); nunca van en el repo ni en logs.
- **Primer frame tras cada conexión** (si el servidor lo rechaza,
  cierra con 1008):

```json
{"type":"auth","token":"<token-de-la-contraparte>","client":"Astel VM","clientVersion":"0.1.0"}
```

La app registra qué contraparte se conectó y cuándo. Revocar una
contraparte en la app corta su acceso desde ese momento.

## Presencia (app → Astel, cada 30 s mientras haya conexión)

Tras la autenticación, la app envía enseguida un frame de presencia y
lo repite cada 30 s mientras el cliente siga conectado. Es el mismo
contenido que el latido del diseño original, con el tipo cambiado:

```json
{
  "type": "presence",
  "ts": 1766000000000,
  "device": "Nothing A059",
  "appVersion": "0.1.0",
  "batteryPct": 87,
  "charging": true,
  "network": "wifi",
  "foregroundApp": "com.marodriguezd.enlace",
  "shizukuPresent": true,
  "shizukuPackage": "moe.shizuku.privileged.api",
  "shizukuGranted": true
}
```

`foregroundApp` se omite si el acceso de uso no está concedido;
`shizukuPackage` se omite si Shizuku no está instalado. En F1 la
detección de Shizuku es de **presencia** (paquete instalado); el enlace
con su binder es F2.

Astel puede pedir la presencia en cualquier momento con
`{"type":"presence_request"}` y la app responde con un frame de
presencia inmediato. **Astel responde a cada frame de presencia con
un `{"type":"ack","ts":<epoch ms>}`** (vale cualquier otro frame suyo
como prueba de vida): el `ack` cambia de dirección respecto al diseño
original, porque quien emite el pulso ahora es la app.

## Stay alive bidireccional (idea de Miguel, 22 dic 2026 00:46)

Ningún extremo se fía de que el otro sigue vivo: ambos emiten y ambos
vigilan, con un **umbral de silencio de ~5 minutos** — el mismo
principio que el modo vigilante de la flota, dentro del canal. Con la
inversión, las direcciones quedan así:

- **La app → Astel:** el frame de presencia de arriba, cada 30 s
  mientras haya un cliente conectado.
- **Astel → la app:** el `ack` a cada presencia (y cualquier frame de
  órdenes o sondeo vale igual como prueba de vida).
- **Vigilancia en la app (`LivenessWatchdog`, sobre el silencio
  entrante):** si un cliente está conectado y no llega ningún frame
  suyo en 5 min (desde el último frame, o desde la conexión si aún no
  llegó ninguno), la app lo señala en el dispositivo (registro,
  notificación y aviso en la pantalla de estado). Un servidor no
  puede detectar a un cliente que nunca se conecta: si Astel no está,
  simplemente no hay sesión, y eso consta en el registro como ausencia
  de conexiones.
- **Vigilancia en Astel (cliente Python):** si con la conexión abierta
  dejan de llegar presencias durante 5 min, o la conexión cae y los
  reintentos con backoff no la recuperan, el dispositivo se presume
  caído o sin red y así consta en los reportes de la flota; cuando la
  presencia vuelve, consta la recuperación. La lógica es la
  `SilenceTracker` ya probada en la implementación de referencia.
- **Verificable:** la app muestra y registra la hora de la última
  presencia enviada y del último frame recibido de cada contraparte;
  «se están haciendo cosas» se comprueba mirando esos relojes, no
  creyendo a nadie.

## El extremo de Astel y la implementación de referencia

El extremo de Astel es un **cliente Python** que reutiliza el paquete
de `server/`: el registro de presencia (que pasa a alimentarse de los
frames que recibe) y la lógica de viveza, ya probados. El **servidor
Python del PR #7 queda como implementación de referencia** del
protocolo (verificada con cliente falso: auth, ack, presencia,
silencio y recuperación) y como posible anfitrión el día que el
Tailscale de Muse acepte entrantes; no es el despliegue actual.

## Órdenes (F2): frames y lista cerrada v1

Las órdenes viajan de Astel a la app por la misma conexión
(cliente → servidor), solo desde sesiones autenticadas:

```json
{"type":"order","id":"<id único>","op":"launch_app","args":{"package":"com.marodriguezd.enlace"}}
```

Y la app responde siempre, y registra la operación en su historial
visible (con la contraparte que la pidió):

```json
{"type":"result","id":"<el mismo id>","ok":true,"detail":"…","output":"…(recortado)"}
```

**Lista cerrada v1** (fuera de ella, nada se ejecuta; `op`
desconocida = `ok:false`):

| op | args | Raíl |
|---|---|---|
| `ping` | — | Solo responde; prueba de vida del ejecutor |
| `launch_app` | `package` | Cualquier app instalada |
| `grant_permission` / `revoke_permission` | `package`, `permission` | Solo paquetes de la flota (`com.marodriguezd.*`); permiso con formato válido |
| `uninstall` | `package` | Solo flota, y **nunca** `com.marodriguezd.enlace` |
| `install_from_path` | `path` | Solo rutas bajo los directorios permitidos (caché de la app, `/data/local/tmp/enlace`) y ficheros `.apk` |
| `shell` | `command` | Solo comandos **con nombre** del catálogo (sin texto libre): `device_info`, `fleet_packages`, `battery`, `storage` |
| `screen_tree` | — | Árbol de la ventana activa por accesibilidad (tope 400 nodos); el texto de un campo de contraseña **nunca** sale del teléfono (sale `•••`) |
| `tap` | `x`, `y` | Coordenadas validadas (0–20000); gesto por accesibilidad |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `durationMs` | Duración 50–5000 ms |
| `type_text` | `text` | Al campo con el foco; **rechazado si el campo es de contraseña** (raíl de texto de Buddy, mecanizado en el ejecutor y en la pasarela); máx 500 caracteres |
| `press_key` | `key` | Lista cerrada: `back`, `home`, `recents` |
| `screenshot` | — | JPEG por accesibilidad (API 30+); el resultado trae `downloadId`, tamaño, SHA-256 y nº de trozos, y la imagen se **descarga** (abajo) |

Toda orden exige Shizuku vivo y concedido (salvo `ping`); sin él, el
resultado es `ok:false` con el motivo. La ejecución pasa por comandos
del sistema con identidad shell vía Shizuku, con tiempo límite y
salida recortada. La transferencia de APKs por el canal (pieza 2 de
F2) añadirá la subida en trozos con hash; la pantalla por
accesibilidad (pieza 3) añadirá sus operaciones con el raíl de texto
de Buddy (nunca contraseñas, códigos ni datos de pago). Sin root; sin
reset de fábrica.

*Pieza 1 implementada el 22 dic 2026: la ejecución va por un
**servicio de usuario de Shizuku** (`ShellService`, AIDL
`IShellService`) porque la API 13.1.5 no expone `newProcess` público;
el servicio es deliberadamente tonto (ejecuta el argv y devuelve el
resultado en JSON) y toda la validación vive en el `Executor` de la
app. La presencia incluye desde esta pieza `shizukuGranted`.*

## Cola de comandos, conjuntos y sincronización (piel TS, P2)

El diseño de la capa de comandos (`docs/diseno-piel-ts.md`) fija la
semántica: **todo comando se encola en el dispositivo** y se ejecuta
desde su cola FIFO de un hilo; el canal entrega y recoge, no
sostiene la ejecución.

- **Id por comando**: la trama `order` puede llevar `cmd` (uuid del
  cliente); sin él, la app genera uno. Es el nombre del comando en
  la cola y en el registro.
- **Acuse**: al aceptarse en la cola, la app responde
  `{"type":"ack","id","cmd"}`. El resultado llega después como la
  trama `result` de siempre, con `cmd` incluido — si la sesión sigue
  viva; si no, queda en el registro y se recoge por sincronización.
- **Deduplicación**: reenviar un `cmd` ya ejecutado devuelve su
  resultado registrado con `"deduped":true`, sin re-ejecutar;
  reenviar uno en cola devuelve su `ack`. La deduplicación vive en
  el historial persistente (ventana: los últimos 500 asientos).
- **Conjuntos**: `{"type":"batch","batch":<id>,"ops":[{"cmd"?,"op",
  "args"}]}`. La app valida el conjunto **entero** contra los
  raíles estáticos (lista cerrada y argumentos; las puertas de
  estado — Shizuku, accesibilidad — se resuelven al ejecutar y se
  registran por comando): si una operación falla la validación, el
  conjunto se rechaza entero (`batch_ack` con `accepted:false`) y no
  se ejecuta nada. Aceptado (`batch_ack`, `accepted:true`,
  `count`), cada comando entra en la misma cola con su `batch`
  registrado y se ejecuta aunque la sesión caiga.
- **Estado de un conjunto**: `{"type":"batch_status","batch":<id>}`
  → `{"type":"batch_status","batch","done","ops":[{"cmd","op",
  "status": "queued"|"done","ok","detail"}]}`.
- **Sincronización**: cada asiento del historial lleva `seq`
  creciente. `{"type":"sync_history","sinceSeq":<n>}` →
  `{"type":"history_sync","entries":[…],"lastSeq":<m>}` con los
  asientos posteriores a `n`: tras reconectar, el cliente recoge
  exactamente lo que se perdió.
- La presencia incluye `queueDepth`: cuántos comandos aguardan en
  la cola (aceptados sin asiento final).

## Dos hallazgos de dispositivo (verificación F2, 22 dic 2026)

La primera pasada real sobre el A059 corrigió dos supuestos del
diseño, ya arreglados en la app:

- **`pm install` no lee el almacenamiento privado de la app.** La
  bandeja de subidas vive en la caché privada, y la identidad shell
  no puede abrirla (ni tampoco rutas de la SD: SELinux lo niega a
  system_server; el propio `pm` sugiere `/data/local/tmp`). Al
  instalar, el servicio de usuario de Shizuku **prepara** el APK:
  la app le pasa un descriptor de fichero por el AIDL
  (`stageApk`) y él lo copia a `/data/local/tmp/enlace/`, desde
  donde `pm install` sí lee. Las rutas ya bajo `/data/local/tmp`
  se instalan directas.
- **`launch_app` necesita visibilidad de paquetes.** Sin una
  consulta `<queries>` de intents MAIN/LAUNCHER en el manifiesto,
  `getLaunchIntentForPackage` devuelve null para toda la flota
  (visibilidad de paquetes de Android 11+). Añadida.

## Subida de APKs (pieza 2 de F2)

Para que «instalar» no dependa de que el APK ya esté en el teléfono
(la VM no acepta entrantes: el móvil no puede ir a buscarlo), el
cliente sube el fichero **por el propio canal**, en trozos:

```json
{"type":"upload_start","uploadId":"<id>","fileName":"aura.apk","sizeBytes":1234567,"sha256":"<hex>"}
{"type":"upload_chunk","uploadId":"<id>","seq":0,"data":"<base64, ≤32 KiB en crudo>"}
{"type":"upload_finish","uploadId":"<id>"}
```

La app confirma el arranque y **cada chunk** (`upload_ack` con
`nextSeq`, control de flujo simple) y, al `upload_finish`, verifica
tamaño y SHA-256: solo entonces el fichero pasa a la bandeja de
subidas (un directorio permitido para `install_from_path`) y el ack
devuelve su `path`, listo para la orden de instalación. Nombre
saneado (solo basename `.apk`), tope de 200 MB, secuencia estricta;
un error aborta la subida y borra el parcial. La subida completada
queda registrada en el historial visible como `upload_apk`.

## Descargas (pieza 3 de F2)

El espejo de la subida, para las capturas: tras el resultado de
`screenshot`, el cliente pide la imagen y la app la sirve en trozos:

```json
{"type":"download_start","downloadId":"<el del resultado>"}
{"type":"download_chunk","downloadId":"…","seq":0,"data":"<base64, 24 KiB en crudo>"}
{"type":"download_finish","downloadId":"…","ok":true}
```

Cada descarga es de un solo uso (se borra al servirse) y el cliente
verifica el SHA-256 contra el que traía el resultado de la orden.
Las operaciones de pantalla exigen el **servicio de accesibilidad**
activo (lo concede Miguel en Ajustes; no depende de Shizuku).

## Parada

Detener el servicio desde la app o desde su notificación cierra el
oyente y corta el canal al instante. Revocar Shizuku corta el ejecutor
(F2). Revocar el token de una contraparte le corta el acceso sin
detener el servicio.
