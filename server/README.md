# The agent-side backend

This package is the agent's end of the Link2Agents channel. Since
the channel is inverted — the phone hosts the listener — the piece
that runs in production is the **client**: it dials the app on the
phone, authenticates with its counterpart token, answers presence
frames, and reconnects with exponential backoff (5 s → 60 s)
whenever either side restarts. The WebSocket server that also
lives here is the protocol's reference implementation: it proved
the protocol end to end before the listener moved into the app,
and it is kept as an executable reference and a possible future
host. The protocol itself is specified in `docs/PROTOCOL.md`.

## Pieces

- `enlace_server/client.py` — the presence client. It writes a
  queryable presence record (`presence.json`: connection state,
  battery, network, Shizuku state, last heartbeat) and applies the
  symmetric silence watch: if the phone goes quiet for ~5 minutes
  on an open connection, it is presumed down and the client redials.
- `enlace_server/device.py` — `DeviceSession`, the operations API:
  orders with deduplication, batches validated whole before they
  run, APK uploads chunked and SHA-256-verified, screenshots as
  verified downloads. It doubles as a batch tool:
  `python -m enlace_server.device ops.json` runs a JSON list of
  orders and prints each verdict.
- `enlace_server/app.py` — the reference WebSocket server (the
  pre-inversion endpoint), with the presence registry and the
  silence tracker the client reuses.
- `enlace_server/config.py` — configuration from the environment;
  tokens are read from files, never from the environment itself.

## Install (supervised, systemd)

```bash
uv sync
./install.sh
```

`install.sh` creates the state directory
(`~/.local/share/enlace-server/`), writes `enlace-server.env`
(mode 0600) if it does not exist, and installs two system units:
`enlace-client.service` (the presence client, the one that matters)
and `enlace-server.service` (the reference server, bound to
localhost unless configured otherwise). Both run with
`Restart=always`.

Two values in the env file are yours to set:

| Variable | Value |
|---|---|
| `ENLACE_DEVICE_HOST` | The phone's Tailscale address (100.64.0.0/10). The app shows it on its status screen. |
| `ENLACE_CLIENT_TOKEN_FILE` | Path to the file holding your counterpart token (default: `client-token` in the state directory). Create the counterpart in the app, and copy the token it shows into this file once. Keep it 0600. |

Other variables (bind address and port for the reference server,
silence thresholds, backoff, an optional CONNECT proxy for
environments whose tailnet is only reachable through one) are
documented in the modules' docstrings.

## Tests

```bash
uv sync --group dev
python -m pytest tests
```

The suite runs the client and the device session against a fake
listener that speaks the same protocol — no phone involved.
