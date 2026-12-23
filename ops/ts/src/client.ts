/**
 * Cliente del canal Enlace sobre el WebSocket global de Node
 * (sin dependencias de runtime).
 *
 * Semántica espejo de `DeviceSession` (server/enlace_server/
 * device.py), ampliada con la capa de comandos del diseño
 * (docs/design-notes.md): cada comando nace con un `cmd` (uuid)
 * que es su nombre para siempre; la app acusa recibo al encolarlo
 * (`{type:"ack", cmd}`) y el resultado llega correlado por `id`
 * (`{type:"result", id, ok, detail, output?}`). Los conjuntos se
 * envían como unidad (`batch` → `batch_ack`) y se consultan sin
 * reenviarlos (`batch_status`); el historial del dispositivo se
 * sincroniza con `sync_history` → `history_sync`.
 *
 * Como en el cliente Python, cada presencia recibida se confirma
 * con `{type:"ack", ts}` (cortesía del protocolo, otra dirección:
 * no confundir con el ack de comando, que lleva `cmd`).
 *
 * Los argumentos viajan como cadenas en el cable, igual que en el
 * cliente Python (la app los lee con optString): los valores
 * tipados de los constructores se serializan aquí.
 *
 * Sin subidas de APK en esta v1: quedan del lado Python.
 */

import { randomUUID } from "node:crypto";

import type { Command } from "./ops.js";
import { validateCommand } from "./validate.js";

export const CLIENT_NAME = "Enlace TS";
export const CLIENT_VERSION = "0.1.0";

/** Tope de operaciones por conjunto (diseño: validación como unidad). */
export const MAX_BATCH_OPS = 50;

export class EnlaceError extends Error {}

export interface PresenceFrame {
  type: "presence";
  ts?: number;
  [key: string]: unknown;
}

export interface ResultFrame {
  type: "result";
  id: string;
  ok: boolean;
  detail: string;
  output?: string;
}

/** Resultado de una orden: el frame de la app + el cmd y si hubo ack previo. */
export interface OrderOutcome extends ResultFrame {
  cmd: string;
  acked: boolean;
}

export interface BatchAckFrame {
  type: "batch_ack";
  batch: string;
  accepted: boolean;
  count?: number;
  detail?: string;
}

export interface BatchOpStatus {
  cmd: string;
  op: string;
  status: string;
  ok?: boolean;
  detail?: string;
}

export interface BatchStatusFrame {
  type: "batch_status";
  batch: string;
  ops: BatchOpStatus[];
  done: boolean;
}

export interface HistorySyncFrame {
  type: "history_sync";
  entries: Array<Record<string, unknown>>;
  lastSeq?: number;
  /** Paginación (app, 23 dic 2026): quedan páginas por pedir. */
  more?: boolean;
  /** `sinceSeq` de la página siguiente cuando `more` es true. */
  nextSince?: number;
}

export interface EnlaceClientOptions {
  /** Tiempo máximo esperando el resultado de una orden (defecto 180 s, como Python). */
  orderTimeoutMs?: number;
  /** Tiempo máximo esperando acks de conjunto y consultas (defecto 30 s). */
  ackTimeoutMs?: number;
  onPresence?: (frame: PresenceFrame) => void;
  /** Se llama cuando la app acusa recibo de un comando (al encolarlo). */
  onAck?: (cmd: string) => void;
}

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (error: Error) => void;
  timer?: ReturnType<typeof setTimeout>;
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

interface PendingOrder {
  result: Deferred<ResultFrame>;
  cmd: string;
  acked: boolean;
}

/** Serializa los argumentos tipados a cadenas, como hace el cliente Python. */
function wireArgs(args: Record<string, unknown>): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [key, value] of Object.entries(args)) {
    if (value === undefined || value === null) continue;
    out[key] = String(value);
  }
  return out;
}

export class EnlaceClient {
  private readonly ws: WebSocket;
  private readonly orderTimeoutMs: number;
  private readonly ackTimeoutMs: number;
  private readonly onPresence?: (frame: PresenceFrame) => void;
  private readonly onAck?: (cmd: string) => void;

  private readonly pendingOrders = new Map<string, PendingOrder>();
  private readonly orderIdByCmd = new Map<string, string>();
  private readonly pendingBatchAcks = new Map<string, Deferred<BatchAckFrame>>();
  private readonly pendingBatchStatus = new Map<string, Deferred<BatchStatusFrame>>();
  private readonly pendingHistory: Array<Deferred<HistorySyncFrame>> = [];
  private closed = false;

