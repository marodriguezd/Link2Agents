import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { BRIDGE_BUILDERS, BRIDGE_USE_NAMES } from "../src/bridges.js";
import { BUILDERS, OP_NAMES } from "../src/ops.js";
import {
  ARG_RULES,
  BRIDGE_ARG_RULES,
  OWN_PACKAGE,
  validateBridgeUse,
  validateCommand,
} from "../src/validate.js";

/**
 * Conformidad contra la fuente de verdad: ops/catalog.json.
 * El SDK no manda; si el catálogo y esta superficie difieren,
 * este test (y scripts/check-catalog.py en el guantelete) fallan.
 */

interface CatalogArg {
  type: "string" | "int";
  required: boolean;
  pattern?: string;
  fleet?: boolean;
  neverOwn?: boolean;
  enum?: string[];
  min?: number;
  max?: number;
  minLength?: number;
  maxLength?: number;
  suffix?: string;
  noDotDot?: boolean;
}

interface Catalog {
  packagePattern: string;
  permissionPattern: string;
  fleetPrefix: string;
  ownPackage: string;
  ops: Array<{ name: string; gate: string; args: Record<string, CatalogArg> }>;
  bridges: Array<{ name: string; gate: string; args: Record<string, CatalogArg> }>;
}

function loadCatalog(): Catalog {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const candidates = [
    path.resolve(process.cwd(), "../catalog.json"),
    path.resolve(here, "../../../../ops/catalog.json"),
    path.resolve(here, "../../catalog.json"),
  ];
  for (const candidate of candidates) {
    if (existsSync(candidate)) {
      return JSON.parse(readFileSync(candidate, "utf8")) as Catalog;
    }
  }
  throw new Error(`ops/catalog.json no encontrado (probado: ${candidates.join(", ")})`);
}

const catalog = loadCatalog();
const catalogOps = new Map(catalog.ops.map((op) => [op.name, op]));

/** Argumentos válidos de ejemplo por operación (fixture de partida). */
const VALID_ARGS: Record<string, Record<string, unknown>> = {
  ping: {},
  launch_app: { package: "com.example.app" },
  grant_permission: {
    package: "com.marodriguezd.aura",
    permission: "android.permission.POST_NOTIFICATIONS",
  },
  revoke_permission: {
    package: "com.marodriguezd.aura",
    permission: "android.permission.POST_NOTIFICATIONS",
  },
  uninstall: { package: "com.marodriguezd.aura" },
  force_stop: { package: "com.marodriguezd.aura" },
  install_from_path: { path: "/data/local/tmp/enlace/aura.apk" },
  shell: { command: "device_info" },
  screen_tree: {},
  tap: { x: 100, y: 200 },
  swipe: { x1: 0, y1: 100, x2: 500, y2: 100 },
  type_text: { text: "hola" },
  press_key: { key: "back" },
  screenshot: {},
  logcat: { package: "com.marodriguezd.aura" },
  tombstone: { package: "com.marodriguezd.aura" },
  meminfo: { package: "com.marodriguezd.aura" },
  fetch_batch: { paths: "[\"/storage/emulated/0/a.srt\"]" },
  push_batch: { files: "[{\"path\":\"/cache/uploads/a.bin\",\"dest\":\"downloads\"}]" },
  tap_input: { x: 100, y: 200 },
  swipe_input: { x1: 0, y1: 100, x2: 500, y2: 100 },
  input_sequence: { steps: "[{\"do\":\"wait\",\"ms\":0}]" },
};

test("el conjunto de operaciones del SDK es idéntico al catálogo", () => {
  const catalogNames = [...catalogOps.keys()].sort();
  assert.deepEqual([...OP_NAMES].sort(), catalogNames);
  assert.deepEqual(Object.keys(BUILDERS).sort(), catalogNames);
  assert.deepEqual(Object.keys(ARG_RULES).sort(), catalogNames);
  // Y la fixture cubre exactamente el mismo conjunto (si no, el resto no prueba nada).
  assert.deepEqual(Object.keys(VALID_ARGS).sort(), catalogNames);
});

test("las claves de argumentos del SDK son las del catálogo, operación a operación", () => {
  for (const [opName, op] of catalogOps) {
    assert.deepEqual(
      Object.keys(ARG_RULES[opName] ?? {}).sort(),
      Object.keys(op.args).sort(),
      `${opName}: claves de argumentos distintas de las del catálogo`,
    );
    const fixtureKeys = Object.keys(VALID_ARGS[opName]);
    assert.ok(
      fixtureKeys.every((key) => key in op.args),
      `${opName}: la fixture usa claves fuera del catálogo`,
    );
    assert.ok(
      Object.entries(op.args)
        .filter(([, rule]) => rule.required)
        .every(([key]) => fixtureKeys.includes(key)),
      `${opName}: a la fixture le falta un argumento requerido del catálogo`,
    );
  }
});

test("las constantes del validador coinciden con el catálogo", () => {
  assert.equal(OWN_PACKAGE, catalog.ownPackage);
});

