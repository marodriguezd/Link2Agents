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
