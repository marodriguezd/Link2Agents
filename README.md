# Link2Agents

Link2Agents lets an AI agent work on your Android phone — install
and remove apps, launch them, grant permissions, run a small set of
shell checks, and see and touch the screen — through a channel that
only exists inside your own [Tailscale](https://tailscale.com)
network. The endpoint lives on the phone itself; your agent connects
to it from wherever it runs.

It was built to replace the usual wireless-ADB bridge, whose failure
modes are structural: pairing ports that change, sessions that drop
mid-install, a forwarder process that has to stay alive. Here the
work executes on the phone, the channel reconnects by itself, and
every operation the agent performs is written to a history you can
read on the phone.

[README in Spanish](README_ES.md) · [Deutsch](README_DE.md) ·
[Français](README_FR.md) · [Italiano](README_IT.md) ·
[简体中文](README_ZH.md)

## Getting started

You need: an Android phone (Android 8.0+, API 26) with Tailscale
signed into your tailnet, [Shizuku](https://shizuku.rikka.app)
running on it, and a machine for your agent that is also on the
tailnet and can run Python 3.12+.

**Your part is four steps. Your agent does everything else.**

1. Install the app on the phone (build it from this repo, see
   below, or take an APK built from it).
2. Connect the app to Shizuku: open Link2Agents, start its service,
   and grant the Shizuku permission it asks for. Enable the
   Link2Agents accessibility service too if you want the agent to
   see and touch the screen.
3. In the app, create a *counterpart* for your agent. The app shows
   a token, once.
4. Give that token to your agent. Done.

**Your agent's part** (this repo is written so an agent can set
itself up from it — point yours at `AGENTS.md`):

```bash
git clone https://github.com/marodriguezd/Link2Agents.git
cd Link2Agents/server
uv sync
./install.sh   # installs the supervised presence client (systemd)
```

`install.sh` writes a state directory (`~/.local/share/enlace-server/`)
with an env file (mode 0600). In it, the agent sets
`ENLACE_DEVICE_HOST` to the phone's Tailscale address — the app
shows it on its status screen — and saves the counterpart token to
the token file the env file points at. From there the presence
client keeps the channel up on its own: it dials the phone, answers
its heartbeats, and reconnects with backoff whenever either side
restarts.

Driving the phone from the agent side is a small Python API
(`server/enlace_server/device.py`) and a typed TypeScript SDK
(`ops/ts/`):

```python
async with DeviceSession(config, token) as phone:
    await phone.install_apk("app.apk")          # verified, then installed silently
    await phone.order("launch_app", {"package": "com.example.app"})
    tree = await phone.order("screen_tree")     # passwords always masked
```

## Building the app

Requires JDK 21 and the Android SDK (compile SDK 37).

```bash
./scripts/gauntlet.sh   # the one gate: secret scan, catalog drift
                        # check, unit tests, lint, assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`. The package id is
`com.marodriguezd.enlace`; it stays stable across versions so
updates install in place and keep the pairing.

## What the agent can do

The operation list is **closed** — if an operation is not in
`ops/catalog.json`, the phone will not run it. Version 1:

- `ping`, and presence with battery, network and queue state every
  30 s.
- Install APKs uploaded through the channel itself (chunked, with
  size and SHA-256 verified before anything is installed), uninstall
  packages, launch apps.
- Grant and revoke runtime permissions.
- A named shell catalog (`device_info`, `fleet_packages`, `battery`,
  `storage`) — templates, never free-form shell text.
- The screen, through accessibility: node tree (password contents
  never leave the phone), tap, swipe, key presses, screenshots, and
  typing into non-password fields only.

Orders carry client ids and are deduplicated: resending an order
returns its recorded result instead of running it twice. Orders can
be batched; a batch is validated whole before anything in it runs.

## Safety model

- **A token per counterpart, revocable on its own.** Each agent (or
  machine) you pair gets its own token, stored on the phone
  encrypted with Android Keystore. Revoking a counterpart in the
  app cuts that agent's access immediately and touches nothing
  else. There is no master token.
- **The listener binds only to the phone's Tailscale address**,
  discovered at runtime in 100.64.0.0/10. It never binds 0.0.0.0:
  no surface on your LAN or the internet.
- **Rails on the dangerous edges.** The agent cannot uninstall
  Link2Agents itself, cannot uninstall apps outside the set you
  allow, and there is no factory-reset operation at all. Typing
  into password fields is refused twice, in two components.
- **A visible history.** Every accepted and executed order is
  recorded on the phone, in the app, where you can read it.
- **A kill switch.** Stopping the service or revoking the Shizuku
  permission stops everything at once.
- **No root.** The privilege is Shizuku (ADB-level), nothing more.

## Repository layout

- `app/` — the Android app (Kotlin, Jetpack Compose).
- `server/` — the agent-side Python backend: presence client,
  device session, batch runner. See `server/README.md`.
- `ops/catalog.json` — the closed operation list, the single source
  of truth the app, the Python client and the TypeScript SDK are
  checked against.
- `ops/ts/` — the TypeScript SDK.
- `docs/PROTOCOL.md` — the channel protocol, frame by frame.
- `docs/design-notes.md` — what was adopted from Buddy and
  aShell You, and what was not.
- `docs/dependencias.md` — the dependency record: what is used and
  the vulnerability check behind each choice (in Spanish).
- `AGENTS.md` — the working contract for an agent developing or
  deploying this project.

## License

GPL-3.0. See `LICENSE`.
