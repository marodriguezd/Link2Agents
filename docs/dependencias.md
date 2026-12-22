# Dependencias adoptadas y evaluadas

Norma de la flota: si una dependencia aporta, se usa; única condición,
**sin vulnerabilidades conocidas** (comprobar y registrar al adoptar).
Últimas versiones completamente estables, también aquí.

## Java-WebSocket (org.java-websocket) — NO adoptada (22 dic 2026)

Evaluada como candidata para el oyente WebSocket de la app (pieza del
oyente en la app, F1). Resultado de la comprobación del 22 dic 2026:

- Última versión completamente estable en Maven Central: **1.6.0**
  (metadata del repositorio, `lastUpdated` 2024-12-15).
- **CVE-2026-90584** (publicada el 13 sep 2026; CVSS 5.3–6.9 según la
  fuente): denegación de servicio por asignación sin límite en el
  manejador de fragmentación `Draft_6455` — un par remoto sin
  autenticar puede declarar una longitud de frame gigante y forzar la
  asignación (~2 GiB) antes de enviar datos. Afecta a **1.6.0 y
  1.6.1**, con PoC público (issue #1508 del repo) y **sin versión
  corregida publicada** (el arreglo sigue en un PR sin fusionar,
  #1509). La explotación descrita requiere el constructor por defecto
  de `Draft_6455` (sin `maxFrameSize` explícito), pero la norma de la
  casa es binaria: la última estable tiene una vulnerabilidad
  conocida → **no se adopta**.
- La anterior, 1.5.7, queda fuera del rango afectado según NVD, pero
  adoptarla sería renunciar a la última estable por un CVE ajeno y su
  superficie histórica (CVE-2020-11050 afectó a ≤1.5.0) no da mejor
  garantía que la alternativa elegida.

**Alternativa adoptada: implementación propia mínima de RFC 6455**
(`channel/MiniWsServer.kt`, ~250 líneas sobre `java.net`): solo lo que
el protocolo necesita (handshake, frames de texto, ping/pong, cierre),
con las defensas que el CVE castiga hechas por diseño — longitud de
frame comprobada contra un máximo de 64 KiB **antes** de asignar,
fragmentación no soportada (se cierra con 1003), frames de cliente
sin máscara rechazados. Sin dependencias nuevas ni transitivas (la
librería arrastraba además slf4j-api). Probada en loopback en los
tests de la app, incluido el rechazo de una longitud declarada
gigante.

Si Java-WebSocket publica una estable corregida, la adopción puede
reevaluarse contra esta nota.

## Shizuku API (dev.rikka.shizuku:api + :provider) — adoptada (22 dic 2026)

Para el ejecutor de F2 (pieza 1). Comprobación del 22 dic 2026:

- Última versión completamente estable en Maven Central: **13.1.5**
  (sep 2023; es la línea vigente del proyecto).
- Licencia **MIT** (la que declara su propio POM), compatible con el
  GPL-3.0 de Enlace.
- **Sin vulnerabilidades conocidas** registradas para 13.1.5
  (Maven Central / mvnrepository: «Vulnerabilities: None»).
- La concede el servidor Shizuku que Miguel ya usa (su fork con
  guardián); la librería es solo el cliente de ese servicio.

## Servidor/cliente Python (server/)

- `websockets` (Python): última estable resuelta por uv al crear el
  proyecto (17.4, dic 2026), sin vulnerabilidades conocidas a la
  fecha; `uv.lock` fija el grafo completo.

## Fuentes de la interfaz: Syne e Inter (OFL-1.1)

Para la estandarización visual de la casa (22 dic 2026), la app
empaqueta las dos caras de la flota en `res/font/`:

- **Syne** (Bold y ExtraBold) — titulares. Diseñada por Bonjour
  Monde / Lucas Descroix; **SIL Open Font License 1.1**. Son los
  mismos ficheros que Project Mountain lleva en sus assets.
- **Inter** (Regular, Medium y SemiBold) — cuerpo y etiquetas.
  De Rasmus Andersson; **SIL Open Font License 1.1**. Mismos
  ficheros que los assets de Mountain.

Sin vulnerabilidades aplicables (son ficheros de fuentes, sin
código) y compatibles con el GPL-3.0 del proyecto vía la OFL.
