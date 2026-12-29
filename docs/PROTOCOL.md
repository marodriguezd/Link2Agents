# Protocolo del canal de Link2Agents

**Principio rector (el dueño, 29 dic 2026):** Link2Agents es la manera
automatizable de llegar desde cualquier backend al dispositivo — el puente
estándar al que cualquier agente o arnés que se le enchufe gana manos y
ojos en el móvil. No es una herramienta para un solo consumidor: cada
operación se diseña como contrato completo (catálogo, este protocolo y los
clientes Python y TS en paridad), nunca como atajo para un uso concreto.

## Quién escucha y quién marca (el canal invertido)

El primer diseño hacía que la app marcara hacia un servidor en la
máquina del agente. Chocó con un hecho de plataforma frecuente: en
muchos entornos el cliente Tailscale del agente es **de solo
salida** — puede abrir conexiones, pero no acepta entrantes ni
aloja nada —, así que el móvil nunca podría entrar a esa máquina.
El teléfono, en cambio, es un nodo Tailscale completo y sí acepta
entrantes.

**El canal se invierte**, con el patrón del modo tailnet de
Buddy:

- **La app es el servidor:** Link2Agents escucha WebSocket **solo
  en la dirección Tailscale del propio teléfono** (la descubre en
  tiempo de ejecución entre sus interfaces, en el rango
  100.64.0.0/10; nunca en 0.0.0.0: sin superficie en la LAN ni en
  internet). Puerto **8787**, ruta **`/enlace`**.
- **El agente es el cliente:** su extremo marca hacia
  `ws://<ip-tailscale-del-telefono>:8787/enlace` como conexión saliente,
  que es justo lo que su VM sí puede hacer, con reconexión y backoff
  exponencial (5 s → 60 s; la lógica `BackoffPolicy` pasa al cliente).
- Tailscale sigue siendo el único transporte (decisión A) y el
  alojamiento no depende de ninguna máquina de escritorio del
  dueño: el backend del canal es el propio dispositivo servido.

Si Tailscale está caído o el teléfono no tiene dirección tailnet, el
oyente queda apagado y la app sigue en **modo presencia local**
(presencia y latidos visibles en el propio dispositivo).

*Implementación: el oyente vive en la app (`EnlaceListener` +
`MiniWsServer`, RFC 6455 propio — ver `docs/dependencias.md`) y el
cliente del agente en `server/enlace_server/client.py`. Ambos
extremos se verifican sin el teléfono: el oyente, en loopback en
los tests de la app; el cliente, contra un oyente falso equivalente
en los tests del paquete Python.*

## Emparejamiento: tokens por contraparte

Patrón Buddy: no hay un token único del canal, sino **un token por
contraparte**, revocable por separado desde la app.

- El dueño crea en la app una contraparte (p. ej. «VM del agente») y la
  app genera su token; ese valor se copia **una vez** al extremo de
  El agente, que lo guarda en su directorio de estado (0600, fuera del
  repo). En la app, los tokens se guardan cifrados con Android
  Keystore (`TokenStore`); nunca van en el repo ni en logs.
- **Primer frame tras cada conexión** (si el servidor lo rechaza,
  cierra con 1008):

```json
{"type":"auth","token":"<token-de-la-contraparte>","client":"Agent VM","clientVersion":"0.1.0"}
```

La app registra qué contraparte se conectó y cuándo. Revocar una
contraparte en la app corta su acceso desde ese momento.

## Presencia (app → el agente, cada 30 s mientras haya conexión)

Tras la autenticación, la app envía enseguida un frame de presencia y
lo repite cada 30 s mientras el cliente siga conectado. Es el mismo
contenido que el latido del diseño original, con el tipo cambiado:

```json
{
  "type": "presence",
  "ts": 1766000000000,
  "device": "<modelo del teléfono>",
  "appVersion": "0.1.0",
  "batteryPct": 87,
  "charging": true,
  "network": "wifi",
  "foregroundApp": "com.marodriguezd.enlace",
  "shizukuPresent": true,
  "shizukuPackage": "moe.shizuku.privileged.api",
  "shizukuGranted": true,
  "accessibility": "enabled_not_connected"
}
```

