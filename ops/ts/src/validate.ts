/**
 * Validador en tiempo de ejecución de la piel TS: reaplica los raíles
 * de `ops/catalog.json` en el lado del cliente (defensa en
 * profundidad; la autoridad sigue siendo el ejecutor de la app, que
 * valida todo otra vez al llegar).
 *
 * Las reglas de esta tabla son un espejo del catálogo; el test de
 * conformidad (test/conformance.test.ts) comprueba que el conjunto
 * de operaciones coincide y que los raíles se comportan como el
 * catálogo declara. Si el catálogo cambia, este fichero cambia con
 * él o el guantelete canta.
 */

export const FLEET_PREFIX = "com.marodriguezd.";
export const OWN_PACKAGE = "com.marodriguezd.enlace";

export const PACKAGE_PATTERN = /^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$/;
export const PERMISSION_PATTERN = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;

export interface ArgRule {
  type: "string" | "int";
  required: boolean;
  /** Patrón con nombre del catálogo: "package" | "permission". */
  pattern?: "package" | "permission";
  /** El valor debe ser un paquete de la flota (prefijo com.marodriguezd.). */
  fleet?: boolean;
  /** El valor no puede ser el propio paquete de Enlace. */
  neverOwn?: boolean;
  enum?: readonly string[];
  min?: number;
  max?: number;
  minLength?: number;
  maxLength?: number;
  suffix?: string;
  /** Sin segmentos ".." en la ruta (mismo chequeo que el ejecutor). */
  noDotDot?: boolean;
}

const PACKAGE_ARG: ArgRule = { type: "string", required: true, pattern: "package" };
const FLEET_PACKAGE_ARG: ArgRule = { ...PACKAGE_ARG, fleet: true };
const PERMISSION_ARG: ArgRule = { type: "string", required: true, pattern: "permission" };
const COORDINATE_ARG: ArgRule = { type: "int", required: true, min: 0, max: 20_000 };

/** Reglas por operación y argumento, espejo de ops/catalog.json. */
export const ARG_RULES: Readonly<Record<string, Readonly<Record<string, ArgRule>>>> = {
  ping: {},
  launch_app: {
    package: PACKAGE_ARG,
  },
  grant_permission: {
    package: FLEET_PACKAGE_ARG,
    permission: PERMISSION_ARG,
  },
  revoke_permission: {
    package: FLEET_PACKAGE_ARG,
    permission: PERMISSION_ARG,
  },
  uninstall: {
    package: { ...FLEET_PACKAGE_ARG, neverOwn: true },
  },
  force_stop: {
    package: { ...FLEET_PACKAGE_ARG, neverOwn: true },
  },
  install_from_path: {
    // En cliente solo se comprueba lo comprobable (.apk y sin "..");
    // los directorios permitidos los valida la app.
    path: { type: "string", required: true, suffix: ".apk", noDotDot: true },
  },
  shell: {
    command: {
      type: "string",
      required: true,
      enum: ["device_info", "fleet_packages", "battery", "storage"],
    },
  },
  screen_tree: {},
  tap: {
    x: COORDINATE_ARG,
    y: COORDINATE_ARG,
  },
  swipe: {
    x1: COORDINATE_ARG,
    y1: COORDINATE_ARG,
    x2: COORDINATE_ARG,
    y2: COORDINATE_ARG,
    durationMs: { type: "int", required: false, min: 50, max: 5000 },
  },
  type_text: {
    text: { type: "string", required: true, minLength: 1, maxLength: 500 },
  },
  press_key: {
    key: { type: "string", required: true, enum: ["back", "home", "recents"] },
  },
  screenshot: {},
  logcat: {
    package: FLEET_PACKAGE_ARG,
    buffer: { type: "string", required: false, enum: ["crash", "main"] },
    minutes: { type: "int", required: false, min: 1, max: 180 },
    lines: { type: "int", required: false, min: 1, max: 500 },
  },
  tombstone: {
    package: FLEET_PACKAGE_ARG,
  },
  meminfo: {
    package: FLEET_PACKAGE_ARG,
  },
  fetch_batch: {
    paths: { type: "string", required: true },
  },
  push_batch: {
    files: { type: "string", required: true },
  },
  tap_input: {
    x: COORDINATE_ARG,
    y: COORDINATE_ARG,
  },
  swipe_input: {
    x1: COORDINATE_ARG,
    y1: COORDINATE_ARG,
    x2: COORDINATE_ARG,
    y2: COORDINATE_ARG,
    durationMs: { type: "int", required: false, min: 50, max: 5000 },
  },
  input_sequence: {
    steps: { type: "string", required: true },
    capture: { type: "string", required: false, enum: ["true", "false"] },
  },
};

function isIntLike(value: unknown): number | null {
  if (typeof value === "number") {
    return Number.isInteger(value) ? value : null;
  }
  if (typeof value === "string" && /^-?\d+$/.test(value.trim())) {
    return Number.parseInt(value.trim(), 10);
  }
  return null;
}

