import assert from "node:assert/strict";
import { after, before, test } from "node:test";

import { WebSocket, WebSocketServer } from "ws";

import { EnlaceClient, EnlaceError } from "../src/client.js";
import { launchApp, ping, pressKey, tap } from "../src/ops.js";

/**
 * Integración del cliente contra una app falsa mínima (servidor WS
 * en el propio test) con la semántica del protocolo: auth, presencia
 * con ack de cortesía, ack de comando al encolar y resultado
 * correlado por id, batch/batch_ack/batch_status y sync_history.
 */

interface ReceivedFrame {
  type: string;
  [key: string]: unknown;
}

const received: ReceivedFrame[] = [];
const batchOps = new Map<string, Array<{ cmd: string; op: string }>>();
let wss: WebSocketServer;
let url: string;

function handleFrame(ws: WebSocket, frame: ReceivedFrame): void {
  received.push(frame);
  switch (frame.type) {
    case "auth":
      ws.send(JSON.stringify({ type: "presence", ts: 111, device: "Fake Phone" }));
      break;
    case "order": {
      // Acuse al encolar, resultado después (ping tarda más a propósito:
      // los resultados llegan desordenados y el cliente correlaciona por id).
      ws.send(JSON.stringify({ type: "ack", cmd: frame.cmd }));
      const delay = frame.op === "ping" ? 40 : 5;
      setTimeout(() => {
        ws.send(
          JSON.stringify({
            type: "result",
            id: frame.id,
            ok: true,
            detail: `hecho ${frame.op}`,
            ...(frame.op === "screen_tree" ? { output: "- FrameLayout" } : {}),
          }),
        );
      }, delay);
      break;
    }
    case "batch":
      batchOps.set(String(frame.batch), frame.ops as Array<{ cmd: string; op: string }>);
      ws.send(
        JSON.stringify({
          type: "batch_ack",
          batch: frame.batch,
          accepted: true,
          count: (frame.ops as unknown[]).length,
        }),
      );
      break;
    case "batch_status": {
      const ops = batchOps.get(String(frame.batch)) ?? [];
      ws.send(
        JSON.stringify({
          type: "batch_status",
          batch: frame.batch,
          ops: ops.map((o) => ({ cmd: o.cmd, op: o.op, status: "ok", ok: true, detail: "hecho" })),
          done: true,
        }),
      );
      break;
    }
    case "sync_history":
      ws.send(
        JSON.stringify({
          type: "history_sync",
          entries: [{ seq: Number(frame.sinceSeq) + 1, op: "ping", ok: true }],
        }),
      );
      break;
  }
}

before(async () => {
  wss = new WebSocketServer({ port: 0 });
  await new Promise<void>((resolve) => wss.on("listening", resolve));
  const address = wss.address();
  const port = typeof address === "object" && address !== null ? address.port : 0;
  url = `ws://127.0.0.1:${port}/enlace`;
  wss.on("connection", (ws) => {
    ws.on("message", (data) => handleFrame(ws, JSON.parse(String(data)) as ReceivedFrame));
  });
});

after(async () => {
  await new Promise<void>((resolve) => wss.close(() => resolve()));
});

async function connectClient(extra: object = {}): Promise<EnlaceClient> {
  return EnlaceClient.connect(url, "token-falso", {
    orderTimeoutMs: 5_000,
    ackTimeoutMs: 2_000,
    ...extra,
  });
}

test("connect autentica, recibe presencia y la confirma con ack", async () => {
  const presences: unknown[] = [];
  const client = await connectClient({ onPresence: (f: unknown) => presences.push(f) });
  try {
    // Esperar a la condición, no un sueño fijo: con la máquina
    // cargada (el guantelete en paralelo) 50 ms no bastaban para el
    // viaje de ida y vuelta de auth + presencia + ack, y el test
    // fallaba sin que nada estuviera roto (flake cazado el 22 dic
    // 2026 durante la pieza del puente). Las aserciones no cambian.
    const deadline = Date.now() + 2_000;
    while (
      Date.now() < deadline &&
      !(
        received.some((f) => f.type === "auth") &&
        presences.length >= 1 &&
        received.some((f) => f.type === "ack" && f.ts === 111)
      )
    ) {
      await new Promise((r) => setTimeout(r, 10));
    }
    const auth = received.find((f) => f.type === "auth");
    assert.equal(auth?.client, "Enlace TS");
    assert.equal(auth?.token, "token-falso");
    assert.equal(presences.length, 1);
    assert.equal((presences[0] as { device: string }).device, "Fake Phone");
    // La cortesía del protocolo: el cliente confirmó la presencia.
    assert.ok(received.some((f) => f.type === "ack" && f.ts === 111));
  } finally {
    client.close();
  }
});