`foregroundApp` se omite si el acceso de uso no está concedido;
`shizukuPackage` se omite si Shizuku no está instalado. En F1 la
detección de Shizuku es de **presencia** (paquete instalado); el enlace
con su binder es F2.

`accessibility` es el estado del servicio de accesibilidad tal como
lo ve la app: `connected`, `enabled_not_connected` (activado en
Ajustes pero no vinculado — tras un cierre el sistema no lo
revincula solo) o `not_enabled`. El registro de presencia del lado
agente lo refleja en `presence.json`: es la señal que permite ver
ese estado sin mirar la pantalla del teléfono. Si el estado
`enabled_not_connected` persiste (~90 s), la propia app hace el
gesto de desactivar/activar por el propietario: con su identidad
Shizuku reescribe `enabled_accessibility_services` sin y con su
componente — solo el suyo, la lista ajena se conserva —, con
intentos acotados y asiento `accessibility_rebind` en el historial
visible; el gesto manual en Ajustes queda como repliegue.

El agente puede pedir la presencia en cualquier momento con
`{"type":"presence_request"}` y la app responde con un frame de
presencia inmediato. **El agente responde a cada frame de presencia con
un `{"type":"ack","ts":<epoch ms>}`** (vale cualquier otro frame suyo
como prueba de vida): el `ack` cambia de dirección respecto al diseño
original, porque quien emite el pulso ahora es la app.

## Stay alive bidireccional

Ningún extremo se fía de que el otro sigue vivo: ambos emiten y ambos
vigilan, con un **umbral de silencio de ~5 minutos** — el mismo
principio que el modo vigilante de la flota, dentro del canal. Con la
inversión, las direcciones quedan así:

- **La app → el agente:** el frame de presencia de arriba, cada 30 s
  mientras haya un cliente conectado.
- **El agente → la app:** el `ack` a cada presencia (y cualquier frame de
  órdenes o sondeo vale igual como prueba de vida).
- **Vigilancia en la app (`LivenessWatchdog`, sobre el silencio
  entrante):** si un cliente está conectado y no llega ningún frame
  suyo en 5 min (desde el último frame, o desde la conexión si aún no
  llegó ninguno), la app lo señala en el dispositivo (registro,
  notificación y aviso en la pantalla de estado). Un servidor no
  puede detectar a un cliente que nunca se conecta: si el agente no está,
  simplemente no hay sesión, y eso consta en el registro como ausencia
  de conexiones.
- **Vigilancia en el agente (cliente Python):** si con la conexión abierta
  dejan de llegar presencias durante 5 min, o la conexión cae y los
  reintentos con backoff no la recuperan, el dispositivo se presume
  caído o sin red y así consta en los reportes de la flota; cuando la
  presencia vuelve, consta la recuperación. La lógica es la
  `SilenceTracker` ya probada en la implementación de referencia.
- **Verificable:** la app muestra y registra la hora de la última
  presencia enviada y del último frame recibido de cada contraparte;
  «se están haciendo cosas» se comprueba mirando esos relojes, no
  creyendo a nadie.

## El extremo del agente y la implementación de referencia

El extremo del agente es un **cliente Python** que reutiliza el paquete
de `server/`: el registro de presencia (que pasa a alimentarse de los
frames que recibe) y la lógica de viveza, ya probados. El **servidor
Python del PR #7 queda como implementación de referencia** del
protocolo (verificada con cliente falso: auth, ack, presencia,
silencio y recuperación) y como posible anfitrión el día que el
Tailscale de Muse acepte entrantes; no es el despliegue actual.

## Órdenes (F2): frames y lista cerrada v1

