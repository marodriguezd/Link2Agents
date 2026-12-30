# AGENTS.md — Link2Agents: working contract

> Repository: `marodriguezd/Link2Agents` — public, GPL-3.0.
> App package: `com.marodriguezd.enlace` (stable on purpose: updates
> must install in place and keep the pairing).
> Protocol: `docs/PROTOCOL.md`. Design background:
> `docs/design-notes.md`. What this is, who it is for, the model
> and the rails, in plain language: `ABOUT.md`. If this file and
> the code disagree, the code wins and this file is the bug.

## What this is

An Android app (Kotlin + Jetpack Compose) that hosts a WebSocket
listener **on the phone itself**, bound only to the phone's
Tailscale address, plus the agent-side Python backend that dials
it. Through the channel an AI agent performs a closed list of
device operations — installs, launches, permission grants, a named
shell catalog, and screen interaction through accessibility — with
the phone's Shizuku privilege doing the work on-device. The
wire protocol, the operation catalog and the safety rails are the
product; the app's UI is deliberately minimal (status, start/stop,
counterpart and permission management, history).

## Continuous improvement (standing rule, owner's call 22 Dec 2026)

Everything that real use shows can be improved in Enlace, is
improved in Enlace, so the channel grows more robust from real
use. Any gap or improvement that real work uncovers — in the
channel itself or in how its consumers use it — is implemented
inside the closed frame (Tailscale only, Shizuku only, minimal
UI, the rails below) without asking the owner piece by piece.
Only what would leave that frame goes back to the owner as a
decision. Improvements land the way everything lands here: a
named piece, the gauntlet green, verified against the real
device when the piece touches the device.

The rule covers more than failures: **anything measurable that
can be improved, is improved**, with the measurement as the
evidence — measure, catch what fails or underperforms, keep
the version that does not fail (SkillOpt as the engine). The
standing example is upload throughput: measured at ~56 KB/s on
22 Dec 2026 (ack-per-chunk); beaten on 23 Dec 2026 by the F3 fast
path (binary frames, 1 MiB chunks, an 8 MiB cumulative-ack
window): 42 KiB/s → 1.49 MB/s (×35) on the same 20 MiB file and
network, where the remaining ceiling is the path (egress proxy +
tailnet/DERP), not the protocol — the measurement lives in
docs/PROTOCOL.md.