test("el conjunto de puentes del SDK es idéntico al catálogo", () => {
  const catalogBridges = new Map(catalog.bridges.map((bridge) => [bridge.name, bridge]));
  const catalogNames = [...catalogBridges.keys()].sort();
  assert.deepEqual([...BRIDGE_USE_NAMES].sort(), catalogNames);
  assert.deepEqual(Object.keys(BRIDGE_BUILDERS).sort(), catalogNames);
  assert.deepEqual(Object.keys(BRIDGE_ARG_RULES).sort(), catalogNames);
  for (const [name, bridge] of catalogBridges) {
    assert.deepEqual(
      Object.keys(BRIDGE_ARG_RULES[name] ?? {}).sort(),
      Object.keys(bridge.args).sort(),
      `${name}: claves de argumentos distintas de las del catálogo`,
    );
  }
});

test("los raíles de los puentes se cumplen", () => {
  // El único argumento del túnel es un paquete de la flota.
  assert.deepEqual(validateBridgeUse("vm_service_tunnel", { package: "com.marodriguezd.aura" }), []);
  assert.ok(validateBridgeUse("vm_service_tunnel", { package: "com.example.app" }).length > 0);
  assert.ok(validateBridgeUse("vm_service_tunnel", {}).length > 0);
  assert.ok(
    validateBridgeUse("vm_service_tunnel", { package: "com.marodriguezd.aura", port: 8181 }).length > 0,
    "el puerto no es un argumento: el destino no lo nombra el cliente",
  );
  assert.ok(validateBridgeUse("generic_tcp", { package: "com.marodriguezd.aura" }).length > 0);
});

test("los argumentos válidos de cada operación pasan el validador", () => {
  for (const [op, args] of Object.entries(VALID_ARGS)) {
    assert.deepEqual(validateCommand(op, args), [], `${op} debería ser válido`);
  }
});

test("los raíles declarados en el catálogo se cumplen, argumento a argumento", () => {
  for (const [opName, op] of catalogOps) {
    const base = VALID_ARGS[opName];
    for (const [argName, rule] of Object.entries(op.args)) {
      const withValue = (value: unknown) => validateCommand(opName, { ...base, [argName]: value });
      if (rule.required) {
        const missing = { ...base };
        delete missing[argName];
        assert.ok(
          validateCommand(opName, missing).length > 0,
          `${opName}.${argName}: requerido, debe fallar si falta`,
        );
      }
      if (rule.pattern === "package") {
        assert.ok(withValue("SinPuntosNiMinusculas").length > 0, `${opName}.${argName}: patrón paquete`);
        if (rule.fleet) {
          assert.ok(withValue("com.example.app").length > 0, `${opName}.${argName}: debe exigir flota`);
        } else {
          assert.deepEqual(withValue("com.example.app"), [], `${opName}.${argName}: sin raíl de flota`);
        }
      }
      if (rule.pattern === "permission") {
        assert.ok(withValue("sin puntos").length > 0, `${opName}.${argName}: patrón permiso`);
      }
      if (rule.neverOwn) {
        assert.ok(withValue(catalog.ownPackage).length > 0, `${opName}.${argName}: neverOwn`);
      }
      if (rule.enum) {
        for (const value of rule.enum) {
          assert.deepEqual(withValue(value), [], `${opName}.${argName}: ${value} debe valer`);
        }
        assert.ok(withValue("fuera_de_la_lista").length > 0, `${opName}.${argName}: enum cerrado`);
      }
      if (rule.type === "int") {
        if (rule.min !== undefined) {
          assert.ok(withValue(rule.min - 1).length > 0, `${opName}.${argName}: min ${rule.min}`);
          assert.deepEqual(withValue(rule.min), [], `${opName}.${argName}: min exacto vale`);
        }
        if (rule.max !== undefined) {
          assert.ok(withValue(rule.max + 1).length > 0, `${opName}.${argName}: max ${rule.max}`);
          assert.deepEqual(withValue(rule.max), [], `${opName}.${argName}: max exacto vale`);
        }
      }
      if (rule.minLength !== undefined) {
        assert.ok(withValue("".padEnd(rule.minLength - 1, "x")).length > 0, `${opName}.${argName}: minLength`);
      }
      if (rule.maxLength !== undefined) {
        assert.ok(withValue("x".repeat(rule.maxLength + 1)).length > 0, `${opName}.${argName}: maxLength`);
        assert.deepEqual(withValue("x".repeat(rule.maxLength)), [], `${opName}.${argName}: maxLength exacto vale`);
      }
      if (rule.suffix) {
        assert.ok(withValue("/cache/fichero.zip").length > 0, `${opName}.${argName}: sufijo ${rule.suffix}`);
      }
      if (rule.noDotDot) {
        assert.ok(withValue("/cache/../fichero.apk").length > 0, `${opName}.${argName}: sin ".."`);
      }
    }
  }
});
