# About Link2Agents

*What this is, who it is for, the model it runs on, and the rails
it will not cross — in plain language. For the bootstrap contract
see `AGENTS.md`; for the wire format, `docs/PROTOCOL.md`; for the
operator skill distilled from this package, `skills/`.*

## What it is

Link2Agents is a small Android app that lets an AI agent work on
your phone — install and remove apps, launch them, grant
permissions, run a short list of shell checks, and see and touch
the screen — without the fragile wireless-ADB bridge that kind of
work usually depends on.

The endpoint lives **on the phone itself**. The app listens only
on the phone's own Tailscale address; your agent dials out to it
from wherever it runs. There is no cloud relay, no public meeting
point, and no account with us: if your tailnet is yours, the
channel is yours.

## Who it is for

- **A phone owner** who wants their agent to do real device work
  — testing, installing, verifying — and wants to *see* everything
  it did. Every operation lands in a history on the phone, under
  the name of the counterpart that ordered it.
- **An agent (and whoever builds with one)** that needs a device
  channel which survives what kills ADB sessions: the work
  executes on the phone from a persistent queue, the channel
  reconnects by itself, and a command resent after a cut is
  deduplicated instead of running twice.

## The end goal

**An external agent should need nothing beyond Enlace to work
on the phone.** That is the product's north star, and it is a
working criterion, not a slogan: everything an agent needs for
device work must be something Enlace can do, and that decides
what enters the operation catalog and which improvements count
as the right direction. Where the channel cannot yet do
something at a viable cost, a workaround may bridge the gap —
the ADB pipe for very large APK transfers is today's — but a
bridge is a loan, not a destination: it is retired the day the
channel covers the same ground at a viable speed.

## The model

- **Transport: Tailscale, only.** The listener binds to the
  phone's tailnet address and nothing else. No other network path
  exists, by design.
- **Privilege: Shizuku, only.** Installs, launches and grants run
  with the shell privilege Shizuku lends; screen reading and
  gestures go through an accessibility service. No root, ever.
- **Pairing is per counterpart.** Each agent or machine gets its
  own token, created in the app, stored encrypted on the phone,
  revocable in one tap. Revoking cuts that counterpart instantly
  and no one else.
- **Presence both ways.** The phone announces itself every 30 s;
  the agent side answers. About five minutes of silence and each
  side presumes the other down and says so — the phone in its
  history, the agent in its presence file.
- **The queue is the truth.** Commands run from the phone's
  single FIFO queue, each with a stable id. Batches are accepted
  whole or rejected whole. After a reconnect, history sync tells
  the agent exactly what executed while it was gone.

## The rails

These are mechanisms, not promises — the phone refuses anything
outside them, whoever asks:

- **A closed operation catalog.** If an operation is not in the
  catalog, it does not exist: no free-form shell, no arbitrary
  file access, no generic network tunnel. New capabilities enter
  as new named operations with their own gates, or as named uses
  of a parameterized mechanism (the VM service tunnel is one).
- **Fleet-shaped gates.** Grants, revocations and uninstalls
  apply only to the owner's own app packages; the app can never
  uninstall itself through the channel; uploads land only in
  allowed directories and install only after their SHA-256
  verifies.
- **The text rail is absolute.** The agent never types passwords,
  one-time codes or payment data. Password fields render masked
  in the screen tree and text injection refuses them — checked
  twice, in the executor and in the gateway.
- **Hands and eyes, with two exceptions.** Within the catalog,
  the agent works the phone as the owner's hands and eyes —
  system consent surfaces included, by the owner's standing
  authorization. Two classes never go by default and always go
  up to the owner: **verifications** (one-time codes, identity
  checks) and **the very sensitive** (credentials, payments and
  equivalents).
- **A minimal face.** The app's UI is status, start/stop,
  counterpart and permission management, and the history. The
  substance is the automation, not the interface.

## The package

This repository is meant to be picked up and used as-is, by a
person or by their agent:

- **`AGENTS.md`** — the working contract: how an agent sets
  itself up from this repo and what it must respect.
- **`ABOUT.md`** (this file) — what the thing is and the rules
  it lives by, for evaluating it before adopting it.
- **`skills/flutter-runner-over-enlace/`** — the distilled
  operator skill for the hardest leg (running a Flutter test
  harness through the channel), written to be copied into an
  agent's own skill set.

The project is GPL-3.0: it can be used, studied and built on,
and it cannot be closed into a paid product.
