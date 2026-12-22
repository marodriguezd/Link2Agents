# AGENTS.md — Enlace: contrato de trabajo (repo autoarrancable)

> Repo: `marodriguezd/Enlace` — **privada** (es una llave del teléfono de
> Miguel; pública solo si Miguel lo dice expresamente).
> Identidad: `applicationId` y namespace = `com.marodriguezd.enlace`.
> Licencia: GPL-3.0.
> Plan íntegro: `PLAN.md`. Protocolo del canal: `docs/PROTOCOL.md`.
> Si este fichero y el código discrepan, el código manda y este fichero es el bug.

## 0. Cómo retomar este proyecto (arranque en frío)

1. Lee este fichero y `PLAN.md`.
2. Estado: **F1 en curso** (ver §4). El andamiaje compila con el guantelete (§3).
3. Dispositivo objetivo: Nothing Phone 3a (A059) de Miguel, con Shizuku y su
   fork con perro guardián (se reactiva solo en cada reinicio).
4. La pasada agrupada de dispositivo en curso en otros proyectos NO se toca
   desde este repo/chat salvo orden expresa de Miguel en el chat principal.

## 1. Qué es Enlace

App Android nativa (Kotlin + Jetpack Compose) que vive en el A059 y
**aloja el endpoint del canal en el propio teléfono** (oyente WebSocket
que escucha solo en su dirección Tailscale; inversión decidida por
Miguel el 22 dic 2026, ver §6): la VM del agente — cuyo Tailscale es de
solo salida — marca hacia el móvil como conexión saliente, y a partir
de F2 la app ejecuta dentro del móvil con Shizuku las operaciones de
las pasadas de dispositivo. Sustituye al frágil puente ADB inalámbrico;
ADB queda como ruta de reserva.

**Principio rector (Miguel, 22 dic 2026 09:51): «emular al máximo y todo
lo posible, pero con lo que sí o sí necesitamos para conectar Muse con
el móvil».** Emulación máxima de la mecánica on-device de Buddy
(`docs/buddy-investigacion.md`) en todo lo que sea capacidad sobre el
dispositivo; como tejido conectivo, solo lo nuestro ya decidido: canal
Tailscale + privilegio Shizuku. Lo que en Buddy dependa de su nube, de
meter el agente dentro del móvil o de envoltorios para otros agentes, no
se emula. Criterio para planificar F2/F3: ante la duda entre «como lo
hace Buddy» e «invención propia», gana Buddy, salvo que choque con
Tailscale/Shizuku o con los rieles del §2.

**Principio de producto (Miguel, 22 dic 2026 10:43): la sustancia es
el automatismo; la interfaz, la justa.** En sus palabras: una mini-app
«estable y funcional» que «no tiene ni que tener interfaz gráfica ni
ser nada importante» — una interfaz «súper sencilla que permita
activar, desactivar» y conceder lo necesario (permisos de Shizuku,
accesibilidad) — para que Astel, «desde tu backend a través de la
aplicación», haga «las conexiones y todo lo necesario» y le dé «todo
ese automatismo que añade Buddy, pero adaptado a lo nuestro».
Consecuencia de diseño: ejecutor y automatismo primero, siempre; la
interfaz queda reducida a **estado + activar/desactivar + concesión
de permisos**, sin pulido visual ni pantallas extra.

## 2. Rieles de seguridad (no negociables)

- **Sin secretos en el repo.** El emparejamiento usa tokens por
  contraparte que la app genera y Miguel copia una vez al otro extremo;
  se guardan cifrados con Android Keystore en el almacenamiento privado
  de la app (`CounterpartStore`) y **nunca** se escriben en código,
  ficheros del repo, logs ni mensajes de commit.
- **Lista cerrada de operaciones** (F2): fuera de la lista, nada se ejecuta.
  Desinstalar apps ajenas a la flota o borrar datos queda excluido o exige
  confirmación en pantalla. **Sin root. Reset de fábrica: línea roja.**
- **Botón de parada:** detener el servicio o revocar Shizuku corta todo al
  instante. Toda orden ejecutada queda en un **historial visible en la app**.
