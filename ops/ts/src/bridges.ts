/**
 * El mecanismo general de puentes de flujo y sus usos con nombre
 * (la sección `bridges` de `ops/catalog.json`, la fuente de verdad).
 *
 * Un puente es un flujo de bytes bidireccional entre el cliente y
 * un destino loopback **en el teléfono**, parametrizado por un
 * resolvedor y un verificador que cada uso fija. El cliente nunca
 * nombra host ni puerto: nombra el uso y sus argumentos, y la app
 * descubre y verifica el destino antes de puentear un byte.
 *
 * Nota de forma: las claves de BRIDGE_BUILDERS se escriben como
 * literales `"uso":` — el chequeo de deriva (scripts/check-catalog.py)
 * las lee para comparar esta superficie con el catálogo.
 */

import { assertValidBridgeUse } from "./validate.js";

export type BridgeUseName = "vm_service_tunnel";

export interface BridgeRequest<A extends Record<string, unknown> = Record<string, unknown>> {
  readonly use: BridgeUseName;
  readonly args: A;
}

export type VmServiceTunnelArgs = {
  package: string;
};

/**
 * El cable del runner de tests: el servicio VM de Dart del proceso
 * del paquete (solo flota). La app lo descubre por pidof + ss y lo
 * verifica hablando su protocolo; el puerto jamás viaja como
 * argumento.
 */
export function vmServiceTunnel(args: VmServiceTunnelArgs): BridgeRequest<VmServiceTunnelArgs> {
  assertValidBridgeUse("vm_service_tunnel", args);
  return { use: "vm_service_tunnel", args };
}

/** Registro uso → constructor; debe ser idéntico al catálogo de puentes. */
export const BRIDGE_BUILDERS = {
  "vm_service_tunnel": (args: VmServiceTunnelArgs) => vmServiceTunnel(args),
} as const satisfies Record<BridgeUseName, unknown>;

export const BRIDGE_USE_NAMES = Object.keys(BRIDGE_BUILDERS) as BridgeUseName[];

// -- Frames del mecanismo -------------------------------------------------

export interface BridgeOpenFrame {
  type: "bridge_open";
  bridge: string;
  use: BridgeUseName;
  args: Record<string, unknown>;
}

export interface BridgeDataFrame {
  type: "bridge_data";
  bridge: string;
  seq: number;
  data: string; // base64
}

export interface BridgeAckFrame {
  type: "bridge_ack";
  bridge: string;
  ok: boolean;
  upto: number;
}

export interface BridgeCloseFrame {
  type: "bridge_close";
  bridge: string;
  reason?: string;
}

export function bridgeOpenFrame(bridge: string, request: BridgeRequest): BridgeOpenFrame {
  assertValidBridgeUse(request.use, request.args);
  return { type: "bridge_open", bridge, use: request.use, args: request.args };
}

export function bridgeDataFrame(bridge: string, seq: number, dataBase64: string): BridgeDataFrame {
  return { type: "bridge_data", bridge, seq, data: dataBase64 };
}

export function bridgeAckFrame(bridge: string, upto: number): BridgeAckFrame {
  return { type: "bridge_ack", bridge, ok: true, upto };
}

export function bridgeCloseFrame(bridge: string, reason?: string): BridgeCloseFrame {
  return reason === undefined
    ? { type: "bridge_close", bridge }
    : { type: "bridge_close", bridge, reason };
}