test("order: el ack llega antes que el resultado y el resultado es el de su cmd", async () => {
  const events: string[] = [];
  const client = await connectClient({
    onAck: (cmd: string) => events.push(`ack:${cmd}`),
  });
  try {
    const outcome = await client.order(pressKey({ key: "back" }));
    events.push(`result:${outcome.cmd}`);
    assert.equal(outcome.ok, true);
    assert.equal(outcome.detail, "hecho press_key");
    assert.equal(outcome.acked, true);
    assert.deepEqual(events, [`ack:${outcome.cmd}`, `result:${outcome.cmd}`]);
    // La trama en el cable lleva id, cmd, op y args como cadenas.
    const frame = received.find((f) => f.type === "order" && f.op === "press_key");
    assert.equal(typeof frame?.id, "string");
    assert.equal(frame?.cmd, outcome.cmd);
    assert.deepEqual(frame?.args, { key: "back" });
  } finally {
    client.close();
  }
});

test("order: resultados desordenados se correlacionan por id", async () => {
  const client = await connectClient();
  try {
    const [slow, fast] = await Promise.all([
      client.order(ping()), // la falsa tarda 40 ms
      client.order(launchApp({ package: "com.example.app" })), // 5 ms
    ]);
    assert.equal(slow.detail, "hecho ping");
    assert.equal(fast.detail, "hecho launch_app");
    assert.notEqual(slow.cmd, fast.cmd);
    assert.notEqual(slow.id, fast.id);
  } finally {
    client.close();
  }
});

test("order: los argumentos numéricos viajan como cadenas (espejo del cliente Python)", async () => {
  const client = await connectClient();
  try {
    await client.order(tap({ x: 100, y: 200 }));
    const frame = received.find((f) => f.type === "order" && f.op === "tap");
    assert.deepEqual(frame?.args, { x: "100", y: "200" });
  } finally {
    client.close();
  }
});

test("order: un comando inválido se rechaza en el cliente y no viaja", async () => {
  const client = await connectClient();
  try {
    const before = received.filter((f) => f.type === "order").length;
    await assert.rejects(
      client.order({ op: "tap", args: { x: -1, y: 0 } }),
      (error: unknown) => error instanceof EnlaceError && /inválido/.test(error.message),
    );
    const afterCount = received.filter((f) => f.type === "order").length;
    assert.equal(afterCount, before);
  } finally {
    client.close();
  }
});

test("submitBatch + batchStatus: aceptación como unidad y consulta sin reenviar", async () => {
  const client = await connectClient();
  try {
    const ack = await client.submitBatch([
      launchApp({ package: "com.example.app" }),
      pressKey({ key: "home" }),
    ]);
    assert.equal(ack.accepted, true);
    assert.equal(ack.count, 2);
    const frame = received.find((f) => f.type === "batch" && f.batch === ack.batch);
    const ops = (frame?.ops ?? []) as Array<{ cmd: string; op: string }>;
    assert.equal(ops.length, 2);
    assert.ok(ops.every((o) => typeof o.cmd === "string" && o.cmd.length > 0));
    assert.deepEqual(
      ops.map((o) => o.op),
      ["launch_app", "press_key"],
    );
    const status = await client.batchStatus(ack.batch);
    assert.equal(status.done, true);
    assert.equal(status.ops.length, 2);
    assert.ok(status.ops.every((o) => o.status === "ok"));
  } finally {
    client.close();
  }
});

test("submitBatch: más de 50 operaciones se rechaza en el cliente", async () => {
  const client = await connectClient();
  try {
    await assert.rejects(client.submitBatch(Array.from({ length: 51 }, () => ping())), /demasiado grande/);
  } finally {
    client.close();
  }
});

test("syncHistory devuelve los asientos posteriores a sinceSeq", async () => {
  const client = await connectClient();
  try {
    const entries = await client.syncHistory(5);
    assert.equal(entries.length, 1);
    assert.equal(entries[0]?.seq, 6);
  } finally {
    client.close();
  }
});