- **GitHub sin tarjetas** (protocolo de la flota, 13 dic 2026): el conector
  integrado de GitHub está retirado para TODO. Merges por git SSH; lecturas
  de API por el helper `python3 ~/workspace/custom-connectors/custom.github-api/bin/gh_api.py`
  (PAT en el almacén seguro, nunca en chat/ficheros/logs).
- Ramas + PR por pieza; nada se fusiona sin la puerta verde (guantelete
  local sobre el resultado combinado, estándar de pipeline por pasadas).

## 3. Guantelete (un solo comando)

```
scripts/gauntlet.sh        # GRADLE_CMD=<ruta gradle> para sobreescribir ./gradlew
```

Ejecuta, en orden: guardarraíl de secretos (grep sobre `app/src`) →
chequeo de deriva del catálogo (`scripts/check-catalog.py`, desde P1
de la piel TS) → `testDebugUnitTest` → `lintDebug` (avisos =
errores) → `assembleDebug`. Local y CI corren exactamente este
script.

**En la VM del agente** el Gradle compartido (`~/.gradle`) se bloquea entre
chats (lock del journal retenido por daemons ajenos): este proyecto usa su
propio home aislado con `GRADLE_CMD=~/workspace/gradle-ns-enlace.sh`
(`GRADLE_USER_HOME=~/.gradle-enlace`, truststore propio
`~/.local/share/hatch-truststore-enlace.jks` con la CA vigente del proxy;
si un build falla por PKIX tras un reemplazo de VM, reconstruir ese
truststore desde los cacerts del JDK 21 + la CA de
`/usr/local/share/ca-certificates/hatch-egress-ca.crt`). Verificado en el
arranque (22 dic 2026): guantelete verde completo, APK debug de ~13 MB.

## 4. Fases

- **F1 — Canal y presencia (EN CURSO, arranque 22 dic 2026):** servicio en
  primer plano (`EnlaceService`), canal WebSocket saliente con reconexión y
  backoff exponencial (`ChannelClient`, `BackoffPolicy`), latido de estado
  cada 30 s (batería, red, app en primer plano, presencia de Shizuku —
  detección de paquete, la integración Shizuku es F2), wake lock de pasada
  activable, pantalla de estado y configuración (endpoint + token).
  Sin endpoint configurado, el servicio corre en modo presencia local y el
  latido se registra en el log de la app: la F1 es verificable sin servidor.
  **Stay alive bidireccional** (idea de Miguel, 22 dic 2026 00:46,
  requisito de F1): el servidor debe responder a los latidos (`ack`); si
  el canal está conectado y la VM calla más de ~5 min, `LivenessWatchdog`
  la presume parada — la app lo señala en el dispositivo (registro,
  notificación, pantalla) y fuerza reconexión. La mitad simétrica (la VM
  presume caída la app si no late en 5 min) se implementa con el servidor.
  Detalle en `docs/PROTOCOL.md` y en el añadido final de `PLAN.md`.
  **Supervivencia** (pieza lanzada el 22 dic 2026 desde el estudio de
  Buddy, §3.4 del informe): `BootReceiver` + `RestartPolicy` rearrancan
  el servicio tras un reinicio del teléfono o una actualización de la
  app **solo si estaba en marcha** (`ServiceRunState` registra la
  intención en cada arranque/parada explícitos), y la pantalla de
  emparejamiento pide la **exención de optimización de batería**
  (`BatteryExemption`) para que el sistema no mate el servicio.
  **Servidor WebSocket (lado VM) construido el 22 dic 2026** en
  `server/` (Python/uv; puerto 8787, ruta `/enlace`, ack por latido,
  stay alive simétrico, presencia consultable; servicio systemd
  supervisado, ver `server/README.md`). **Alojamiento decidido por
  Miguel (22 dic 2026): el backend propio de Astel, nunca máquinas
  suyas** («esto busca estabilidad»; el portátil quedó rechazado). El
  cliente Tailscale de esta VM es de solo salida y no acepta entrantes,
  así que el despliegue en la tailnet queda **aparcado** hasta que la
  plataforma lo permita; mientras tanto el servidor corre verificado
  en local y la primera prueba en el A059 será en modo presencia
  local. No reabrir el alojamiento sin orden suya.
  **Inversión del canal (propuesta de Miguel, 22 dic 2026 10:40,
  validada y adoptada como diseño el mismo día): el endpoint vive en
  el propio A059.** La app escucha solo en su dirección Tailscale con
  tokens por contraparte revocables (patrón del modo tailnet de
  Buddy) y Astel marca hacia ella como conexión saliente permitida;
  presencia y stay alive se espejan (detalle en `docs/PROTOCOL.md`).
  El servidor Python queda como **implementación de referencia**
  probada y posible anfitrión futuro si la plataforma acepta
  entrantes; el extremo del agente pasa a ser un cliente Python que
  reutiliza su registro de presencia y su lógica de viveza.
  **Oyente implementado el 22 dic 2026** (la pieza siguiente de F1):
  `EnlaceListener` + `MiniWsServer` viven en el servicio en primer
  plano y escuchan solo en la dirección Tailscale descubierta en
  tiempo de ejecución (`TailnetAddress`; si no hay, modo presencia
  local); tokens por contraparte con gestión completa en la app
  (`CounterpartStore`/`CounterpartAuth`: crear, copiar, revocar);
  presencia cada 30 s a las sesiones autenticadas y respuesta a
  `presence_request`; stay alive espejado sobre el silencio entrante.
  El cliente del agente está en `server/enlace_server/client.py`
  (marca con backoff, ack por presencia, registro consultable,
  `SilenceTracker` reutilizada). **Sin librería WebSocket en la app:**
  Java-WebSocket 1.6.0 (última estable) trae el CVE-2026-90584 sin
  corrección publicada y no pasa la norma de dependencias de la flota;
  `MiniWsServer` es una implementación propia mínima de RFC 6455 con
  las defensas por diseño (evaluación completa en
  `docs/dependencias.md`). OkHttp salió del proyecto con el
  `ChannelClient`. Verificación sin el A059: 30 tests de app (incluido
  el protocolo del oyente en loopback) + 10 del paquete Python
  (cliente contra oyente falso equivalente).