Las órdenes viajan del agente a la app por la misma conexión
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
| `force_stop` | `package` | Parada forzada (`am force-stop`): detiene los procesos y servicios de la app y la saca del primer plano. Solo flota, y **nunca** `com.marodriguezd.enlace` — pararlo mataría el canal a mitad de orden. Para cerrar una app de pruebas atascada sin gestos |
| `install_from_path` | `path` | Solo rutas bajo los directorios permitidos (caché de la app, `/data/local/tmp/enlace`) y ficheros `.apk` |
| `shell` | `command` | Solo comandos **con nombre** del catálogo (sin texto libre): `device_info`, `fleet_packages`, `battery`, `storage` |
| `screen_tree` | — | Árbol de la ventana activa por accesibilidad (tope 400 nodos); el texto de un campo de contraseña **nunca** sale del teléfono (sale `•••`) |
| `tap` | `x`, `y` | Coordenadas validadas (0–20000); gesto por accesibilidad |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `durationMs` | Duración 50–5000 ms. **No desplaza vistas Flutter** en el A059 (medido el 23 y el 27 dic 2026 con tres formas de trazo — simple, densificado y en dos fases —, desplazamiento cero en las tres sobre la lista de Mountain): la diferencia está en la fuente del evento, no en la trayectoria. Para Flutter, `swipe_input` |
| `type_text` | `text` | Al campo con el foco, con semántica **ACTION_SET_TEXT: sustituye el contenido entero del campo** (no inserta ni añade; medido el 28 dic 2026). Para editar sin sustituir, leer el contenido del árbol y enviar el texto completo. **Rechazado si el campo es de contraseña** (raíl de texto de Buddy, mecanizado en el ejecutor y en la pasarela); máx 500 caracteres |
| `press_key` | `key` | Lista cerrada: `back`, `home`, `recents` |
| `screenshot` | — | JPEG por accesibilidad (API 30+); el resultado trae `downloadId`, tamaño, SHA-256 y nº de trozos, y la imagen se **descarga** (abajo) |
| `logcat` | `package`, `buffer?`, `minutes?`, `lines?` | Solo lectura y solo flota. Un búfer con nombre (`crash` por defecto, o `main`), ventana de tiempo opcional (`minutes` 1–180) y tope de líneas devueltas (`lines` 1–500, 200 por defecto). El búfer crash se filtra por **registros completos** del paquete (un backtrace nativo no repite el nombre del proceso en cada línea); el main, por paquete **y por los PID vivos del paquete** (resueltos de la tabla de procesos al leer: las líneas propias de una app llevan su etiqueta, no el paquete, y un filtro de solo substring las perdía — medido con las sondas M5 de Aura, 26–27 dic 2026; las líneas de una encarnación muerta solo pasan si nombran el paquete). Salida recortada a 50 000 caracteres. Sin coincidencias = `ok:true` con el detalle «sin líneas…» |
| `tombstone` | `package` | Solo lectura y solo flota. El tombstone de caída nativa más reciente del paquete: escaneo de `/data/tombstones` del más nuevo al más viejo, el primero cuya cabecera nombra al paquete, recortado a 50 000 caracteres. Sin tombstone = `ok:true` avisándolo; si la identidad shell no puede ni listar el directorio, `ok:false` «sin acceso» — nunca un vacío fingido |
| `meminfo` | `package` | Solo lectura y solo flota. `dumpsys meminfo` del paquete, recortado a 50 000 caracteres: el TOTAL PSS y el desglose para medir la residencia en memoria (la deuda M5-4 de Aura, que no tenía ninguna op) |
| `fetch_batch` | `paths` | **Cosecha de muchos ficheros en una sola operación** (29 dic 2026; la herida: 80 SRT fichero a fichero tardaron ~1 h). `paths` = array JSON de rutas absolutas (1..200) bajo el almacenamiento compartido o la zona de paso del canal, sin `..`. La op hace preflight (stat por fichero; veredicto por fichero en el resultado; topes de 2 GiB por fichero y en total) y registra el batch. El cliente lo recoge con `fetch_start`: por fichero, trama `fetch_file` (con su veredicto de preflight), chunks binarios de 256 KiB leídos con identidad shell y ventana de 8 con acuses `fetch_ack`, y `fetch_file_end` con el SHA-256 de lo enviado; un fichero fallido se marca y el batch sigue; cierra `fetch_finish` con las cuentas. La recogida corre en su propio hilo (no bloquea las demás órdenes), un timeout de acuse aborta el batch entero, y si la sesión se cierra el envío se cancela. Lo privado de apps (`/data/data`) queda fuera de esta op |
| `push_batch` | `files` | **Entrega de muchos ficheros en una sola operación** (29 dic 2026; absorbe la entrega genérica: un lote de uno es la entrega, no hay otra ruta de envío). `files` = array JSON de objetos `{path, dest, package?, subdir?, overwrite?}` (1..200); `path` es la ruta en la bandeja de un fichero ya subido por el canal de subida (SHA-256 verificado en streaming al aterrizar). `dest`: `downloads` (Download compartido), `external` (`Android/data/<pkg>/files`, flota) o `files_dir` (privado vía `run-as`, solo builds debuggables; si no, rechazo honesto por fichero). `subdir` relativo estricto; `overwrite` por defecto false. La app prepara el fichero en la zona de paso, copia con identidad shell y **verifica tamaño + SHA-256 en destino** antes de darlo por entregado; la entrega verificada borra el origen (semántica de mover) y la copia no verificada se retira conservando el origen. Un fallo no tumba el lote: veredicto por fichero en el resultado. Topes de 2 GiB por fichero y en total. La entrega es síncrona dentro de la orden (copias dentro del propio teléfono): un lote grande retiene la cola de órdenes mientras entrega — limitación conocida y aceptada para lotes de mano; si el uso real lo sufre, el arreglo es el patrón de `fetch_batch` (executor dedicado + cierre asíncrono), registrado el 29 dic 2026 |
| `tap_input` | `x`, `y` | Toque por **inyección de entrada** bajo identidad shell (`input tap`, nivel InputManager): la vía para las superficies donde el gesto de accesibilidad no aterriza (selector del sistema/DocumentsUI, WebViews de SDKs). La app valida contra las **métricas reales de la pantalla** y rechaza fuera de rango. `tap` (accesibilidad) sigue siendo la vía por defecto. **Carta del dueño (26 dic 2026):** las superficies de consentimiento se operan por defecto vía Enlace, sin OK en el momento (autorización permanente que deroga la cautela del 23 dic); siempre a Miguel, en cambio, las verificaciones (códigos de un solo uso, identidad) y lo muy sensible (credenciales, pagos y equivalentes) |
| `swipe_input` | `x1`, `y1`, `x2`, `y2`, `durationMs` | El deslizamiento de la misma vía (`input swipe`): mismas validaciones y la misma carta del dueño. **Es la vía que sí desplaza vistas Flutter** (medido el 27 dic 2026: el mismo gesto desplazó la lista de Mountain más de una pantalla) |
| `input_sequence` | `steps`, `capture` | **Conducción a ciegas**: lote de entrada inyectada temporizada que el dispositivo ejecuta entero, sin captura intermedia (ver la sección siguiente). `steps` es un array JSON en un string: pasos `tap_input`, `swipe_input` y `wait`; topes 50 pasos, espera ≤30 s por paso y ≤120 s en suma; coordenadas con los validadores de las ops sueltas; **fail-fast** (un paso que falla detiene la secuencia y no hay captura). Con `capture` ≠ `false` (defecto), una única captura final por la vía de descarga de `screenshot` (su `output` trae el mismo JSON de metadatos); si la captura no está disponible, el resultado sigue `ok` y lo dice. Hereda la carta del dueño de `tap_input`/`swipe_input` |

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

