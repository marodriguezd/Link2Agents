import assert from "node:assert/strict";
import { test } from "node:test";

import {
  grantPermission,
  installFromPath,
  launchApp,
  ping,
  pressKey,
  revokePermission,
  screenTree,
  screenshot,
  shell,
  swipe,
  tap,
  typeText,
  uninstall,
  forceStop,
} from "../src/ops.js";
import {
  bridgeAckFrame,
  bridgeCloseFrame,
  bridgeDataFrame,
  bridgeOpenFrame,
  vmServiceTunnel,
} from "../src/bridges.js";
import { validateBridgeUse, validateCommand } from "../src/validate.js";

test("los constructores devuelven {op, args} del catálogo", () => {
  assert.deepEqual(ping(), { op: "ping", args: {} });
  assert.deepEqual(screenTree(), { op: "screen_tree", args: {} });
  assert.deepEqual(screenshot(), { op: "screenshot", args: {} });
  assert.deepEqual(launchApp({ package: "com.example.app" }), {
    op: "launch_app",
    args: { package: "com.example.app" },
  });
  assert.deepEqual(tap({ x: 10, y: 20 }), { op: "tap", args: { x: 10, y: 20 } });
  assert.deepEqual(pressKey({ key: "recents" }), { op: "press_key", args: { key: "recents" } });
  assert.deepEqual(shell({ command: "battery" }), { op: "shell", args: { command: "battery" } });
});

test("el validador acepta los comandos válidos", () => {
  assert.deepEqual(validateCommand("ping", {}), []);
  assert.deepEqual(validateCommand("launch_app", { package: "com.example.app" }), []);
  assert.deepEqual(
    validateCommand("grant_permission", {
      package: "com.marodriguezd.aura",
      permission: "android.permission.POST_NOTIFICATIONS",
    }),
    [],
  );
  assert.deepEqual(validateCommand("tap", { x: 0, y: 20_000 }), []);
  assert.deepEqual(validateCommand("tap", { x: "100", y: "200" }), []); // enteros como cadena
  assert.deepEqual(
    validateCommand("swipe", { x1: 0, y1: 0, x2: 100, y2: 100 }),
    [],
  );
  assert.deepEqual(
    validateCommand("swipe", { x1: 0, y1: 0, x2: 100, y2: 100, durationMs: 300 }),
    [],
  );
  assert.deepEqual(validateCommand("type_text", { text: "x".repeat(500) }), []);
  assert.deepEqual(validateCommand("install_from_path", { path: "/cache/uploads/a.apk" }), []);
  assert.deepEqual(validateCommand("shell", { command: "storage" }), []);
  assert.deepEqual(validateCommand("press_key", { key: "home" }), []);
});