- **F2 — Ejecutor Shizuku:** instalar/desinstalar, lanzar, permisos, shell,
  capturas; historial visible y rieles del §2 mecanizados. **En el loop
  desde el 22 dic 2026 (orden de Miguel, 11:02)** con plan por piezas en
  PLAN.md: (1) ejecutor Shizuku con lista cerrada v1, historial visible
  persistente y kill switch; (2) transferencia de APK por el canal en
  trozos con hash; (3) accesibilidad como segunda vía de pantalla;
  (4) helper shell vía Shizuku con pantallas virtuales; (5) operaciones
  en el cliente Python. Salida y protocolo de órdenes en PLAN.md y
  `docs/PROTOCOL.md`. Las verificaciones en dispositivo se encolan
  hasta que Miguel devuelva el A059 (coordinación desde el principal).
  **Pieza 1 hecha el 22 dic 2026 (en host):** API Shizuku 13.1.5
  adoptada (MIT, sin vulnerabilidades conocidas;
  `docs/dependencias.md`); ejecutor con la lista cerrada v1 tras la
  interfaz `ShellRunner` — la ejecución real va por un **servicio de
  usuario de Shizuku** (`ShellService` AIDL, deliberadamente tonto;
  la API 13.1.5 no expone `newProcess`) —, historial visible
  persistente (`OperationHistory`, JSONL en el almacenamiento privado,
  tarjeta en la app) y kill switch triple (parar servicio, revocar
  contraparte, revocar Shizuku). La presencia incluye
  `shizukuGranted`. 44 tests de app en verde; la verificación en el
  A059 queda encolada con el resto de F2. **Pieza 2 hecha el 22 dic
  2026:** subida de APKs por el propio canal en trozos base64 con
  verificación de tamaño y SHA-256 (`UploadManager`); solo un fichero
  verificado entra en la bandeja instalable y la subida queda en el
  historial (protocolo en `docs/PROTOCOL.md`). 50 tests en verde.
  **Pieza 4, estado:** su núcleo (el proceso con identidad shell
  arrancado por Shizuku) aterrizó ya en la pieza 1 como
  `ShellService`; lo que resta — pantallas virtuales — va contra APIs
  ocultas de Android, varía por versión/fabricante y **no se escribe
  a ciegas**: queda encolado para desarrollarlo con el A059 en la
  mano. Ninguna capacidad de la salida de F2 depende de ello.
  **Pieza 5 hecha el 22 dic 2026:** `enlace_server/device.py` —
  `DeviceSession` con órdenes, subida verificada, `install_apk`,
  árbol y capturas con SHA-256, más la herramienta de tanda
  `python -m enlace_server.device ops.json`; 16/16 pytest contra una
  app falsa con el protocolo completo. Con esto, **toda la parte de
  F2 construible en host está en main**; lo que queda es la
  verificación en el A059 (encolada) y las pantallas virtuales.
  **Pieza 3 hecha el 22 dic 2026:** servicio de accesibilidad propio
  (árbol, gestos, captura) tras la interfaz `ScreenGateway`;
  operaciones `screen_tree`, `tap`, `swipe`, `type_text`, `press_key`
  y `screenshot` en la lista cerrada, con el raíl de texto mecanizado
  dos veces (el ejecutor y la pasarela se niegan ante un campo de
  contraseña, y el árbol jamás incluye el contenido de uno) y las
  capturas servidas por descarga en trozos con SHA-256
  (`DownloadStore`). 57 tests en verde.