The direction all of it serves is the product's north star
(owner's words, 22 Dec 2026): **an external agent should need
nothing beyond Enlace to work on the phone**. That criterion
decides what enters the catalog and which improvements count
as the right direction. Workarounds that bridge a gap the
channel cannot yet cover — the ADB dumb pipe for very large
APK transfers is the standing one — are loans, not
destinations: each is retired the day the channel covers the
same ground at a viable speed.

## Charter (owner's words, 26 Dec 2026)

«Enlace debe ser tus manos y ojos en Android que te permitan
hacer todo sin mí menos cosas de verificación y cosas muy
sensibles» — Enlace is the agent's hands and eyes on the owner's
Android: full autonomy and authority to work the phone without
the owner, with two classes out of default scope, which always
go up to him:

- **Verifications** — one-time codes, identity verification.
- **The very sensitive** — credentials, payments and equivalents.

Companion standing authorization (26 Dec 2026, 00:59): system
consent surfaces are operated by default through Enlace, with
no in-the-moment OK — this supersedes the 23 Dec caution that
asked for an express OK per consent surface. The reporting
duties stand: warn just before any reboot, and declare what
data each device pass touched. The mechanized text rail above
is the charter's floor, not its ceiling: the two classes bind
every input route, taps and sequences included, not just typed
text.

## Deploying it (for an agent setting this up)

The human's part is four steps: install the app, connect it to
Shizuku (and enable the accessibility service), create a
counterpart in the app, and hand you the token it shows. Everything
else is yours:

1. `cd server && uv sync && ./install.sh` — installs the
   supervised presence client (systemd, `Restart=always`) and the
   state directory `~/.local/share/enlace-server/`.
2. Set `ENLACE_DEVICE_HOST` in `enlace-server.env` to the phone's
   Tailscale address (the app's status screen shows it) and save
   the counterpart token to the token file (0600).
3. Verify: the client log shows authentication, and
   `presence.json` reports `connected: true` with heartbeats every
   ~30 s. A first `ping` order through `DeviceSession` should
   return `pong (shizuku: listo)` when Shizuku is granted.
4. Keep the channel: the client reconnects on its own after phone
   reboots, app updates and your own restarts. If presence goes
   silent for ~5 min on an open connection, the phone is presumed
   down — that signal is the one to act on.

Details: `server/README.md`.

## Safety rails (not negotiable)

- **No secrets in the repo.** Pairing tokens are generated by the
  app per counterpart and stored on the phone encrypted with
  Android Keystore; on the agent side they live in a 0600 file
  outside the repo. Never write a token into code, a repo file, a
  log or a commit message.
- **Closed operation list.** The catalog (`ops/catalog.json`) is
  the whole of what the phone will execute. Adding an operation
  means changing the catalog and every implementation together —
  the gauntlet's drift check fails otherwise.
- **Text rail, mechanized.** The agent never types passwords,
  one-time codes or payment data. Password fields render masked in
  the screen tree, and text injection refuses them in two
  independent components. Do not weaken either check.
- **Bounded damage.** No uninstalling the app itself, no
  uninstalling packages outside the allowed set, no data deletion
  without an on-phone confirmation, no factory reset operation at
  all, no root.
- **Visible history.** Every accepted and executed order is
  recorded in the app's on-phone history. An operation that leaves
  no trace does not ship.
- **Kill switch stays.** Stopping the service or revoking the
  Shizuku permission must always stop everything immediately.

## Building and checking

One gate, identical locally and in CI:

```bash
./scripts/gauntlet.sh
```

It runs, in order: a secret scan over `app/src`, the catalog drift
check (`scripts/check-catalog.py`), `:app:testDebugUnitTest`,
`:app:lintDebug` (warnings are errors), `:app:assembleDebug`.
The Python side: `cd server && uv sync --group dev && python -m
pytest tests`. The TypeScript SDK: `cd ops/ts && npm test`.
Needs JDK 21 and the Android SDK (compile SDK 37, min SDK 26).

Exception, recorded deliberately: the Blood client in
`client-blood/` is not built by the gauntlet yet (the Blood
toolchain is not installed in CI). Its own gate is
`cd client-blood && blood check && blood test &&
tests/paridad_b0.sh` — unit tests for the proxy parser plus a
hermetic parity run against the Python suite's FakeApp and raw
protocol probes. Folding it into the gauntlet is pending a
decision on installing the Blood toolchain in CI.

Version bumps are deliberate: latest fully stable only, and every
dependency adoption is recorded with its vulnerability check in
`docs/dependencias.md`. (Standing example: the app implements
RFC 6455 itself in `MiniWsServer` because the current stable
Java-WebSocket release carries an unpatched CVE — the reasoning is
in that file.)

## Layout

- `app/` — the Android app: listener (`channel/`), executor over
  Shizuku (`executor/`), accessibility gateway (`accessibility/`),
  presence (`presence/`), service and survival (`service/`), the
  minimal UI (`MainActivity.kt`, `ui/`).
- `server/` — the Python backend (client, device session,
  reference server, systemd units, `install.sh`).
- `client-blood/` — the Blood client: the VM-side migration of
  the Python client (transport, session, orders), built piece
  by piece against the Python implementation as parity oracle.
- `ops/` — `catalog.json` and the TypeScript SDK (`ops/ts/`).
- `docs/` — protocol, design notes, dependency record.
- `skills/` — the vendored skills set for this stack, plus
  house-authored skills (marked as such), with provenance and
  licenses in `skills/PROVENANCE.md`.
