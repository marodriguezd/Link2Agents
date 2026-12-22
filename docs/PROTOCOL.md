# Protocolo del canal Enlace (F1)

Transporte: WebSocket saliente desde la app hacia la VM de Astel, a través de
Tailscale. La app reconecta sola con backoff exponencial (5 s → 60 s,
`BackoffPolicy`). Todos los mensajes son JSON en texto.

## Emparejamiento

- Miguel introduce **una vez** en la app: el endpoint (`ws://<ip-tailscale-vm>:<puerto>/enlace`)
  y un token compartido con el servidor de la VM.
- El token se guarda cifrado con Android Keystore (`TokenStore`) en el
  almacenamiento privado de la app. Nunca va en el repo, en logs ni en
  mensajes que no sean el frame de autenticación.
- **Primer frame tras cada conexión** (si el servidor lo rechaza, cierra):

```json
{"type":"auth","token":"<token>","device":"Nothing A059","app":"Enlace","appVersion":"0.1.0"}
```

## Latido (cada 30 s, app → VM)

```json
{
  "type": "heartbeat",
  "ts": 1766000000000,
  "device": "Nothing A059",
  "appVersion": "0.1.0",
  "batteryPct": 87,
  "charging": true,
  "network": "wifi",
  "foregroundApp": "com.marodriguezd.enlace",
  "shizukuPresent": true,
  "shizukuPackage": "moe.shizuku.privileged.api"
}
```

`foregroundApp` se omite si el acceso de uso no está concedido;
`shizukuPackage` se omite si Shizuku no está instalado. En F1 la detección
de Shizuku es de **presencia** (paquete instalado); el enlace con su binder
es F2.

## Stay alive bidireccional (idea de Miguel, 22 dic 2026 00:46)

Ningún extremo se fía de que el otro sigue vivo: ambos pinguean y ambos
vigilan, con un **umbral de silencio de ~5 minutos** — el mismo principio
que el modo vigilante de la flota, dentro del canal.

- **La app → la VM:** el latido de arriba, cada 30 s.
- **La VM → la app:** el servidor debe responder a cada latido con un
  `{"type":"ack","ts":<epoch ms>}` (vale cualquier otro frame suyo como
  prueba de vida). Responder es obligatorio: un servidor que no responde
  es, a efectos de la app, un servidor parado.
- **Vigilancia en la app (implementada en F1, `LivenessWatchdog`):** si el
  canal está conectado y no llega ningún frame en 5 min (contados desde el
  último frame, o desde la apertura de la conexión si aún no llegó
  ninguno), la app lo señala en el dispositivo (registro, notificación y
  aviso en la pantalla de estado) y fuerza una reconexión.
- **Vigilancia en la VM (a implementar con el servidor):** si no llega
  ningún latido en 5 min, el dispositivo se presume caído o sin red y así
  debe constar en los reportes de la flota; al volver un latido, consta la
  recuperación.
- **Verificable:** la app muestra y registra la hora del último latido
  enviado y de la última respuesta recibida; «se están haciendo cosas» se
  comprueba mirando esos dos relojes, no creyendo a nadie.

## Servidor (VM de Astel, implementado el 22 dic 2026)

Código en `server/` (Python + uv, paquete `enlace_server`), con su
README de explotación. Puerto **8787**, ruta WebSocket **`/enlace`**;
escucha solo en la dirección que fije `ENLACE_BIND` (por la decisión A,
solo Tailscale: sin superficie pública). Autentica el primer frame con
el token de emparejamiento (comparación en tiempo constante; rechazo =
cierre 1008), responde `ack` a cada latido, evalúa el silencio cada
15 s y mantiene el registro de presencia en
`~/.local/share/enlace-server/presence.json`, consultable también por
HTTP: `GET /presence` con `Authorization: Bearer <token>` y `GET
/health` sin token, en el mismo puerto. Corre como servicio systemd
supervisado (`server/install.sh`, `Restart=always`).

⚠️ **Despliegue en la tailnet aparcado por plataforma** (decisión de
Miguel, 22 dic 2026): el servidor vive en el backend propio de Astel
(esta VM) — la opción de alojarlo en el portátil de Miguel quedó
rechazada —, pero el cliente Tailscale de la VM es de solo salida y no
acepta conexiones entrantes, así que hoy el móvil no puede entrar. El
servicio queda verificado y corriendo en local
(`ENLACE_BIND=127.0.0.1`); si la plataforma acepta entrantes, se activa
fijando el bind a la dirección tailnet de la VM (100.64.0.20).
Detalle en `server/README.md`.

## Órdenes (F2, aún no implementadas)

En F1 la app solo registra los mensajes entrantes en su registro visible.
En F2 las órdenes serán un conjunto cerrado de operaciones
(instalar/desinstalar, lanzar, permisos, shell, capturas), cada una quedará
en el historial visible de la app, y lo que quede fuera de la lista cerrada
no se ejecutará. Desinstalar apps ajenas a la flota o borrar datos:
excluido o con confirmación en pantalla. Sin root; sin reset de fábrica.

## Parada

Detener el servicio desde la app o desde su notificación corta el canal y
el wake lock al instante. Revocar Shizuku corta el ejecutor (F2).
