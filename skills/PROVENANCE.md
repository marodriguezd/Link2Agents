# Procedencia del set de skills de Enlace

Set vendorado el **22 dic 2026** con la pasada estándar de la flota:
selección curada para el stack de Enlace (Kotlin/Compose Android +
Python asyncio/uv), ~10 skills, **licencia verificada contra el
fichero LICENSE real** de cada repositorio origen (descargado y
leído en la pasada, no de memoria ni de la ficha de GitHub). Sin
licencia verificable, fuera — así quedaron descartadas colecciones
por lo demás interesantes.

| Skill | Origen | Ruta en el origen | Licencia verificada |
|---|---|---|---|
| compose-state-and-effects | github.com/chrisbanes/skills | `skills/compose-state-and-effects` | Apache-2.0 (LICENSE del repo) |
| compose-component-design | github.com/chrisbanes/skills | `skills/compose-component-design` | Apache-2.0 |
| compose-performance | github.com/chrisbanes/skills | `skills/compose-performance` | Apache-2.0 |
| kotlin-concurrency-and-flow | github.com/chrisbanes/skills | `skills/kotlin-concurrency-and-flow` | Apache-2.0 |
| kotlin-api-design | github.com/chrisbanes/skills | `skills/kotlin-api-design` | Apache-2.0 |
| android-permissions-security | github.com/android/skills | `security/android-permissions-security` | Apache-2.0 (LICENSE del repo) |
| anr-audit-and-fix | github.com/android/skills | `performance/anr-audit-and-fix` | Apache-2.0 |
| uv-package-manager | github.com/wshobson/agents | `plugins/python-development/skills/uv-package-manager` | MIT (LICENSE del repo) |
| python-testing-patterns | github.com/wshobson/agents | `plugins/python-development/skills/python-testing-patterns` | MIT |
| python-resilience | github.com/wshobson/agents | `plugins/python-development/skills/python-resilience` | MIT |

Las copias son íntegras (SKILL.md y sus ficheros de referencia, sin
editar): el set se sigue lo más a rajatabla posible y los añadidos
de la casa (principio rector, principio de producto, raíles del §2)
van **por encima, nunca en vez**. Si una skill y un raíl de Enlace
chocan, manda el raíl y se anota aquí.

## Skills de la casa (no vendidas)

Autoría del propio repo (GPL-3.0, como el resto del proyecto); no
son copias de ningún origen y su «procedencia» es la evidencia del
propio proyecto:

| Skill | Qué destila | Evidencia |
|---|---|---|
| flutter-runner-over-enlace | La pata del runner de Flutter sobre Enlace: velocidad medida del canal (1,49 MB/s, F3 del 23 dic 2026; los ~56 KB/s pre-F3 son historia), la excepción autorizada del traspaso de APKs grandes por ADB como tubería tonta, el trampolín debug que enciende el servicio VM y el patrón del SDK sombra con adaptador adb | Túnel y trampolín probados en el A059 el 22 dic 2026 (getVM íntegro por el puente); el adaptador lo está construyendo su primer consumidor (el arnés de Mountain) |

## Por qué estas diez

- **El lado Android es la sustancia de Enlace** (7 de 10): Compose
  para la interfaz mínima (estado/efectos, diseño de componentes,
  rendimiento), Kotlin para el ejecutor y el servicio (concurrencia
  y Flow, diseño de API — la lista cerrada *es* una API), y las dos
  de la colección oficial de Android que tocan el corazón del
  producto: **permisos** (Enlace vive de privilegios: Shizuku,
  accesibilidad, exenciones) y **ANR** (un servicio en primer plano
  que debe no morir ni colgarse).
- **El lado Python es el extremo del agente** (3 de 10): uv es el
  estándar de la flota para Python; testing-patterns sostiene la
  batería pytest contra apps falsas; resilience es, literalmente, el
  diseño del cliente (backoff, reconexión, degradación amable).

## Revisión de aplicación (fase 4, 22 dic 2026)

Enlace es joven y la mayoría del set aplica «desde ahora» más que
como refactorización; lo concreto que la revisión encontró:

- `android-permissions-security`: la superficie exportada de Enlace
  ya es la mínima por diseño (servicio no exportado, oyente solo en
  la IP tailnet, provider de Shizuku con su permiso de sistema). La
  skill queda como lista de chequeo obligada al tocar el manifiesto.
- `kotlin-concurrency-and-flow`: el servicio usa ejecutores
  acotados (tick, órdenes) y StateFlow para la UI a propósito; la
  skill gobierna cualquier paso futuro a corrutinas (no mezclar sin
  motivo).
- `compose-state-and-effects`: la pantalla única recoge los flujos
  de `EnlaceState` tal como la skill prescribe (estado en un solo
  sitio, efectos fuera de la composición).
- `python-resilience`: el cliente ya implementa su patrón central
  (backoff exponencial con tope + registro consultable); la skill
  queda como referencia al endurecer F4.
- `uv-package-manager` y `python-testing-patterns`: el paquete
  `server/` ya trabaja con uv y pytest; sin desviaciones que
  corregir.
