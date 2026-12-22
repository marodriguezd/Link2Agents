# enlace-ops — la piel TypeScript de Enlace

SDK TypeScript del canal Enlace (diseño en `docs/diseno-piel-ts.md`):
constructores tipados de las operaciones, validador de raíles en
tiempo de ejecución y cliente WebSocket del canal. **El catálogo
manda**: la lista cerrada vive en `ops/catalog.json`; este paquete la
viste, no la amplia — por el canal no viaja código arbitrario y una
operación nueva entra por release de la app, no por script remoto.

## Piezas

- `src/ops.ts` — un constructor por operación de la lista cerrada
  (las 13 del catálogo). Los tipos excluyen lo imposible
  (`pressKey` solo admite `"back" | "home" | "recents"`, `shell`
  solo los cuatro nombres del catálogo) y cada constructor valida al
  construir: si un raíl se rompe, lanza antes de que exista comando.
- `src/validate.ts` — `validateCommand(op, args): string[]` reaplica
  los raíles del catálogo en el cliente (patrones de paquete y
  permiso, prefijo de flota `com.marodriguezd.`, «nunca el propio
  Enlace» al desinstalar, coordenadas 0–20000, `durationMs` 50–5000,
  texto 1–500, `.apk` y sin `..` en rutas). Defensa en profundidad:
  la app sigue siendo la autoridad y su rechazo manda.
- `src/client.ts` — `EnlaceClient` sobre el WebSocket global de
  Node (cero dependencias de runtime). Semántica espejo del
  `DeviceSession` Python, con la capa de comandos del diseño:
  - `order(cmd)` — cada comando nace con un `cmd` (uuid); la app
    acusa recibo al encolarlo (`ack`) y el resultado llega correlado
    por `id`. El resultado incluye `acked` y el propio `cmd`.
  - `submitBatch([...])` — conjunto como unidad: validación entera
    en el cliente (y otra vez en la app), `batch_ack` de aceptación
    y ejecución desacoplada del canal en el dispositivo.
  - `batchStatus(batch)` — estado de un conjunto sin reenviarlo.
  - `syncHistory(sinceSeq)` — asientos del historial persistente
    del teléfono posteriores a una secuencia (lo que se perdió en
    una caída se recoge aquí; la deduplicación vive en la app).
  - Cada presencia se confirma con el `ack` de cortesía del
    protocolo; `onPresence` y `onAck` son observables opcionales.
  - Los argumentos viajan como cadenas, igual que en el cliente
    Python (la app los lee como cadenas).

## Uso

```ts
import { EnlaceClient, launchApp, grantPermission, tap } from "enlace-ops";

const client = await EnlaceClient.connect("ws://100.x.y.z:8787/enlace", token);
await client.orderChecked(launchApp({ package: "com.marodriguezd.aura" }));
const ack = await client.submitBatch([
  grantPermission({
    package: "com.marodriguezd.aura",
    permission: "android.permission.POST_NOTIFICATIONS",
  }),
  tap({ x: 500, y: 800 }),
]);
// …si el canal cae, el conjunto sigue en el teléfono;
// al reconectar: await client.batchStatus(ack.batch);
client.close();
```

## Qué no hace (v1)

- **Sin subidas de APK**: subir el fichero e instalarlo
  (`installApk` = subida + `install_from_path`) queda del lado
  Python (`server/enlace_server/device.py`), que es el extremo
  supervisado y probado en el dispositivo. La piel construye la
  orden `install_from_path` para ficheros que ya están en la
  bandeja del teléfono.
- Sin descargas de capturas: la orden `screenshot` se puede enviar,
  pero recoger la imagen por `download_*` también queda en Python
  por ahora.
- Sin reconexión propia: el cliente es de una sesión; reconectar es
  trabajo de quien lo envuelve (como en el diseño: el canal entrega
  y recoge, la ejecución vive en el teléfono).

## Verificación

```
npm install
npm test        # build (tsc, estricto) + node:test: constructores,
                # validador, conformidad contra ops/catalog.json e
                # integración contra una app falsa en el propio test
```

Y desde la raíz del repo, el chequeo de deriva del guantelete:

```
python3 scripts/check-catalog.py   # catálogo ≡ Kotlin ≡ Python ≡ TS
```