test("cada raíl roto produce error en el validador", () => {
  // operación fuera de la lista cerrada
  assert.ok(validateCommand("factory_reset", {}).length > 0);
  // argumento requerido que falta
  assert.ok(validateCommand("launch_app", {}).length > 0);
  // argumento fuera del catálogo
  assert.ok(validateCommand("ping", { extra: "x" }).length > 0);
  // patrón de paquete
  assert.ok(validateCommand("launch_app", { package: "SinPuntos" }).length > 0);
  assert.ok(validateCommand("launch_app", { package: "com" }).length > 0);
  // patrón de permiso
  assert.ok(
    validateCommand("grant_permission", {
      package: "com.marodriguezd.aura",
      permission: "sin puntos",
    }).length > 0,
  );
  // prefijo de flota en permisos y desinstalación
  assert.ok(
    validateCommand("grant_permission", {
      package: "com.example.app",
      permission: "android.permission.CAMERA",
    }).length > 0,
  );
  assert.ok(
    validateCommand("revoke_permission", {
      package: "com.example.app",
      permission: "android.permission.CAMERA",
    }).length > 0,
  );
  assert.ok(validateCommand("uninstall", { package: "com.example.app" }).length > 0);
  // neverOwn: Enlace no se desinstala a sí mismo
  assert.ok(validateCommand("uninstall", { package: "com.marodriguezd.enlace" }).length > 0);
  assert.ok(validateCommand("force_stop", { package: "com.example.app" }).length > 0);
  // neverOwn: Enlace tampoco se detiene a sí mismo
  assert.ok(validateCommand("force_stop", { package: "com.marodriguezd.enlace" }).length > 0);
  // install_from_path: .apk y sin ".."
  assert.ok(validateCommand("install_from_path", { path: "/cache/a.zip" }).length > 0);
  assert.ok(validateCommand("install_from_path", { path: "/cache/../a.apk" }).length > 0);
  // shell: solo nombres del catálogo
  assert.ok(validateCommand("shell", { command: "rm -rf /" }).length > 0);
  // coordenadas en rango y enteras
  assert.ok(validateCommand("tap", { x: -1, y: 0 }).length > 0);
  assert.ok(validateCommand("tap", { x: 20_001, y: 0 }).length > 0);
  assert.ok(validateCommand("tap", { x: 1.5, y: 0 }).length > 0);
  // swipe: duración 50–5000
  assert.ok(
    validateCommand("swipe", { x1: 0, y1: 0, x2: 1, y2: 1, durationMs: 49 }).length > 0,
  );
  assert.ok(
    validateCommand("swipe", { x1: 0, y1: 0, x2: 1, y2: 1, durationMs: 5001 }).length > 0,
  );
  // type_text: 1–500 caracteres
  assert.ok(validateCommand("type_text", { text: "" }).length > 0);
  assert.ok(validateCommand("type_text", { text: "x".repeat(501) }).length > 0);
  // press_key: lista cerrada
  assert.ok(validateCommand("press_key", { key: "power" }).length > 0);
});

test("el constructor del túnel y los frames del puente tienen la forma del protocolo", () => {
  assert.deepEqual(vmServiceTunnel({ package: "com.marodriguezd.mountain" }), {
    use: "vm_service_tunnel",
    args: { package: "com.marodriguezd.mountain" },
  });
  assert.throws(() => vmServiceTunnel({ package: "com.example.app" }));
  assert.deepEqual(validateBridgeUse("vm_service_tunnel", { package: "com.marodriguezd.aura" }), []);
  const request = vmServiceTunnel({ package: "com.marodriguezd.aura" });
  assert.deepEqual(bridgeOpenFrame("b1", request), {
    type: "bridge_open",
    bridge: "b1",
    use: "vm_service_tunnel",
    args: { package: "com.marodriguezd.aura" },
  });
  assert.deepEqual(bridgeDataFrame("b1", 3, "aG9sYQ=="), {
    type: "bridge_data",
    bridge: "b1",
    seq: 3,
    data: "aG9sYQ==",
  });
  assert.deepEqual(bridgeAckFrame("b1", 3), { type: "bridge_ack", bridge: "b1", ok: true, upto: 3 });
  assert.deepEqual(bridgeCloseFrame("b1"), { type: "bridge_close", bridge: "b1" });
});

test("los constructores lanzan en construcción si el raíl se rompe", () => {
  assert.throws(() => launchApp({ package: "SinPuntos" }));
  assert.throws(() =>
    grantPermission({ package: "com.example.app", permission: "android.permission.CAMERA" }),
  );
  assert.throws(() =>
    revokePermission({ package: "com.example.app", permission: "android.permission.CAMERA" }),
  );
  assert.throws(() => uninstall({ package: "com.marodriguezd.enlace" }));
  assert.throws(() => forceStop({ package: "com.marodriguezd.enlace" }));
  assert.throws(() => installFromPath({ path: "/cache/../a.apk" }));
  assert.throws(() => installFromPath({ path: "/cache/a.zip" }));
  assert.throws(() => tap({ x: -1, y: 0 }));
  assert.throws(() => tap({ x: 0, y: 20_001 }));
  assert.throws(() => swipe({ x1: 0, y1: 0, x2: 1, y2: 1, durationMs: 10 }));
  assert.throws(() => typeText({ text: "" }));
  assert.throws(() => typeText({ text: "x".repeat(501) }));
  // Lo imposible por tipos se fuerza con cast para probar el runtime:
  assert.throws(() => shell({ command: "libre" as never }));
  assert.throws(() => pressKey({ key: "power" as never }));
});