## Conducción a ciegas (26 dic 2026)

Principio del dueño, destapado por la batería de EverTranslator: al
conducir un flujo delicado por el canal, las capturas intermedias
compiten por la misma tubería de imagen que la proyección de la app
bajo prueba y pueden ahogarla (un timeout de captura lo demostró);
la variante que discriminó fue conducir **a ciegas**. La disciplina
por defecto en toda pasada de dispositivo:

- Dentro de un flujo que se está midiendo o diagnosticando, la
  entrada es **inyectada** (`tap_input`/`swipe_input` o un lote
  `input_sequence`) y **no se captura nada entre pasos**: capturas
  solo en hitos y **una sola lectura al final** (captura o árbol,
  según lo que se verifique).
- Las capturas intermedias no son información gratis: pueden
  falsear la medición o ahogar el flujo que se observa.
- Si un paso falla a ciegas, se para y se lee el estado **una vez**
  para diagnosticar; no se sigue avanzando sobre un estado
  desconocido.

`input_sequence` mecaniza la disciplina: el lote corre entero en el
dispositivo, sin captura intermedia, con topes y fail-fast, y
devuelve como mucho una captura final. La disciplina sigue
aplicando a las órdenes sueltas cuando no se usa el lote.

### La escalera de tres peldaños (refinamiento del dueño, 26 dic 2026)