  private constructor(ws: WebSocket, options: EnlaceClientOptions) {
    this.ws = ws;
    this.orderTimeoutMs = options.orderTimeoutMs ?? 180_000;
    this.ackTimeoutMs = options.ackTimeoutMs ?? 30_000;
    this.onPresence = options.onPresence;
    this.onAck = options.onAck;
    ws.addEventListener("message", (event) => this.onMessage(event.data));
    ws.addEventListener("close", () => this.failAll(new EnlaceError("la conexión con la app se cerró")));
    ws.addEventListener("error", () => this.failAll(new EnlaceError("error en la conexión con la app")));
  }

  /**
   * Abre la conexión y envía la trama de autenticación (primer frame,
   * como manda el protocolo; si el token no vale, la app cierra con
   * 1008 y las operaciones pendientes fallan).
   */
  static async connect(
    url: string,
    token: string,
    options: EnlaceClientOptions = {},
  ): Promise<EnlaceClient> {
    const ws = new WebSocket(url);
    await new Promise<void>((resolve, reject) => {
      ws.addEventListener("open", () => resolve(), { once: true });
      ws.addEventListener("error", () => reject(new EnlaceError(`no se pudo conectar con ${url}`)), {
        once: true,
      });
    });
    const client = new EnlaceClient(ws, options);
    client.send({ type: "auth", token, client: CLIENT_NAME, clientVersion: CLIENT_VERSION });
    return client;
  }

  close(): void {
    this.closed = true;
    this.ws.close();
    this.failAll(new EnlaceError("cliente cerrado"));
  }

  /**
   * Envía una orden de la lista cerrada y espera su resultado.
   * El comando se valida antes de salir: si no pasa los raíles,
   * se rechaza aquí y no viaja nada.
   */
  async order(command: Command): Promise<OrderOutcome> {
    const errors = validateCommand(command.op, command.args);
    if (errors.length > 0) {
      throw new EnlaceError(`comando inválido (${command.op}): ${errors.join("; ")}`);
    }
    const id = randomUUID().replace(/-/g, "");
    const cmd = randomUUID();
    const pending: PendingOrder = { result: deferred<ResultFrame>(), cmd, acked: false };
    pending.result.timer = setTimeout(() => {
      this.pendingOrders.delete(id);
      this.orderIdByCmd.delete(cmd);
      pending.result.reject(
        new EnlaceError(`sin resultado para ${command.op} en ${this.orderTimeoutMs} ms`),
      );
    }, this.orderTimeoutMs);
    this.pendingOrders.set(id, pending);
    this.orderIdByCmd.set(cmd, id);
    this.send({
      type: "order",
      id,
      cmd,
      op: command.op,
      args: wireArgs(command.args),
    });
    const frame = await pending.result.promise;
    return { ...frame, cmd, acked: pending.acked };
  }

  /** Como order(), pero lanza si la app responde ok:false. */
  async orderChecked(command: Command): Promise<OrderOutcome> {
    const outcome = await this.order(command);
    if (!outcome.ok) {
      throw new EnlaceError(`${command.op} rechazada: ${outcome.detail}`);
    }
    return outcome;
  }

  /**
   * Envía un conjunto como unidad: la app lo valida entero antes de
   * ejecutar nada y responde `batch_ack`. Devuelve el ack; la
   * ejecución sigue en el dispositivo aunque el canal caiga, y su
   * estado se consulta con batchStatus(batch) tras reconectar.
   */
  async submitBatch(commands: Command[]): Promise<BatchAckFrame> {
    if (commands.length === 0) {
      throw new EnlaceError("conjunto vacío");
    }
    if (commands.length > MAX_BATCH_OPS) {
      throw new EnlaceError(`conjunto demasiado grande: ${commands.length} > ${MAX_BATCH_OPS}`);
    }
    for (const command of commands) {
      const errors = validateCommand(command.op, command.args);
      if (errors.length > 0) {
        throw new EnlaceError(`comando inválido en el conjunto (${command.op}): ${errors.join("; ")}`);
      }
    }
    const batch = randomUUID();
    const wait = this.waitFor<BatchAckFrame>(this.pendingBatchAcks, batch, this.ackTimeoutMs, "batch_ack");
    this.send({
      type: "batch",
      batch,
      ops: commands.map((command) => ({
        cmd: randomUUID(),
        op: command.op,
        args: wireArgs(command.args),
      })),
    });
    return wait;
  }

  /** Estado de un conjunto ya aceptado, sin reenviarlo. */
  async batchStatus(batch: string): Promise<BatchStatusFrame> {
    const wait = this.waitFor<BatchStatusFrame>(
      this.pendingBatchStatus,
      batch,
      this.ackTimeoutMs,
      "batch_status",
    );
    this.send({ type: "batch_status", batch });
    return wait;
  }

