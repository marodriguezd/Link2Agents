/**
 * Constructores tipados de las operaciones de Enlace (la lista
 * cerrada de `ops/catalog.json`, que es la fuente de verdad).
 *
 * Cada constructor devuelve un comando `{ op, args }` listo para el
 * cliente, y valida en construcción: los tipos excluyen lo imposible
 * (una tecla fuera de `back | home | recents` no compila) y el
 * validador de raíles (validate.ts) rechaza en tiempo de ejecución lo
 * que los tipos no pueden ver (patrones, rangos, prefijo de flota).
 * La app sigue siendo la autoridad: valida todo otra vez al llegar.
 *
 * Nota de forma: cada constructor devuelve el literal `{ op: "…" }`
 * explícito — el chequeo de deriva (scripts/check-catalog.py) lee
 * esos literales para comparar esta superficie con el catálogo.
 */

import { assertValidCommand } from "./validate.js";

export const SHELL_COMMANDS = ["device_info", "fleet_packages", "battery", "storage"] as const;
export type ShellCommandName = (typeof SHELL_COMMANDS)[number];

export const PRESS_KEYS = ["back", "home", "recents"] as const;
export type PressKey = (typeof PRESS_KEYS)[number];

export const LOGCAT_BUFFERS = ["crash", "main"] as const;
export type LogcatBuffer = (typeof LOGCAT_BUFFERS)[number];

export type OpName =
  | "ping"
  | "launch_app"
  | "grant_permission"
  | "revoke_permission"
  | "uninstall"
  | "force_stop"
  | "install_from_path"
  | "shell"
  | "screen_tree"
  | "tap"
  | "swipe"
  | "type_text"
  | "press_key"
  | "screenshot"
  | "logcat"
  | "tombstone"
  | "meminfo"
  | "fetch_batch"
  | "push_batch"
  | "tap_input"
  | "swipe_input"
  | "input_sequence";

export interface Command<A extends Record<string, unknown> = Record<string, unknown>> {
  readonly op: OpName;
  readonly args: A;
}

export type EmptyArgs = Record<string, never>;
export type LaunchAppArgs = {
  package: string;
};
export type PermissionArgs = {
  package: string;
  permission: string;
};
export type UninstallArgs = {
  package: string;
};
export type ForceStopArgs = {
  package: string;
};
export type InstallFromPathArgs = {
  path: string;
};
export type ShellArgs = {
  command: ShellCommandName;
};
export type TapArgs = {
  x: number;
  y: number;
};
export type SwipeArgs = {
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  durationMs?: number;
};
export type TypeTextArgs = {
  text: string;
};
export type PressKeyArgs = {
  key: PressKey;
};
export type LogcatArgs = {
  package: string;
  buffer?: LogcatBuffer;
  minutes?: number;
  lines?: number;
};
export type TombstoneArgs = {
  package: string;
};
export type TapInputArgs = TapArgs;
export type SwipeInputArgs = SwipeArgs;
/** Conducción a ciegas: `steps` es el array JSON de pasos en un
 *  string (los args del protocolo son planos); `capture` pide la
 *  única captura final ("true" por defecto, "false" la omite). */
export type InputSequenceArgs = {
  steps: string;
  capture?: string;
};

export function ping(): Command<EmptyArgs> {
  return { op: "ping", args: {} };
}

export function launchApp(args: LaunchAppArgs): Command<LaunchAppArgs> {
  assertValidCommand("launch_app", args);
  return { op: "launch_app", args };
}

export function grantPermission(args: PermissionArgs): Command<PermissionArgs> {
  assertValidCommand("grant_permission", args);
  return { op: "grant_permission", args };
}

export function revokePermission(args: PermissionArgs): Command<PermissionArgs> {
  assertValidCommand("revoke_permission", args);
  return { op: "revoke_permission", args };
}

export function uninstall(args: UninstallArgs): Command<UninstallArgs> {
  assertValidCommand("uninstall", args);
  return { op: "uninstall", args };
}

export function forceStop(args: ForceStopArgs): Command<ForceStopArgs> {
  assertValidCommand("force_stop", args);
  return { op: "force_stop", args };
}

export function installFromPath(args: InstallFromPathArgs): Command<InstallFromPathArgs> {
  assertValidCommand("install_from_path", args);
  return { op: "install_from_path", args };
}