Conducir captura → análisis → toque → captura por cada paso es muy
ineficiente: si el camino se conoce y va por comandos, lo que así
tarda tres minutos se hace en diez segundos a ciegas, sabiendo
dónde se quiere ir. El modo de conducción se elige por **cuánto se
conoce el camino**, no por costumbre:

1. **Por defecto — secuencia a ciegas con captura única final.**
   El camino es conocido: se lanza el lote entero (o las órdenes
   inyectadas en cadena) sin mirar, y al final se saca **una**
   captura. Si es correcta, se sigue.
2. **Si la captura final no cuadra — una lectura para situarse.**
   Se lee el estado una vez (captura o árbol), se ve dónde se está
   de verdad y se arregla desde ahí, volviendo al peldaño 1 en
   cuanto el camino vuelve a ser conocido.
3. **Modo cuidadoso — captura por paso.** Solo si está muy liado,
   o la tarea es delicada o compleja y hace falta ir con pies de
   plomo: paso, captura, análisis, paso. Es la excepción deliberada,
   no el defecto.

Enlace da manos y ojos para hacer todo lo que haga falta como si
fuera el propio dueño, sin necesidad de él — y exponencialmente
más rápido, porque va por código a todos los sitios.

## Cola de comandos, conjuntos y sincronización (piel TS, P2)

El diseño de la capa de comandos (`docs/design-notes.md`) fija la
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
  exactamente lo que se perdió. La respuesta va **paginada**
  (23 dic 2026: el historial entero en una trama reventaba los
  límites del canal y la sincronización fallaba en silencio):
  máximo 100 asientos por respuesta, con `"more":true` y
  `"nextSince":<seq del último asiento enviado>` mientras queden
  más; el cliente repite la petición con ese `sinceSeq` hasta
  `more:false`. Un cliente antiguo que ignora los campos nuevos
  recibe la primera página, como antes recibía el conjunto
  entero cuando cabía.
- La presencia incluye `queueDepth`: cuántos comandos aguardan en
  la cola (aceptados sin asiento final).

## Dos hallazgos de dispositivo (verificación F2, 22 dic 2026)

La primera pasada real sobre el dispositivo corrigió dos supuestos del
diseño, ya arreglados en la app:

- **`pm install` no lee el almacenamiento privado de la app.** La
  bandeja de subidas vive en la caché privada, y la identidad shell
  no puede abrirla (ni tampoco rutas de la SD: SELinux lo niega a
  system_server; el propio `pm` sugiere `/data/local/tmp`). Al
  instalar, el servicio de usuario de Shizuku **prepara** el APK:
  la app le pasa un descriptor de fichero por el AIDL
  (`stageFile`, el nombre original `stageApk` hasta el 29 dic
  2026, cuando push_batch lo generalizó a cualquier fichero) y
  él lo copia a `/data/local/tmp/enlace/`, desde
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
saneado (solo basename `.apk`), tope de 2 GiB, secuencia estricta;
un error aborta la subida y borra el parcial. La subida completada
queda registrada en el historial visible como `upload_apk`.