function validateArg(op: string, name: string, rule: ArgRule, value: unknown): string[] {
  const errors: string[] = [];
  const label = `${op}.${name}`;
  if (value === undefined || value === null || value === "") {
    if (rule.required) errors.push(`falta el argumento requerido: ${label}`);
    return errors;
  }
  if (rule.type === "int") {
    const n = isIntLike(value);
    if (n === null) {
      errors.push(`${label} debe ser un entero: ${JSON.stringify(value)}`);
      return errors;
    }
    if (rule.min !== undefined && n < rule.min) {
      errors.push(`${label} por debajo del mínimo (${rule.min}): ${n}`);
    }
    if (rule.max !== undefined && n > rule.max) {
      errors.push(`${label} por encima del máximo (${rule.max}): ${n}`);
    }
    return errors;
  }
  // type === "string"
  if (typeof value !== "string") {
    errors.push(`${label} debe ser una cadena: ${JSON.stringify(value)}`);
    return errors;
  }
  if (rule.pattern === "package" && !PACKAGE_PATTERN.test(value)) {
    errors.push(`${label} no es un nombre de paquete válido: ${value}`);
  }
  if (rule.pattern === "permission" && !PERMISSION_PATTERN.test(value)) {
    errors.push(`${label} no es un nombre de permiso válido: ${value}`);
  }
  if (rule.fleet && !value.startsWith(FLEET_PREFIX)) {
    errors.push(`${label} fuera de la flota (${FLEET_PREFIX}*): ${value}`);
  }
  if (rule.neverOwn && value === OWN_PACKAGE) {
    errors.push(`${label} no puede ser el propio Enlace (${OWN_PACKAGE})`);
  }
  if (rule.enum && !rule.enum.includes(value)) {
    errors.push(`${label} fuera de la lista cerrada (${rule.enum.join(", ")}): ${value}`);
  }
  if (rule.minLength !== undefined && value.length < rule.minLength) {
    errors.push(`${label} demasiado corto (mínimo ${rule.minLength}): ${value.length}`);
  }
  if (rule.maxLength !== undefined && value.length > rule.maxLength) {
    errors.push(`${label} demasiado largo (máximo ${rule.maxLength}): ${value.length}`);
  }
  if (rule.suffix && !value.endsWith(rule.suffix)) {
    errors.push(`${label} debe terminar en ${rule.suffix}: ${value}`);
  }
  if (rule.noDotDot && value.split("/").includes("..")) {
    errors.push(`${label} no puede contener segmentos "..": ${value}`);
  }
  return errors;
}

/**
 * Valida un comando contra los raíles del catálogo.
 * Devuelve la lista de errores; vacía = válido.
 */
export function validateCommand(op: string, args: Record<string, unknown>): string[] {
  const rules = ARG_RULES[op];
  if (!rules) {
    return [`operación fuera de la lista cerrada: ${op}`];
  }
  const errors: string[] = [];
  for (const name of Object.keys(args)) {
    if (!(name in rules)) {
      errors.push(`argumento fuera del catálogo para ${op}: ${name}`);
    }
  }
  for (const [name, rule] of Object.entries(rules)) {
    errors.push(...validateArg(op, name, rule, args[name]));
  }
  return errors;
}

/** Como validateCommand, pero lanza con los errores si el comando no pasa. */
export function assertValidCommand(op: string, args: Record<string, unknown>): void {
  const errors = validateCommand(op, args);
  if (errors.length > 0) {
    throw new Error(`comando inválido (${op}): ${errors.join("; ")}`);
  }
}

/**
 * Reglas de los usos del mecanismo de puentes (`bridges` en el
 * catálogo): el mismo espejo, para las aperturas `bridge_open`.
 * El destino nunca se nombra: el único argumento es el paquete.
 */
export const BRIDGE_ARG_RULES: Readonly<Record<string, Readonly<Record<string, ArgRule>>>> = {
  vm_service_tunnel: {
    package: FLEET_PACKAGE_ARG,
  },
};

/** Valida una apertura de puente contra los raíles del catálogo. */
export function validateBridgeUse(use: string, args: Record<string, unknown>): string[] {
  const rules = BRIDGE_ARG_RULES[use];
  if (!rules) {
    return [`uso de puente fuera del catálogo: ${use}`];
  }
  const errors: string[] = [];
  for (const name of Object.keys(args)) {
    if (!(name in rules)) {
      errors.push(`argumento fuera del catálogo para ${use}: ${name}`);
    }
  }
  for (const [name, rule] of Object.entries(rules)) {
    errors.push(...validateArg(use, name, rule, args[name]));
  }
  return errors;
}

/** Como validateBridgeUse, pero lanza con los errores si no pasa. */
export function assertValidBridgeUse(use: string, args: Record<string, unknown>): void {
  const errors = validateBridgeUse(use, args);
  if (errors.length > 0) {
    throw new Error(`puente inválido (${use}): ${errors.join("; ")}`);
  }
}