- **F3 — Integración con el protocolo de pasadas:** la app reporta los
  puntos de control de cada eslabón; la pasada agrupada se conduce por este
  canal y ADB/túnel queda de reserva.

**F5 hecha el 22 dic 2026:** endurecimiento del oyente — al caer una
sesión, sus subidas a medias se abortan y el parcial se borra; al
arrancar el servicio se barren los parciales huérfanos; las
descargas caducan (TTL 10 min, máx. 3, barrido en el tick); tope de
8 sesiones simultáneas (cierre 1013). 62 tests de app en verde.

**Piel TS implementada el 22 dic 2026 (diseño en
`docs/diseno-piel-ts.md`, OK de Miguel 12:05):** catálogo de
operaciones como fuente única (`ops/catalog.json`) con chequeo de
deriva en el guantelete (P1, PR #27); en la app, cola única de
comandos con id, ack y deduplicación sobre el historial-ledger,
conjuntos de ejecución autónoma con validación entera,
`batch_status` y `sync_history`, `queueDepth` en presencia (P2,
PR #29; 70 tests); el cliente Python a la par (P3, PR #30); y el
SDK TypeScript en `ops/ts/` — constructores tipados, validador de
raíles y cliente, cero dependencias de runtime (P4, PR #28).

**F4 hecha el 22 dic 2026:** el cliente de presencia corre como
servicio systemd supervisado (`server/enlace-client.service`, lo
instala `server/install.sh`, `Restart=always`, verificado activo y
reintentando con la autenticación del proxy aceptada). Lección de
plataforma cazada aquí: la credencial del proxy de sesión
(`HTTPS_PROXY`) es de vida corta (407 en procesos longevos); la
estable para el proxy de la tailnet (3130) es la credencial larga de
los `gradle.properties` — `install.sh` la toma de
`~/.gradle-enlace/gradle.properties`.
- **Firma de las builds de dispositivo**: la clave debug por
  defecto de Gradle vive en el home de la celda y muere con ella
  (un reemplazo dejó la app inactualizable el 22 dic 2026; balance
  en `docs/verificacion-f2-2026-12-22.md`). Las builds que vayan
  al A059 se re-firman siempre, tras `assembleDebug`, con el
  keystore fijado `~/workspace/enlace-signing/debug.keystore`
  (alias `androiddebugkey`) usando el `apksigner` del SDK; así
  las actualizaciones conservan datos y emparejamiento.

## 5. Stack fijado

| Capa | Valor | Dónde |
|---|---|---|
| AGP | 9.4.1 (Kotlin integrado; sin plugin `kotlin.android`) | `gradle/libs.versions.toml` |
| Gradle | 9.8.0 (wrapper, SHA-256 fijado) | `gradle/wrapper/gradle-wrapper.properties` |
| Kotlin | 2.5.0 (vía classpath del buildscript raíz, como en Aura) | `gradle/libs.versions.toml` |
| compileSdk / targetSdk / minSdk | 37.2 / 37 / 26 | `app/build.gradle.kts` |
| Compose | BOM 2026.12.00, Material 3 | `gradle/libs.versions.toml` |
| Canal | OkHttp 4.12.0 (WebSocket) | `gradle/libs.versions.toml` |
| Java | 21 | — |

Subidas de versión: deliberadas y aprobadas por Miguel; última versión
completamente estable, nunca previews.

## Set de skills (pasada de flota, 22 dic 2026)

En `skills/` vive el set vendorado de Enlace (10 skills: 5 de
chrisbanes/skills y 2 de android/skills, Apache-2.0; 3 de
wshobson/agents, MIT), con la procedencia y la licencia verificada
contra el fichero real en `skills/PROVENANCE.md`. Se sigue lo más a
rajatabla posible; los añadidos de la casa (principios rector y de
producto, raíles del §2, interfaz mínima) van por encima, nunca en
vez — y si una skill choca con un raíl, manda el raíl. La revisión
de aplicación (qué toca de lo ya construido) está en el mismo
PROVENANCE.md.

## 6. Decisiones cerradas (no reabrir)

- Repo privada de momento; nombre **Enlace**; paquete
  `com.marodriguezd.enlace`; GPL-3.0 (Miguel, 22 dic 2026).
- La opción USB desde el portátil está **descartada** por Miguel: no
  proponerla como ruta.
- **Transporte: Tailscale es el único transporte de Enlace** (decisión de
  Miguel, 22 dic 2026 09:50, opción A): no se construye ningún punto de
  encuentro público ni híbrido, y el diseño de F1 sigue como está. La
  investigación de Buddy (`docs/buddy-investigacion.md`) se valora solo
  por su mecánica on-device; sus adopciones (accesibilidad como segunda
  vía de pantalla, helper shell arrancado por Shizuku con pantallas
  virtuales, operaciones como herramientas con tokens por contraparte)
  se deciden dentro de ese marco para F2/F3. No reabrir.
- **Alojamiento del servidor: el backend propio de Astel** (Miguel,
  22 dic 2026 10:39): «Tiene que ser tu propio backend mientras
  trabajemos juntos como ahora, esto busca estabilidad». Rechazada la
  opción de su portátil: el servidor no vive en máquinas de Miguel ni
  depende de que estén encendidas. Como el Tailscale de la VM hoy es de
  solo salida, el despliegue queda aparcado hasta que la plataforma
  acepte entrantes; no reabrir ni mover el servidor a máquinas suyas.
- **El endpoint vive en el propio A059** (propuesta de Miguel, 22 dic
  2026 10:40: «¿Y no se podría entonces que sea mi propio móvil?»):
  precisión de la anterior — el «backend» del canal es el dispositivo
  servido, que sí es un nodo Tailscale completo y acepta entrantes;
  El agente se conecta saliendo, que es lo que su VM sí puede hacer. Sin
  portátil ni máquinas de escritorio de por medio. El servidor Python
  de la VM queda como referencia y anfitrión futuro posible. No
  reabrir la dirección del canal sin orden suya.
- Referencia de categoría: la app «Buddy» (F-Droid) hace de enlace entre
  agentes y el dispositivo ejecutándose en el propio móvil.
- **Enlace es el canal estándar para trabajar con el móvil en toda
  la flota** (Miguel, 22 dic 2026 13:37): verificada la capa de
  operaciones entera en el A059 (balance
  `docs/verificacion-f2-2026-12-22.md`), toda pasada de dispositivo
  de cualquier aplicación va por Enlace; el puente ADB queda como
  reserva (su propio arranque, diagnósticos de bajo nivel y lo que
  el catálogo cerrado no cubra), no como ruta por defecto.