**Retransmisión (un ack perdido no mata la subida).** Si el ack de
un chunk no llega en el plazo, el cliente reenvía ESE chunk (hasta
5 veces). La app distingue la retransmisión del último chunk
aceptado (`seq == nextSeq - 1`): lo re-confirma con el mismo
`nextSeq` SIN reescribirlo — entrega al-menos-una-vez con receptor
idempotente — y cualquier otro desorden sigue siendo rechazo y
aborto. El cliente lee los acks por su `nextSeq` y descarta los
duplicados tardíos. La integridad no depende de este baile: manda
el SHA-256 de `upload_finish`, como siempre.

**La vía rápida (F3).** La vía anterior mueve 24 KiB por ciclo
completo (medido: ~56 KB/s; un APK de 65 MB tarda ~19 min). Si el
ack de `upload_start` trae `"binary": true`, el cliente puede usar
la vía rápida: los chunks viajan como **tramas binarias**
(opcode 2) con la cabecera fija `[16 B uploadId en binario]
[4 B seq, big-endian][datos en crudo]`, de **1 MiB** por chunk
(máximo 1 MiB), y el control de flujo es una **ventana con ack
acumulativo**: la app responde `upload_ack` con su marca
(`nextSeq`) tras cada chunk — escrito, duplicado o hueco, sin
abortar por desorden — y el emisor mantiene hasta **8 MiB** sin
confirmar en vuelo, deteniéndose solo cuando la ventana se llena.
Medido en el A059 el 23 dic 2026 (mismo fichero de 20 MiB, misma
red, antes y después en la misma sesión): vía original 42 KiB/s
(492 s); vía rápida **1,49 MB/s** (14,1 s) — ×35. Y subir la
ventana a 16 MiB no mejora la meseta (~1,2 MB/s en las sondas):
con el protocolo arreglado, el techo pasa a ser el camino (proxy
de salida + tailnet, con relé DERP), no el protocolo.
Si la marca deja de avanzar, el emisor pregunta con
`{"type":"upload_status","uploadId":"<id>"}` (la app responde su
`nextSeq` actual) y reenvía desde la marca: reenviar un chunk ya
escrito es inocuo, la app lo re-confirma sin reescribir. Las
tramas de texto conservan su tope de 64 KiB; las binarias tienen
el suyo (1 MiB + cabecera). Sin el anuncio `binary`, todo sigue
como en la vía original: despliegues escalonados no se rompen.
La verificación de tamaño + SHA-256 en `upload_finish` y el tope
de 2 GiB son idénticos en ambas vías. El SHA-256 se alimenta en
streaming al escribir cada chunk (un duplicado re-confirmado no
lo realimenta), así que verificar no relee el fichero; y el
fichero verificado aterriza en la bandeja por renombrado, no por
copia. El emisor Python también va en streaming desde disco:
ni el payload ni su hash cargan el fichero entero en RAM.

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
activo (lo concede el dueño en Ajustes; no depende de Shizuku).

## Puentes de flujo: el mecanismo general y `vm_service_tunnel`

Principio de diseño: **todo lo nativo se generaliza dentro de la
app** — como las clases genéricas que trabajan con un tipo T, un
mecanismo general y parametrizable expresa las operaciones con
flexibilidad sin depender de nada externo; cada uso concreto
entra con nombre propio y sus raíles (el patrón de la lista de
herramientas de Buddy: protocolo genérico, herramientas con
nombre).

El **puente de flujo** es ese mecanismo para los flujos de bytes:
un canal bidireccional entre el cliente y un destino loopback
**en el teléfono**, parametrizado por dos piezas que cada uso
fija:

- un **resolvedor**: de los argumentos del uso al puerto loopback
  concreto. El cliente nunca nombra host ni puerto.