export function shell(args: ShellArgs): Command<ShellArgs> {
  assertValidCommand("shell", args);
  return { op: "shell", args };
}

export function screenTree(): Command<EmptyArgs> {
  return { op: "screen_tree", args: {} };
}

export function tap(args: TapArgs): Command<TapArgs> {
  assertValidCommand("tap", args);
  return { op: "tap", args };
}

export function swipe(args: SwipeArgs): Command<SwipeArgs> {
  assertValidCommand("swipe", args);
  return { op: "swipe", args };
}

export function typeText(args: TypeTextArgs): Command<TypeTextArgs> {
  assertValidCommand("type_text", args);
  return { op: "type_text", args };
}

export function pressKey(args: PressKeyArgs): Command<PressKeyArgs> {
  assertValidCommand("press_key", args);
  return { op: "press_key", args };
}

export function screenshot(): Command<EmptyArgs> {
  return { op: "screenshot", args: {} };
}

export function logcat(args: LogcatArgs): Command<LogcatArgs> {
  assertValidCommand("logcat", args);
  return { op: "logcat", args };
}

export function tombstone(args: TombstoneArgs): Command<TombstoneArgs> {
  assertValidCommand("tombstone", args);
  return { op: "tombstone", args };
}

export type MeminfoArgs = TombstoneArgs;

export function meminfo(args: MeminfoArgs): Command<MeminfoArgs> {
  assertValidCommand("meminfo", args);
  return { op: "meminfo", args };
}

export type FetchBatchArgs = {
  /** JSON array of absolute paths (the op's rails live in the app). */
  paths: string;
};

export function fetchBatch(args: FetchBatchArgs): Command<FetchBatchArgs> {
  assertValidCommand("fetch_batch", args);
  return { op: "fetch_batch", args };
}

export type PushBatchArgs = {
  /** JSON array of {path, dest, package?, subdir?, overwrite?} entries. */
  files: string;
};

export function pushBatch(args: PushBatchArgs): Command<PushBatchArgs> {
  assertValidCommand("push_batch", args);
  return { op: "push_batch", args };
}

export function tapInput(args: TapInputArgs): Command<TapInputArgs> {
  assertValidCommand("tap_input", args);
  return { op: "tap_input", args };
}

export function swipeInput(args: SwipeInputArgs): Command<SwipeInputArgs> {
  assertValidCommand("swipe_input", args);
  return { op: "swipe_input", args };
}

export function inputSequence(
  args: InputSequenceArgs,
): Command<InputSequenceArgs> {
  assertValidCommand("input_sequence", args);
  return { op: "input_sequence", args };
}

/**
 * Registro op → constructor, con las operaciones del catálogo.
 * El chequeo de deriva (scripts/check-catalog.py) y el test de
 * conformidad leen este conjunto: debe ser idéntico al catálogo.
 */
export const BUILDERS = {
  ping: () => ping(),
  launch_app: (args: LaunchAppArgs) => launchApp(args),
  grant_permission: (args: PermissionArgs) => grantPermission(args),
  revoke_permission: (args: PermissionArgs) => revokePermission(args),
  uninstall: (args: UninstallArgs) => uninstall(args),
  force_stop: (args: ForceStopArgs) => forceStop(args),
  install_from_path: (args: InstallFromPathArgs) => installFromPath(args),
  shell: (args: ShellArgs) => shell(args),
  screen_tree: () => screenTree(),
  tap: (args: TapArgs) => tap(args),
  swipe: (args: SwipeArgs) => swipe(args),
  type_text: (args: TypeTextArgs) => typeText(args),
  press_key: (args: PressKeyArgs) => pressKey(args),
  screenshot: () => screenshot(),
  logcat: (args: LogcatArgs) => logcat(args),
  tombstone: (args: TombstoneArgs) => tombstone(args),
  meminfo: (args: MeminfoArgs) => meminfo(args),
  fetch_batch: (args: FetchBatchArgs) => fetchBatch(args),
  push_batch: (args: PushBatchArgs) => pushBatch(args),
  tap_input: (args: TapInputArgs) => tapInput(args),
  swipe_input: (args: SwipeInputArgs) => swipeInput(args),
  input_sequence: (args: InputSequenceArgs) => inputSequence(args),
} as const satisfies Record<OpName, unknown>;

export const OP_NAMES = Object.keys(BUILDERS) as OpName[];