  /**
   * Asientos del historial del dispositivo con seq mayor que sinceSeq.
   * La app pagina la respuesta (23 dic 2026); este método sigue las
   * páginas hasta completar y devuelve el conjunto entero. Con una
   * app antigua sin paginación devuelve la única página.
   */
  async syncHistory(sinceSeq: number): Promise<Array<Record<string, unknown>>> {
    const all: Array<Record<string, unknown>> = [];
    let since = sinceSeq;
    for (let page = 0; page < 64; page++) {
      const wait = deferred<HistorySyncFrame>();
      wait.timer = setTimeout(() => {
        const index = this.pendingHistory.indexOf(wait);
        if (index >= 0) this.pendingHistory.splice(index, 1);
        wait.reject(new EnlaceError(`sin history_sync en ${this.ackTimeoutMs} ms`));
      }, this.ackTimeoutMs);
      this.pendingHistory.push(wait);
      this.send({ type: "sync_history", sinceSeq: since });
      const frame = await wait.promise;
      all.push(...frame.entries);
      if (!frame.more) break;
      since = frame.nextSince ?? since;
    }
    return all;
  }

  // -- recepción -------------------------------------------------------

  private onMessage(data: unknown): void {
    let frame: Record<string, unknown>;
    try {
      frame = JSON.parse(String(data)) as Record<string, unknown>;
    } catch {
      return;
    }
    if (typeof frame !== "object" || frame === null) return;
    switch (frame.type) {
      case "presence": {
        const presence = frame as PresenceFrame;
        this.send({ type: "ack", ts: presence.ts });
        this.onPresence?.(presence);
        break;
      }
      case "ack": {
        // Ack de comando (lleva cmd; el de presencia lleva ts y es saliente).
        const cmd = typeof frame.cmd === "string" ? frame.cmd : undefined;
        if (!cmd) break;
        const orderId = this.orderIdByCmd.get(cmd);
        const pending = orderId ? this.pendingOrders.get(orderId) : undefined;
        if (pending) pending.acked = true;
        this.onAck?.(cmd);
        break;
      }
      case "result": {
        const result = frame as unknown as ResultFrame;
        const pending = this.pendingOrders.get(result.id);
        if (pending) {
          this.pendingOrders.delete(result.id);
          this.orderIdByCmd.delete(pending.cmd);
          if (pending.result.timer) clearTimeout(pending.result.timer);
          pending.result.resolve(result);
        }
        break;
      }
      case "batch_ack": {
        const ack = frame as unknown as BatchAckFrame;
        this.settle(this.pendingBatchAcks, ack.batch, ack);
        break;
      }
      case "batch_status": {
        const status = frame as unknown as BatchStatusFrame;
        this.settle(this.pendingBatchStatus, status.batch, status);
        break;
      }
      case "history_sync": {
        const sync = frame as unknown as HistorySyncFrame;
        const wait = this.pendingHistory.shift();
        if (wait) {
          if (wait.timer) clearTimeout(wait.timer);
          wait.resolve(sync);
        }
        break;
      }
    }
  }

  // -- utilidades --------------------------------------------------------

  private send(frame: Record<string, unknown>): void {
    if (this.closed) {
      throw new EnlaceError("el cliente está cerrado");
    }
    this.ws.send(JSON.stringify(frame));
  }

  private waitFor<T>(
    map: Map<string, Deferred<T>>,
    key: string,
    timeoutMs: number,
    what: string,
  ): Promise<T> {
    const wait = deferred<T>();
    wait.timer = setTimeout(() => {
      map.delete(key);
      wait.reject(new EnlaceError(`sin ${what} para ${key} en ${timeoutMs} ms`));
    }, timeoutMs);
    map.set(key, wait);
    return wait.promise;
  }

  private settle<T>(map: Map<string, Deferred<T>>, key: string, value: T): void {
    const wait = map.get(key);
    if (!wait) return;
    map.delete(key);
    if (wait.timer) clearTimeout(wait.timer);
    wait.resolve(value);
  }

  private failAll(error: Error): void {
    for (const pending of this.pendingOrders.values()) {
      if (pending.result.timer) clearTimeout(pending.result.timer);
      pending.result.reject(error);
    }
    this.pendingOrders.clear();
    this.orderIdByCmd.clear();
    for (const map of [this.pendingBatchAcks, this.pendingBatchStatus]) {
      for (const wait of map.values()) {
        if (wait.timer) clearTimeout(wait.timer);
        wait.reject(error);
      }
      map.clear();
    }
    for (const wait of this.pendingHistory.splice(0)) {
      if (wait.timer) clearTimeout(wait.timer);
      wait.reject(error);
    }
  }
}