- un **verificador**: el destino debe demostrar que habla el
  protocolo esperado antes de que se puentee un solo byte.

Frames (fuera de la cola de comandos, como las transferencias):

```json
{"type":"bridge_open","bridge":"<id>","use":"vm_service_tunnel","args":{"package":"com.example.app"}}
{"type":"bridge_ack","bridge":"<id>","ok":true,"port":4321}
{"type":"bridge_data","bridge":"<id>","seq":0,"data":"<base64, ≤16 KiB en crudo>"}
{"type":"bridge_ack","bridge":"<id>","ok":true,"upto":0}
{"type":"bridge_close","bridge":"<id>","reason":"…"}
```

El flujo va con **ventana**: `seq` estricto por sentido y acuses
acumulativos (`bridge_ack` con `upto`); nadie corre más de
**8 trozos** sin acuse, y pasarse cierra el puente. Un puente por
sesión; sin tráfico en ningún sentido durante 120 s, se barre; si
la sesión cae, el puente cae con ella. La apertura y el cierre
quedan en el historial visible (la apertura rechazada también),
con contraparte, paquete, puerto, duración y bytes por sentido.

**Uso `vm_service_tunnel`** (catálogo `bridges`, puerta Shizuku):
el cable del runner de tests de Flutter — el servicio VM de Dart
del proceso de test — que antes tendía `adb forward`. Raíles:

- Solo paquetes de la flota (`com.marodriguezd.*`); el único
  argumento es `package`.
- La app **descubre** el endpoint (host loopback — `127.0.0.1` o
  `::1` — y puerto) en el dispositivo: procesos del paquete
  (`pidof`), sus oyentes loopback (`ss -ltnp`), y **verifica**
  cada candidato con una sonda antes de conectar el socket. Si
  `ss` no puede atribuir los oyentes (bajo la identidad shell no
  se pueden leer los `/proc/<pid>/fd` de otras apps y sus sockets
  vuelven sin dueño), el respaldo es el **anuncio del propio
  proceso**: el servicio VM publica su URI en el logcat al
  arrancar y `logcat --pid` ata ese anuncio al proceso exacto.
  La atribución la dan `ss`/`logcat`; la sonda solo exige que en
  el endpoint atribuido responda un servidor HTTP como lo hace el
  servicio VM (pide el RPC `getVM`), reintentando unas veces
  porque el anuncio puede preceder en un suspiro a que el socket
  acepte. (La primera sonda pedía marcas de identidad en un
  `GET /` y falló contra un servicio real anunciado: su página de
  aterrizaje no se autonombra. Corregido en dispositivo el
  22 dic 2026.) Y si el anuncio ya rotó fuera del buffer de
  logcat (la app lleva un rato lanzada), queda una **tercera
  ruta**: barrer los oyentes loopback sin dueño exigiendo
  **identidad** de servicio VM — su respuesta `getVM` se nombra
  a sí misma (`"type":"VM"`, `jsonrpc`); con los códigos de
  autenticación activos, el servicio redirige a su ruta con
  token y la sonda sigue una redirección y pregunta allí — con
  la puerta de siempre delante: el proceso del paquete nombrado
  está vivo.
- Sin destino a petición, sin otros hosts, sin túnel TCP
  genérico: si el uso no está en el catálogo de puentes, no se
  abre nada.

Lado cliente: `DeviceSession.open_vm_tunnel(package)` abre el
puente y levanta un oyente TCP local (127.0.0.1, puerto efímero);
`tunnel.uri(token)` da la URI que el runner espera, como si
hubiera un `adb forward` detrás. El SDK TypeScript trae los
constructores tipados del uso y de los frames (`bridges.ts`).

## Parada

Detener el servicio desde la app o desde su notificación cierra el
oyente y corta el canal al instante. Revocar Shizuku corta el ejecutor
(F2). Revocar el token de una contraparte le corta el acceso sin
detener el servicio.
